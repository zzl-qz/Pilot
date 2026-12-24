package com.pilot.core.model;

/**
 * 单次请求的归一化用量：总输入包含缓存读写，exact 表示输入与输出均来自端点，
 * cacheReadObserved / cacheWriteObserved 区分实测零值与字段缺失
 */
public record ModelUsage(long inputTokens, long outputTokens, long reasoningTokens, long cachedInputTokens,
        long cacheWriteTokens, boolean exact, boolean cacheReadObserved, boolean cacheWriteObserved) {

    public ModelUsage(long input, long output, long reasoning, long cached, long written, boolean exact) {
        this(input, output, reasoning, cached, written, exact, exact, exact);
    }

    /**
     * 兼容没有缓存观测的调用方（估算路径、第三方 ModelClient）：缓存部分视为 0
     */
    public ModelUsage(long inputTokens, long outputTokens, long reasoningTokens, boolean exact) {
        this(inputTokens, outputTokens, reasoningTokens, 0L, 0L, exact, false, false);
    }

    // 紧凑构造：把负数归零，并把缓存读写量夹取在总输入范围内，同时剔除自相矛盾的观测标记
    public ModelUsage {
        inputTokens = Math.max(0L, inputTokens);
        outputTokens = Math.max(0L, outputTokens);
        reasoningTokens = Math.max(0L, reasoningTokens);
        // 数值限制在输入范围内供旧消费者使用；矛盾的读数不能作为命中率、计价或预热证据
        cacheReadObserved &= exact && cachedInputTokens >= 0 && cachedInputTokens <= inputTokens;
        cachedInputTokens = Math.clamp(cachedInputTokens, 0L, inputTokens);
        long remaining = inputTokens - cachedInputTokens;
        cacheWriteObserved &= exact && cacheWriteTokens >= 0 && cacheWriteTokens <= remaining;
        cacheWriteTokens = Math.clamp(cacheWriteTokens, 0L, remaining);
    }

    public static ModelUsage unknown() {
        return new ModelUsage(0, 0, 0, false);
    }

    public boolean present() {
        return inputTokens > 0 || outputTokens > 0 || reasoningTokens > 0;
    }

    /**
     * 缓存命中占比（0~1）；没有精确 usage 或总输入为 0 时为 0
     */
    public double cacheHitRatio() {
        if (!cacheReadObserved || inputTokens <= 0) {
            return 0d;
        }
        return cachedInputTokens / (double) inputTokens;
    }

    /**
     * 按全价计费的输入部分：总输入减去命中缓存与写入缓存的部分
     */
    public long fullPriceInputTokens() {
        return Math.max(0L, inputTokens - cachedInputTokens - cacheWriteTokens);
    }
}
