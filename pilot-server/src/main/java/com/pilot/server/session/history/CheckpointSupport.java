package com.pilot.server.session.history;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentReferences;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.workspace.HistoryFileChange;
import com.pilot.server.workspace.RunSnapshotService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 检查点内部协作器：收敛检查点定位、工作区占用守卫、分支创建（含附件继承与 Worktree 隔离）及摘要起点解析。
 */
@Slf4j
class CheckpointSupport {

    private final SessionService sessions; // 会话事件与元数据服务
    private final RunStarter runs; // 运行槽位与工作区锁服务
    private final RunSnapshotService snapshots; // 代码与对话检查点快照服务
    private final ConversationRepository conversations; // 模型对话记忆仓储
    private final PlanRepository plans; // 会话执行计划仓储
    private final AgentProperties properties; // 默认工作区配置
    private final TaskControlService tasks; // 任务契约状态服务
    private final AttachmentReferences attachmentReferences; // 附件引用继承解析器

    CheckpointSupport(SessionService sessions, RunStarter runs, RunSnapshotService snapshots,
        ConversationRepository conversations, PlanRepository plans, AgentProperties properties,
        TaskControlService tasks, AttachmentReferences attachmentReferences) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runs = Checks.isNotNull(runs, "runs 不能为空");
        this.snapshots = Checks.isNotNull(snapshots, "snapshots 不能为空");
        this.conversations = Checks.isNotNull(conversations, "conversations 不能为空");
        this.plans = Checks.isNotNull(plans, "plans 不能为空");
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
        this.tasks = Checks.isNotNull(tasks, "tasks 不能为空");
        this.attachmentReferences = Checks.isNotNull(attachmentReferences, "attachmentReferences 不能为空");
    }

    /** 只有用户输入可以当检查点，代码回退范围从选中那一轮算起。 */
    Selection select(String id, long sequence) {
        Session session = requireSession(id);
        List<EventEnvelope> events = sessions.events(id);
        EventEnvelope selected = events.stream()
            .filter(event -> event.sequence() == sequence && event.payload() instanceof RunStarted).findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "该消息已变化，请刷新后重新选择用户消息"));
        List<String> runIds = events.stream().filter(event -> event.sequence() >= sequence).map(EventEnvelope::runId)
            .filter(runId -> runId != null && !runId.isBlank() && !runId.startsWith("compact_")).distinct().toList();
        return new Selection(session, selected, events, runIds, ((RunStarted)selected.payload()).input());
    }

    Session requireSession(String id) {
        return SessionLookup.require(sessions, id);
    }

    String claim(String id) {
        requireSession(id);
        return runs.claimRun(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "该会话仍在运行，请等任务结束或停止后再操作"));
    }

    void checkRevision(Selection selection, Long revision) {
        Checks.isTrue(revision == null || selection.getEvents().getLast().sequence() == revision,
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "对话在预览后已变化，请关闭并重新选择检查点"));
    }

    /** 当前会话空闲还不够，其他对话也可能在写同一个目录。 */
    void requireIdleWorkspace(Session source, String slot) {
        String sourceWorkspace = workspace(source);
        for (Session session : sessions.list()) {
            Checks.isTrue(
                !(sameWorkspace(sourceWorkspace, workspace(session))
                    && runs.activeRun(session.id()).filter(runId -> !runId.equals(slot)).isPresent()),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "同一工作区有其他对话正在运行，请等它结束再回退代码"));
        }
    }

    /** 逐轮确认快照还属于现在的工作区，不能把原项目的内容恢复到新目录。 */
    RunSnapshotService.RestorePreview codePreview(Selection selection) {
        RunSnapshotService.RestorePreview preview = snapshots.preview(selection.getRunIds());
        String currentWorkspace = workspace(selection.getSession());
        for (String runId : selection.getRunIds()) {
            RunSnapshotService.SnapshotMeta meta = snapshots.meta(runId);
            if (meta != null && !sameWorkspace(currentWorkspace, meta.workspace())) {
                List<String> unavailable = new ArrayList<>(preview.unavailable());
                unavailable.add("当前工作区与检查点不同，请切回原工作区后回退代码");
                return new RunSnapshotService.RestorePreview(preview.files(), preview.conflicts(), unavailable);
            }
        }
        return preview;
    }

    String workspace(Session session) {
        return session.workspace() == null || session.workspace().isBlank() ? properties.workspace()
            : session.workspace();
    }

    /** 从选中消息之前的状态建分支，原输入单独返回，方便用户修改后再发。 */
    CheckpointController.ForkResponse createFork(String id, CheckpointController.Request request,
        GitWorktrees worktrees) {
        Selection selection = select(id, request.sequence());
        checkRevision(selection, request.revision());
        RunSnapshotService.ConversationCheckpoint checkpoint =
            Checks.isNotNull(snapshots.conversation(selection.getEvent().runId()),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "对话检查点不存在或已过期，无法创建分支"));

        // 1. 按需为 Git 仓库创建隔离 Worktree；若仓库尚无提交则平滑回退到共享目录
        Session source = selection.getSession();
        String forkWorkspace = source.workspace();
        GitWorktrees.Created isolated = tryIsolateWorktree(source, request.isolateWorktree(), worktrees);
        if (isolated != null) {
            forkWorkspace = isolated.path();
        }

        // 2. 创建分支会话并复制分叉点前的事件、任务、对话记忆与计划；任一步失败整体回滚
        Session fork = sessions.createSession(source.title() + " · 分支", forkWorkspace, source.projectId(), false);
        try {
            sessions.updateForkOrigin(fork.id(), source.id(), request.sequence(), source.title());
            publishEventsBefore(fork.id(), source.id(), selection.getEvents(), request.sequence());
            tasks.restoreTo(fork.id(), selection.getEvent().runId());
            conversations.save(fork.id(), copyForkMessages(source.id(), checkpoint.messages()));
            plans.save(fork.id(), checkpoint.plan());
        } catch (RuntimeException e) {
            rollbackFork(fork.id(), isolated, worktrees, e);
            throw e;
        }
        return new CheckpointController.ForkResponse(fork.id(), fork.title(), fork.workspace(), selection.getInput(),
            isolated == null ? "" : isolated.worktreeBranch(), source.id(), request.sequence(), source.title());
    }

    /** 同一句话可能问过好几次，先用检查点找确切位置。 */
    int resolveSummarizeStartIndex(Selection selection, List<Message> history) {
        if (history == null || history.isEmpty()) return -1;
        String target = selection.getInput() == null ? "" : selection.getInput().strip();
        int fromCheckpoint =
            matchCheckpointStartIndex(snapshots.conversation(selection.getEvent().runId()), history, target);
        if (fromCheckpoint >= 0) return fromCheckpoint;
        // 检查点对不上时从后往前找，跳过系统补进去的用户消息。
        for (int i = history.size() - 1; i >= 0; i--) {
            Message msg = history.get(i);
            if ("user".equals(msg.role()) && !Message.isInternalUserText(msg.content())
                && msg.content().strip().equals(target)) {
                return i;
            }
        }
        return -1;
    }

    /** 在分支会话重放选中位置之前的消息，起点那条消息留给后续步骤处理。 */
    private void publishEventsBefore(String forkId, String sourceId, List<EventEnvelope> events, long sequence) {
        for (EventEnvelope event : events) {
            if (event.sequence() >= sequence) break;
            sessions.publish(forkId, event.runId(), copyForkEvent(sourceId, event.payload()));
        }
    }

    /** 检查点保存的是这一轮开始前的记忆，对得上时下一条就是摘要起点。 */
    private static int matchCheckpointStartIndex(RunSnapshotService.ConversationCheckpoint checkpoint,
        List<Message> history, String target) {
        if (checkpoint == null || checkpoint.messages() == null) return -1;
        int size = checkpoint.messages().size();
        if (size == 0) {
            boolean firstMatches =
                "user".equals(history.getFirst().role()) && history.getFirst().content().strip().equals(target);
            return firstMatches ? 0 : -1;
        }
        if (history.size() > size && history.subList(0, size).equals(checkpoint.messages())) return size;
        return -1;
    }

    static List<String> relativePaths(List<HistoryFileChange> changes, boolean presentAfter) {
        return changes.stream().filter(change -> presentAfter ? change.after() != null : change.after() == null)
            .map(change -> change.root().relativize(change.target()).toString()).toList();
    }

    static boolean sameWorkspace(String first, String second) {
        if (first == null || second == null) {
            return Objects.equals(first, second);
        }
        return Path.of(first).toAbsolutePath().normalize().equals(Path.of(second).toAbsolutePath().normalize());
    }

    /** 分支默认尝试隔离 Git 工作区，条件不允许时仍可在原目录继续对话。 */
    private GitWorktrees.Created tryIsolateWorktree(Session source, Boolean isolateWorktree, GitWorktrees worktrees) {
        boolean shouldIsolate = !Boolean.FALSE.equals(isolateWorktree);
        if (!shouldIsolate || worktrees == null || source.workspace() == null || source.workspace().isBlank()) {
            return null;
        }
        Path sourcePath = Path.of(source.workspace());
        if (!worktrees.isGitRepository(sourcePath)) {
            return null;
        }
        try {
            return worktrees.create(sourcePath, "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
        } catch (IllegalArgumentException e) {
            // 例如仓库尚无提交时回退到共享目录，不阻断对话分支
            log.debug("创建隔离 worktree 失败，回退共享工作区: workspace={}, reason={}", sourcePath, e.getMessage());
            return null;
        }
    }

    /** 分支没建完整就撤回新记录和工作树，保留最初导致失败的原因。 */
    private void rollbackFork(String forkId, GitWorktrees.Created isolated, GitWorktrees worktrees,
        RuntimeException failure) {
        tasks.delete(forkId);
        conversations.delete(forkId);
        plans.delete(forkId);
        sessions.delete(forkId);
        if (isolated == null || worktrees == null) return;
        try {
            worktrees.remove(Path.of(isolated.path()), true);
        } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    /** 复制用户输入事件时把正文中引用的附件也带到分支里。 */
    private SessionEvent copyForkEvent(String sourceSessionId, SessionEvent payload) {
        if (!(payload instanceof RunStarted started)) {
            return payload;
        }
        List<Attachment> merged = mergeOwnedAttachments(sourceSessionId, started.input(), started.attachments());
        return merged == started.attachments() ? started
            : new RunStarted(started.input(), merged, started.imagePositions());
    }

    /** 保存给模型看的历史和页面展示的事件都需要保留原会话的附件引用。 */
    private List<Message> copyForkMessages(String sourceSessionId, List<Message> messages) {
        List<Message> copied = new ArrayList<>(messages.size());
        for (Message message : messages) {
            if (!"user".equals(message.role())) {
                copied.add(message);
                continue;
            }
            List<Attachment> merged = mergeOwnedAttachments(sourceSessionId, message.content(), message.attachments());
            copied.add(merged == message.attachments() ? message
                : new Message(message.role(), message.content(), message.toolCalls(), message.toolCallId(), merged,
                    message.imagePositions(), message.reasoningContent()));
        }
        return copied;
    }

    /** 按路径合并附件，显式上传过的保留原信息，正文只补缺的部分。 */
    private List<Attachment> mergeOwnedAttachments(String sourceSessionId, String text, List<Attachment> existing) {
        List<Attachment> inherited = attachmentReferences.ownedTextReferences(sourceSessionId, text);
        if (inherited.isEmpty()) {
            return existing;
        }
        Map<String, Attachment> merged = new LinkedHashMap<>();
        for (Attachment item : existing) {
            merged.put(item.path(), item);
        }
        for (Attachment item : inherited) {
            merged.putIfAbsent(item.path(), item);
        }
        return merged.size() == existing.size() ? existing : new ArrayList<>(merged.values());
    }

    @Getter
    static class Selection {
        private final Session session; // 目标会话实体
        private final EventEnvelope event; // 选中的用户消息起始事件
        private final List<EventEnvelope> events; // 会话完整事件流
        private final List<String> runIds; // 从选中事件起涉及的运行标识集合
        private final String input; // 选中节点对应的用户输入文本

        Selection(Session session, EventEnvelope event, List<EventEnvelope> events, List<String> runIds, String input) {
            this.session = session;
            this.event = event;
            this.events = events;
            this.runIds = runIds;
            this.input = input;
        }
    }
}
