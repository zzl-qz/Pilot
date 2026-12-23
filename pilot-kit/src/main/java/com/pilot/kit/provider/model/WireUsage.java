package com.pilot.kit.provider.model;

import lombok.Getter;
import lombok.Setter;

/**
 * 协议无关的模型 Token 用量统计
 */
@Getter
@Setter
public class WireUsage {

    public static final WireUsage EMPTY = new WireUsage(0L, 0L, 0L, 0L, false, false);

    private long inputTokens; // 输入 Token 数
    private long outputTokens; // 输出 Token 数
    private long cachedInputTokens; // 命中前缀缓存的输入 Token 数
    private long reasoningTokens; // 思考过程消耗的 Token 数
    private boolean reported; // 上游是否返回了有效用量字段
    private boolean cacheReadObserved; // 上游是否明确回报了缓存命中指标

    public WireUsage() {
    }

    public WireUsage(long inputTokens, long outputTokens, long cachedInputTokens, boolean reported) {
        this(inputTokens, outputTokens, cachedInputTokens, 0L, reported, reported && cachedInputTokens > 0);
    }

    public WireUsage(long inputTokens, long outputTokens, long cachedInputTokens, boolean reported,
                     boolean cacheReadObserved) {
        this(inputTokens, outputTokens, cachedInputTokens, 0L, reported, cacheReadObserved);
    }

    public WireUsage(long inputTokens, long outputTokens, long cachedInputTokens, long reasoningTokens,
                     boolean reported) {
        this(inputTokens, outputTokens, cachedInputTokens, reasoningTokens, reported,
                reported && cachedInputTokens > 0);
    }

    public WireUsage(long inputTokens, long outputTokens, long cachedInputTokens, long reasoningTokens,
                     boolean reported, boolean cacheReadObserved) {
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        this.cachedInputTokens = cachedInputTokens;
        this.reasoningTokens = reasoningTokens;
        this.reported = reported;
        this.cacheReadObserved = cacheReadObserved;
    }
}
