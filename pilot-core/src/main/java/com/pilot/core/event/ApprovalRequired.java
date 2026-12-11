package com.pilot.core.event;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 需要用户审批后才能继续执行的高风险工具调用。
 *
 * @param args              结构化参数（仅保留短标量值）；供前端做「批准并信任」这类次级决策，
 *                          大对象与超长文本不进事件，展示仍以 {@code argsSummary} 为准
 * @param agentId           若由子代理发起，标记所属子代理 ID，便于在子代理操控台按代理归组并就地批准
 * @param safetyTier        安全三层边界（IN_SANDBOX / OUT_OF_SANDBOX_REVERSIBLE / OUT_OF_SANDBOX_IRREVERSIBLE）
 * @param reversibilityNote 可逆性与影响边界说明
 */
public record ApprovalRequired(String callId, String name, String argsSummary, Map<String, Object> args,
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
