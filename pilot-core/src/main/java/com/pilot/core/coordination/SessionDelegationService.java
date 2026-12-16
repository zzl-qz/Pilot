package com.pilot.core.coordination;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 多会话主从任务委派与看门狗状态机。
 *
 * <p>沿用 {@link SessionCoordinationService} 的锁与持久化模式：锁内改状态并原子落盘
 * （{@link DelegationSnapshotStore}），工作区事件在锁外发布；内置 DAG 防环、深度/扇出硬上限、
 * 幂等防重派、催办与重试冷却限流、主会话唤醒指纹去重与滑动窗口熔断。
 */
public final class SessionDelegationService {

    /** 活跃委派链最大深度（A→B 为 1，A→B→C 为 2，拒绝再向下委派）。 */
    public static final int MAX_DELEGATION_DEPTH = 2;
    /** 单个主会话同时活跃的最大委派数。 */
    public static final int MAX_ACTIVE_DELEGATIONS_PER_MASTER = 8;
    /** 默认催办冷却时长。 */
    public static final Duration DEFAULT_NUDGE_COOLDOWN = Duration.ofSeconds(90);
    /** 默认自动重试冷却时长。 */
    public static final Duration DEFAULT_RETRY_COOLDOWN = Duration.ofSeconds(30);
    /** 主会话唤醒滑动统计窗口。 */
    public static final Duration MASTER_WAKEUP_WINDOW = Duration.ofMinutes(10);
    /** 滑动窗口内单个主会话允许的最大唤醒次数。 */
    public static final int MAX_MASTER_WAKEUPS_PER_WINDOW = 12;
    /** 终态历史保留条数上限，超出后按完成时间淘汰最旧终态记录。 */
    public static final int MAX_RETAINED_TERMINAL = 200;

    /** 创建任务委派的入参对象。 */
    public record CreateCommand(String masterSessionId, String workerSessionId, String title, String objective,
        String acceptanceCriteria, String workspace, boolean worktreeIsolated, boolean autoRetry, int maxRetries,
        int maxNudges) {

        public CreateCommand {
            masterSessionId = Checks.isNotBlank(masterSessionId,
                () -> new IllegalArgumentException("masterSessionId must not be blank"));
            workerSessionId = Checks.isNotBlank(workerSessionId,
                () -> new IllegalArgumentException("workerSessionId must not be blank"));
            objective = Checks.isNotBlank(objective, () -> new IllegalArgumentException("objective must not be blank"));
            title = Copies.trimmed(title);
            acceptanceCriteria = Copies.trimmed(acceptanceCriteria);
            workspace = Copies.trimmed(workspace);
            maxRetries = Math.clamp(maxRetries, 0, SessionDelegation.MAX_RETRIES_LIMIT);
            maxNudges = Math.clamp(maxNudges, 0, SessionDelegation.MAX_NUDGES_LIMIT);
        }

        public static CreateCommand of(String masterSessionId, String workerSessionId, String title, String objective) {
            return new CreateCommand(masterSessionId, workerSessionId, title, objective, "", "", false, true,
                SessionDelegation.DEFAULT_MAX_RETRIES, SessionDelegation.DEFAULT_MAX_NUDGES);
        }

        public CreateCommand withAutoRetry(boolean enabled) {
            return new CreateCommand(masterSessionId, workerSessionId, title, objective, acceptanceCriteria, workspace,
                worktreeIsolated, enabled, maxRetries, maxNudges);
        }

        public CreateCommand withLimits(int nextMaxRetries, int nextMaxNudges) {
            return new CreateCommand(masterSessionId, workerSessionId, title, objective, acceptanceCriteria, workspace,
                worktreeIsolated, autoRetry, nextMaxRetries, nextMaxNudges);
        }
    }

    private final SessionRepository sessions;
    private final CoordinationScopeResolver scopes;
    private final WorkspaceEventPublisher events;
    private final DelegationSnapshotStore store;
    private final Clock clock;
    private final Object lock = new Object();
    private final List<SessionDelegation> delegations = new ArrayList<>();
    private final Map<String, String> masterNotifiedDigests = new LinkedHashMap<>();
    private final Map<String, Deque<Instant>> masterWakeupHistory = new HashMap<>();

