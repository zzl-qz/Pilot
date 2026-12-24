package com.pilot.core.coordination;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.kit.util.Checks;

/**
 * 会话协调巡检与可见快照投影：清理过期和幽灵条目、检测死锁与停滞风险，并按调用方协调范围过滤视图
 */
class SessionCoordinationPatrol {

    private final SessionCoordinationState state; // 共享协调状态容器

    SessionCoordinationPatrol(SessionCoordinationState state) {
        this.state = Checks.isNotNull(state, "state 不能为空");
    }

    /**
     * 清理过期占用、异常终止会话的幽灵占用、超时协作请求与超时交接，并收集待发布事件
     */
    void sweep(List<WorkspaceEventDraft> out) {
        Instant now = state.now();
        boolean changed = sweepClaims(now, out) | sweepRequests(now, out) | sweepHandoffs(now, out);
        if (changed) {
            state.persist();
        }
    }

    /**
     * 看门狗巡检：清理过期与失效条目，分析跨会话死锁与停滞会话，仅对首次出现的告警签名发事件
     */
    SessionCoordinationService.WatchdogReport patrol(List<WorkspaceEventDraft> out) {
        Instant now = state.now();
        int openBefore = state.countActiveEntries();
        sweep(out);
        int swept = Math.max(0, openBefore - state.countActiveEntries());

        // 统计所有会话的实时停滞状态
        List<CoordinationSessionView> allViews = state.getSessions().list().stream()
            .map(candidate -> toSessionView(candidate, now))
            .toList();
        int stalledSessions = 0;
        for (CoordinationSessionView view : allViews) {
            if (view.stalled()) {
                stalledSessions++;
            }
        }

        // 分析死锁与停滞依赖，并按告警签名去重推送
        List<CoordinationAlert> alerts = CoordinationDiagnostics.analyze(allViews, state.getRequests(),
            state.getHandoffs());
        int deadlocks = 0;
        Set<String> activeSignatures = new HashSet<>();
        for (CoordinationAlert alert : alerts) {
            if (CoordinationAlert.DEADLOCK.equals(alert.kind())) {
                deadlocks++;
            }
            String signature = alert.kind() + ":" + String.join(",", alert.sessionIds());
            activeSignatures.add(signature);
            if (state.getAnnouncedAlerts().add(signature)) {
                out.add(state.alertEvent(alert));
            }
        }
        state.getAnnouncedAlerts().retainAll(activeSignatures);
        return new SessionCoordinationService.WatchdogReport(swept, deadlocks, stalledSessions);
    }

    /**
     * 按调用方协调范围投影可见会话、占用、请求、交接与风险告警
     */
    CoordinationSnapshot visibleSnapshot(Session caller) {
        Instant now = state.now();
        ProjectCoordinationScope callerScope = state.resolveScope(caller);

        // 只筛出与调用方共享同一协调范围的会话，并顺带算出每个会话的停滞状态
        List<CoordinationSessionView> visibleSessions = new ArrayList<>();
        for (Session candidate : state.getSessions().list()) {
            if (state.shares(callerScope, candidate)) {
                visibleSessions.add(toSessionView(candidate, now));
            }
        }

        // 按调用方范围过滤路径占用、协作请求和任务交接，防不同项目间串数据
        List<CoordinationClaim> visibleClaims = state.getClaims().stream()
            .filter(claim -> claimVisible(callerScope, claim))
            .toList();
        List<CoordinationRequest> visibleRequests = state.getRequests().stream()
            .filter(entry -> partiesVisible(caller, callerScope, entry.fromSessionId(), entry.toSessionId()))
            .toList();
        List<CoordinationHandoff> visibleHandoffs = state.getHandoffs().stream()
            .filter(entry -> partiesVisible(caller, callerScope, entry.fromSessionId(), entry.toSessionId()))
            .toList();

        // 只在可见子图内重算死锁与停滞依赖告警，不泄漏隐藏会话信息
        List<CoordinationAlert> visibleAlerts = CoordinationDiagnostics.analyze(visibleSessions, visibleRequests,
            visibleHandoffs);
        return new CoordinationSnapshot(callerScope.projectId(), visibleSessions, visibleClaims, visibleRequests,
            visibleHandoffs, visibleAlerts);
    }

