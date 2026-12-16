package com.pilot.server.coordination;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.coordination.SessionDelegation;
import com.pilot.core.coordination.SessionDelegationService;
import com.pilot.core.coordination.SessionDelegationService.CreateCommand;
import com.pilot.core.coordination.SessionDelegationStatus;
import com.pilot.core.coordination.WorkspaceEventDraft;
import com.pilot.core.coordination.WorkspaceEventPublisher;
import com.pilot.core.coordination.WorkspaceEventType;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.coordination.DelegationPatrolEngine.DeliveryMode;
import com.pilot.server.coordination.DelegationPatrolEngine.WorktreeMergeOutcome;
import com.pilot.server.coordination.DelegationPromptSupport.WorkerSnapshot;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.settings.AutonomySettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 多会话主从编排与主动看门狗巡检入口。
 *
 * <p>对外提供派发（复用已有会话或新建可见子会话/隔离 worktree）、结果收集、实时纠偏、取消、
 * 事件驱动即时收尾回调与定时看门狗巡检接口；具体巡检评估与安全投递委托给
 * {@link DelegationPatrolEngine}，保证职责高内聚。
 */
@Service
@Slf4j
public class SessionDelegationOrchestrator {

    public static final Duration DEFAULT_STALL_TIMEOUT = SessionCoordinationService.DEFAULT_STALL_TIMEOUT;

    /** 派发委派任务的请求参数对象。 */
    public record DispatchRequest(String masterSessionId, String workerSessionId, String title, String objective,
        String acceptanceCriteria, boolean isolatedWorktree, boolean autoRetry, String skill, String modelProfileId,
        Integer maxRetries, Integer maxNudges) {

        public static DispatchRequest of(String masterSessionId, String workerSessionId, String title,
            String objective) {
            return new DispatchRequest(masterSessionId, workerSessionId, title, objective, "", false, true, "", "",
                null, null);
        }

        public DispatchRequest withCriteria(String criteria) {
            return new DispatchRequest(masterSessionId, workerSessionId, title, objective, criteria, isolatedWorktree,
                autoRetry, skill, modelProfileId, maxRetries, maxNudges);
        }

        public DispatchRequest withOptions(boolean isolated, boolean retry, String nextSkill, String nextProfile) {
            return new DispatchRequest(masterSessionId, workerSessionId, title, objective, acceptanceCriteria, isolated,
                retry, nextSkill, nextProfile, maxRetries, maxNudges);
        }

        public DispatchRequest withLimits(Integer retries, Integer nudges) {
            return new DispatchRequest(masterSessionId, workerSessionId, title, objective, acceptanceCriteria,
                isolatedWorktree, autoRetry, skill, modelProfileId, retries, nudges);
        }

        public DispatchRequest {
            masterSessionId = Checks.isNotBlank(masterSessionId,
                () -> new IllegalArgumentException("masterSessionId must not be blank"));
            workerSessionId = Copies.trimmed(workerSessionId);
            title = Copies.trimmed(title);
            objective = Checks.isNotBlank(objective, () -> new IllegalArgumentException("objective must not be blank"));
            acceptanceCriteria = Copies.trimmed(acceptanceCriteria);
            skill = Copies.trimmed(skill);
            modelProfileId = Copies.trimmed(modelProfileId);
        }

        int resolvedMaxRetries() {
            if (!autoRetry) {
                return 0;
            }
            return maxRetries == null ? SessionDelegation.MAX_RETRIES_LIMIT
                : Math.clamp(maxRetries, 0, SessionDelegation.MAX_RETRIES_LIMIT);
        }

        int resolvedMaxNudges() {
            return maxNudges == null ? SessionDelegation.MAX_NUDGES_LIMIT
                : Math.clamp(maxNudges, 0, SessionDelegation.MAX_NUDGES_LIMIT);
        }
    }

