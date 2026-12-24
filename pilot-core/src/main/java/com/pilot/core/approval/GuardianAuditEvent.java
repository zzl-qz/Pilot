package com.pilot.core.approval;

import com.pilot.core.approval.GuardianApprovalReviewer.Decision;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.time.Instant;

/**
 * Guardian 只读审批子代理的不可变审计事件，供服务端日志、事件流与审计查询消费
 */
public record GuardianAuditEvent(
        String sessionId,
        String callId,
        String toolName,
        Decision decision,
        int riskScore,
        String reason,
        long elapsedMillis,
        Instant reviewedAt) {

    // 规整空串、把风险分钳在 0~100、并兜底补上当前时间，保证审计记录字段齐全
    public GuardianAuditEvent {
        sessionId = Copies.trimmed(sessionId);
        callId = Copies.trimmed(callId);
        toolName = Copies.trimmed(toolName);
        decision = Checks.isNotNull(decision, "decision 不能为空");
        riskScore = Math.max(0, Math.min(100, riskScore));
        reason = Copies.trimmed(reason);
        elapsedMillis = Math.max(0L, elapsedMillis);
        reviewedAt = reviewedAt == null ? Instant.now() : reviewedAt;
    }
}
