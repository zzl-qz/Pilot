package com.pilot.server.session.history;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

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
import com.pilot.server.workspace.HistoryFileChange;
import com.pilot.server.workspace.RunSnapshotService;

import lombok.Getter;

/**
 * 会话检查点接口：按用户消息预览、回退代码或对话、撤销最近一次代码回退、创建分叉会话及局部摘要折叠。
 */
@RestController
@RequestMapping("/api/sessions/{id}/checkpoints")
public class CheckpointController {

    private static final Set<String> RESTORE_MODES = Set.of("code", "conversation", "both"); // 允许的回退模式集合

    private final SessionService sessions; // 会话事件与历史版本服务
    private final RunStarter runs; // 运行槽位、工作区锁与摘要入口
    private final RunSnapshotService snapshots; // 代码与对话快照服务
    private final ConversationRepository conversations; // 模型对话记忆仓储
    private final PlanRepository plans; // 会话执行计划仓储
    private final TaskControlService tasks; // 任务契约状态服务
    private final AttachmentReferences attachmentReferences; // 分叉附件并发保护锁与引用解析器
    private final HistoryEditCoordinator historyEdits; // 文件与数据库原子编辑协调器
    private final CheckpointSupport support; // 检查点定位、分叉与守卫内部协作器
    private GitWorktrees worktrees; // 可选 Git Worktree 隔离服务

