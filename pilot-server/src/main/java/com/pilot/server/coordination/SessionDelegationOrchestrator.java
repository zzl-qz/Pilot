package com.pilot.server.coordination;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.coordination.SessionDelegation;
import com.pilot.core.coordination.SessionDelegationService;
import com.pilot.core.coordination.SessionDelegationStatus;
import com.pilot.core.coordination.WorkspaceEventPublisher;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.coordination.DelegationLifecycleSupport.WorkerTarget;
import com.pilot.server.coordination.DelegationPatrolEngine.DeliveryMode;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.settings.AutonomySettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 主会话派出任务从 {@link #dispatch} 开始，执行会话结束后从 {@link #onSessionRunSettled} 通知回来。
 * 要查催办和重试看 {@link DelegationPatrolEngine}，收集结果和合并分支看 {@link DelegationLifecycleSupport}。
 */
@Service
@Slf4j
public class SessionDelegationOrchestrator {

    public static final Duration DEFAULT_STALL_TIMEOUT = SessionCoordinationService.DEFAULT_STALL_TIMEOUT; // 默认停滞判定阈值

    /** 主会话说明要做的事，也可以点名执行会话、指定模型或限制重试次数。 */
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

        /** 必须说清谁派的、要做什么，执行会话没指定时可以稍后新建。 */
        public DispatchRequest {
            masterSessionId = Checks.isNotBlank(masterSessionId, "masterSessionId 不能为空");
            workerSessionId = Copies.trimmed(workerSessionId);
            title = Copies.trimmed(title);
            objective = Checks.isNotBlank(objective, "objective 不能为空");
            acceptanceCriteria = Copies.trimmed(acceptanceCriteria);
            skill = Copies.trimmed(skill);
            modelProfileId = Copies.trimmed(modelProfileId);
        }

        /** 显式禁用重试优先于次数设置，开启时仍不能超过服务允许的次数。 */
        int resolvedMaxRetries() {
            if (!autoRetry) {
                return 0;
            }
            return maxRetries == null ? SessionDelegation.MAX_RETRIES_LIMIT
                : Math.clamp(maxRetries, 0, SessionDelegation.MAX_RETRIES_LIMIT);
        }

        /** 没指定时用默认上限，显式传零表示不发催办。 */
        int resolvedMaxNudges() {
            return maxNudges == null ? SessionDelegation.MAX_NUDGES_LIMIT
                : Math.clamp(maxNudges, 0, SessionDelegation.MAX_NUDGES_LIMIT);
        }
    }

    /** 列表里一条委派要能看出谁交给了谁、进展怎样、是否已经合回。 */
    public record DelegationView(String id, String masterSessionId, String masterTitle, String workerSessionId,
        String workerTitle, String title, String objective, String acceptanceCriteria, String workspace,
        boolean worktreeIsolated, boolean worktreeMerged, String mergedAt, SessionDelegationStatus status,
        boolean autoRetry, int retryCount, int maxRetries, int nudgeCount, int maxNudges, String resultSummary,
        String errorDetail, String lastActivityAt, String createdAt, String updatedAt, String completedAt) {
    }

    /** 消息已送达可能只是排好队了，是否已经运行还得看委派状态。 */
    public record SteerResult(boolean delivered, DelegationView delegation) {
    }

    /** 合并成功时列出分支方向，发生冲突时还要带回文件清单。 */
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

    /** {@link CoordinationWatchdog} 会把这次催办、重试和唤醒次数记进巡检历史。 */
    public record PatrolSummary(int delegationsChecked, int nudgesSent, int autoRetriesTriggered,
        int masterWakeupsTriggered, List<String> affectedWorkspaces, List<String> notes) {
        public static PatrolSummary empty() {
            return new PatrolSummary(0, 0, 0, 0, List.of(), List.of());
        }
    }

    /** 测试可以传入可控的时钟和最短重试间隔，无需真的等到超时。 */
    public record RuntimeDeps(RunStarter runStarter, ConversationRepository conversations, RunStateTracker runStates,
        GitWorktrees worktrees, Clock clock, Duration nudgeCooldown, Duration retryCooldown) {

        public RuntimeDeps(RunStarter runStarter, ConversationRepository conversations, RunStateTracker runStates,
            GitWorktrees worktrees, Clock clock) {
            this(runStarter, conversations, runStates, worktrees, clock,
                SessionDelegationService.DEFAULT_NUDGE_COOLDOWN, SessionDelegationService.DEFAULT_RETRY_COOLDOWN);
        }
    }

    private final SessionDelegationService delegations; // 保存委派关系、状态和已用次数
    private final SessionCoordinationService coordination; // 跨会话协调服务
    private final SessionService sessions; // 会话服务
    private final ObjectProvider<RunStarter> runStarterProvider; // 发任务和中途纠正时用
    private final ObjectProvider<ConversationRepository> conversationsProvider; // 从历史回复补齐结果摘要
    private final ObjectProvider<RunStateTracker> runStatesProvider; // 查执行会话最近一次进展
    private final ObjectProvider<GitWorktrees> worktreesProvider; // 需要单独隔离工作目录时才用
    private final RunStarter directRunStarter; // 直注运行启停（测试用）
    private final ConversationRepository directConversations; // 直注对话仓储（测试用）
    private final RunStateTracker directRunStates; // 直注运行状态追踪（测试用）
    private final GitWorktrees directWorktrees; // 直注 worktree 服务（测试用）
    private final Clock clock; // 时钟来源
    private final DelegationPatrolEngine engine; // 巡检与投递引擎
    private final DelegationLifecycleSupport lifecycle; // 准备执行会话并收回结果
    private final ReentrantLock patrolLock = new ReentrantLock(); // 定时检查和收到结束消息时共用
    private volatile WorkspaceEventPublisher events; // 可选工作区事件发布器
    private volatile AutonomySettingsStore autonomySettings; // 可选动态自治配置存储

    /** 应用启动时先接好委派服务，其他组件等实际需要时再取。 */
    @Autowired
    public SessionDelegationOrchestrator(SessionDelegationService delegations, SessionCoordinationService coordination,
        SessionService sessions, ObjectProvider<RunStarter> runStarterProvider,
        ObjectProvider<ConversationRepository> conversationsProvider, ObjectProvider<RunStateTracker> runStatesProvider,
        ObjectProvider<GitWorktrees> worktreesProvider) {
        this.delegations = Checks.isNotNull(delegations, "delegations 不能为空");
        this.coordination = Checks.isNotNull(coordination, "coordination 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        // 启动任务的服务本身也可能用到委派工具，这里先留取用入口，避免互相等待。
        this.runStarterProvider = runStarterProvider;
        this.conversationsProvider = conversationsProvider;
        this.runStatesProvider = runStatesProvider;
        this.worktreesProvider = worktreesProvider;
        this.directRunStarter = null;
        this.directConversations = null;
        this.directRunStates = null;
        this.directWorktrees = null;
        this.clock = Clock.systemUTC();
        // 进度巡检和结果收集都通过同一组入口查询执行会话。
        this.engine = new DelegationPatrolEngine(new DelegationPatrolEngine.Dependencies(this.delegations,
            this.sessions, this::runStarter, this::conversations, this::runStates, this.clock,
            SessionDelegationService.DEFAULT_NUDGE_COOLDOWN, SessionDelegationService.DEFAULT_RETRY_COOLDOWN));
        this.lifecycle = new DelegationLifecycleSupport(this.delegations, this.sessions, this::runStarter,
            this::conversations, this::runStates, this::worktrees);
    }

    /** 手动构造时可以传入自己的时钟、会话服务和重试间隔，方便模拟超时。 */
    public SessionDelegationOrchestrator(SessionDelegationService delegations, SessionCoordinationService coordination,
        SessionService sessions, RuntimeDeps runtime) {
        this.delegations = Checks.isNotNull(delegations, "delegations 不能为空");
        this.coordination = Checks.isNotNull(coordination, "coordination 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runStarterProvider = null;
        this.conversationsProvider = null;
        this.runStatesProvider = null;
        this.worktreesProvider = null;
        // 这里直接用传进来的实例，测试不需要启动整个应用。
        this.directRunStarter = runtime == null ? null : runtime.runStarter();
        this.directConversations = runtime == null ? null : runtime.conversations();
        this.directRunStates = runtime == null ? null : runtime.runStates();
        this.directWorktrees = runtime == null ? null : runtime.worktrees();
        this.clock = runtime == null || runtime.clock() == null ? Clock.systemUTC() : runtime.clock();
        // 催办和失败重试各有自己的最短间隔，没指定的那一项继续用默认值。
        Duration nudgeCd = runtime == null || runtime.nudgeCooldown() == null
            ? SessionDelegationService.DEFAULT_NUDGE_COOLDOWN : runtime.nudgeCooldown();
        Duration retryCd = runtime == null || runtime.retryCooldown() == null
            ? SessionDelegationService.DEFAULT_RETRY_COOLDOWN : runtime.retryCooldown();
        this.engine = new DelegationPatrolEngine(new DelegationPatrolEngine.Dependencies(this.delegations,
            this.sessions, this::runStarter, this::conversations, this::runStates, this.clock, nudgeCd, retryCd));
        this.lifecycle = new DelegationLifecycleSupport(this.delegations, this.sessions, this::runStarter,
            this::conversations, this::runStates, this::worktrees);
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

    /** 派发委派任务到已有可见会话或自动新建可见会话，并投递到目标会话执行。 */
    public DelegationView dispatch(DispatchRequest request) {
        Checks.isNotNull(request, "request 不能为空");
        Session master = lifecycle.requireNonSideMaster(request.masterSessionId());
        // 先准备执行会话并登记委派关系，后面就能按同一个编号跟踪投递结果。
        WorkerTarget target = lifecycle.resolveOrCreateWorker(master, request);
        SessionDelegation created = lifecycle.createDelegationSafely(master, target, request);
        // 已经离开待派发状态的记录直接返回，避免重复发送同一任务。
        if (created.status() != SessionDelegationStatus.PENDING) {
            return lifecycle.toView(created);
        }
        String prompt = DelegationPromptSupport.buildDispatchPrompt(master, created);
        try {
            DeliveryMode mode = engine.deliverPrompt(target.getWorker().id(), prompt, request.skill(),
                request.modelProfileId(), false, !target.isWorktreeIsolated());
            // 放进队列还没有真正开工，巡检需要区分这两种情况。
            String workerStatus = mode == DeliveryMode.STARTED ? "RUNNING" : "QUEUED";
            return lifecycle.toView(delegations.markDispatched(created.id(), workerStatus));
        } catch (RuntimeException failure) {
            // 委派已经登记，投递失败也要留下原因，免得列表一直显示待派发。
            String reason = "任务投递失败：" + DelegationPromptSupport.safeMessage(failure);
            delegations.syncWorkerState(created.id(), SessionDelegationStatus.FAILED, "FAILED", clock.instant(), null,
                reason);
            throw failure;
        }
    }

    public List<DelegationView> listMasterViews(String masterSessionId) {
        return delegations.listByMaster(masterSessionId).stream().map(lifecycle::toView).toList();
    }

    public List<DelegationView> listWorkerViews(String workerSessionId) {
        return delegations.listByWorker(workerSessionId).stream().map(lifecycle::toView).toList();
    }

    /** 收集指定或全部子会话的产出摘要、变更文件、验证状态与看门狗计数。 */
    public CollectResult collect(String masterSessionId, String delegationIdOrNull) {
        return lifecycle.collect(masterSessionId, delegationIdOrNull);
    }

    /** 向执行会话发送实时纠偏（运行中走 steer，空闲则启动新一轮或入队）。 */
    public SteerResult steer(String masterSessionId, String delegationId, String message) {
        String cleanMessage = Checks.isNotBlank(message, "message 不能为空");
        SessionDelegation current = delegations.find(delegationId)
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null,
                delegationId, "没有这个委派记录：" + delegationId));
        // 只有派出这项任务的会话才能纠正方向，已结束的任务也不能再改。
        Checks.isTrue(masterSessionId.equals(current.masterSessionId()),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, current.masterSessionId(),
                current.id(), "只有主会话可以向该委派发送纠偏指令：" + current.masterSessionId()));
        Checks.isTrue(!current.status().terminal(),
            () -> new CoordinationRefusedException(CoordinationRefusedException.CLOSED, current.masterSessionId(),
                current.id(), "委派已经结束，不能纠偏：" + current.status()));
        Session master = sessions.find(masterSessionId)
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个会话：" + masterSessionId));

        // 正在执行就优先中途送入，不能直接送达时允许排队或另起一轮。
        String prompt = DelegationPromptSupport.buildSteerPrompt(master, cleanMessage);
        DeliveryMode mode =
            engine.deliverPrompt(current.workerSessionId(), prompt, "", "", true, !current.worktreeIsolated());
        // 仅仅入队时保留原状态，等执行会话真正处理这条消息再更新。
        SessionDelegation updated = current;
        if (mode == DeliveryMode.STARTED) {
            updated = delegations.syncWorkerState(current.id(), SessionDelegationStatus.RUNNING, "RUNNING",
                clock.instant(), null, "");
        } else if (mode == DeliveryMode.STEERED) {
            updated = delegations.syncWorkerState(current.id(), SessionDelegationStatus.RUNNING, "RUNNING",
                clock.instant(), null, null);
        }
        return new SteerResult(true, lifecycle.toView(updated));
    }

    /** 先验证发起方并记下取消，再停止执行会话、释放文件占用，避免巡检把中止误当成需要重试。 */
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
        return lifecycle.toView(cancelled);
    }

    /** 安全合并已完成隔离 worktree 子会话的分支到主工作区当前分支，冲突时自动回滚保持主工作区干净。 */
    public MergeResult merge(String masterSessionId, String delegationId) {
        return lifecycle.merge(masterSessionId, delegationId, events);
    }

    /** 执行会话一轮结束后立即同步结果，不必等下次定时巡检。 */
    public PatrolSummary onSessionRunSettled(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return PatrolSummary.empty();
        }
        // 只检查刚结束这轮执行的会话手里还有哪些委派，其他会话留给定时巡检。
        List<SessionDelegation> active =
            delegations.listByWorker(sessionId).stream().filter(d -> d.status().active()).toList();
        if (active.isEmpty()) {
            return PatrolSummary.empty();
        }
        AutonomySettingsStore store = autonomySettings;
        Duration stallTimeout =
            store != null ? Duration.ofSeconds(store.read().stallTimeoutSeconds()) : DEFAULT_STALL_TIMEOUT;
        boolean autoWakeMaster = store == null || store.read().autoWakeMaster();
        // 和定时巡检共用一把锁，免得同一任务结束时两边同时发起重试。
        patrolLock.lock();
        try {
            // 这次是收到结束消息来同步结果，不在这里判断其他任务有没有停滞。
            return engine.patrolBatch(active, stallTimeout, autoWakeMaster, false);
        } finally {
            patrolLock.unlock();
        }
    }

    /** 定时或手动检查所有活跃委派，按需催办、重试并通知主会话。 */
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
        return lifecycle.toView(item);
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
}
