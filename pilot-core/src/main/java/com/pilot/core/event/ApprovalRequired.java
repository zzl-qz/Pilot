package com.pilot.core.event;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;

/**
 * 需要用户审批后才能继续执行的高风险工具调用（args 仅保留短标量供次级信任决策，展示以 argsSummary 为准）
 */
public record ApprovalRequired(
        String callId,
        String name,
        String argsSummary,
        Map<String, Object> args,
        @JsonInclude(JsonInclude.Include.NON_NULL) String agentId,
        @JsonInclude(JsonInclude.Include.NON_NULL) String safetyTier,
        @JsonInclude(JsonInclude.Include.NON_NULL) String reversibilityNote) implements SessionEvent {

    public ApprovalRequired(String callId, String name, String argsSummary) {
        this(callId, name, argsSummary, null, null, null, null);
    }

    public ApprovalRequired(String callId, String name, String argsSummary, Map<String, Object> args) {
        this(callId, name, argsSummary, args, null, null, null);
    }

    @Override
    public EventType type() {
        return EventType.APPROVAL_REQUIRED;
    }
}
