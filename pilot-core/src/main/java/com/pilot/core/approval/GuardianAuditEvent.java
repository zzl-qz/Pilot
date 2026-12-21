// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.approval;

import java.time.Instant;
import java.util.Objects;

/**
 * Guardian 只读审批子代理的不可变审计事件，供服务端日志、事件流与审计查询消费。
 *
 * <p>示例：{@code GuardianAuditEvent event = new GuardianAuditEvent("s1", "c1", "run_command",
 * GuardianApprovalReviewer.Decision.ALLOW, 15, "只读测试命令", 120L, Instant.now());}
 */
public record GuardianAuditEvent(String sessionId, String callId, String toolName,
    GuardianApprovalReviewer.Decision decision, int riskScore, String reason, long elapsedMillis, Instant reviewedAt) {
    public GuardianAuditEvent {
        sessionId = sessionId == null ? "" : sessionId.strip();
        callId = callId == null ? "" : callId.strip();
        toolName = toolName == null ? "" : toolName.strip();
        decision = Objects.requireNonNull(decision, "decision must not be null");
        riskScore = Math.max(0, Math.min(100, riskScore));
        reason = reason == null ? "" : reason.strip();
        elapsedMillis = Math.max(0L, elapsedMillis);
        reviewedAt = reviewedAt == null ? Instant.now() : reviewedAt;
    }
}
