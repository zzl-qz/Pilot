package com.pilot.core.event;

import com.pilot.core.model.RequestTotals;

/**
 * 当前运行的累计模型用量事件（inputTokens 包含缓存命中部分，exact 标记是否全部来自端点精确返回）
 */
public record RunUsageUpdated(
        int modelRequests,
        long inputTokens,
        long outputTokens,
        long cachedInputTokens,
        int contextTokens,
        int contextLimit,
        boolean exact,
        RequestTotals.Summary details) implements SessionEvent {

    public RunUsageUpdated(int requests, long input, long output, long cached, int context, int limit, boolean exact) {
        this(requests, input, output, cached, context, limit, exact, null);
    }

    /**
     * 兼容无缓存观测字段的调用方，缓存命中数默认按 0 处理
     */
    public RunUsageUpdated(
            int modelRequests, long inputTokens, long outputTokens, int contextTokens, int contextLimit,
            boolean exact) {
        this(modelRequests, inputTokens, outputTokens, 0L, contextTokens, contextLimit, exact);
    }

    public RunUsageUpdated {
        modelRequests = Math.max(0, modelRequests);
        inputTokens = Math.max(0L, inputTokens);
        outputTokens = Math.max(0L, outputTokens);
        cachedInputTokens = Math.min(Math.max(0L, cachedInputTokens), inputTokens);
        contextTokens = Math.max(0, contextTokens);
        contextLimit = Math.max(1, contextLimit);
    }

    @Override
    public EventType type() {
        return EventType.RUN_USAGE_UPDATED;
    }
}