    /** 清理已过期或所属会话已消失/异常终止的幽灵路径占用，并追加释放事件 */
    private boolean sweepClaims(Instant now, List<WorkspaceEventDraft> out) {
        boolean changed = false;
        for (Iterator<CoordinationClaim> iterator = state.getClaims().iterator(); iterator.hasNext();) {
            CoordinationClaim claim = iterator.next();
            String reason = expireReason(claim, now);
            if (reason == null) continue;
            iterator.remove();
            out.add(state.releaseEvent(claim, reason));
            changed = true;
        }
        return changed;
    }

    /** 判定单条占用的清理原因（到期、会话已删或异常停止）；仍有效时返回 null */
    private String expireReason(CoordinationClaim claim, Instant now) {
        if (claim.expiredAt(now)) {
            return SessionCoordinationService.LEASE_EXPIRED;
        }
        Optional<Session> owner = state.getSessions().find(claim.sessionId());
        if (owner.isEmpty()) {
            return SessionCoordinationService.SESSION_GONE;
        }
        if (isAbortedOwner(owner.get().status())) {
            return SessionCoordinationService.OWNER_INACTIVE;
        }
        return null;
    }

    /** 把超时的未关闭协作请求推进为 EXPIRED，并生成更新事件 */
    private boolean sweepRequests(Instant now, List<WorkspaceEventDraft> out) {
        boolean changed = false;
        List<CoordinationRequest> requests = state.getRequests();
        for (int i = 0; i < requests.size(); i++) {
            CoordinationRequest request = requests.get(i);
            if (!request.expiredAt(now)) continue;
            CoordinationRequest expired = request.withStatus(CoordinationRequestStatus.EXPIRED, now);
            requests.set(i, expired);
            out.add(state.requestUpdatedEvent(expired.toSessionId(), expired, "协作请求 expired",
                SessionCoordinationService.REQUEST_EXPIRED));
            changed = true;
        }
        return changed;
    }

    /** 把超时的未关闭任务交接推进为 EXPIRED，并生成完结事件 */
    private boolean sweepHandoffs(Instant now, List<WorkspaceEventDraft> out) {
        boolean changed = false;
        List<CoordinationHandoff> handoffs = state.getHandoffs();
        for (int i = 0; i < handoffs.size(); i++) {
            CoordinationHandoff handoff = handoffs.get(i);
            if (!handoff.expiredAt(now)) continue;
            CoordinationHandoff expired = handoff.withStatus(CoordinationHandoffStatus.EXPIRED, now);
            handoffs.set(i, expired);
            out.add(state.handoffEvent(expired, SessionCoordinationService.HANDOFF_EXPIRED, null));
            changed = true;
        }
        return changed;
    }

    /** 判断占用所属会话是否已进入失败、取消或中断这类不会再主动释放锁的异常终态 */
    private static boolean isAbortedOwner(SessionStatus status) {
        return status == SessionStatus.FAILED || status == SessionStatus.CANCELLED
            || status == SessionStatus.INTERRUPTED;
    }

    /** 把会话领域对象投影成协调视图，附带在线状态和运行停滞判定 */
    private CoordinationSessionView toSessionView(Session candidate, Instant now) {
        Instant lastActivity = candidate.updatedAt();
        boolean stalled = candidate.status() == SessionStatus.RUNNING && lastActivity != null
            && !lastActivity.plus(state.getStallTimeout()).isAfter(now);
        return new CoordinationSessionView(candidate.id(), candidate.title(), candidate.status().name(),
            candidate.workspace(), state.getPresence().isOnline(candidate.id()), candidate.archived(), lastActivity,
            stalled);
    }

    /** 校验某条路径占用是否属于调用方可见项目且路径落在其范围内 */
    private boolean claimVisible(ProjectCoordinationScope callerScope, CoordinationClaim claim) {
        if (claim.projectId() != null && callerScope.projectId() != null
            && !claim.projectId().equals(callerScope.projectId())) {
            return false;
        }
        return callerScope.includes(state.toPath(claim.path()));
    }

    /** 校验请求/交接双方是否对调用方可见（调用方自己参与的直接可见，否则要求双方都在同一范围内） */
    private boolean partiesVisible(Session caller, ProjectCoordinationScope callerScope, String fromSessionId,
        String toSessionId) {
        if (caller.id().equals(fromSessionId) || caller.id().equals(toSessionId)) {
            return true;
        }
        Session from = state.getSessions().find(fromSessionId).orElse(null);
        Session to = state.getSessions().find(toSessionId).orElse(null);
        return from != null && to != null && state.shares(callerScope, from) && state.shares(callerScope, to);
    }
}
