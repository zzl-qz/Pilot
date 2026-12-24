package com.pilot.core.coordination;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import com.pilot.core.coordination.SessionDelegationTransitions.Mutation;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 多会话主从任务委派与看门狗状态机门面：在锁内协调状态流转与原子落盘、在锁外发布工作区事件，
 * 具体状态迁移委托给 {@link SessionDelegationTransitions}，图防环与上限校验委托给
 * {@link SessionDelegationGraph}，主会话唤醒去重与熔断委托给 {@link SessionDelegationWakeupGate}
 */
public class SessionDelegationService {

    public static final int MAX_DELEGATION_DEPTH = 2; // 活跃委派链最大深度（A->B 为 1，A->B->C 为 2）
    public static final int MAX_ACTIVE_DELEGATIONS_PER_MASTER = 8; // 单个主会话同时活跃的最大委派数
    public static final Duration DEFAULT_NUDGE_COOLDOWN = Duration.ofSeconds(90); // 默认催办冷却时长
    public static final Duration DEFAULT_RETRY_COOLDOWN = Duration.ofSeconds(30); // 默认自动重试冷却时长
    public static final Duration MASTER_WAKEUP_WINDOW = Duration.ofMinutes(10); // 主会话唤醒滑动统计窗口
    public static final int MAX_MASTER_WAKEUPS_PER_WINDOW = 12; // 滑动窗口内单个主会话允许的最大唤醒次数
    public static final int MAX_RETAINED_TERMINAL = 200; // 终态历史保留上限，超出后按完成时间淘汰最旧记录

    /** 创建任务委派的入参对象 */
    public record CreateCommand(String masterSessionId, String workerSessionId, String title, String objective,
        String acceptanceCriteria, String workspace, boolean worktreeIsolated, boolean autoRetry, int maxRetries,
        int maxNudges) {

        /** 校验主从会话和任务目标非空，并把重试与催办上限钳制在允许区间内 */
        public CreateCommand {
            masterSessionId = Checks.isNotBlank(masterSessionId, "masterSessionId 不能为空");
            workerSessionId = Checks.isNotBlank(workerSessionId, "workerSessionId 不能为空");
            objective = Checks.isNotBlank(objective, "objective 不能为空");
            title = Copies.trimmed(title);
            acceptanceCriteria = Copies.trimmed(acceptanceCriteria);
            workspace = Copies.trimmed(workspace);
            maxRetries = Math.clamp(maxRetries, 0, SessionDelegation.MAX_RETRIES_LIMIT);
            maxNudges = Math.clamp(maxNudges, 0, SessionDelegation.MAX_NUDGES_LIMIT);
        }

        /** 快速构造默认委派命令（开启自动重试，沿用默认重试与催办次数） */
        public static CreateCommand of(String masterSessionId, String workerSessionId, String title, String objective) {
            return new CreateCommand(masterSessionId, workerSessionId, title, objective, "", "", false, true,
                SessionDelegation.DEFAULT_MAX_RETRIES, SessionDelegation.DEFAULT_MAX_NUDGES);
        }

        /** 切换自动重试开关，返回新的不可变命令副本 */
        public CreateCommand withAutoRetry(boolean enabled) {
            return new CreateCommand(masterSessionId, workerSessionId, title, objective, acceptanceCriteria, workspace,
                worktreeIsolated, enabled, maxRetries, maxNudges);
        }

        /** 覆盖最大重试和最大催办次数，返回新的不可变命令副本 */
        public CreateCommand withLimits(int nextMaxRetries, int nextMaxNudges) {
            return new CreateCommand(masterSessionId, workerSessionId, title, objective, acceptanceCriteria, workspace,
                worktreeIsolated, autoRetry, nextMaxRetries, nextMaxNudges);
        }
    }

    private final WorkspaceEventPublisher events; // 工作区事件发布器
    private final DelegationSnapshotStore store; // 委派快照持久化端口
    private final Clock clock; // 系统或测试时钟
    private final Object lock = new Object(); // 状态修改与落盘串行锁
    private final SessionDelegationTransitions transitions; // 委派生命周期流转执行器
    private final SessionDelegationWakeupGate wakeupGate = new SessionDelegationWakeupGate(); // 主会话唤醒去重与熔断闸门

