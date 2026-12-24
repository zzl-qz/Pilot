package com.pilot.core.coordination;

import java.time.Instant;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 任务交接：将未完成事项转交给另一个会话决定是否承接；仅转移任务责任，不转移工作区写权限
 */
public record CoordinationHandoff(String id, String projectId, String fromSessionId, String toSessionId, String taskId,
    String summary, CoordinationHandoffStatus status, Instant createdAt, Instant updatedAt, Instant expiresAt) {

    /** 校验交接双方与时间字段非空，未填 updatedAt 时默认对齐创建时间 */
    public CoordinationHandoff {
        Checks.isNotBlank(id, "id 不能为空");
        Checks.isTrue(
            fromSessionId != null && !fromSessionId.isBlank() && toSessionId != null && !toSessionId.isBlank(),
            "交接参与会话不能为空");
        taskId = Copies.trimmed(taskId);
        summary = Copies.trimmed(summary);
        Checks.isNotNull(status, "status 不能为空");
        Checks.isNotNull(createdAt, "createdAt 不能为空");
        updatedAt = updatedAt == null ? createdAt : updatedAt;
        Checks.isNotNull(expiresAt, "expiresAt 不能为空");
    }

    /** 推进交接状态并刷新更新时间，返回新不可变副本 */
    public CoordinationHandoff withStatus(CoordinationHandoffStatus next, Instant at) {
        return new CoordinationHandoff(id, projectId, fromSessionId, toSessionId, taskId, summary, next, createdAt, at,
            expiresAt);
    }

    public boolean expiredAt(Instant now) {
        return status.open() && !expiresAt.isAfter(now);
    }
}
