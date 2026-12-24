package com.pilot.server.session;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Attachment;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunSubmissionService;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.WorkspaceBusyException;
import com.pilot.server.session.SessionController.BtwRequest;
import com.pilot.server.session.SessionController.BtwResponse;
import com.pilot.server.session.SessionController.MessageRequest;
import com.pilot.server.session.SessionController.MessageResponse;
import com.pilot.server.session.SessionController.RegenerateRequest;
import com.pilot.server.session.SessionController.ResendRequest;
import com.pilot.server.session.SessionController.SteerRequest;
import com.pilot.server.session.SessionMessagePreparer.MessageInputSpec;
import com.pilot.server.session.SessionMessagePreparer.PreparedMessageRun;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.skill.SkillService;
import com.pilot.server.workspace.RunSnapshotService;

import lombok.extern.slf4j.Slf4j;

/**
 * 会话运行调度协作器：收口发消息、重发、重生成、续跑、引导、旁路追问及工作区写冲突策略处理。
 */
@Slf4j
class SessionRunCoordinator {

    private static final String CONTINUE_INPUT_MARKER = "（继续上一次未完成的任务）"; // 续跑事件占位标记

    private final SessionService sessions; // 会话事件流与历史版本服务
    private final RunStarter runStarter; // 运行槽位、排队、引导与工作区锁服务
    private final AgentProperties agentProperties; // 默认工作区配置
    private final SessionCleanupService cleanup; // 旁路追问失败时的级联回滚服务
    private final ConversationRepository conversations; // 对话记忆仓储
    private final SessionMessagePreparer preparer; // 消息预处理与附件校验协作器
    private GitWorktrees worktrees; // 可选 Git Worktree 隔离服务
    private RunSnapshotService snapshots; // 可选代码与对话检查点快照服务