    /** 完整装配构造器：初始化流转器与唤醒闸门，并从持久化快照恢复历史委派与已通知指纹 */
    public SessionDelegationService(SessionRepository sessions, CoordinationScopeResolver scopes,
        WorkspaceEventPublisher events, DelegationSnapshotStore store, Clock clock) {
        SessionRepository checkedSessions = Checks.isNotNull(sessions, "sessions 不能为空");
        CoordinationScopeResolver checkedScopes = Checks.isNotNull(scopes, "scopes 不能为空");
        this.events = Checks.isNotNull(events, "events 不能为空");
        this.store = store == null ? new DelegationSnapshotStore.InMemory() : store;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.transitions = new SessionDelegationTransitions(checkedSessions, checkedScopes);

        // 启动时从持久化快照恢复委派列表与已通知指纹
        DelegationSnapshotStore.Snapshot saved = this.store.load();
        if (saved != null) {
            this.transitions.restore(saved.delegations());
            this.wakeupGate.restore(saved.masterNotifiedDigests());
        }
    }

    /** 使用内存快照和系统时钟的便捷构造器，供单测或无持久化场景使用 */
    public SessionDelegationService(SessionRepository sessions, CoordinationScopeResolver scopes,
        WorkspaceEventPublisher events) {
        this(sessions, scopes, events, new DelegationSnapshotStore.InMemory(), Clock.systemUTC());
    }

    /** 创建主从任务委派；命中活跃幂等键时直接返回已有委派，不重复创建 */
    public SessionDelegation createDelegation(CreateCommand command) {
        Checks.isNotNull(command, "command 不能为空");
        return executeMutation(() -> transitions.create(command, clock.instant())).getDelegation();
    }

    /** 将委派推进为已派发或运行中（依据 workerStatus） */
    public SessionDelegation markDispatched(String delegationId, String workerStatus) {
        return executeMutation(() -> transitions.markDispatched(delegationId, workerStatus, clock.instant()))
            .getDelegation();
    }

    /** 同步执行会话最新状态与摘要；无实质变化则不重写磁盘不刷事件，已终态记录不被覆写 */
    public SessionDelegation syncWorkerState(String delegationId, SessionDelegationStatus nextStatus,
        String workerStatus, Instant lastActivityAt, String resultSummary, String errorDetail) {
        return executeMutation(() -> transitions.syncWorkerState(delegationId, nextStatus, workerStatus, lastActivityAt,
            resultSummary, errorDetail, clock.instant())).getDelegation();
    }

    /** 按默认 90s 冷却尝试记录一次看门狗催办 */
    public Optional<SessionDelegation> tryRecordNudge(String delegationId) {
        return tryRecordNudge(delegationId, DEFAULT_NUDGE_COOLDOWN);
    }

    /** 严格检查 RUNNING + 未达上限 + 冷却已满后才自增 nudgeCount，否则返回 empty */
    public Optional<SessionDelegation> tryRecordNudge(String delegationId, Duration cooldown) {
        Mutation mutation = executeMutation(() -> transitions.tryRecordNudge(delegationId, cooldown, clock.instant()));
        return Optional.ofNullable(mutation.getDelegation());
    }

    /** 将持续停滞的活跃委派标记为 STALLED */
    public SessionDelegation markStalled(String delegationId, String reason) {
        return executeMutation(() -> transitions.markStalled(delegationId, reason, clock.instant())).getDelegation();
    }

    /** 按默认 30s 冷却尝试记录一次自动重试 */
    public Optional<SessionDelegation> tryRecordRetry(String delegationId) {
        return tryRecordRetry(delegationId, DEFAULT_RETRY_COOLDOWN);
    }

    /** 严格检查可重试状态 + autoRetry + 未达上限 + 冷却已满 + 防环安全后自增 retryCount 并置回 DISPATCHED */
    public Optional<SessionDelegation> tryRecordRetry(String delegationId, Duration cooldown) {
        Mutation mutation = executeMutation(() -> transitions.tryRecordRetry(delegationId, cooldown, clock.instant()));
        return Optional.ofNullable(mutation.getDelegation());
    }

    /** 取消委派：仅允许主会话调用，越权抛出 DENIED */
    public SessionDelegation cancel(String callerSessionId, String delegationId, String reason) {
        return executeMutation(() -> transitions.cancel(callerSessionId, delegationId, reason, clock.instant()))
            .getDelegation();
    }

    /** 持久化标记独立工作树委派分支已安全合并，防止刷新或重复点击二次触发合并 */
    public SessionDelegation markMerged(String callerSessionId, String delegationId) {
        return executeMutation(() -> transitions.markMerged(callerSessionId, delegationId, clock.instant()))
            .getDelegation();
    }