    /** 与前端 {@code SessionDelegationView} 精确对齐的对外视图（24 字段）。 */
    public record DelegationView(String id, String masterSessionId, String masterTitle, String workerSessionId,
        String workerTitle, String title, String objective, String acceptanceCriteria, String workspace,
        boolean worktreeIsolated, boolean worktreeMerged, String mergedAt, SessionDelegationStatus status,
        boolean autoRetry, int retryCount, int maxRetries, int nudgeCount, int maxNudges, String resultSummary,
        String errorDetail, String lastActivityAt, String createdAt, String updatedAt, String completedAt) {
    }

    /** 实时纠偏执行结果，与前端 {@code SteerSessionDelegationResult} 对齐。 */
    public record SteerResult(boolean delivered, DelegationView delegation) {
    }

    /** 子会话独立 worktree 分支安全合并结果，与前端 6 字段契约精确对齐。 */
    public record MergeResult(boolean merged, String branch, String targetBranch, String summary,
        List<String> conflictFiles, DelegationView delegation) {
    }

    /** 单条委派任务的完整收集报告（含最新回复摘要、改动文件与验证状态）。 */
    public record DelegationReport(DelegationView delegation, String workerStatus, String latestReplySummary,
        int changedFileCount, List<String> changedFiles, String verificationStatus, List<String> checks) {
    }

    /** 汇总收集响应。 */
    public record CollectResult(String masterSessionId, List<DelegationReport> items) {
    }

    /** 单轮看门狗委派巡检统计，供 {@link CoordinationWatchdog} 汇总入环。 */
    public record PatrolSummary(int delegationsChecked, int nudgesSent, int autoRetriesTriggered,
        int masterWakeupsTriggered, List<String> affectedWorkspaces, List<String> notes) {
        public static PatrolSummary empty() {
            return new PatrolSummary(0, 0, 0, 0, List.of(), List.of());
        }
    }

    /** 可选运行时协作者封装（测试可直接构造，避免过长构造参数表）。 */
    public record RuntimeDeps(RunStarter runStarter, ConversationRepository conversations, RunStateTracker runStates,
        GitWorktrees worktrees, Clock clock, Duration nudgeCooldown, Duration retryCooldown) {

        public RuntimeDeps(RunStarter runStarter, ConversationRepository conversations, RunStateTracker runStates,
            GitWorktrees worktrees, Clock clock) {
            this(runStarter, conversations, runStates, worktrees, clock,
                SessionDelegationService.DEFAULT_NUDGE_COOLDOWN, SessionDelegationService.DEFAULT_RETRY_COOLDOWN);
        }
    }

    private record WorkerTarget(Session worker, String workspace, boolean worktreeIsolated, boolean newlyCreated,
        Path createdWorktree) {
    }

    private final SessionDelegationService delegations;
    private final SessionCoordinationService coordination;
    private final SessionService sessions;
    private final ObjectProvider<RunStarter> runStarterProvider;
    private final ObjectProvider<ConversationRepository> conversationsProvider;
    private final ObjectProvider<RunStateTracker> runStatesProvider;
    private final ObjectProvider<GitWorktrees> worktreesProvider;
    private final RunStarter directRunStarter;
    private final ConversationRepository directConversations;
    private final RunStateTracker directRunStates;
    private final GitWorktrees directWorktrees;
    private final Clock clock;
    private final DelegationPatrolEngine engine;
    private final ReentrantLock patrolLock = new ReentrantLock();
    private final ReentrantLock mergeLock = new ReentrantLock();
    private volatile WorkspaceEventPublisher events;
    private volatile AutonomySettingsStore autonomySettings;

    @Autowired
    public SessionDelegationOrchestrator(SessionDelegationService delegations, SessionCoordinationService coordination,
        SessionService sessions, ObjectProvider<RunStarter> runStarterProvider,
        ObjectProvider<ConversationRepository> conversationsProvider, ObjectProvider<RunStateTracker> runStatesProvider,
        ObjectProvider<GitWorktrees> worktreesProvider) {
        this.delegations = delegations;
        this.coordination = coordination;
        this.sessions = sessions;
        this.runStarterProvider = runStarterProvider;
        this.conversationsProvider = conversationsProvider;
        this.runStatesProvider = runStatesProvider;
        this.worktreesProvider = worktreesProvider;
        this.directRunStarter = null;
        this.directConversations = null;
        this.directRunStates = null;
        this.directWorktrees = null;
        this.clock = Clock.systemUTC();
        this.engine = new DelegationPatrolEngine(new DelegationPatrolEngine.Dependencies(delegations, sessions,
            this::runStarter, this::conversations, this::runStates, this.clock,
            SessionDelegationService.DEFAULT_NUDGE_COOLDOWN, SessionDelegationService.DEFAULT_RETRY_COOLDOWN));
    }