    public SessionDelegationService(SessionRepository sessions, CoordinationScopeResolver scopes,
        WorkspaceEventPublisher events, DelegationSnapshotStore store, Clock clock) {
        this.sessions = Checks.isNotNull(sessions, () -> new IllegalArgumentException("sessions must not be null"));
        this.scopes = Checks.isNotNull(scopes, () -> new IllegalArgumentException("scopes must not be null"));
        this.events = Checks.isNotNull(events, () -> new IllegalArgumentException("events must not be null"));
        this.store = store == null ? new DelegationSnapshotStore.InMemory() : store;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        DelegationSnapshotStore.Snapshot saved = this.store.load();
        if (saved != null) {
            delegations.addAll(saved.delegations());
            masterNotifiedDigests.putAll(saved.masterNotifiedDigests());
        }
    }

    public SessionDelegationService(SessionRepository sessions, CoordinationScopeResolver scopes,
        WorkspaceEventPublisher events) {
        this(sessions, scopes, events, new DelegationSnapshotStore.InMemory(), Clock.systemUTC());
    }

    /** 创建主从任务委派；命中活跃幂等键时直接返回已有委派，不重复创建。 */
    public SessionDelegation createDelegation(CreateCommand command) {
        Checks.isNotNull(command, () -> new IllegalArgumentException("command must not be null"));
        WorkspaceEventDraft event = null;
        SessionDelegation result;
        synchronized (lock) {
            Session master = requireSession(command.masterSessionId());
            Session worker = requireSession(command.workerSessionId());
            Checks.isTrue(!master.id().equals(worker.id()),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, worker.id(), null,
                    "不能将任务委派给自己"));
            if (!SessionDelegation.isAuthorizedWorktreeBypass(master, worker, command.worktreeIsolated(), scopes)) {
                requireSharedScope(master, worker);
            }
            Checks.isTrue(!wouldCreateCycleLocked(master.id(), worker.id()),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, worker.id(), null,
                    "检测到委派环路，拒绝形成互派死循环：" + master.id() + " -> " + worker.id()));

