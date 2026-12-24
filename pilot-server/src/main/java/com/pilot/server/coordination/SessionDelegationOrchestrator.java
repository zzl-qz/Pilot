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
 * 多会话主从编排与主动看门狗巡检门面。
 *
 * <p>对外提供派发、结果收集、实时纠偏、取消、worktree 合并、事件驱动即时收尾与定时巡检接口；
 * 执行会话准备与结果收集委托给 {@link DelegationLifecycleSupport}，巡检与投递委托给 {@link DelegationPatrolEngine}。
 */
@Service
@Slf4j
public class SessionDelegationOrchestrator {

    public static final Duration DEFAULT_STALL_TIMEOUT = SessionCoordinationService.DEFAULT_STALL_TIMEOUT; // 默认停滞判定阈值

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
            masterSessionId = Checks.isNotBlank(masterSessionId, "masterSessionId 不能为空");
            workerSessionId = Copies.trimmed(workerSessionId);
            title = Copies.trimmed(title);
            objective = Checks.isNotBlank(objective, "objective 不能为空");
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

    private final SessionDelegationService delegations; // 委派状态领域服务
    private final SessionCoordinationService coordination; // 跨会话协调服务
    private final SessionService sessions; // 会话服务
    private final ObjectProvider<RunStarter> runStarterProvider; // 运行启停延迟提供器
    private final ObjectProvider<ConversationRepository> conversationsProvider; // 对话仓储延迟提供器
    private final ObjectProvider<RunStateTracker> runStatesProvider; // 运行状态追踪延迟提供器
    private final ObjectProvider<GitWorktrees> worktreesProvider; // Git worktree 延迟提供器
    private final RunStarter directRunStarter; // 直注运行启停（测试用）
    private final ConversationRepository directConversations; // 直注对话仓储（测试用）
    private final RunStateTracker directRunStates; // 直注运行状态追踪（测试用）
    private final GitWorktrees directWorktrees; // 直注 worktree 服务（测试用）
    private final Clock clock; // 时钟来源
    private final DelegationPatrolEngine engine; // 巡检与投递引擎
    private final DelegationLifecycleSupport lifecycle; // 会话准备、收集与合并协作者
    private final ReentrantLock patrolLock = new ReentrantLock(); // 巡检并发互斥锁
    private volatile WorkspaceEventPublisher events; // 可选工作区事件发布器
    private volatile AutonomySettingsStore autonomySettings; // 可选动态自治配置存储

    @Autowired
    public SessionDelegationOrchestrator(SessionDelegationService delegations, SessionCoordinationService coordination,
        SessionService sessions, ObjectProvider<RunStarter> runStarterProvider,
        ObjectProvider<ConversationRepository> conversationsProvider, ObjectProvider<RunStateTracker> runStatesProvider,
        ObjectProvider<GitWorktrees> worktreesProvider) {
        this.delegations = Checks.isNotNull(delegations, "delegations 不能为空");
        this.coordination = Checks.isNotNull(coordination, "coordination 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runStarterProvider = runStarterProvider;
        this.conversationsProvider = conversationsProvider;
        this.runStatesProvider = runStatesProvider;
        this.worktreesProvider = worktreesProvider;
        this.directRunStarter = null;
        this.directConversations = null;
        this.directRunStates = null;
        this.directWorktrees = null;
        this.clock = Clock.systemUTC();
        this.engine = new DelegationPatrolEngine(new DelegationPatrolEngine.Dependencies(this.delegations,
            this.sessions, this::runStarter, this::conversations, this::runStates, this.clock,
            SessionDelegationService.DEFAULT_NUDGE_COOLDOWN, SessionDelegationService.DEFAULT_RETRY_COOLDOWN));
        this.lifecycle = new DelegationLifecycleSupport(this.delegations, this.sessions, this::runStarter,
            this::conversations, this::runStates, this::worktrees);
    }

    public SessionDelegationOrchestrator(SessionDelegationService delegations, SessionCoordinationService coordination,
        SessionService sessions, RuntimeDeps runtime) {
        this.delegations = Checks.isNotNull(delegations, "delegations 不能为空");
        this.coordination = Checks.isNotNull(coordination, "coordination 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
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
        WorkerTarget target = lifecycle.resolveOrCreateWorker(master, request);
        SessionDelegation created = lifecycle.createDelegationSafely(master, target, request);
        if (created.status() != SessionDelegationStatus.PENDING) {
            return lifecycle.toView(created);
        }
        String prompt = DelegationPromptSupport.buildDispatchPrompt(master, created);
        try {
            DeliveryMode mode = engine.deliverPrompt(target.getWorker().id(), prompt, request.skill(),
                request.modelProfileId(), false, !target.isWorktreeIsolated());
            String workerStatus = mode == DeliveryMode.STARTED ? "RUNNING" : "QUEUED";
            return lifecycle.toView(delegations.markDispatched(created.id(), workerStatus));
        } catch (RuntimeException failure) {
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
        return new SteerResult(true, lifecycle.toView(updated));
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
        return lifecycle.toView(cancelled);
    }

    /** 安全合并已完成隔离 worktree 子会话的分支到主工作区当前分支，冲突时自动回滚保持主工作区干净。 */
    public MergeResult merge(String masterSessionId, String delegationId) {
        return lifecycle.merge(masterSessionId, delegationId, events);
    }

    /** 事件驱动即时回调：当被委派的执行会话运行落稳时即时同步并按需唤醒主会话。 */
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

    /** 主动看门狗巡检闭环：同步活跃委派、停滞催办/升停滞、崩溃有界重试与主会话去重自动唤醒。 */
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
