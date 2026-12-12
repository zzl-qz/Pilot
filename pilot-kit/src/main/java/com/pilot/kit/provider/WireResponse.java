package com.pilot.kit.provider;

import java.util.List;
import java.util.function.Consumer;

import com.pilot.kit.util.Copies;

/**
 * 协议无关的模型响应与增量回调（P3）。
 */
public record WireResponse(String content, List<WireRequest.WireToolCall> toolCalls, String reasoning,
    String finishReason, WireUsage usage) {
    public record WireUsage(long inputTokens, long outputTokens, long cachedInputTokens, long reasoningTokens,
        boolean reported, boolean cacheReadObserved) {
        public static final WireUsage EMPTY = new WireUsage(0, 0, 0, 0L, false, false);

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
    }

    public record DeltaSink(Consumer<String> text, Consumer<String> reasoning) {
        public static final DeltaSink NOOP = new DeltaSink(null, null);

        public void emitText(String piece) {
            if (text != null && piece != null && !piece.isEmpty()) {
                text.accept(piece);
            }
        }

        public void emitReasoning(String piece) {
            if (reasoning != null && piece != null && !piece.isEmpty()) {
                reasoning.accept(piece);
            }
        }
    }

    public WireResponse {
        content = Copies.text(content);
        toolCalls = Copies.list(toolCalls);
        reasoning = Copies.text(reasoning);
        finishReason = finishReason == null ? "stop" : finishReason;
        usage = usage == null ? WireUsage.EMPTY : usage;
    }
}