    public SessionDelegationOrchestrator(SessionDelegationService delegations, SessionCoordinationService coordination,
        SessionService sessions, RuntimeDeps runtime) {
        this.delegations = delegations;
        this.coordination = coordination;
        this.sessions = sessions;
        this.runStarterProvider = null;
        this.conversationsProvider = null;
        this.runStatesProvider = null;
        this.worktreesProvider = null;
        this.directRunStarter = runtime == null ? null : runtime.runStarter();
        this.directConversations = runtime == null ? null : runtime.conversations();
        this.directRunStates = runtime == null ? null : runtime.runStates();
        this.directWorktrees = runtime == null ? null : runtime.worktrees();
        this.clock = runtime == null || runtime.clock() == null ? Clock.systemUTC() : runtime.clock();
        Duration nudgeCd = runtime == null || runtime.nudgeCooldown() == null
            ? SessionDelegationService.DEFAULT_NUDGE_COOLDOWN : runtime.nudgeCooldown();
        Duration retryCd = runtime == null || runtime.retryCooldown() == null
            ? SessionDelegationService.DEFAULT_RETRY_COOLDOWN : runtime.retryCooldown();
        this.engine = new DelegationPatrolEngine(new DelegationPatrolEngine.Dependencies(delegations, sessions,
            this::runStarter, this::conversations, this::runStates, this.clock, nudgeCd, retryCd));
    }

    /** 派发委派任务到已有可见会话或自动新建真实可见会话，并投递到目标会话执行（空闲直跑，忙碌安全入队）。 */
    public DelegationView dispatch(DispatchRequest request) {
        Checks.isNotNull(request, () -> new IllegalArgumentException("request must not be null"));
        Session master = requireNonSideMaster(request.masterSessionId());
        WorkerTarget target = resolveOrCreateWorker(master, request);
        SessionDelegation created = createDelegationSafely(master, target, request);
        if (created.status() != SessionDelegationStatus.PENDING) {
            return toView(created);
        }
        String prompt = DelegationPromptSupport.buildDispatchPrompt(master, created);
        try {
            DeliveryMode mode = engine.deliverPrompt(target.worker().id(), prompt, request.skill(),
                request.modelProfileId(), false, !target.worktreeIsolated());
            String workerStatus = mode == DeliveryMode.STARTED ? "RUNNING" : "QUEUED";
            return toView(delegations.markDispatched(created.id(), workerStatus));
        } catch (RuntimeException failure) {
            String reason = "任务投递失败：" + DelegationPatrolEngine.safeMessage(failure);
            delegations.syncWorkerState(created.id(), SessionDelegationStatus.FAILED, "FAILED", clock.instant(), null,
                reason);
            throw failure;
        }
    }

    public List<DelegationView> listMasterViews(String masterSessionId) {
        return delegations.listByMaster(masterSessionId).stream().map(this::toView).toList();
    }

    public List<DelegationView> listWorkerViews(String workerSessionId) {
        return delegations.listByWorker(workerSessionId).stream().map(this::toView).toList();
    }

