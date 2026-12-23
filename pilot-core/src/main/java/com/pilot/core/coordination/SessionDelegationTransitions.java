package com.pilot.core.coordination;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.pilot.core.coordination.SessionDelegationService.CreateCommand;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import lombok.Getter;

/**
 * 任务委派状态流转执行器：在调用方持锁保护下管理内存委派列表、执行生命周期状态迁移与权限校验，
 * 并返回是否需落盘及待在锁外发布的工作区事件草稿
 */
class SessionDelegationTransitions {

    /**
     * 单次状态流转结果：封装最新委派快照、待发布事件草稿与落盘标记
     */
    @Getter
    static class Mutation {

        private final SessionDelegation delegation; // 流转后的委派记录（未命中时可为 null）
        private final WorkspaceEventDraft event; // 需在锁外发布的工作区事件（无事件时为 null）
        private final boolean changed; // 内存状态是否发生变化并需持久化

        private Mutation(SessionDelegation delegation, WorkspaceEventDraft event, boolean changed) {
            this.delegation = delegation;
            this.event = event;
            this.changed = changed;
        }

        static Mutation unchanged(SessionDelegation delegation) {
            return new Mutation(delegation, null, false);
        }

        static Mutation persistedOnly(SessionDelegation delegation) {
            return new Mutation(delegation, null, true);
        }

        static Mutation updated(SessionDelegation delegation, WorkspaceEventDraft event) {
            return new Mutation(delegation, event, true);
        }
    }

    private final SessionRepository sessions; // 会话仓储，用于校验主从会话存在性与归属
    private final CoordinationScopeResolver scopes; // 协调范围解析器
    private final List<SessionDelegation> delegations = new ArrayList<>(); // 内存中的全部委派记录

    SessionDelegationTransitions(SessionRepository sessions, CoordinationScopeResolver scopes) {
        this.sessions = sessions;
        this.scopes = scopes;
    }

    /** 启动时加载历史持久化委派列表 */
    void restore(List<SessionDelegation> saved) {
        if (saved != null) {
            delegations.addAll(saved);
        }
    }

    /** 返回内部委派列表引用（仅限持锁调用方用于淘汰与落盘） */
    List<SessionDelegation> rawList() {
        return delegations;
    }

