package com.pilot.core.event;

/**
 * 任务评估与验证进度事件（独立于多智能体 DAG 事件）
 */
public record ExecutionUpdated(
        String mode,
        String phase,
        int requests,
        String reason,
        String gap) implements SessionEvent {

    @Override
    public EventType type() {
        return EventType.EXECUTION_UPDATED;
    }
}
