package com.pilot.core.coordination;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;

/**
 * 会话间显式协调协议门面：提供协作请求、文件/目录占用、任务交接与看门狗巡检。
 * 状态修改在实例互斥锁内完成并写入不可变快照，工作区事件在解锁后统一发布；
 * 在线状态来自运行时 SessionPresence，不进入持久化快照。
 */
public class SessionCoordinationService {

    public static final Duration DEFAULT_CLAIM_TTL = Duration.ofMinutes(30); // 默认占用租约，防止崩溃会话永久占锁
    public static final Duration DEFAULT_HANDOFF_TTL = Duration.ofHours(12); // 默认交接待办期限
    public static final Duration DEFAULT_REQUEST_TTL = Duration.ofHours(2); // 默认协作请求期限
    public static final Duration DEFAULT_STALL_TIMEOUT = Duration.ofMinutes(3); // 默认运行停滞判定阈值

    public static final String RELEASED = "released"; // 占用方主动释放
    public static final String LEASE_EXPIRED = "lease-expired"; // 租约到期释放
    public static final String SESSION_GONE = "session-gone"; // 占用会话已不存在
    public static final String OWNER_INACTIVE = "owner-inactive"; // 占用会话异常终止提前释放
    public static final String HANDOFF_EXPIRED = "expired"; // 交接超时未接受
    public static final String REQUEST_EXPIRED = "expired"; // 协作请求超时未回应

    /**
     * 看门狗单次巡检摘要，供日志与可观测性记录
     */
    public record WatchdogReport(int sweptCount, int deadlockCount, int stalledSessionCount) {
    }

    private final SessionCoordinationState state; // 共享锁、台账与持久化状态
    private final SessionCoordinationPatrol patrol; // 过期清理、看门狗巡检与范围投影
    private final SessionCoordinationClaims claims; // 文件与目录路径占用管理
    private final SessionCoordinationWorkflows workflows; // 协作请求与任务交接工作流

    /** 完整装配构造器：初始化共享状态并挂载巡检、路径占用与工作流三个协作者 */
    public SessionCoordinationService(SessionRepository sessions, CoordinationScopeResolver scopes,
        WorkspaceEventPublisher events, CoordinationSnapshotStore store, CoordinationSettings settings) {
        this.state = new SessionCoordinationState(sessions, scopes, events, store, settings);
        this.patrol = new SessionCoordinationPatrol(state);
        this.claims = new SessionCoordinationClaims(state);
        this.workflows = new SessionCoordinationWorkflows(state);
    }

    /**
     * 使用内存快照与默认设置的装配构造器，供测试与无需持久化场景使用
     */
    public SessionCoordinationService(SessionRepository sessions, CoordinationScopeResolver scopes,
        WorkspaceEventPublisher events) {
        this(sessions, scopes, events, new CoordinationSnapshotStore.InMemory(), CoordinationSettings.defaults());
    }

    /**
     * 返回调用方协调范围内可见的会话、占用、请求、交接与告警快照（查询前先清理过期条目）
     */
    public CoordinationSnapshot snapshot(String callerSessionId) {
        return runInLock(out -> {
            Session caller = state.requireSession(callerSessionId);
            return patrol.visibleSnapshot(caller);
        });
    }

    /**
     * 发起协作请求；同一发起方对同一目标、同一任务的待处理请求重复提交时幂等返回原请求
     */
    public CoordinationRequest request(String fromSessionId, String toSessionId, String reason, String taskId) {
        return runInLock(out -> workflows.createRequest(fromSessionId, toSessionId, reason, taskId, out));
    }

    /**
     * 目标会话接受协作请求
     */
    public CoordinationRequest acceptRequest(String callerSessionId, String requestId) {
        return runInLock(
            out -> workflows.decideRequest(callerSessionId, requestId, CoordinationRequestStatus.ACCEPTED, out));
    }

    /**
     * 目标会话拒绝协作请求
     */
    public CoordinationRequest declineRequest(String callerSessionId, String requestId) {
        return runInLock(
            out -> workflows.decideRequest(callerSessionId, requestId, CoordinationRequestStatus.DECLINED, out));
    }