    /** 创建新委派；若命中活跃幂等键则直接返回已有记录且不落盘 */
    Mutation create(CreateCommand command, Instant now) {
        Session master = requireSession(command.masterSessionId());
        Session worker = requireSession(command.workerSessionId());
        Checks.isTrue(!master.id().equals(worker.id()),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, worker.id(), null,
                "不能将任务委派给自己"));
        if (!SessionDelegationGraph.isAuthorizedWorktreeBypass(master, worker, command.worktreeIsolated(), scopes)) {
            requireSharedScope(master, worker);
        }
        Checks.isTrue(!SessionDelegationGraph.wouldCreateCycle(delegations, master.id(), worker.id()),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, worker.id(), null,
                "检测到委派环路，拒绝形成互派死循环：" + master.id() + " -> " + worker.id()));

        String normalizedObjective =
            SessionDelegation.truncate(command.objective(), SessionDelegation.MAX_OBJECTIVE_LENGTH);
        String objectiveHash = SessionDelegation.sha256Hex(normalizedObjective);
        Optional<SessionDelegation> existing =
            SessionDelegationGraph.findActiveDuplicate(delegations, master.id(), worker.id(), objectiveHash);
        if (existing.isPresent()) {
            return Mutation.unchanged(existing.get());
        }

        SessionDelegationGraph.enforceDepthAndFanout(delegations, master.id(), worker.id());
        String resolvedWorkspace = !command.workspace().isEmpty() ? command.workspace()
            : Copies.firstNonBlank(worker.workspace(), master.workspace());
        String resolvedTitle =
            command.title().isEmpty() ? SessionDelegation.deriveTitle(normalizedObjective) : command.title();
        String projectId = master.projectId() != null ? master.projectId() : worker.projectId();
        String workerStatus = worker.status() == null ? "" : worker.status().name();
        SessionDelegation created = new SessionDelegation(SessionDelegation.newId(), projectId, master.id(),
            worker.id(), resolvedTitle, normalizedObjective, objectiveHash, command.acceptanceCriteria(),
            resolvedWorkspace, command.worktreeIsolated(), SessionDelegationStatus.PENDING, command.autoRetry(), 0,
            command.maxRetries(), 0, command.maxNudges(), "", "", workerStatus, now, null, null, now, now, null, null);
        delegations.add(created);
        WorkspaceEventDraft event =
            created.toEvent(WorkspaceEventType.DELEGATION_CREATED, "委派子会话 → " + worker.id(), "created", null);
        return Mutation.updated(created, event);
    }

    /** 将委派推进为已派发或运行中 */
    Mutation markDispatched(String delegationId, String workerStatus, Instant now) {
        int index = requireIndex(delegationId);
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
        SessionDelegation updated = current.withDispatched(nextStatus, resolvedWorkerStatus, now);
        delegations.set(index, updated);
        WorkspaceEventDraft event = updated.toEvent(WorkspaceEventType.DELEGATION_UPDATED,
            "委派已派发 (" + nextStatus.name() + ")", "dispatched", null);
        return Mutation.updated(updated, event);
    }

    /** 同步执行会话最新状态、活动时间与结果摘要；终态不覆写，无变化不落盘 */
    Mutation syncWorkerState(String delegationId, SessionDelegationStatus nextStatus, String workerStatus,
        Instant lastActivityAt, String resultSummary, String errorDetail, Instant now) {
        int index = requireIndex(delegationId);
        SessionDelegation current = delegations.get(index);
        if (current.status().terminal()) {
            return Mutation.unchanged(current);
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
            return Mutation.unchanged(current);
        }
        SessionDelegation updated = current.withSynced(resolvedStatus, resolvedWorkerStatus, resolvedActivity,
            resolvedSummary, resolvedError, now);
        delegations.set(index, updated);
        if (!stateChanged) {
            return Mutation.persistedOnly(updated);
        }
        WorkspaceEventDraft event = updated.toEvent(WorkspaceEventType.DELEGATION_UPDATED,
            "委派状态同步 → " + resolvedStatus.name(), "sync", null);
        return Mutation.updated(updated, event);
    }

    /** 检查运行中状态、催办上限与冷却后尝试记录一次催办 */
    Mutation tryRecordNudge(String delegationId, Duration cooldown, Instant now) {
        int index = findIndex(delegationId);
        if (index < 0) {
            return Mutation.unchanged(null);
        }
        SessionDelegation current = delegations.get(index);
        if (current.status() != SessionDelegationStatus.RUNNING || current.nudgeCount() >= current.maxNudges()
            || !SessionDelegation.cooldownElapsed(current.lastNudgedAt(), cooldown,
                SessionDelegationService.DEFAULT_NUDGE_COOLDOWN, now)) {
            return Mutation.unchanged(null);
        }
        SessionDelegation updated = current.withNudgeRecorded(now);
        delegations.set(index, updated);
        WorkspaceEventDraft event = updated.toEvent(WorkspaceEventType.DELEGATION_UPDATED,
            "看门狗催办 (" + updated.nudgeCount() + "/" + updated.maxNudges() + ")", "nudge", null);
        return Mutation.updated(updated, event);
    }

    /** 将持续停滞的活跃委派标记为 STALLED */
    Mutation markStalled(String delegationId, String reason, Instant now) {
        int index = requireIndex(delegationId);
        SessionDelegation current = delegations.get(index);
        if (current.status().terminal()) {
            return Mutation.unchanged(current);
        }
        String cleanReason = SessionDelegation.truncate(Copies.trimmed(reason), SessionDelegation.MAX_ERROR_LENGTH);
        String nextError = cleanReason.isEmpty() ? current.errorDetail() : cleanReason;
        if (current.status() == SessionDelegationStatus.STALLED && nextError.equals(current.errorDetail())) {
            return Mutation.unchanged(current);
        }
        SessionDelegation updated = current.withStalled(nextError, now);
        delegations.set(index, updated);
        WorkspaceEventDraft event =
            updated.toEvent(WorkspaceEventType.DELEGATION_UPDATED, "委派停滞", "stalled", cleanReason);
        return Mutation.updated(updated, event);
    }

    /** 检查可重试状态、上限、冷却与重新激活安全性后尝试记录一次自动重试 */
    Mutation tryRecordRetry(String delegationId, Duration cooldown, Instant now) {
        int index = findIndex(delegationId);
        if (index < 0) {
            return Mutation.unchanged(null);
        }
        SessionDelegation current = delegations.get(index);
        if (!current.retryableStatus() || !current.autoRetry() || current.retryCount() >= current.maxRetries()
            || !SessionDelegation.cooldownElapsed(current.lastRetriedAt(), cooldown,
                SessionDelegationService.DEFAULT_RETRY_COOLDOWN, now)
            || !SessionDelegationGraph.canReactivate(delegations, current)) {
            return Mutation.unchanged(null);
        }
        SessionDelegation updated = current.withRetryRecorded(now);
        delegations.set(index, updated);
        WorkspaceEventDraft event = updated.toEvent(WorkspaceEventType.DELEGATION_UPDATED,
            "委派自动重试 (" + updated.retryCount() + "/" + updated.maxRetries() + ")", "retry", null);
        return Mutation.updated(updated, event);
    }

    /** 取消委派（仅允许主会话调用） */
    Mutation cancel(String callerSessionId, String delegationId, String reason, Instant now) {
        int index = requireIndex(delegationId);
        SessionDelegation current = delegations.get(index);
        requireMaster(current, callerSessionId, "只有主会话可以取消委派：");
        Checks.isTrue(!current.status().terminal(),
            () -> new CoordinationRefusedException(CoordinationRefusedException.CLOSED, current.masterSessionId(),
                current.id(), "委派已经结束：" + current.status()));
        String cleanReason = SessionDelegation.truncate(Copies.trimmed(reason), SessionDelegation.MAX_ERROR_LENGTH);
        String nextError = cleanReason.isEmpty() ? current.errorDetail() : cleanReason;
        SessionDelegation updated = current.withCancelled(nextError, now);
        delegations.set(index, updated);
        WorkspaceEventDraft event =
            updated.toEvent(WorkspaceEventType.DELEGATION_UPDATED, "委派已取消", "cancelled", cleanReason);
        return Mutation.updated(updated, event);
    }

    /** 持久化标记独立工作树委派分支已合并（幂等，仅允许主会话调用） */
    Mutation markMerged(String callerSessionId, String delegationId, Instant now) {
        int index = requireIndex(delegationId);
        SessionDelegation current = delegations.get(index);
        requireMaster(current, callerSessionId, "只有主会话可以标记委派分支已合并：");
        if (current.worktreeMerged()) {
            return Mutation.unchanged(current);
        }
        SessionDelegation updated = current.withMerged(now);
        delegations.set(index, updated);
        WorkspaceEventDraft event = updated.toEvent(WorkspaceEventType.DELEGATION_UPDATED, "委派分支已合并", "merged", null);
        return Mutation.updated(updated, event);
    }

    List<SessionDelegation> listByMaster(String masterSessionId) {
        return delegations.stream().filter(item -> item.masterSessionId().equals(masterSessionId)).toList();
    }

    List<SessionDelegation> listByWorker(String workerSessionId) {
        return delegations.stream().filter(item -> item.workerSessionId().equals(workerSessionId)).toList();
    }

    List<SessionDelegation> listActive() {
        return delegations.stream().filter(item -> item.status().active()).toList();
    }

    List<SessionDelegation> listAll() {
        return List.copyOf(delegations);
    }

    Optional<SessionDelegation> find(String delegationId) {
        int index = findIndex(delegationId);
        return index < 0 ? Optional.empty() : Optional.of(delegations.get(index));
    }

    private int findIndex(String delegationId) {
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

    private int requireIndex(String delegationId) {
        int index = findIndex(delegationId);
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

    private static void requireMaster(SessionDelegation current, String callerSessionId, String messagePrefix) {
        Checks.isTrue(current.masterSessionId().equals(callerSessionId),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, current.masterSessionId(),
                current.id(), messagePrefix + current.masterSessionId()));
    }
}
