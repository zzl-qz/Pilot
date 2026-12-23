package com.pilot.core.event;

/**
 * 工具执行完成事件，携带结果摘要与执行耗时
 */
public record ToolCompleted(String callId, String resultSummary, long latencyMs) implements SessionEvent {

    @Override
    public EventType type() {
        return EventType.TOOL_COMPLETED;
    }
}
