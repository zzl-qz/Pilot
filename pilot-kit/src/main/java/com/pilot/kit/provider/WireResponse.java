package com.pilot.kit.provider;

import java.util.List;
import java.util.function.Consumer;

/**
 * 协议无关的模型响应与增量回调（P3）。
 */
public record WireResponse(String content, List<WireRequest.WireToolCall> toolCalls, String reasoning,
    String finishReason, WireUsage usage) {
    public record WireUsage(long inputTokens, long outputTokens, long cachedInputTokens, boolean reported) {
        public static final WireUsage EMPTY = new WireUsage(0, 0, 0, false);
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
        content = content == null ? "" : content;
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        reasoning = reasoning == null ? "" : reasoning;
        finishReason = finishReason == null ? "stop" : finishReason;
        usage = usage == null ? WireUsage.EMPTY : usage;
    }
}