    SessionRunCoordinator(SessionService sessions, RunStarter runStarter, AgentProperties agentProperties,
        AttachmentService attachments, SessionCleanupService cleanup, SkillService skills,
        ConversationRepository conversations) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runStarter = Checks.isNotNull(runStarter, "runStarter 不能为空");
        this.agentProperties = Checks.isNotNull(agentProperties, "agentProperties 不能为空");
        this.cleanup = Checks.isNotNull(cleanup, "cleanup 不能为空");
        this.conversations = Checks.isNotNull(conversations, "conversations 不能为空");
        this.preparer = new SessionMessagePreparer(attachments, skills);
    }

    void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    void setSnapshots(RunSnapshotService snapshots) {
        this.snapshots = snapshots;
    }

    ResponseEntity<BtwResponse> askBtw(String id, BtwRequest request) {
        Session parent = requireSession(id);
        Checks.isTrue(!parent.isSide(),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "侧边对话里不能再开旁路追问，请回到主对话"));
        Checks.isTrue(request != null && request.content() != null && !request.content().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "content must not be blank"));
        SessionMessagePreparer.requireContentWithinLimit(request.content());
        String cleanQuestion = request.content().strip();
        String effort = SessionMessagePreparer.normalizeReasoningEffort(request.reasoningEffort());
        Session side = sessions.createSession("旁路追问", parent.workspace(), parent.projectId(), false, parent.id());
        try {
            conversations.save(side.id(), conversations.load(parent.id()));
            String runId = runStarter.claimRun(side.id(), "plan")
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "旁路追问启动失败，请重试"));
            RunSubmissionService.start(sessions, runStarter, side.id(), runId, cleanQuestion,
                new RunStarter.StartOptions(List.of(), List.of(), null, null, "plan", false, effort, null, false));
            return ResponseEntity.ok(new BtwResponse(side.id(), runId));
        } catch (RuntimeException e) {
            cleanup.delete(side.id());
            throw e;
        }
    }

    MessageResponse regenerate(String id, RegenerateRequest request) {
        requireSession(id);
        EventEnvelope lastUser = Checks.isNotNull(lastUserEvent(id),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "没有可重新生成的输入"));
        RunStarted lastStarted = (RunStarted)lastUser.payload();
        String input = lastStarted.input();
        List<Attachment> lastAttachments = lastStarted.attachments();
        List<Integer> imagePositions = lastStarted.imagePositions();
        String targetRunId = lastUser.runId();
        boolean rollbackCode = request != null && Boolean.TRUE.equals(request.rollbackCode());
        RunSnapshotService.ConversationCheckpoint checkpoint =
            snapshots == null || targetRunId == null ? null : snapshots.conversation(targetRunId);
        String claimMode =
            !rollbackCode && checkpoint != null && "plan".equalsIgnoreCase(checkpoint.mode()) ? "plan" : "act";
        long historyRevision = sessions.historyRevision(id);
        String runId = claimRun(id, claimMode);
        launch(runId, () -> {
            if (rollbackCode) {
                rollbackRunsSince(id, lastUser.sequence());
            }
            // 先从历史事件流截掉上一轮（含旧用户消息与旧回复），避免界面出现重复的用户气泡
            sessions.editHistory(id, lastUser.sequence(), historyRevision, () -> {
            });
            sessions.publish(id, runId, new RunStarted(input, lastAttachments, imagePositions));
            runStarter.regenerate(id, runId, input, targetRunId, lastAttachments, imagePositions);
        });
        return new MessageResponse(id, runId);
    }

    MessageResponse continueRun(String id) {
        requireSession(id);
        Checks.isTrue(runStarter.resumable(id),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "没有可继续的对话记忆"));
        String resumeMode = runStarter.resumableExecutionMode(id);
        String runId = claimRun(id, resumeMode);
        launch(runId, () -> {
            sessions.publish(id, runId, new RunStarted(CONTINUE_INPUT_MARKER));
            runStarter.resume(id, runId);
        });
        return new MessageResponse(id, runId);
    }

    MessageResponse resend(String id, ResendRequest request, HttpServletRequest httpRequest) {
        Session session = requireSession(id);
        Checks.isTrue(request != null && request.sequence() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "sequence must not be null"));
        boolean hasAttachments = request.attachments() != null && !request.attachments().isEmpty();
        Checks.isTrue(hasAttachments || (request.content() != null && !request.content().isBlank()),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "content must not be blank"));
        SessionMessagePreparer.requireContentWithinLimit(request.content());

        EventEnvelope targetEvent = findRunStartedEvent(id, request.sequence());
        Checks.isTrue(targetEvent != null,
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "只能改你发出去的那一句"));
        PreparedMessageRun prepared = preparer.prepare(session,
            new MessageInputSpec(request.content() == null ? "" : request.content().strip(), request.attachments(),
                request.imagePositions(), request.skill(), request.mode(), request.reasoningEffort(), null,
                request.boost(), null, null),
            httpRequest);
        String rewindRunId = targetEvent.runId();
        boolean rollbackCode = Boolean.TRUE.equals(request.rollbackCode());
        long historyRevision = sessions.historyRevision(id);
        String runId = claimRun(id, prepared.getOptions().mode());
        launch(runId, () -> {
            if (rollbackCode) {
                rollbackRunsSince(id, request.sequence());
            }
            sessions.editHistory(id, request.sequence(), historyRevision,
                () -> runStarter.rewindToRun(id, rewindRunId));
            sessions.publish(id, runId, new RunStarted(prepared.getContent(), prepared.getOptions().attachments(),
                prepared.getOptions().imagePositions()));
            runStarter.start(id, runId, prepared.getContent(), prepared.getOptions());
        });
        return new MessageResponse(id, runId);
    }

    ResponseEntity<MessageResponse> steer(String id, SteerRequest request) {
        requireSession(id);
        Checks.isTrue(request != null && request.content() != null && !request.content().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "引导内容不能为空"));
        SessionMessagePreparer.requireContentWithinLimit(request.content());
        String runId = request.runId() == null ? runStarter.activeRun(id).orElse(null) : request.runId();
        Checks.isTrue(runId != null && runStarter.steer(id, runId, request.content()),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "当前任务已结束或正在停止，引导未发送"));
        return ResponseEntity.accepted().body(new MessageResponse(id, runId));
    }

    ResponseEntity<MessageResponse> sendMessage(String id, MessageRequest request, HttpServletRequest httpRequest) {
        Session session = requireSession(id);
        boolean hasAttachments = request != null && request.attachments() != null && !request.attachments().isEmpty();
        Checks.isTrue(
            request != null && (hasAttachments || (request.content() != null && !request.content().isBlank())),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "content must not be blank"));
        SessionMessagePreparer.requireContentWithinLimit(request.content());

        // 1. 解析运行选项、校验技能并落盘附件
        PreparedMessageRun preparedRun = preparer.prepare(session,
            new MessageInputSpec(request.content(), request.attachments(), request.imagePositions(), request.skill(),
                request.mode(), request.reasoningEffort(), request.modelProfileId(), request.boost(), request.task(),
                request.conflictPolicy()),
            httpRequest);
        RunStarter.QueueRequirements queuedRequirements = request.task() == null ? null
            : new RunStarter.QueueRequirements(request.task().constraints(),
                request.task().acceptance().stream().map(TaskControlService.Acceptance::text).toList());
        RunStarter.StartOptions options = preparedRun.getOptions();
        String mode = options.mode();
        RunStarter.QueuedMessage pending = new RunStarter.QueuedMessage(preparedRun.getContent(), options.attachments(),
            options.imagePositions(), queuedRequirements, mode, options.skill(), options.reasoningEffort(),
            options.modelProfileId(), options.boost());

        // 2. 运行中的消息先进入本会话排队队列，等本轮结束后按序自动启动
        String activeRun = runStarter.activeRun(id).orElse(null);
        if (activeRun != null) {
            ResponseEntity<MessageResponse> queued = tryFollowup(id, activeRun, pending);
            if (queued != null) {
                return queued;
            }
        }

        // 3. 抢占运行槽位；失败时退化为排队或按工作区写冲突策略处理
        String runId = runStarter.claimRun(id, mode).orElse(null);
        if (runId == null) {
            ResponseEntity<MessageResponse> queued = tryFollowup(id, null, pending);
            if (queued != null) {
                return queued;
            }
            Optional<RunStarter.WorkspaceConflict> conflict = runStarter.workspaceWriteConflict(id);
            if (conflict.isPresent()) {
                return handleWorkspaceConflict(session, conflict.get(), preparedRun.getConflictPolicy(), pending,
                    options);
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该会话仍有运行在进行");
        }
        RunSubmissionService.start(sessions, runStarter, id, runId, pending.content(), options);
        return ResponseEntity.ok().body(new MessageResponse(id, runId));
    }

    private ResponseEntity<MessageResponse> handleWorkspaceConflict(Session session,
        RunStarter.WorkspaceConflict conflict, String policy, RunStarter.QueuedMessage pending,
        RunStarter.StartOptions options) {
        if ("queue".equals(policy)) {
            return handleQueueConflict(session.id(), conflict, pending, options);
        }
        if ("worktree".equals(policy)) {
            return handleWorktreeConflict(session, pending, options);
        }
        if ("coordinate".equals(policy)) {
            return handleCoordinateConflict(session, conflict, pending, options);
        }
        throw new WorkspaceBusyException(conflict);
    }

    private ResponseEntity<MessageResponse> handleQueueConflict(String sessionId, RunStarter.WorkspaceConflict conflict,
        RunStarter.QueuedMessage pending, RunStarter.StartOptions options) {
        if (runStarter.enqueueWaitingForWorkspace(sessionId, pending)) {
            sessions.markUsed(sessionId, pending.content());
            return ResponseEntity.accepted().body(new MessageResponse(sessionId, null));
        }
        // 对方恰好释放了锁：直接抢占启动
        String retryRun = runStarter.claimRun(sessionId, options.mode()).orElse(null);
        if (retryRun != null) {
            RunSubmissionService.start(sessions, runStarter, sessionId, retryRun, pending.content(), options);
            return ResponseEntity.ok().body(new MessageResponse(sessionId, retryRun));
        }
        throw new WorkspaceBusyException(runStarter.workspaceWriteConflict(sessionId).orElse(conflict));
    }

    private ResponseEntity<MessageResponse> handleWorktreeConflict(Session session, RunStarter.QueuedMessage pending,
        RunStarter.StartOptions options) {
        Checks.isTrue(worktrees != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前服务未启用 worktree 隔离"));
        String id = session.id();
        String originalWorkspace = session.workspace() == null || session.workspace().isBlank()
            ? agentProperties.workspace() : session.workspace();
        GitWorktrees.Created created;
        try {
            created = worktrees.create(Path.of(originalWorkspace), "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        sessions.moveToWorkspace(id, created.path());
        String isolatedRun = runStarter.claimRun(id, options.mode()).orElse(null);
        if (isolatedRun == null) {
            rollbackIsolatedWorktree(id, originalWorkspace, created.path());
            throw new ResponseStatusException(HttpStatus.CONFLICT, "切换 worktree 后仍无法抢占运行槽位");
        }
        try {
            RunSubmissionService.start(sessions, runStarter, id, isolatedRun, pending.content(), options);
        } catch (RuntimeException failure) {
            rollbackIsolatedWorktree(id, originalWorkspace, created.path());
            throw failure;
        }
        return ResponseEntity.ok()
            .body(new MessageResponse(id, isolatedRun, created.path(), created.worktreeBranch()));
    }

    private void rollbackIsolatedWorktree(String sessionId, String originalWorkspace, String createdPath) {
        sessions.moveToWorkspace(sessionId, originalWorkspace);
        try {
            worktrees.remove(Path.of(createdPath), true);
        } catch (RuntimeException ignored) {
            log.warn("回滚隔离 worktree 失败: path={}, reason={}", createdPath, ignored.getMessage());
        }
    }

    private ResponseEntity<MessageResponse> handleCoordinateConflict(Session session,
        RunStarter.WorkspaceConflict conflict, RunStarter.QueuedMessage pending, RunStarter.StartOptions options) {
        Checks.isTrue(!conflict.operation(), () -> new WorkspaceBusyException(conflict));
        String id = session.id();
        String mode = options.mode();
        String collabRun = runStarter.claimRun(id, mode, true).orElse(null);
        Checks.isNotNull(collabRun,
            () -> new WorkspaceBusyException(runStarter.workspaceWriteConflict(id).orElse(conflict)));
        RunSubmissionService.start(sessions, runStarter, id, collabRun, pending.content(),
            new RunStarter.StartOptions(options.attachments(), options.imagePositions(), options.task(), options.skill(),
                mode, true, options.reasoningEffort(), options.modelProfileId(), options.boost()));
        if (conflict.occupantSessionId() != null && !conflict.occupantSessionId().isBlank()) {
            runStarter.steer(conflict.occupantSessionId(), "[跨会话协作通知] 会话「" + session.title() + "」(" + id
                + ") 已加入当前目录协同并行工作，系统已启用文件级原子认领防冲突；请专注各自负责范围，如遇重叠文件或接口依赖可通过 coordinate_session 协商。");
        }
        return ResponseEntity.ok().body(new MessageResponse(id, collabRun));
    }

    private ResponseEntity<MessageResponse> tryFollowup(String sessionId, String activeRun,
        RunStarter.QueuedMessage pending) {
        if (!runStarter.followup(sessionId, pending)) {
            return null;
        }
        sessions.markUsed(sessionId, pending.content());
        String runId = activeRun != null ? activeRun : runStarter.activeRun(sessionId).orElse(null);
        return ResponseEntity.accepted().body(new MessageResponse(sessionId, runId));
    }

    private String claimRun(String sessionId, String mode) {
        Optional<String> claimed = runStarter.claimRun(sessionId, mode);
        if (claimed.isPresent()) {
            return claimed.get();
        }
        Optional<RunStarter.WorkspaceConflict> conflict = runStarter.workspaceWriteConflict(sessionId);
        Checks.isTrue(!conflict.isPresent(), () -> new WorkspaceBusyException(conflict.get()));
        throw new ResponseStatusException(HttpStatus.CONFLICT, "该会话仍有运行在进行");
    }

    private void launch(String runId, Runnable starter) {
        try {
            starter.run();
        } catch (RuntimeException e) {
            runStarter.abandon(runId);
            throw e;
        }
    }

    private EventEnvelope findRunStartedEvent(String sessionId, long sequence) {
        for (EventEnvelope event : sessions.events(sessionId)) {
            if (event.sequence() == sequence && event.payload() instanceof RunStarted) {
                return event;
            }
        }
        return null;
    }

    private EventEnvelope lastUserEvent(String sessionId) {
        List<EventEnvelope> events = sessions.events(sessionId);
        for (int i = events.size() - 1; i >= 0; i--) {
            EventEnvelope event = events.get(i);
            if (event.payload() instanceof RunStarted started && !CONTINUE_INPUT_MARKER.equals(started.input())) {
                return event;
            }
        }
        return null;
    }

    private void rollbackRunsSince(String sessionId, long sequence) {
        if (snapshots == null) {
            return;
        }
        List<String> runIds = sessions.events(sessionId).stream().filter(event -> event.sequence() >= sequence)
            .map(EventEnvelope::runId)
            .filter(runId -> runId != null && !runId.isBlank() && !runId.startsWith("compact_")).distinct().toList();
        if (runIds.isEmpty()) {
            return;
        }
        RunSnapshotService.RestorePreview preview = snapshots.preview(runIds);
        String previewReason = !preview.conflicts().isEmpty()
            ? "检测到外部修改，已拒绝自动覆盖：" + String.join("、", preview.conflicts())
            : String.join("，", preview.unavailable());
        Checks.isTrue(preview.ready(), () -> new ResponseStatusException(HttpStatus.CONFLICT,
            "代码无法安全回退：" + (previewReason.isBlank() ? "请先在检查点窗口确认" : previewReason)));
        if (!preview.files().isEmpty()) {
            RunSnapshotService.RollbackReport report = snapshots.rollback(runIds);
            Checks.isTrue(report.conflicts().isEmpty() && report.failed().isEmpty(),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "代码回退未完成，请打开检查点窗口查看详情"));
        }
    }

    private Session requireSession(String id) {
        return SessionLookup.require(sessions, id);
    }
}
