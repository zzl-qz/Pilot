package com.pilot.core.approval;

import com.pilot.kit.util.Copies;

import java.time.Instant;
import java.util.Map;

/**
 * 等待用户决策的工具调用记录，用于展示待审批列表与排查超时
 * <p>
 * args 仅承载短标量结构化参数，与 ApprovalRequired 事件的展示与次级信任契约保持一致。
 */
public record PendingApproval(
        String callId,
        String toolName,
        String argsSummary,
        Map<String, Object> args,
        Instant requestedAt,
        String sessionId,
        Instant expiresAt) {

    public PendingApproval {
        sessionId = Copies.trimmed(sessionId);
    }

    public PendingApproval(String callId, String toolName, String argsSummary, Instant requestedAt) {
        this(callId, toolName, argsSummary, null, requestedAt, "", null);
    }

    public PendingApproval(String callId, String toolName, String argsSummary, Map<String, Object> args,
                           Instant requestedAt) {
        this(callId, toolName, argsSummary, args, requestedAt, "", null);
    }
}
