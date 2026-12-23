package com.pilot.core.event;

import com.pilot.core.model.RequestReport;

/**
 * 单次模型请求完成事件，携带本次请求的用量、上下文与费用报告
 */
public record ModelRequestCompleted(RequestReport report) implements SessionEvent {

    @Override
    public EventType type() {
        return EventType.MODEL_REQUEST_COMPLETED;
    }
}
