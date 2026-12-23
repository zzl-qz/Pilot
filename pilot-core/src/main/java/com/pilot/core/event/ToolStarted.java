package com.pilot.core.event;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 工具开始执行事件（callId 用于关联后续结果与审批事件；主智能体发起时 agentId 为 null）
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ToolStarted(String callId, String name, String summary, String agentId) implements SessionEvent {

    public ToolStarted(String callId, String name, String summary) {
        this(callId, name, summary, null);
    }

    /**
     * 将同一工具调用归属到指定子智能体名下
     */
    public ToolStarted forAgent(String agent) {
        return new ToolStarted(callId, name, summary, agent == null || agent.isBlank() ? null : agent);
    }

    @Override
    public EventType type() {
        return EventType.TOOL_STARTED;
    }
}
