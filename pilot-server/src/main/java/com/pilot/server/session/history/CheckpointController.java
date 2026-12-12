package com.pilot.server.session.history;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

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

import lombok.RequiredArgsConstructor;

/** 按用户消息回到发送前；分支保留原对话，使用当前工作区文件。 */
@RestController
@RequestMapping("/api/sessions/{id}/checkpoints")
@RequiredArgsConstructor
public class CheckpointController {
    private final SessionService sessions;
    private final RunStarter runs;
    private final RunSnapshotService snapshots;
    private final ConversationRepository conversations;
    private final PlanRepository plans;
    private final AgentProperties properties;
    private final TaskControlService tasks;
    private final AttachmentReferences attachmentReferences;
    private final HistoryEditCoordinator historyEdits;
    private GitWorktrees worktrees;

    @Autowired(required = false)
    void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    @GetMapping
    public Preview preview(@PathVariable String id, @RequestParam long sequence) {
        Selection selection = select(id, sequence);
        return new Preview(sequence, selection.events().getLast().sequence(), selection.input(),
            selection.runIds().size(), snapshots.conversation(selection.event().runId()) != null,
            codePreview(selection));
    }

    @PostMapping("/restore")
    public RestoreResponse restore(@PathVariable String id, @RequestBody Request request) {
        Checks.isTrue(
            request != null && request.sequence() != null && request.mode() != null
                && List.of("code", "conversation", "both").contains(request.mode()),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择只撤代码、只撤对话或一起撤"));
        String slot = claim(id);
        try {
            boolean force = Boolean.TRUE.equals(request.force());
            String operationId = HistoryEditCoordinator.operationId(request.operationId());
            String operationKey =
                id + ":" + request.sequence() + ":" + request.mode() + ":" + request.revision() + ":" + force;
            var completed = historyEdits.completed(operationId, operationKey, RestoreResponse.class);
            if (completed.isPresent()) {
                return completed.get();
            }
            Selection selection = select(id, request.sequence());
            long historyRevision = sessions.historyRevision(id);
            checkRevision(selection, request.revision());
            boolean withConversation = !"code".equals(request.mode());
            RunSnapshotService.ConversationCheckpoint checkpoint =
                withConversation ? snapshots.conversation(selection.event().runId()) : null;
            Checks.isTrue(!withConversation || checkpoint != null,
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "对话检查点不存在或已过期，无法恢复模型记忆"));
            Checks.isTrue(!withConversation || runs.queued(id).isEmpty(),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "请先处理等待发送的消息，再回退对话"));
            RunSnapshotService.RollbackReport report = null;
            List<HistoryFileChange> changes = new ArrayList<>();
            List<HistoryFileChange> codeChanges = List.of();
            if (!"conversation".equals(request.mode())) {
                requireIdleWorkspace(selection.session(), slot);
                Checks.isTrue(runs.lockWorkspace(slot, Path.of(workspace(selection.session()))),
                    () -> new ResponseStatusException(HttpStatus.CONFLICT, "同一工作区有任务正在运行或回退，请稍后重试"));
                RunSnapshotService.RestorePreview preview = codePreview(selection);
                if (!preview.ready() && !(force && preview.canForce())) {
                    return new RestoreResponse(false, selection.input(),
                        new RunSnapshotService.RollbackReport(selection.event().runId(), workspace(selection.session()),
                            List.of(), List.of(), preview.unavailable(), preview.conflicts()),
                        null);
                }
                List<HistoryFileChange> code = snapshots.historyChanges(selection.runIds(), force);
                codeChanges = code;
                changes.addAll(code);
                report =
                    new RunSnapshotService.RollbackReport(selection.event().runId(), workspace(selection.session()),
                        code.stream().filter(change -> change.after() != null)
                            .map(change -> change.root().relativize(change.target()).toString()).toList(),
                        code.stream().filter(change -> change.after() == null)
                            .map(change -> change.root().relativize(change.target()).toString()).toList(),
                        List.of(), List.of());
            }
            if (withConversation) {
                changes.add(tasks.historyChange(id, selection.event().runId()));
            }
            String undoToken = codeChanges.isEmpty() ? null : snapshots.saveUndoPoint(id, codeChanges);
            RestoreResponse result = new RestoreResponse(true, selection.input(), report, undoToken);
            try {
                historyEdits.execute(operationId, operationKey, changes, result, mark -> {
                    if (withConversation) {
                        sessions.editHistory(id, request.sequence(), historyRevision, () -> {
                            conversations.save(id, checkpoint.messages());
                            plans.save(id, checkpoint.plan());
                            mark.run();
                        });
                    } else {
                        historyEdits.commitCodeOnly(mark);
                    }
                });
            } catch (RuntimeException failure) {
                if (undoToken != null) {
                    snapshots.clearUndoPoint(id);
                }
                throw failure;
            }
            if (withConversation) {
                runs.discardSteering(id);
            }
            return result;
        } finally {
            runs.abandon(slot);
        }
    }

    /** 撤销最近一次代码回退（基于回退前自动保存的 preRestoreTree 与文件前后像安全点）。 */
    @PostMapping("/undo-restore")
    public UndoRestoreResponse undoRestore(@PathVariable String id,
        @RequestBody(required = false) UndoRestoreRequest request) {
        String slot = claim(id);
        try {
            Session session = requireSession(id);
            requireIdleWorkspace(session, slot);
            Checks.isTrue(runs.lockWorkspace(slot, Path.of(workspace(session))),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "同一工作区有任务正在运行或回退，请稍后重试"));
            String token = request == null ? null : request.token();
            boolean force = request != null && Boolean.TRUE.equals(request.force());
            String operationId = HistoryEditCoordinator.operationId(request == null ? null : request.operationId());
            String operationKey = id + ":undo:" + (token == null ? "latest" : token) + ":" + force;
            var completed = historyEdits.completed(operationId, operationKey, UndoRestoreResponse.class);
            if (completed.isPresent()) {
                return completed.get();
            }
            List<HistoryFileChange> changes;
            try {
                changes = snapshots.undoHistoryChanges(id, token, force);
            } catch (IllegalStateException e) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
            }
            List<String> restored = changes.stream().filter(change -> change.after() != null)
                .map(change -> change.root().relativize(change.target()).toString()).toList();
            List<String> deleted = changes.stream().filter(change -> change.after() == null)
                .map(change -> change.root().relativize(change.target()).toString()).toList();
            UndoRestoreResponse result = new UndoRestoreResponse(true, restored, deleted, "已撤销上次代码回退（恢复 "
                + restored.size() + " 个文件" + (deleted.isEmpty() ? "" : "，移除 " + deleted.size() + " 个文件") + "）");
            historyEdits.execute(operationId, operationKey, changes, result, historyEdits::commitCodeOnly);
            snapshots.clearUndoPoint(id);
            return result;
        } finally {
            runs.abandon(slot);
        }
    }

    @PostMapping("/fork")
    public ForkResponse fork(@PathVariable String id, @RequestBody Request request) {
        Checks.isTrue(request != null && request.sequence() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "sequence must not be null"));
        String slot = claim(id);
        try {
            synchronized (attachmentReferences) {
                return createFork(id, request);
            }
        } finally {
            runs.abandon(slot);
        }
    }

    private ForkResponse createFork(String id, Request request) {
        Selection selection = select(id, request.sequence());
        checkRevision(selection, request.revision());
        RunSnapshotService.ConversationCheckpoint checkpoint =
            Checks.isNotNull(snapshots.conversation(selection.event().runId()),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "对话检查点不存在或已过期，无法创建分支"));
        Session source = selection.session();
        String forkWorkspace = source.workspace();
        GitWorktrees.Created isolated = null;
        boolean shouldIsolate = !Boolean.FALSE.equals(request.isolateWorktree());
        if (shouldIsolate && worktrees != null && source.workspace() != null && !source.workspace().isBlank()) {
            Path sourcePath = Path.of(source.workspace());
            if (worktrees.isGitRepository(sourcePath)) {
                try {
                    isolated = worktrees.create(sourcePath, "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
                    forkWorkspace = isolated.path();
                } catch (IllegalArgumentException ignored) {
                    // 例如仓库尚无提交时回退到共享目录，不阻断对话分支
                }
            }
        }
        Session fork = sessions.createSession(source.title() + " · 分支", forkWorkspace, source.projectId(), false);
        try {
            sessions.updateForkOrigin(fork.id(), source.id(), request.sequence(), source.title());
            for (EventEnvelope event : selection.events()) {
                if (event.sequence() >= request.sequence()) {
                    break;
                }
                sessions.publish(fork.id(), event.runId(), copyForkEvent(source.id(), event.payload()));
            }
            tasks.restoreTo(fork.id(), selection.event().runId());
            conversations.save(fork.id(), copyForkMessages(source.id(), checkpoint.messages()));
            plans.save(fork.id(), checkpoint.plan());
        } catch (RuntimeException e) {
            tasks.delete(fork.id());
            conversations.delete(fork.id());
            plans.delete(fork.id());
            sessions.delete(fork.id());
            if (isolated != null) {
                try {
                    worktrees.remove(Path.of(isolated.path()), true);
                } catch (RuntimeException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        }
        return new ForkResponse(fork.id(), fork.title(), fork.workspace(), selection.input(),
            isolated == null ? "" : isolated.worktreeBranch(), source.id(), request.sequence(), source.title());
    }

    /** 从指定用户消息起将其之后对话折叠成上下文摘要（保留此前原始消息与工作区文件）。 */
    @PostMapping("/summarize")
    public SummarizeResponse summarizeFrom(@PathVariable String id, @RequestBody SummarizeRequest request) {
        Checks.isTrue(request != null && request.sequence() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "sequence must not be null"));
        Session session = requireSession(id);
        Checks.isTrue(runs.activeRun(id).isEmpty(),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "该会话仍在运行，请等任务结束或停止后再操作"));
        Selection selection = select(id, request.sequence());
        checkRevision(selection, request.revision());
        List<Message> history = conversations.load(id);
        int fromIndex = resolveSummarizeStartIndex(selection, history);
        Checks.isTrue(fromIndex >= 0 && fromIndex < history.size(),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "所选节点之后没有可摘要的对话内容"));
        try {
            RunStarter.CompactionResult result = runs.summarizeFrom(session.id(), fromIndex, request.focus());
            return new SummarizeResponse(result.compacted(), result.coveredMessages(), result.tokensBefore(),
                result.tokensAfter(), result.message(), sessions.historyRevision(id));
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    private int resolveSummarizeStartIndex(Selection selection, List<Message> history) {
        if (history == null || history.isEmpty()) {
            return -1;
        }
        String target = selection.input() == null ? "" : selection.input().strip();
        RunSnapshotService.ConversationCheckpoint checkpoint = snapshots.conversation(selection.event().runId());
        if (checkpoint != null && checkpoint.messages() != null) {
            int size = checkpoint.messages().size();
            if (size == 0) {
                if ("user".equals(history.get(0).role()) && history.get(0).content().strip().equals(target)) {
                    return 0;
                }
            } else if (history.size() > size && history.subList(0, size).equals(checkpoint.messages())) {
                return size;
            }
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            Message msg = history.get(i);
            if ("user".equals(msg.role()) && !Message.isInternalUserText(msg.content())
                && msg.content().strip().equals(target)) {
                return i;
            }
        }
        return -1;
    }

    private SessionEvent copyForkEvent(String sourceSessionId, SessionEvent payload) {
        if (!(payload instanceof RunStarted started)) {
            return payload;
        }
        List<Attachment> merged = mergeOwnedAttachments(sourceSessionId, started.input(), started.attachments());
        return merged == started.attachments() ? started
            : new RunStarted(started.input(), merged, started.imagePositions());
    }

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

    private void checkRevision(Selection selection, Long revision) {
        Checks.isTrue(revision == null || selection.events().getLast().sequence() == revision,
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "对话在预览后已变化，请关闭并重新选择检查点"));
    }

    private String claim(String id) {
        requireSession(id);
        return runs.claimRun(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "该会话仍在运行，请等任务结束或停止后再操作"));
    }

    private void requireIdleWorkspace(Session source, String slot) {
        for (Session session : sessions.list()) {
            Checks.isTrue(
                !(sameWorkspace(workspace(source), workspace(session))
                    && runs.activeRun(session.id()).filter(runId -> !runId.equals(slot)).isPresent()),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "同一工作区有其他对话正在运行，请等它结束再回退代码"));
        }
    }

    private RunSnapshotService.RestorePreview codePreview(Selection selection) {
        RunSnapshotService.RestorePreview preview = snapshots.preview(selection.runIds());
        for (String runId : selection.runIds()) {
            RunSnapshotService.SnapshotMeta meta = snapshots.meta(runId);
            if (meta != null && !sameWorkspace(workspace(selection.session()), meta.workspace())) {
                ArrayList<String> unavailable = new ArrayList<>(preview.unavailable());
                unavailable.add("当前工作区与检查点不同，请切回原工作区后回退代码");
                return new RunSnapshotService.RestorePreview(preview.files(), preview.conflicts(), unavailable);
            }
        }
        return preview;
    }

    private String workspace(Session session) {
        return session.workspace() == null || session.workspace().isBlank() ? properties.workspace()
            : session.workspace();
    }

    private static boolean sameWorkspace(String first, String second) {
        if (first == null || second == null) {
            return Objects.equals(first, second);
        }
        return Path.of(first).toAbsolutePath().normalize().equals(Path.of(second).toAbsolutePath().normalize());
    }

    private Selection select(String id, long sequence) {
        Session session = requireSession(id);
        List<EventEnvelope> events = sessions.events(id);
        EventEnvelope selected =
            events.stream().filter(event -> event.sequence() == sequence && event.payload() instanceof RunStarted)
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "该消息已变化，请刷新后重新选择用户消息"));
        List<String> runIds = events.stream().filter(event -> event.sequence() >= sequence).map(EventEnvelope::runId)
            .filter(runId -> runId != null && !runId.isBlank() && !runId.startsWith("compact_")).distinct().toList();
        return new Selection(session, selected, events, runIds, ((RunStarted)selected.payload()).input());
    }

    private Session requireSession(String id) {
        return SessionLookup.require(sessions, id);
    }

    private record Selection(Session session, EventEnvelope event, List<EventEnvelope> events, List<String> runIds,
        String input) {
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
}