    /**
     * 发起会话撤销协作请求
     */
    public CoordinationRequest withdrawRequest(String callerSessionId, String requestId) {
        return runInLock(
            out -> workflows.decideRequest(callerSessionId, requestId, CoordinationRequestStatus.WITHDRAWN, out));
    }

    /**
     * 声明文件或目录占用；ttl 为 null 时使用默认租约
     */
    public CoordinationClaim claim(String callerSessionId, String path, CoordinationClaimKind kind, Duration ttl) {
        return runInLock(out -> claims.acquire(callerSessionId, path, kind, ttl, false, out));
    }

    /**
     * 原子认领或续租路径（非阻塞防死锁）：已有覆盖占用时原地续租，被他人占用时立即拒绝
     */
    public CoordinationClaim claimOrRenew(String callerSessionId, String path, CoordinationClaimKind kind,
        Duration ttl) {
        return runInLock(out -> claims.acquire(callerSessionId, path, kind, ttl, true, out));
    }

    /**
     * 释放指定会话持有的全部路径占用，避免运行结束或取消后留下幽灵占锁
     */
    public List<String> releaseBySession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        return runInLock(out -> claims.releaseBySession(sessionId, out));
    }

    /**
     * 检查新增一条 fromSessionId -> toSessionId 的待处理协作请求是否会构成互等闭环
     */
    public boolean wouldCreateWaitCycle(String fromSessionId, String toSessionId) {
        if (fromSessionId == null || toSessionId == null || fromSessionId.equals(toSessionId)) {
            return true;
        }
        return runInLock(out -> workflows.hasWaitCycle(fromSessionId, toSessionId));
    }

    /**
     * 释放调用方自己持有的占用
     */
    public CoordinationClaim release(String callerSessionId, String claimId) {
        return runInLock(out -> claims.release(callerSessionId, claimId, out));
    }

    /**
     * 危险操作前的占用预检：无人占用返回 null，被其他会话占用则抛出拒绝异常
     */
    public CoordinationClaim requireUnclaimed(String callerSessionId, String path) {
        CoordinationClaim blocker = runInLock(out -> claims.findBlocker(callerSessionId, path));
        Checks.isTrue(blocker == null, () -> new CoordinationRefusedException(CoordinationRefusedException.CLAIMED,
            blocker.sessionId(), blocker.path(), "该位置已被会话 " + blocker.sessionId() + " 占用：" + blocker.path()));
        return null;
    }

    /**
     * 创建任务交接
     */
    public CoordinationHandoff handoff(String fromSessionId, String toSessionId, String taskId, String summary) {
        return runInLock(out -> workflows.createHandoff(fromSessionId, toSessionId, taskId, summary, out));
    }

    /**
     * 目标会话接受任务交接
     */
    public CoordinationHandoff acceptHandoff(String callerSessionId, String handoffId) {
        return runInLock(
            out -> workflows.decideHandoff(callerSessionId, handoffId, CoordinationHandoffStatus.ACCEPTED, out));
    }

    /**
     * 目标会话拒绝任务交接
     */
    public CoordinationHandoff declineHandoff(String callerSessionId, String handoffId) {
        return runInLock(
            out -> workflows.decideHandoff(callerSessionId, handoffId, CoordinationHandoffStatus.DECLINED, out));
    }

    /**
     * 立即执行一次清理巡检并返回清理条数
     */
    public int sweepNow() {
        return patrol().sweptCount();
    }

    /**
     * 看门狗巡检：清理过期与失效条目，并检测跨会话互等死锁与运行停滞会话
     */
    public WatchdogReport patrol() {
        List<WorkspaceEventDraft> out = new ArrayList<>();
        WatchdogReport report;
        synchronized (state.getLock()) {
            report = patrol.patrol(out);
        }
        state.flush(out);
        return report;
    }

    /** 统一在互斥锁内先清过期条目再执行业务操作，解锁后再批量发布事件，防事件回调反冲死锁 */
    private <T> T runInLock(Function<List<WorkspaceEventDraft>, T> action) {
        List<WorkspaceEventDraft> out = new ArrayList<>();
        T result;
        synchronized (state.getLock()) {
            patrol.sweep(out);
            result = action.apply(out);
        }
        state.flush(out);
        return result;
    }
}
