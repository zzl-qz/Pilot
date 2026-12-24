package com.pilot.core.coordination;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 跨会话协作请求与任务交接工作流：负责幂等创建、权限校验推进状态以及等待环路判定
 */
class SessionCoordinationWorkflows {

    private final SessionCoordinationState state; // 共享协调状态容器

    SessionCoordinationWorkflows(SessionCoordinationState state) {
        this.state = Checks.isNotNull(state, "state 不能为空");
    }

    /**
     * 发起协作请求；同一发起方对同一目标、同一任务的未关闭请求幂等返回原条目
     */
    CoordinationRequest createRequest(String fromSessionId, String toSessionId, String reason, String taskId,
        List<WorkspaceEventDraft> out) {
        Session from = state.requireSession(fromSessionId);
        Session to = state.requireSession(toSessionId);
        Checks.isTrue(!from.id().equals(to.id()),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, to.id(), null,
                "不能向自己发起协作请求"));
        state.requireSharedScope(from, to);

        String task = Copies.trimmed(taskId);
        List<CoordinationRequest> requests = state.getRequests();
        Optional<CoordinationRequest> existing = requests.stream()
            .filter(entry -> entry.status().open() && entry.fromSessionId().equals(from.id())
                && entry.toSessionId().equals(to.id()) && entry.taskId().equals(task))
            .findFirst();
        if (existing.isPresent()) {
            return existing.get();
        }

        Instant now = state.now();
        CoordinationRequest created = new CoordinationRequest(SessionCoordinationState.newId(), from.projectId(),
            from.id(), to.id(), reason, task, CoordinationRequestStatus.PENDING, now, now,
            now.plus(state.getRequestTtl()));
        requests.add(created);
        out.add(state.requestCreatedEvent(from, to, created));
        state.persist();
        return created;
    }

    /**
     * 推进协作请求状态：仅目标会话可接受或拒绝，仅发起会话可撤销
     */
    CoordinationRequest decideRequest(String callerSessionId, String requestId, CoordinationRequestStatus next,
        List<WorkspaceEventDraft> out) {
        List<CoordinationRequest> requests = state.getRequests();
        CoordinationRequest request = requests.stream().filter(entry -> entry.id().equals(requestId)).findFirst()
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个协作请求：" + requestId));
        Checks.isTrue(request.status().open(),
            () -> new CoordinationRefusedException(CoordinationRefusedException.CLOSED, null, null,
                "协作请求已经结束：" + request.status()));

        boolean withdrawing = next == CoordinationRequestStatus.WITHDRAWN;
        boolean permitted = withdrawing
            ? request.fromSessionId().equals(callerSessionId)
            : request.toSessionId().equals(callerSessionId);
        Checks.isTrue(permitted,
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED,
                withdrawing ? request.fromSessionId() : request.toSessionId(), null,
                withdrawing ? "只有发起会话可以撤销请求" : "只有目标会话可以处理请求"));

        CoordinationRequest updated = request.withStatus(next, state.now());
        requests.set(requests.indexOf(request), updated);
        out.add(state.requestUpdatedEvent(callerSessionId, updated, "协作请求 " + next.name().toLowerCase(Locale.ROOT),
            null));
        state.persist();
        return updated;
    }

    /**
     * 判定新增 fromSessionId -> toSessionId 的待处理协作请求是否会构成等待闭环
     */
    boolean hasWaitCycle(String fromSessionId, String toSessionId) {
        Set<String> visited = new HashSet<>();
        List<String> frontier = new ArrayList<>();
        frontier.add(toSessionId);
        while (!frontier.isEmpty()) {
            String current = frontier.removeLast();
            if (!visited.add(current)) continue;
            if (expandWaitFrontier(current, fromSessionId, frontier)) return true;
        }
        return false;
    }

    private boolean expandWaitFrontier(String current, String targetSessionId, List<String> frontier) {
        for (CoordinationRequest request : state.getRequests()) {
            if (!request.status().open() || !request.fromSessionId().equals(current)) continue;
            if (request.toSessionId().equals(targetSessionId)) return true;
            frontier.add(request.toSessionId());
        }
        return false;
    }

    /**
     * 创建任务交接
     */
    CoordinationHandoff createHandoff(String fromSessionId, String toSessionId, String taskId, String summary,
        List<WorkspaceEventDraft> out) {
        Session from = state.requireSession(fromSessionId);
        Session to = state.requireSession(toSessionId);
        Checks.isTrue(!from.id().equals(to.id()),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, to.id(), null,
                "不能把任务交接给自己"));
        state.requireSharedScope(from, to);

        Instant now = state.now();
        CoordinationHandoff created = new CoordinationHandoff(SessionCoordinationState.newId(), from.projectId(),
            from.id(), to.id(), taskId, summary, CoordinationHandoffStatus.PENDING, now, now,
            now.plus(state.getHandoffTtl()));
        state.getHandoffs().add(created);
        out.add(state.handoffEvent(created, "created", from));
        state.persist();
        return created;
    }

    /**
     * 推进任务交接状态：仅目标会话可接受或拒绝
     */
    CoordinationHandoff decideHandoff(String callerSessionId, String handoffId, CoordinationHandoffStatus next,
        List<WorkspaceEventDraft> out) {
        List<CoordinationHandoff> handoffs = state.getHandoffs();
        CoordinationHandoff handoff = handoffs.stream().filter(entry -> entry.id().equals(handoffId)).findFirst()
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个交接：" + handoffId));
        Checks.isTrue(handoff.status().open(),
            () -> new CoordinationRefusedException(CoordinationRefusedException.CLOSED, null, null,
                "交接已经结束：" + handoff.status()));
        Checks.isTrue(handoff.toSessionId().equals(callerSessionId),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, handoff.toSessionId(), null,
                "只有目标会话可以处理交接"));

        CoordinationHandoff updated = handoff.withStatus(next, state.now());
        handoffs.set(handoffs.indexOf(handoff), updated);
        out.add(state.handoffEvent(updated, next.name().toLowerCase(Locale.ROOT), null));
        state.persist();
        return updated;
    }
}