    public CheckpointController(SessionService sessions, RunStarter runs, RunSnapshotService snapshots,
        ConversationRepository conversations, PlanRepository plans, AgentProperties properties,
        TaskControlService tasks, AttachmentReferences attachmentReferences, HistoryEditCoordinator historyEdits) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runs = Checks.isNotNull(runs, "runs 不能为空");
        this.snapshots = Checks.isNotNull(snapshots, "snapshots 不能为空");
        this.conversations = Checks.isNotNull(conversations, "conversations 不能为空");
        this.plans = Checks.isNotNull(plans, "plans 不能为空");
        Checks.isNotNull(properties, "properties 不能为空");
        this.tasks = Checks.isNotNull(tasks, "tasks 不能为空");
        this.attachmentReferences = Checks.isNotNull(attachmentReferences, "attachmentReferences 不能为空");
        this.historyEdits = Checks.isNotNull(historyEdits, "historyEdits 不能为空");
        this.support = new CheckpointSupport(sessions, runs, snapshots, conversations, plans, properties, tasks,
            attachmentReferences);
    }

    @Autowired(required = false)
    void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    /** 预览指定用户消息节点的回退影响范围与代码可恢复状态。 */
    @GetMapping
    public Preview preview(@PathVariable String id, @RequestParam long sequence) {
        CheckpointSupport.Selection selection = support.select(id, sequence);
        return new Preview(sequence, selection.getEvents().getLast().sequence(), selection.getInput(),
            selection.getRunIds().size(), snapshots.conversation(selection.getEvent().runId()) != null,
            support.codePreview(selection));
    }

    /** 按指定模式（仅代码、仅对话或二者一起）回退到目标用户消息发送前。 */
    @PostMapping("/restore")
    public RestoreResponse restore(@PathVariable String id, @RequestBody Request request) {
        Checks.isTrue(
            request != null && request.sequence() != null && request.mode() != null
                && RESTORE_MODES.contains(request.mode()),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择只撤代码、只撤对话或一起撤"));
        String slot = support.claim(id);
        try {
            boolean force = Boolean.TRUE.equals(request.force());
            String operationId = HistoryEditCoordinator.operationId(request.operationId());
            String operationKey =
                id + ":" + request.sequence() + ":" + request.mode() + ":" + request.revision() + ":" + force;
            Optional<RestoreResponse> completed = historyEdits.completed(operationId, operationKey,
                RestoreResponse.class);
            if (completed.isPresent()) {
                return completed.get();
            }

            // 1. 校验检查点版本、对话记忆可用性与待发队列
            CheckpointSupport.Selection selection = support.select(id, request.sequence());
            long historyRevision = sessions.historyRevision(id);
            support.checkRevision(selection, request.revision());
            boolean withConversation = !"code".equals(request.mode());
            RunSnapshotService.ConversationCheckpoint checkpoint =
                withConversation ? snapshots.conversation(selection.getEvent().runId()) : null;
            Checks.isTrue(!withConversation || checkpoint != null,
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "对话检查点不存在或已过期，无法恢复模型记忆"));
            Checks.isTrue(!withConversation || runs.queued(id).isEmpty(),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "请先处理等待发送的消息，再回退对话"));

            // 2. 收集代码与任务文件变更清单；代码存在冲突且未强制覆盖时直接返回冲突报告
            CodeRestorePlan codePlan = "conversation".equals(request.mode()) ? CodeRestorePlan.EMPTY
                : prepareCodeRestore(selection, slot, force);
            if (codePlan.getBlockedResponse() != null) return codePlan.getBlockedResponse();
            List<HistoryFileChange> changes = new ArrayList<>(codePlan.getCodeChanges());
            if (withConversation) changes.add(tasks.historyChange(id, selection.getEvent().runId()));

            // 3. 保存代码撤销安全点并执行原子回退，失败时清理临时安全点
            String undoToken =
                codePlan.getCodeChanges().isEmpty() ? null : snapshots.saveUndoPoint(id, codePlan.getCodeChanges());
            RestoreResponse result = new RestoreResponse(true, selection.getInput(), codePlan.getReport(), undoToken);
            executeRestoreTransaction(id, request.sequence(), historyRevision, operationId, operationKey, changes,
                result, withConversation, checkpoint, undoToken);
            if (withConversation) runs.discardSteering(id);
            return result;
        } finally {
            runs.abandon(slot);
        }
    }

    /** 锁住工作区再准备回退清单，准备阶段还不写文件。 */
    private CodeRestorePlan prepareCodeRestore(CheckpointSupport.Selection selection, String slot, boolean force) {
        String workspace = support.workspace(selection.getSession());
        support.requireIdleWorkspace(selection.getSession(), slot);
        Checks.isTrue(runs.lockWorkspace(slot, Path.of(workspace)),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "同一工作区有任务正在运行或回退，请稍后重试"));
        RunSnapshotService.RestorePreview preview = support.codePreview(selection);
        // 用户选了强制回退也只能处理允许覆盖的冲突，缺失快照仍要停下。
        if (!preview.ready() && !(force && preview.canForce())) {
            RestoreResponse conflict = new RestoreResponse(false, selection.getInput(),
                new RunSnapshotService.RollbackReport(selection.getEvent().runId(), workspace, List.of(), List.of(),
                    preview.unavailable(), preview.conflicts()),
                null);
            return CodeRestorePlan.blocked(conflict);
        }
        // 预览允许执行后，分别列出要写回和要删除的文件。
        List<HistoryFileChange> codeChanges = snapshots.historyChanges(selection.getRunIds(), force);
        RunSnapshotService.RollbackReport report = new RunSnapshotService.RollbackReport(selection.getEvent().runId(),
            workspace, CheckpointSupport.relativePaths(codeChanges, true),
            CheckpointSupport.relativePaths(codeChanges, false), List.of(), List.of());
        return CodeRestorePlan.ready(codeChanges, report);
    }

    /** 回退没成功时撤掉为这次操作准备的撤销点，免得用户撤销一件没发生的事。 */
    private void executeRestoreTransaction(String id, long sequence, long historyRevision, String operationId,
        String operationKey, List<HistoryFileChange> changes, RestoreResponse result, boolean withConversation,
        RunSnapshotService.ConversationCheckpoint checkpoint, String undoToken) {
        try {
            historyEdits.execute(operationId, operationKey, changes, result,
                mark -> commitRestore(id, sequence, historyRevision, withConversation, checkpoint, mark));
        } catch (RuntimeException failure) {
            if (undoToken != null) snapshots.clearUndoPoint(id);
            throw failure;
        }
    }

    /** 只回退代码时保留对话，连对话一起回退才需要还原消息和计划。 */
    private void commitRestore(String id, long sequence, long historyRevision, boolean withConversation,
        RunSnapshotService.ConversationCheckpoint checkpoint, Runnable mark) {
        if (!withConversation) {
            historyEdits.commitCodeOnly(mark);
            return;
        }
        sessions.editHistory(id, sequence, historyRevision, () -> {
            conversations.save(id, checkpoint.messages());
            plans.save(id, checkpoint.plan());
            mark.run();
        });
    }

    /** 撤销最近一次代码回退（基于回退前自动保存的安全点与文件前后像）。 */
    @PostMapping("/undo-restore")
    public UndoRestoreResponse undoRestore(@PathVariable String id,
        @RequestBody(required = false) UndoRestoreRequest request) {
        String slot = support.claim(id);
        try {
            Session session = support.requireSession(id);
            // 撤销也会改磁盘上的文件，同样要等工作区空闲并锁住目录。
            support.requireIdleWorkspace(session, slot);
            Checks.isTrue(runs.lockWorkspace(slot, Path.of(support.workspace(session))),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "同一工作区有任务正在运行或回退，请稍后重试"));
            String token = request == null ? null : request.token();
            boolean force = request != null && Boolean.TRUE.equals(request.force());
            String operationId = HistoryEditCoordinator.operationId(request == null ? null : request.operationId());
            String operationKey = id + ":undo:" + (token == null ? "latest" : token) + ":" + force;
            // 请求可能只是上次没收到响应，已完成的撤销直接返回上次结果。
            Optional<UndoRestoreResponse> completed = historyEdits.completed(operationId, operationKey,
                UndoRestoreResponse.class);
            if (completed.isPresent()) {
                return completed.get();
            }

            List<HistoryFileChange> changes;
            try {
                changes = snapshots.undoHistoryChanges(id, token, force);
            } catch (IllegalStateException e) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
            }
            List<String> restored = CheckpointSupport.relativePaths(changes, true);
            List<String> deleted = CheckpointSupport.relativePaths(changes, false);
            String message = "已撤销上次代码回退（恢复 " + restored.size() + " 个文件"
                + (deleted.isEmpty() ? "" : "，移除 " + deleted.size() + " 个文件") + "）";
            UndoRestoreResponse result = new UndoRestoreResponse(true, restored, deleted, message);
            // 等文件和执行结果都保存好才清掉撤销点。
            historyEdits.execute(operationId, operationKey, changes, result, historyEdits::commitCodeOnly);
            snapshots.clearUndoPoint(id);
            return result;
        } finally {
            runs.abandon(slot);
        }
    }

    /** 从指定用户消息处分叉新会话，保留原会话历史并按需隔离 Git Worktree。 */
    @PostMapping("/fork")
    public ForkResponse fork(@PathVariable String id, @RequestBody Request request) {
        Checks.isTrue(request != null && request.sequence() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "sequence must not be null"));
        String slot = support.claim(id);
        try {
            synchronized (attachmentReferences) {
                return support.createFork(id, request, worktrees);
            }
        } finally {
            runs.abandon(slot);
        }
    }

    /** 从指定用户消息起将其之后对话折叠成上下文摘要（保留此前原始消息与工作区文件）。 */
    @PostMapping("/summarize")
    public SummarizeResponse summarizeFrom(@PathVariable String id, @RequestBody SummarizeRequest request) {
        Checks.isTrue(request != null && request.sequence() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "sequence must not be null"));
        Session session = support.requireSession(id);
        Checks.isTrue(runs.activeRun(id).isEmpty(),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "该会话仍在运行，请等任务结束或停止后再操作"));
        // 页面选中的是事件序号，要先确认版本，再换算成模型记忆里的消息位置。
        CheckpointSupport.Selection selection = support.select(id, request.sequence());
        support.checkRevision(selection, request.revision());
        List<Message> history = conversations.load(id);
        int fromIndex = support.resolveSummarizeStartIndex(selection, history);
        Checks.isTrue(fromIndex >= 0 && fromIndex < history.size(),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "所选节点之后没有可摘要的对话内容"));
        try {
            // 压缩会改变历史，把最新版本号带回去供下次操作使用。
            RunStarter.CompactionResult result = runs.summarizeFrom(session.id(), fromIndex, request.focus());
            return new SummarizeResponse(result.compacted(), result.coveredMessages(), result.tokensBefore(),
                result.tokensAfter(), result.message(), sessions.historyRevision(id));
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    public record Request(Long sequence, String mode, Long revision, String operationId, Boolean isolateWorktree,
        Boolean force) {
        public Request(Long sequence, String mode, Long revision) {
            this(sequence, mode, revision, null, null, null);
        }

        public Request(Long sequence, String mode, Long revision, String operationId) {
            this(sequence, mode, revision, operationId, null, null);
        }

        public Request(Long sequence, String mode, Long revision, String operationId, Boolean isolateWorktree) {
            this(sequence, mode, revision, operationId, isolateWorktree, null);
        }
    }

    public record Preview(long sequence, long revision, String input, int runs, boolean conversationAvailable,
        RunSnapshotService.RestorePreview code) {
    }

    public record RestoreResponse(boolean applied, String input, RunSnapshotService.RollbackReport code,
        String undoToken) {
        public RestoreResponse(boolean applied, String input, RunSnapshotService.RollbackReport code) {
            this(applied, input, code, null);
        }
    }

    public record UndoRestoreRequest(String token, Boolean force, String operationId) {
    }

    public record UndoRestoreResponse(boolean applied, List<String> restored, List<String> deleted, String message) {
    }

    public record ForkResponse(String sessionId, String title, String workspace, String input, String worktreeBranch,
        String forkedFromSessionId, long forkedAtSequence, String forkedFromTitle) {
        public ForkResponse(String sessionId, String title, String workspace, String input) {
            this(sessionId, title, workspace, input, "", null, 0L, null);
        }

        public ForkResponse(String sessionId, String title, String workspace, String input, String worktreeBranch) {
            this(sessionId, title, workspace, input, worktreeBranch, null, 0L, null);
        }
    }

    public record SummarizeRequest(Long sequence, Long revision, String focus) {
        public SummarizeRequest(Long sequence, Long revision) {
            this(sequence, revision, null);
        }
    }

    public record SummarizeResponse(boolean compacted, int coveredMessages, int tokensBefore, int tokensAfter,
        String message, long revision) {
    }

    @Getter
    private static class CodeRestorePlan {
        private static final CodeRestorePlan EMPTY = new CodeRestorePlan(List.of(), null, null);

        private final List<HistoryFileChange> codeChanges; // 需要回退的工作区文件变更列表
        private final RunSnapshotService.RollbackReport report; // 代码回退预览报告
        private final RestoreResponse blockedResponse; // 存在冲突阻断时直接返回的响应

        private CodeRestorePlan(List<HistoryFileChange> codeChanges, RunSnapshotService.RollbackReport report,
            RestoreResponse blockedResponse) {
            this.codeChanges = codeChanges;
            this.report = report;
            this.blockedResponse = blockedResponse;
        }

        static CodeRestorePlan ready(List<HistoryFileChange> codeChanges, RunSnapshotService.RollbackReport report) {
            return new CodeRestorePlan(codeChanges, report, null);
        }

        static CodeRestorePlan blocked(RestoreResponse response) {
            return new CodeRestorePlan(List.of(), null, response);
        }
    }
}
