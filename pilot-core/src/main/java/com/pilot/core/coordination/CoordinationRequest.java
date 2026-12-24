package com.pilot.core.coordination;

import java.time.Instant;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 跨会话协作请求：表达一个会话向另一个会话发出的协作意图，仅目标会话可接受或拒绝，发起方仅可撤销
 */
public record CoordinationRequest(String id, String projectId, String fromSessionId, String toSessionId, String reason,
    String taskId, CoordinationRequestStatus status, Instant createdAt, Instant updatedAt, Instant expiresAt) {

    public CoordinationRequest(String id, String projectId, String fromSessionId, String toSessionId, String reason,
        String taskId, CoordinationRequestStatus status, Instant createdAt, Instant updatedAt) {
        this(id, projectId, fromSessionId, toSessionId, reason, taskId, status, createdAt, updatedAt, null);
    }

    /** 校验协作请求核心字段，未显式传入过期时间时按默认请求 TTL 自动补齐 */
    public CoordinationRequest {
        id = Checks.isNotBlank(id, "id 不能为空");
        fromSessionId = Checks.isNotBlank(fromSessionId, "fromSessionId 不能为空");
        toSessionId = Checks.isNotBlank(toSessionId, "toSessionId 不能为空");
        reason = Copies.trimmed(reason);
        taskId = Copies.trimmed(taskId);
        Checks.isNotNull(status, "status 不能为空");
        Checks.isNotNull(createdAt, "createdAt 不能为空");
        updatedAt = updatedAt == null ? createdAt : updatedAt;
        expiresAt = expiresAt == null ? createdAt.plus(SessionCoordinationService.DEFAULT_REQUEST_TTL) : expiresAt;
    }

    /** 推进请求状态并刷新更新时间，返回新不可变副本 */
    public CoordinationRequest withStatus(CoordinationRequestStatus next, Instant at) {
        return new CoordinationRequest(id, projectId, fromSessionId, toSessionId, reason, taskId, next, createdAt, at,
            expiresAt);
    }

    public boolean expiredAt(Instant now) {
        return status.open() && !expiresAt.isAfter(now);
    }
}