    /** 收集指定或全部子会话的产出摘要、变更文件、验证状态与看门狗计数。 */
    public CollectResult collect(String masterSessionId, String delegationIdOrNull) {
        Checks.isNotBlank(masterSessionId, () -> new IllegalArgumentException("masterSessionId must not be blank"));
        List<SessionDelegation> targets;
        if (delegationIdOrNull != null && !delegationIdOrNull.isBlank()) {
            SessionDelegation found = delegations.find(delegationIdOrNull.strip())
                .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null,
                    delegationIdOrNull, "没有这个委派记录：" + delegationIdOrNull));
            Checks.isTrue(masterSessionId.equals(found.masterSessionId()),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, found.masterSessionId(),
                    found.id(), "只有主会话可以查看该委派详情：" + found.masterSessionId()));
            targets = List.of(found);
        } else {
            targets = delegations.listByMaster(masterSessionId);
        }
        List<DelegationReport> reports = new ArrayList<>(targets.size());
        for (SessionDelegation item : targets) {
            reports.add(buildReport(item));
        }
        return new CollectResult(masterSessionId, List.copyOf(reports));
    }

    /** 向执行会话发送实时纠偏（运行中走 steer，空闲则启动新一轮或入队）。 */
    public SteerResult steer(String masterSessionId, String delegationId, String message) {
        String cleanMessage =
            Checks.isNotBlank(message, () -> new IllegalArgumentException("message must not be blank"));
        SessionDelegation current = delegations.find(delegationId)
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null,
                delegationId, "没有这个委派记录：" + delegationId));
        Checks.isTrue(masterSessionId.equals(current.masterSessionId()),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, current.masterSessionId(),
                current.id(), "只有主会话可以向该委派发送纠偏指令：" + current.masterSessionId()));
        Checks.isTrue(!current.status().terminal(),
            () -> new CoordinationRefusedException(CoordinationRefusedException.CLOSED, current.masterSessionId(),
                current.id(), "委派已经结束，不能纠偏：" + current.status()));
        Session master = sessions.find(masterSessionId)
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个会话：" + masterSessionId));
        String prompt = DelegationPromptSupport.buildSteerPrompt(master, cleanMessage);
        DeliveryMode mode =
            engine.deliverPrompt(current.workerSessionId(), prompt, "", "", true, !current.worktreeIsolated());
        SessionDelegation updated = current;
        if (mode == DeliveryMode.STARTED) {
            updated = delegations.syncWorkerState(current.id(), SessionDelegationStatus.RUNNING, "RUNNING",
                clock.instant(), null, "");
        } else if (mode == DeliveryMode.STEERED) {
            updated = delegations.syncWorkerState(current.id(), SessionDelegationStatus.RUNNING, "RUNNING",
                clock.instant(), null, null);
        }
        return new SteerResult(true, toView(updated));
    }

    @Autowired(required = false)
    void useEvents(WorkspaceEventPublisher events) {
        this.events = events;
    }

    @Autowired(required = false)
    void useAutonomySettings(AutonomySettingsStore autonomySettings) {
        this.autonomySettings = autonomySettings;
    }

    public SessionDelegationOrchestrator withEvents(WorkspaceEventPublisher events) {
        this.events = events;
        return this;
    }

    public SessionDelegationOrchestrator withAutonomySettings(AutonomySettingsStore autonomySettings) {
        this.autonomySettings = autonomySettings;
        return this;
    }

    /** 取消委派：先鉴权落终态，再停止运行中的执行会话并释放其文件占用。 */
    public DelegationView cancel(String masterSessionId, String delegationId, String reason) {
        SessionDelegation cancelled = delegations.cancel(masterSessionId, delegationId, reason);
        RunStarter runs = runStarter();
        if (runs != null) {
            runs.activeRun(cancelled.workerSessionId()).ifPresent(runs::cancel);
        }
        try {
            coordination.releaseBySession(cancelled.workerSessionId());
        } catch (RuntimeException e) {
            log.warn("取消委派 {} 后释放执行会话 {} 文件占用失败：{}", cancelled.id(), cancelled.workerSessionId(), e.getMessage());
        }
        return toView(cancelled);
    }

    /** 安全合并已完成隔离 worktree 子会话的分支到主工作区当前分支，冲突时自动 git merge --abort 保持主工作区干净。 */
    public MergeResult merge(String masterSessionId, String delegationId) {
        String cleanMaster =
            Checks.isNotBlank(masterSessionId, () -> new IllegalArgumentException("masterSessionId must not be blank"));
        String cleanDelegation =
            Checks.isNotBlank(delegationId, () -> new IllegalArgumentException("delegationId must not be blank"));
        mergeLock.lock();
        try {
            SessionDelegation current = delegations.find(cleanDelegation)
                .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null,
                    cleanDelegation, "没有这个委派记录：" + cleanDelegation));
            Checks.isTrue(cleanMaster.equals(current.masterSessionId()),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, current.masterSessionId(),
                    current.id(), "只有主会话可以合并该委派分支：" + current.masterSessionId()));
            Checks.isTrue(current.worktreeIsolated(),
                () -> new IllegalArgumentException("该委派未启用独立 worktree 隔离，无法执行分支合并"));
            Checks.isTrue(!current.worktreeMerged(), () -> new IllegalStateException("该委派分支已合并，无需重复操作"));
            Checks.isTrue(current.status() == SessionDelegationStatus.COMPLETED,
                () -> new IllegalStateException("只有已完成（COMPLETED）的委派才允许合并分支，当前状态：" + current.status()));
            RunStarter runs = runStarter();
            Checks.isTrue(runs == null || runs.activeRun(current.workerSessionId()).isEmpty(),
                () -> new IllegalStateException("子会话仍在运行中，请等待结束后再合并分支"));
            Session master = sessions.find(cleanMaster)
                .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                    "没有这个主会话：" + cleanMaster));
            Checks.isTrue(master.workspace() != null && !master.workspace().isBlank(),
                () -> new IllegalArgumentException("主会话未绑定工作区，无法执行分支合并"));
            Checks.isTrue(current.workspace() != null && !current.workspace().isBlank(),
                () -> new IllegalArgumentException("委派记录缺少有效 worktree 工作区路径"));

            WorktreeMergeOutcome outcome = DelegationPatrolEngine.mergeWorktreeBranch(Path.of(master.workspace()),
                Path.of(current.workspace()), current.id());
            SessionDelegation latest = outcome.merged() ? delegations.markMerged(cleanMaster, current.id())
                : delegations.find(current.id()).orElse(current);
            publishMergeAuditEvent(latest, outcome);
            return new MergeResult(outcome.merged(), outcome.branch(), outcome.targetBranch(), outcome.summary(),
                outcome.conflictFiles(), toView(latest));
        } finally {
            mergeLock.unlock();
        }
    }

    private void publishMergeAuditEvent(SessionDelegation delegation, WorktreeMergeOutcome outcome) {
        WorkspaceEventPublisher publisher = events;
        if (publisher == null) {
            return;
        }
        String action = outcome.merged() ? "merged" : "merge_conflict";
        String subject = outcome.merged() ? "合并委派分支 " + outcome.branch() + " → " + outcome.targetBranch()
            : "合并委派分支冲突并已回滚 " + outcome.branch() + " → " + outcome.targetBranch();
        Map<String,
            String> details = Map.of("delegationId", delegation.id(), "workerSessionId", delegation.workerSessionId(),
                "action", action, "branch", outcome.branch(), "targetBranch", outcome.targetBranch(), "conflictCount",
                Integer.toString(outcome.conflictFiles().size()));
        try {
            publisher.publish(new WorkspaceEventDraft(WorkspaceEventType.DELEGATION_UPDATED, delegation.projectId(),
                delegation.masterSessionId(), delegation.workspace(), subject, details));
        } catch (RuntimeException e) {
            log.debug("发布委派分支合并审计事件失败：{}", e.getMessage());
        }
    }

    /** 事件驱动即时回调：当任意被委派的执行会话运行结束/失败/中断/待审批时即时同步并按需唤醒主会话。 */
    public PatrolSummary onSessionRunSettled(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return PatrolSummary.empty();
        }
        List<SessionDelegation> active =
            delegations.listByWorker(sessionId).stream().filter(d -> d.status().active()).toList();
        if (active.isEmpty()) {
            return PatrolSummary.empty();
        }
        AutonomySettingsStore store = autonomySettings;
        Duration stallTimeout =
            store != null ? Duration.ofSeconds(store.read().stallTimeoutSeconds()) : DEFAULT_STALL_TIMEOUT;
        boolean autoWakeMaster = store == null || store.read().autoWakeMaster();
        patrolLock.lock();
        try {
            return engine.patrolBatch(active, stallTimeout, autoWakeMaster, false);
        } finally {
            patrolLock.unlock();
        }
    }

    /** 主动看门狗巡检闭环：同步活跃委派、停滞催办/升停滞、崩溃有界重试、主会话去重自动唤醒。 */
    public PatrolSummary patrolDelegations(Duration stallTimeout, boolean autoWakeMaster) {
        Duration effectiveStall = stallTimeout == null || stallTimeout.isNegative() || stallTimeout.isZero()
            ? DEFAULT_STALL_TIMEOUT : stallTimeout;
        patrolLock.lock();
        try {
            return engine.patrolBatch(delegations.listActive(), effectiveStall, autoWakeMaster, true);
        } finally {
            patrolLock.unlock();
        }
    }

    public DelegationView toView(SessionDelegation item) {
        String masterTitle = sessions.find(item.masterSessionId()).map(Session::title).orElse(null);
        String workerTitle = sessions.find(item.workerSessionId()).map(Session::title).orElse(null);
        return new DelegationView(item.id(), item.masterSessionId(), masterTitle, item.workerSessionId(), workerTitle,
            item.title(), item.objective(), blankToNull(item.acceptanceCriteria()), item.workspace(),
            item.worktreeIsolated(), item.worktreeMerged(), formatInstant(item.mergedAt()), item.status(),
            item.autoRetry(), item.retryCount(), item.maxRetries(), item.nudgeCount(), item.maxNudges(),
            blankToNull(item.resultSummary()), blankToNull(item.errorDetail()), formatInstant(item.lastActivityAt()),
            formatInstant(item.createdAt()), formatInstant(item.updatedAt()), formatInstant(item.completedAt()));
    }

    private Session requireNonSideMaster(String masterSessionId) {
        Session master = sessions.find(masterSessionId)
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个主会话：" + masterSessionId));
        Checks.isTrue(!master.isSide(), () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED,
            master.id(), null, "侧边对话不能作为主会话派发多会话任务"));
        return master;
    }

    private WorkerTarget resolveOrCreateWorker(Session master, DispatchRequest request) {
        if (!request.workerSessionId().isEmpty()) {
            Session existing = sessions.find(request.workerSessionId())
                .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                    "没有这个目标执行会话：" + request.workerSessionId()));
            Checks.isTrue(!existing.isSide(),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, existing.id(), null,
                    "不能向侧边对话派发多会话任务"));
            String workspace = Copies.firstNonBlank(existing.workspace(), master.workspace());
            return new WorkerTarget(existing, workspace, false, false, null);
        }
        Checks.isTrue(delegations.delegationDepth(master.id()) < SessionDelegationService.MAX_DELEGATION_DEPTH,
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                "已达到最大委派层级上限（" + SessionDelegationService.MAX_DELEGATION_DEPTH + "），禁止继续向下委派"));
        long activeCount = delegations.listByMaster(master.id()).stream().filter(d -> d.status().active()).count();
        Checks.isTrue(activeCount < SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER,
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                "主会话活跃委派数已达上限（" + SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER + "）"));

        String targetWorkspace = master.workspace();
        Path createdWorktree = null;
        boolean isolated = false;
        if (request.isolatedWorktree()) {
            GitWorktrees wt = worktrees();
            Checks.isTrue(wt != null && master.workspace() != null && !master.workspace().isBlank(),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                    "无法启用隔离 worktree：主会话未绑定工作区或工作树服务不可用"));
            Path repoPath = Path.of(master.workspace());
            Checks.isTrue(wt.isGitRepository(repoPath),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                    "当前工作区不是 Git 仓库，无法启用隔离 worktree：" + master.workspace()));
            GitWorktrees.Created created = wt.create(repoPath, "HEAD");
            targetWorkspace = created.path();
            createdWorktree = Path.of(created.path());
            isolated = true;
        }
        String workerTitle = DelegationPromptSupport.deriveSessionTitle(request.title(), request.objective());
        Session worker = sessions.createSession(workerTitle, targetWorkspace, master.projectId(), false, null);
        return new WorkerTarget(worker, Copies.trimmed(targetWorkspace), isolated, true, createdWorktree);
    }

    private SessionDelegation createDelegationSafely(Session master, WorkerTarget target, DispatchRequest request) {
        try {
            CreateCommand cmd = new CreateCommand(master.id(), target.worker().id(), request.title(),
                request.objective(), request.acceptanceCriteria(), target.workspace(), target.worktreeIsolated(),
                request.autoRetry(), request.resolvedMaxRetries(), request.resolvedMaxNudges());
            return delegations.createDelegation(cmd);
        } catch (RuntimeException failure) {
            cleanupUnusedWorker(target);
            throw failure;
        }
    }

    private void cleanupUnusedWorker(WorkerTarget target) {
        if (!target.newlyCreated()) {
            return;
        }
        try {
            sessions.delete(target.worker().id());
        } catch (RuntimeException e) {
            log.debug("回滚未生效的委派会话 {} 失败：{}", target.worker().id(), e.getMessage());
        }
        if (target.createdWorktree() != null && worktrees() != null) {
            try {
                worktrees().remove(target.createdWorktree(), true);
            } catch (RuntimeException e) {
                log.debug("回滚未生效的隔离 worktree {} 失败：{}", target.createdWorktree(), e.getMessage());
            }
        }
    }

    private DelegationReport buildReport(SessionDelegation item) {
        Session worker = sessions.find(item.workerSessionId()).orElse(null);
        if (worker == null) {
            return new DelegationReport(toView(item), "DELETED", item.resultSummary(), 0, List.of(), "failed",
                List.of());
        }
        WorkerSnapshot snap =
            DelegationPromptSupport.extractWorkerSnapshot(worker, item, sessions, conversations(), runStates());
        SessionDelegation latest = item;
        if (item.status().active()) {
            SessionDelegationStatus mapped = mapPassiveStatus(item.status(), worker.status());
            latest = delegations.syncWorkerState(item.id(), mapped, worker.status().name(), snap.lastActivityAt(),
                snap.resultSummary().isEmpty() ? null : snap.resultSummary(),
                snap.errorDetail().isEmpty() ? null : snap.errorDetail());
        }
        String summary = snap.resultSummary().isEmpty() ? latest.resultSummary() : snap.resultSummary();
        return new DelegationReport(toView(latest), worker.status().name(), summary, snap.changedFiles().size(),
            snap.changedFiles(), snap.verificationStatus(), snap.checks());
    }

    private static SessionDelegationStatus mapPassiveStatus(SessionDelegationStatus current, SessionStatus worker) {
        return switch (worker) {
            case COMPLETED -> SessionDelegationStatus.COMPLETED;
            case CANCELLED -> SessionDelegationStatus.CANCELLED;
            case WAITING_APPROVAL -> SessionDelegationStatus.WAITING_APPROVAL;
            case RUNNING -> current == SessionDelegationStatus.STALLED ? current : SessionDelegationStatus.RUNNING;
            default -> current;
        };
    }

    private RunStarter runStarter() {
        return directRunStarter != null ? directRunStarter
            : (runStarterProvider == null ? null : runStarterProvider.getIfAvailable());
    }

    private ConversationRepository conversations() {
        return directConversations != null ? directConversations
            : (conversationsProvider == null ? null : conversationsProvider.getIfAvailable());
    }

    private RunStateTracker runStates() {
        return directRunStates != null ? directRunStates
            : (runStatesProvider == null ? null : runStatesProvider.getIfAvailable());
    }

    private GitWorktrees worktrees() {
        return directWorktrees != null ? directWorktrees
            : (worktreesProvider == null ? null : worktreesProvider.getIfAvailable());
    }

    private static String blankToNull(String text) {
        return text == null || text.isBlank() ? null : text;
    }

    private static String formatInstant(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
