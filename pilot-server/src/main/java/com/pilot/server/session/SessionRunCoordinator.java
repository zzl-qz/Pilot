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

    /** 旁路追问单独开会话，只带走当前上下文，不打断主线上正在做的事。 */
    ResponseEntity<BtwResponse> askBtw(String id, BtwRequest request) {
        Session parent = requireSession(id);
        Checks.isTrue(!parent.isSide(),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "侧边对话里不能再开旁路追问，请回到主对话"));
        Checks.isTrue(request != null && request.content() != null && !request.content().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "content must not be blank"));
        SessionMessagePreparer.requireContentWithinLimit(request.content());
        String cleanQuestion = request.content().strip();
        String effort = SessionMessagePreparer.normalizeReasoningEffort(request.reasoningEffort());
        // 先检查问题再建会话，避免空输入在列表里留下记录。
        Session side = sessions.createSession("旁路追问", parent.workspace(), parent.projectId(), false, parent.id());
        try {
            conversations.save(side.id(), conversations.load(parent.id()));
            // 旁路只做问答，按计划模式申请运行和发起请求。
            String runId = runStarter.claimRun(side.id(), "plan")
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "旁路追问启动失败，请重试"));
            RunSubmissionService.start(sessions, runStarter, side.id(), runId, cleanQuestion,
                new RunStarter.StartOptions(List.of(), List.of(), null, null, "plan", false, effort, null, false));
            return ResponseEntity.ok(new BtwResponse(side.id(), runId));
        } catch (RuntimeException e) {
            // 复制历史或启动失败时，把没能用上的侧边会话清掉。
            cleanup.delete(side.id());
            throw e;
        }
    }

    /** 重新生成沿用上次的文字、附件和图片位置，是否同时回退代码由用户决定。 */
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

    /** 点击继续只在界面留一条提示，模型从原有记忆接着跑。 */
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

    /** 用户修改历史输入后，从那一轮之前的状态开始发出新消息。 */
    MessageResponse resend(String id, ResendRequest request, HttpServletRequest httpRequest) {
        Session session = requireSession(id);
        Checks.isTrue(request != null && request.sequence() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "sequence must not be null"));
        boolean hasAttachments = request.attachments() != null && !request.attachments().isEmpty();
        Checks.isTrue(hasAttachments || (request.content() != null && !request.content().isBlank()),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "content must not be blank"));
        SessionMessagePreparer.requireContentWithinLimit(request.content());

        // 只能选中原来的用户输入，不能拿助手回复或工具结果当回退起点。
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
        // 先占到本轮运行位置，避免历史截断后才发现会话正在忙。
        String runId = claimRun(id, prepared.getOptions().mode());
        launch(runId, () -> {
            if (rollbackCode) {
                rollbackRunsSince(id, request.sequence());
            }
            // 对话记忆和页面历史退到同一处，再把改过的输入作为新一轮发布。
            sessions.editHistory(id, request.sequence(), historyRevision,
                () -> runStarter.rewindToRun(id, rewindRunId));
            sessions.publish(id, runId, new RunStarted(prepared.getContent(), prepared.getOptions().attachments(),
                prepared.getOptions().imagePositions()));
            runStarter.start(id, runId, prepared.getContent(), prepared.getOptions());
        });
        return new MessageResponse(id, runId);
    }

    /** 引导消息交给指定的运行，原任务已停下时不能擅自另起一轮。 */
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

    /** 优先接到本会话正在跑的任务后面，只有确实要新开一轮才处理目录冲突。 */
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
        ResponseEntity<MessageResponse> activeQueued = activeRun == null ? null : tryFollowup(id, activeRun, pending);
        if (activeQueued != null) return activeQueued;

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

    /** 其他会话正在写同一目录时，按用户的选择等待、另开工作树或协同执行。 */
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

    /** 先排队等目录可用，排队失败时检查是不是对方刚好已经结束。 */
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

    /** 在独立工作树里启动这次任务，没启动成功就把会话切回原目录。 */
    private ResponseEntity<MessageResponse> handleWorktreeConflict(Session session, RunStarter.QueuedMessage pending,
        RunStarter.StartOptions options) {
        Checks.isTrue(worktrees != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前服务未启用 worktree 隔离"));
        String id = session.id();
        String originalWorkspace = session.workspace() == null || session.workspace().isBlank()
            ? agentProperties.workspace() : session.workspace();
        GitWorktrees.Created created;
        try {
            // 未提交的改动也要带过去，否则新任务看到的文件和用户看到的不一样。
            created = worktrees.create(Path.of(originalWorkspace), "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        // 先切目录再申请运行，让冲突检查针对刚创建的工作树。
        sessions.moveToWorkspace(id, created.path());
        String isolatedRun = runStarter.claimRun(id, options.mode()).orElse(null);
        if (isolatedRun == null) {
            rollbackIsolatedWorktree(id, originalWorkspace, created.path());
            throw new ResponseStatusException(HttpStatus.CONFLICT, "切换 worktree 后仍无法抢占运行槽位");
        }
        try {
            RunSubmissionService.start(sessions, runStarter, id, isolatedRun, pending.content(), options);
        } catch (RuntimeException failure) {
            // 启动抛错和没能取得运行位置一样，都不能让会话留在临时目录。
            rollbackIsolatedWorktree(id, originalWorkspace, created.path());
            throw failure;
        }
        return ResponseEntity.ok()
            .body(new MessageResponse(id, isolatedRun, created.path(), created.worktreeBranch()));
    }

    /** 先把会话移回去，之后即便工作树没删掉也不影响用户继续在原目录操作。 */
    private void rollbackIsolatedWorktree(String sessionId, String originalWorkspace, String createdPath) {
        sessions.moveToWorkspace(sessionId, originalWorkspace);
        try {
            worktrees.remove(Path.of(createdPath), true);
        } catch (RuntimeException ignored) {
            log.warn("回滚隔离 worktree 失败: path={}, reason={}", createdPath, ignored.getMessage());
        }
    }

    /** 用户选择协同时允许两个会话共用目录，但不能跳过其他独占操作。 */
    private ResponseEntity<MessageResponse> handleCoordinateConflict(Session session,
        RunStarter.WorkspaceConflict conflict, RunStarter.QueuedMessage pending, RunStarter.StartOptions options) {
        // 独占操作没有可以一起协商的运行，仍按目录忙处理。
        Checks.isTrue(!conflict.operation(), () -> new WorkspaceBusyException(conflict));
        String id = session.id();
        String mode = options.mode();
        String collabRun = runStarter.claimRun(id, mode, true).orElse(null);
        Checks.isNotNull(collabRun,
            () -> new WorkspaceBusyException(runStarter.workspaceWriteConflict(id).orElse(conflict)));
        RunSubmissionService.start(sessions, runStarter, id, collabRun, pending.content(),
            new RunStarter.StartOptions(options.attachments(), options.imagePositions(), options.task(), options.skill(),
                mode, true, options.reasoningEffort(), options.modelProfileId(), options.boost()));
        // 等自己的任务确实启动了再通知对方，避免发出一条无效的协作消息。
        if (conflict.occupantSessionId() != null && !conflict.occupantSessionId().isBlank()) {
            runStarter.steer(conflict.occupantSessionId(), "[跨会话协作通知] 会话「" + session.title() + "」(" + id
                + ") 已加入当前目录协同并行工作，系统已启用文件级原子认领防冲突；请专注各自负责范围，如遇重叠文件或接口依赖可通过 coordinate_session 协商。");
        }
        return ResponseEntity.ok().body(new MessageResponse(id, collabRun));
    }

    /** 只有后续消息真正入队才把会话标成已使用，失败则让调用方继续尝试启动。 */
    private ResponseEntity<MessageResponse> tryFollowup(String sessionId, String activeRun,
        RunStarter.QueuedMessage pending) {
        if (!runStarter.followup(sessionId, pending)) {
            return null;
        }
        sessions.markUsed(sessionId, pending.content());
        String runId = activeRun != null ? activeRun : runStarter.activeRun(sessionId).orElse(null);
        return ResponseEntity.accepted().body(new MessageResponse(sessionId, runId));
    }

    /** 启动失败时分清是其他会话占用了目录，还是当前会话自己还在运行。 */
    private String claimRun(String sessionId, String mode) {
        Optional<String> claimed = runStarter.claimRun(sessionId, mode);
        if (claimed.isPresent()) {
            return claimed.get();
        }
        Optional<RunStarter.WorkspaceConflict> conflict = runStarter.workspaceWriteConflict(sessionId);
        Checks.isTrue(!conflict.isPresent(), () -> new WorkspaceBusyException(conflict.get()));
        throw new ResponseStatusException(HttpStatus.CONFLICT, "该会话仍有运行在进行");
    }

    /** 启动前已经申请了运行位置，抛错时必须归还，否则会话会一直显示忙。 */
    private void launch(String runId, Runnable starter) {
        try {
            starter.run();
        } catch (RuntimeException e) {
            runStarter.abandon(runId);
            throw e;
        }
    }

    /** 即便序号存在，也只有运行开始事件能作为修改输入的起点。 */
    private EventEnvelope findRunStartedEvent(String sessionId, long sequence) {
        for (EventEnvelope event : sessions.events(sessionId)) {
            if (event.sequence() == sequence && event.payload() instanceof RunStarted) {
                return event;
            }
        }
        return null;
    }

    /** 点击继续产生的占位文字不能当成用户上一条问题。 */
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

    /** 需要连代码一起回退时，先确认从目标消息到现在的改动都能安全还原。 */
    private void rollbackRunsSince(String sessionId, long sequence) {
        if (snapshots == null) {
            return;
        }
        // 一轮会产生多条事件，只取一次编号，并跳过压缩上下文的记录。
        List<String> runIds = sessions.events(sessionId).stream().filter(event -> event.sequence() >= sequence)
            .map(EventEnvelope::runId)
            .filter(runId -> runId != null && !runId.isBlank() && !runId.startsWith("compact_")).distinct().toList();
        if (runIds.isEmpty()) {
            return;
        }
        // 发现外部编辑或缺失快照时先停下，留给用户核对。
        RunSnapshotService.RestorePreview preview = snapshots.preview(runIds);
        String previewReason = !preview.conflicts().isEmpty()
            ? "检测到外部修改，已拒绝自动覆盖：" + String.join("、", preview.conflicts())
            : String.join("，", preview.unavailable());
        Checks.isTrue(preview.ready(), () -> new ResponseStatusException(HttpStatus.CONFLICT,
            "代码无法安全回退：" + (previewReason.isBlank() ? "请先在检查点窗口确认" : previewReason)));
        // 预览通过后磁盘仍可能变化，实际回退结果也要检查。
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