    /** 检测新增 masterSessionId -> workerSessionId 边是否会在活跃委派图中构成环路 */
    public boolean wouldCreateDelegationCycle(String masterSessionId, String workerSessionId) {
        if (masterSessionId == null || masterSessionId.isBlank() || workerSessionId == null
            || workerSessionId.isBlank()) {
            return true;
        }
        String master = masterSessionId.strip();
        String worker = workerSessionId.strip();
        if (master.equals(worker)) {
            return true;
        }
        synchronized (lock) {
            return SessionDelegationGraph.wouldCreateCycle(transitions.rawList(), master, worker);
        }
    }

    /** 计算会话在当前活跃委派图中的最大祖先深度（无上级委派时为 0） */
    public int delegationDepth(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        synchronized (lock) {
            return SessionDelegationGraph.delegationDepth(transitions.rawList(), sessionId.strip());
        }
    }

    /** 按主会话 ID 查询其派发出的全部委派记录 */
    public List<SessionDelegation> listByMaster(String masterSessionId) {
        if (masterSessionId == null || masterSessionId.isBlank()) {
            return List.of();
        }
        synchronized (lock) {
            return transitions.listByMaster(masterSessionId);
        }
    }

    /** 按执行子会话 ID 查询其承接的全部委派记录 */
    public List<SessionDelegation> listByWorker(String workerSessionId) {
        if (workerSessionId == null || workerSessionId.isBlank()) {
            return List.of();
        }
        synchronized (lock) {
            return transitions.listByWorker(workerSessionId);
        }
    }

    /** 列出当前全部未进入终态的活跃委派记录 */
    public List<SessionDelegation> listActive() {
        synchronized (lock) {
            return transitions.listActive();
        }
    }

    /** 列出内存中的全部委派记录（含保留的近期终态历史） */
    public List<SessionDelegation> listAll() {
        synchronized (lock) {
            return transitions.listAll();
        }
    }

    /** 按委派 ID 精确查找单条委派记录 */
    public Optional<SessionDelegation> find(String delegationId) {
        if (delegationId == null || delegationId.isBlank()) {
            return Optional.empty();
        }
        synchronized (lock) {
            return transitions.find(delegationId);
        }
    }

    /** 计算主会话下全部委派状态的确定性 SHA-256 指纹 */
    public String computeMasterDigest(String masterSessionId) {
        if (masterSessionId == null || masterSessionId.isBlank()) {
            return SessionDelegation.sha256Hex("");
        }
        synchronized (lock) {
            return wakeupGate.computeMasterDigest(transitions.rawList(), masterSessionId);
        }
    }

    /** 只读预检主会话是否允许按该指纹唤醒（复核去重与 10 分钟 12 次滑动窗口，不落盘、不消耗额度） */
    public boolean canAcquireMasterWakeup(String masterSessionId, String digest) {
        if (masterSessionId == null || masterSessionId.isBlank() || digest == null || digest.isBlank()) {
            return false;
        }
        synchronized (lock) {
            return wakeupGate.canAcquire(masterSessionId, digest, clock.instant());
        }
    }

    /** 主会话唤醒去重与滑动 10 分钟窗口熔断闸门（最多放行 12 次），通过后持久化已通知指纹 */
    public boolean tryAcquireMasterWakeup(String masterSessionId, String digest) {
        if (masterSessionId == null || masterSessionId.isBlank() || digest == null || digest.isBlank()) {
            return false;
        }
        synchronized (lock) {
            if (!wakeupGate.tryAcquire(masterSessionId, digest, clock.instant())) {
                return false;
            }
            persistLocked();
            return true;
        }
    }

    /** 锁内执行状态变更与落盘，解锁后发布工作区事件 */
    private Mutation executeMutation(Supplier<Mutation> action) {
        Mutation mutation;
        synchronized (lock) {
            mutation = action.get();
            if (mutation.isChanged()) {
                persistLocked();
            }
        }
        publish(mutation.getEvent());
        return mutation;
    }

    /** 在持锁状态下淘汰超限的旧终态记录，并原子保存当前委派与已通知指纹快照 */
    private void persistLocked() {
        List<SessionDelegation> currentList = transitions.rawList();
        SessionDelegation.pruneOldestTerminal(currentList, MAX_RETAINED_TERMINAL);
        store.save(new DelegationSnapshotStore.Snapshot(currentList, wakeupGate.notifiedDigests()));
    }

    /** 在释放主锁后向事件总线发布非空事件草稿 */
    private void publish(WorkspaceEventDraft event) {
        if (event != null) {
            events.publish(event);
        }
    }
}