            String normalizedObjective =
                SessionDelegation.truncate(command.objective(), SessionDelegation.MAX_OBJECTIVE_LENGTH);
            String objectiveHash = SessionDelegation.sha256Hex(normalizedObjective);
            Optional<SessionDelegation> existing = findActiveDuplicateLocked(master.id(), worker.id(), objectiveHash);
            if (existing.isPresent()) {
                result = existing.get();
            } else {
                enforceDepthAndFanoutLocked(master.id(), worker.id());
                Instant now = clock.instant();
                String resolvedWorkspace = !command.workspace().isEmpty() ? command.workspace()
                    : Copies.firstNonBlank(worker.workspace(), master.workspace());
                String resolvedTitle =
                    command.title().isEmpty() ? SessionDelegation.deriveTitle(normalizedObjective) : command.title();
                String projectId = master.projectId() != null ? master.projectId() : worker.projectId();
                String workerStatus = worker.status() == null ? "" : worker.status().name();
                result = new SessionDelegation(SessionDelegation.newId(), projectId, master.id(), worker.id(),
                    resolvedTitle, normalizedObjective, objectiveHash, command.acceptanceCriteria(), resolvedWorkspace,
                    command.worktreeIsolated(), SessionDelegationStatus.PENDING, command.autoRetry(), 0,
                    command.maxRetries(), 0, command.maxNudges(), "", "", workerStatus, now, null, null, now, now, null,
                    null);
                delegations.add(result);
                event =
                    result.toEvent(WorkspaceEventType.DELEGATION_CREATED, "委派子会话 → " + worker.id(), "created", null);
                persistLocked();
            }
        }
        publish(event);
        return result;
    }

    /** 将委派推进为已派发或运行中（依据 workerStatus）。 */
    public SessionDelegation markDispatched(String delegationId, String workerStatus) {
        WorkspaceEventDraft event;
        SessionDelegation updated;
        synchronized (lock) {
            int index = requireDelegationIndexLocked(delegationId);
            SessionDelegation current = delegations.get(index);
            Checks.isTrue(!current.status().terminal(),
                () -> new CoordinationRefusedException(CoordinationRefusedException.CLOSED, current.masterSessionId(),
                    current.id(), "委派已经结束，不能重新派发：" + current.status()));
            String cleanStatus =
                SessionDelegation.truncate(Copies.trimmed(workerStatus), SessionDelegation.MAX_WORKER_STATUS_LENGTH);
            SessionDelegationStatus nextStatus =
                "RUNNING".equalsIgnoreCase(cleanStatus) || current.status() == SessionDelegationStatus.RUNNING
                    ? SessionDelegationStatus.RUNNING : SessionDelegationStatus.DISPATCHED;
            String resolvedWorkerStatus = cleanStatus.isEmpty() ? current.lastWorkerStatus() : cleanStatus;
            updated = current.withDispatched(nextStatus, resolvedWorkerStatus, clock.instant());
            delegations.set(index, updated);
            event = updated.toEvent(WorkspaceEventType.DELEGATION_UPDATED, "委派已派发 (" + nextStatus.name() + ")",
                "dispatched", null);
            persistLocked();
        }
        publish(event);
        return updated;
    }

    /** 同步执行会话最新状态与摘要；无实质变化则不重写磁盘不刷事件，已终态记录不被覆写。 */
    public SessionDelegation syncWorkerState(String delegationId, SessionDelegationStatus nextStatus,
        String workerStatus, Instant lastActivityAt, String resultSummary, String errorDetail) {
        WorkspaceEventDraft event = null;
        SessionDelegation result;
        synchronized (lock) {
            int index = requireDelegationIndexLocked(delegationId);
            SessionDelegation current = delegations.get(index);
            if (current.status().terminal()) {
                return current;
            }
            SessionDelegationStatus resolvedStatus = nextStatus == null ? current.status() : nextStatus;
            String resolvedWorkerStatus = workerStatus == null ? current.lastWorkerStatus()
                : SessionDelegation.truncate(Copies.trimmed(workerStatus), SessionDelegation.MAX_WORKER_STATUS_LENGTH);
            String resolvedSummary = resultSummary == null ? current.resultSummary()
                : SessionDelegation.truncate(Copies.trimmed(resultSummary), SessionDelegation.MAX_SUMMARY_LENGTH);
            String resolvedError = errorDetail == null ? current.errorDetail()
                : SessionDelegation.truncate(Copies.trimmed(errorDetail), SessionDelegation.MAX_ERROR_LENGTH);
            Instant resolvedActivity = SessionDelegation.resolveActivityAt(current.lastActivityAt(), lastActivityAt);
            boolean stateChanged =
                resolvedStatus != current.status() || !resolvedWorkerStatus.equals(current.lastWorkerStatus())
                    || !resolvedSummary.equals(current.resultSummary()) || !resolvedError.equals(current.errorDetail());
            if (!stateChanged && Objects.equals(resolvedActivity, current.lastActivityAt())) {
                return current;
            }
            result = current.withSynced(resolvedStatus, resolvedWorkerStatus, resolvedActivity, resolvedSummary,
                resolvedError, clock.instant());
            delegations.set(index, result);
            if (stateChanged) {
                event = result.toEvent(WorkspaceEventType.DELEGATION_UPDATED, "委派状态同步 → " + resolvedStatus.name(),
                    "sync", null);
            }
            persistLocked();
        }
        publish(event);
        return result;
    }

    /** 按默认 90s 冷却尝试记录一次看门狗催办。 */
    public Optional<SessionDelegation> tryRecordNudge(String delegationId) {
        return tryRecordNudge(delegationId, DEFAULT_NUDGE_COOLDOWN);
    }

    /** 严格检查 RUNNING + 未达上限 + 冷却已满后才自增 nudgeCount，否则返回 empty。 */
    public Optional<SessionDelegation> tryRecordNudge(String delegationId, Duration cooldown) {
        WorkspaceEventDraft event = null;
        Optional<SessionDelegation> result = Optional.empty();
        synchronized (lock) {
            int index = findDelegationIndexLocked(delegationId);
            if (index >= 0) {
                SessionDelegation current = delegations.get(index);
                Instant now = clock.instant();
                if (current.status() == SessionDelegationStatus.RUNNING && current.nudgeCount() < current.maxNudges()
                    && SessionDelegation.cooldownElapsed(current.lastNudgedAt(), cooldown, DEFAULT_NUDGE_COOLDOWN,
                        now)) {
                    SessionDelegation updated = current.withNudgeRecorded(now);
                    delegations.set(index, updated);
                    event = updated.toEvent(WorkspaceEventType.DELEGATION_UPDATED,
                        "看门狗催办 (" + updated.nudgeCount() + "/" + updated.maxNudges() + ")", "nudge", null);
                    persistLocked();
                    result = Optional.of(updated);
                }
            }
        }
        publish(event);
        return result;
    }

    /** 将持续停滞的活跃委派标记为 {@link SessionDelegationStatus#STALLED}。 */
    public SessionDelegation markStalled(String delegationId, String reason) {
        WorkspaceEventDraft event;
        SessionDelegation result;
        synchronized (lock) {
            int index = requireDelegationIndexLocked(delegationId);
            SessionDelegation current = delegations.get(index);
            if (current.status().terminal()) {
                return current;
            }
            String cleanReason = SessionDelegation.truncate(Copies.trimmed(reason), SessionDelegation.MAX_ERROR_LENGTH);
            String nextError = cleanReason.isEmpty() ? current.errorDetail() : cleanReason;
            if (current.status() == SessionDelegationStatus.STALLED && nextError.equals(current.errorDetail())) {
                return current;
            }
            result = current.withStalled(nextError, clock.instant());
            delegations.set(index, result);
            event = result.toEvent(WorkspaceEventType.DELEGATION_UPDATED, "委派停滞", "stalled", cleanReason);
            persistLocked();
        }
        publish(event);
        return result;
    }

    /** 按默认 30s 冷却尝试记录一次自动重试。 */
    public Optional<SessionDelegation> tryRecordRetry(String delegationId) {
        return tryRecordRetry(delegationId, DEFAULT_RETRY_COOLDOWN);
    }

    /** 严格检查可重试状态 + autoRetry + 未达上限 + 冷却已满 + 防环安全后自增 retryCount 并置回 DISPATCHED。 */
    public Optional<SessionDelegation> tryRecordRetry(String delegationId, Duration cooldown) {
        WorkspaceEventDraft event = null;
        Optional<SessionDelegation> result = Optional.empty();
        synchronized (lock) {
            int index = findDelegationIndexLocked(delegationId);
            if (index >= 0) {
                SessionDelegation current = delegations.get(index);
                Instant now = clock.instant();
                if (current.retryableStatus() && current.autoRetry() && current.retryCount() < current.maxRetries()
                    && SessionDelegation.cooldownElapsed(current.lastRetriedAt(), cooldown, DEFAULT_RETRY_COOLDOWN, now)
                    && canReactivateLocked(current)) {
                    SessionDelegation updated = current.withRetryRecorded(now);
                    delegations.set(index, updated);
                    event = updated.toEvent(WorkspaceEventType.DELEGATION_UPDATED,
                        "委派自动重试 (" + updated.retryCount() + "/" + updated.maxRetries() + ")", "retry", null);
                    persistLocked();
                    result = Optional.of(updated);
                }
            }
        }
        publish(event);
        return result;
    }

    /** 取消委派：仅允许 {@code masterSessionId} 调用，越权抛 {@link CoordinationRefusedException#DENIED}。 */
    public SessionDelegation cancel(String callerSessionId, String delegationId, String reason) {
        WorkspaceEventDraft event;
        SessionDelegation result;
        synchronized (lock) {
            int index = requireDelegationIndexLocked(delegationId);
            SessionDelegation current = delegations.get(index);
            requireMaster(current, callerSessionId, "只有主会话可以取消委派：");
            Checks.isTrue(!current.status().terminal(),
                () -> new CoordinationRefusedException(CoordinationRefusedException.CLOSED, current.masterSessionId(),
                    current.id(), "委派已经结束：" + current.status()));
            String cleanReason = SessionDelegation.truncate(Copies.trimmed(reason), SessionDelegation.MAX_ERROR_LENGTH);
            String nextError = cleanReason.isEmpty() ? current.errorDetail() : cleanReason;
            result = current.withCancelled(nextError, clock.instant());
            delegations.set(index, result);
            event = result.toEvent(WorkspaceEventType.DELEGATION_UPDATED, "委派已取消", "cancelled", cleanReason);
            persistLocked();
        }
        publish(event);
        return result;
    }

    /** 持久化标记独立工作树委派分支已安全合并，防止刷新或重复点击二次触发合并。 */
    public SessionDelegation markMerged(String callerSessionId, String delegationId) {
        WorkspaceEventDraft event;
        SessionDelegation result;
        synchronized (lock) {
            int index = requireDelegationIndexLocked(delegationId);
            SessionDelegation current = delegations.get(index);
            requireMaster(current, callerSessionId, "只有主会话可以标记委派分支已合并：");
            if (current.worktreeMerged()) {
                return current;
            }
            result = current.withMerged(clock.instant());
            delegations.set(index, result);
            event = result.toEvent(WorkspaceEventType.DELEGATION_UPDATED, "委派分支已合并", "merged", null);
            persistLocked();
        }
        publish(event);
        return result;
    }

    private static void requireMaster(SessionDelegation current, String callerSessionId, String messagePrefix) {
        Checks.isTrue(current.masterSessionId().equals(callerSessionId),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, current.masterSessionId(),
                current.id(), messagePrefix + current.masterSessionId()));
    }

    /** 检测新增 {@code masterSessionId -> workerSessionId} 边是否会在活跃委派图中构成环路。 */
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
            return wouldCreateCycleLocked(master, worker);
        }
    }

    /** 计算会话在当前活跃委派图中的最大祖先深度（无上级委派时为 0）。 */
    public int delegationDepth(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        synchronized (lock) {
            return maxGraphDepthLocked(sessionId.strip(), true, new HashSet<>());
        }
    }

    public List<SessionDelegation> listByMaster(String masterSessionId) {
        if (masterSessionId == null || masterSessionId.isBlank()) {
            return List.of();
        }
        synchronized (lock) {
            return delegations.stream().filter(d -> d.masterSessionId().equals(masterSessionId)).toList();
        }
    }

    public List<SessionDelegation> listByWorker(String workerSessionId) {
        if (workerSessionId == null || workerSessionId.isBlank()) {
            return List.of();
        }
        synchronized (lock) {
            return delegations.stream().filter(d -> d.workerSessionId().equals(workerSessionId)).toList();
        }
    }

    public List<SessionDelegation> listActive() {
        synchronized (lock) {
            return delegations.stream().filter(d -> d.status().active()).toList();
        }
    }

    public List<SessionDelegation> listAll() {
        synchronized (lock) {
            return List.copyOf(delegations);
        }
    }

    public Optional<SessionDelegation> find(String delegationId) {
        if (delegationId == null || delegationId.isBlank()) {
            return Optional.empty();
        }
        synchronized (lock) {
            int index = findDelegationIndexLocked(delegationId);
            return index < 0 ? Optional.empty() : Optional.of(delegations.get(index));
        }
    }

    /** 计算主会话下全部委派状态的确定性 SHA-256 指纹。 */
    public String computeMasterDigest(String masterSessionId) {
        if (masterSessionId == null || masterSessionId.isBlank()) {
            return SessionDelegation.sha256Hex("");
        }
        synchronized (lock) {
            List<String> lines = delegations.stream().filter(d -> d.masterSessionId().equals(masterSessionId))
                .sorted(Comparator.comparing(SessionDelegation::id)).map(SessionDelegation::digestLine).toList();
            return SessionDelegation.sha256Hex(String.join("\n", lines));
        }
    }

    /** 只读预检主会话是否允许按该指纹唤醒（复核去重与 10 分钟 12 次滑动窗口，不落盘、不消耗额度）。 */
    public boolean canAcquireMasterWakeup(String masterSessionId, String digest) {
        if (masterSessionId == null || masterSessionId.isBlank() || digest == null || digest.isBlank()) {
            return false;
        }
        synchronized (lock) {
            return canAcquireWakeupLocked(masterSessionId.strip(), digest.strip(), clock.instant());
        }
    }

    /** 主会话唤醒去重与滑动 10 分钟窗口熔断闸门（最多放行 12 次），通过后持久化已通知指纹。 */
    public boolean tryAcquireMasterWakeup(String masterSessionId, String digest) {
        if (masterSessionId == null || masterSessionId.isBlank() || digest == null || digest.isBlank()) {
            return false;
        }
        String master = masterSessionId.strip();
        String cleanDigest = digest.strip();
        synchronized (lock) {
            Instant now = clock.instant();
            if (!canAcquireWakeupLocked(master, cleanDigest, now)) {
                return false;
            }
            masterWakeupHistory.computeIfAbsent(master, ignored -> new ArrayDeque<>()).addLast(now);
            masterNotifiedDigests.put(master, cleanDigest);
            persistLocked();
            return true;
        }
    }

    private boolean canAcquireWakeupLocked(String master, String cleanDigest, Instant now) {
        if (cleanDigest.equals(masterNotifiedDigests.get(master))) {
            return false;
        }
        Instant cutoff = now.minus(MASTER_WAKEUP_WINDOW);
        Deque<Instant> timestamps = masterWakeupHistory.get(master);
        if (timestamps == null) {
            return true;
        }
        while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
            timestamps.removeFirst();
        }
        return timestamps.size() < MAX_MASTER_WAKEUPS_PER_WINDOW;
    }

    private void enforceDepthAndFanoutLocked(String masterId, String workerId) {
        Checks.isTrue(withinDepthLimitLocked(masterId, workerId),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, masterId, null,
                "已达到最大委派层级上限（" + MAX_DELEGATION_DEPTH + "），禁止继续向下委派"));
        Checks.isTrue(countActiveByMasterLocked(masterId) < MAX_ACTIVE_DELEGATIONS_PER_MASTER,
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, masterId, null,
                "主会话活跃委派数已达上限（" + MAX_ACTIVE_DELEGATIONS_PER_MASTER + "）"));
    }

    private boolean canReactivateLocked(SessionDelegation current) {
        if (!current.status().terminal()) {
            return true;
        }
        return !wouldCreateCycleLocked(current.masterSessionId(), current.workerSessionId())
            && withinDepthLimitLocked(current.masterSessionId(), current.workerSessionId())
            && countActiveByMasterLocked(current.masterSessionId()) < MAX_ACTIVE_DELEGATIONS_PER_MASTER;
    }

    private boolean withinDepthLimitLocked(String masterId, String workerId) {
        int masterDepth = maxGraphDepthLocked(masterId, true, new HashSet<>());
        int workerSubtree = maxGraphDepthLocked(workerId, false, new HashSet<>());
        return masterDepth < MAX_DELEGATION_DEPTH && masterDepth + 1 + workerSubtree <= MAX_DELEGATION_DEPTH;
    }

    private long countActiveByMasterLocked(String masterId) {
        return delegations.stream().filter(d -> d.status().active() && d.masterSessionId().equals(masterId)).count();
    }

    private boolean wouldCreateCycleLocked(String masterId, String workerId) {
        Set<String> visited = new HashSet<>();
        Deque<String> frontier = new ArrayDeque<>();
        frontier.addLast(workerId);
        while (!frontier.isEmpty()) {
            String current = frontier.removeFirst();
            if (!visited.add(current)) {
                continue;
            }
            for (SessionDelegation item : delegations) {
                if (!item.status().active() || !item.masterSessionId().equals(current)) {
                    continue;
                }
                if (item.workerSessionId().equals(masterId)) {
                    return true;
                }
                frontier.addLast(item.workerSessionId());
            }
        }
        return false;
    }

    private int maxGraphDepthLocked(String node, boolean upward, Set<String> activePath) {
        if (!activePath.add(node)) {
            return 0;
        }
        int deepest = 0;
        for (SessionDelegation item : delegations) {
            if (!item.status().active()) {
                continue;
            }
            String next = upward ? (item.workerSessionId().equals(node) ? item.masterSessionId() : null)
                : (item.masterSessionId().equals(node) ? item.workerSessionId() : null);
            if (next != null) {
                deepest = Math.max(deepest, 1 + maxGraphDepthLocked(next, upward, activePath));
            }
        }
        activePath.remove(node);
        return deepest;
    }

    private Optional<SessionDelegation> findActiveDuplicateLocked(String masterId, String workerId,
        String objectiveHash) {
        return delegations.stream().filter(d -> d.status().active() && d.masterSessionId().equals(masterId)
            && d.workerSessionId().equals(workerId) && d.objectiveHash().equals(objectiveHash)).findFirst();
    }

    private int findDelegationIndexLocked(String delegationId) {
        if (delegationId == null || delegationId.isBlank()) {
            return -1;
        }
        for (int i = 0; i < delegations.size(); i++) {
            if (delegations.get(i).id().equals(delegationId)) {
                return i;
            }
        }
        return -1;
    }

    private int requireDelegationIndexLocked(String delegationId) {
        int index = findDelegationIndexLocked(delegationId);
        Checks.isTrue(index >= 0, () -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null,
            delegationId, "没有这个委派记录：" + delegationId));
        return index;
    }

    private Session requireSession(String sessionId) {
        return sessions.find(sessionId)
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个会话：" + sessionId));
    }

    private void requireSharedScope(Session master, Session worker) {
        Checks.isTrue(scopes.resolve(master).sharesCoordinationWith(scopes.resolve(worker)),
            () -> new CoordinationRefusedException(CoordinationRefusedException.OUT_OF_SCOPE, worker.id(), null,
                "目标会话不在主会话的协调范围内：" + worker.id()));
    }

    private void persistLocked() {
        SessionDelegation.pruneOldestTerminal(delegations, MAX_RETAINED_TERMINAL);
        store.save(new DelegationSnapshotStore.Snapshot(delegations, masterNotifiedDigests));
    }

    private void publish(WorkspaceEventDraft event) {
        if (event != null) {
            events.publish(event);
        }
    }
}
