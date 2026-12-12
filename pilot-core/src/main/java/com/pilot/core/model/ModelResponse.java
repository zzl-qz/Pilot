package com.pilot.core.model;

import java.util.List;
import java.util.Locale;

import com.pilot.core.message.ToolCall;

public record ModelResponse(String content, List<ToolCall> toolCalls, ModelUsage usage, FinishReason finishReason,
    String reasoningContent) {
    public enum FinishReason {
        STOP, TOOL_CALLS, LENGTH, CONTENT_FILTER, ERROR, UNKNOWN;

        public static FinishReason fromWire(String value) {
            if (value == null || value.isBlank()) {
                return UNKNOWN;
            }
            return switch (value.strip().toLowerCase(Locale.ROOT)) {
                case "stop", "end_turn", "stop_sequence" -> STOP;
                case "tool_calls", "function_call", "tool_use" -> TOOL_CALLS;
                case "length", "max_tokens", "max_output_tokens" -> LENGTH;
                case "content_filter", "safety", "recitation", "refusal" -> CONTENT_FILTER;
                case "error" -> ERROR;
                default -> UNKNOWN;
            };
        }
    }

    public ModelResponse {
        usage = usage == null ? ModelUsage.unknown() : usage;
        finishReason = finishReason == null ? FinishReason.UNKNOWN : finishReason;
        reasoningContent = reasoningContent == null ? "" : reasoningContent;
    }

    public ModelResponse(String content, List<ToolCall> toolCalls, ModelUsage usage, FinishReason finishReason) {
        this(content, toolCalls, usage, finishReason, "");
    }

    /** 兼容测试和第三方 ModelClient：没有 usage 时由 AgentLoop 做本地估算。 */
    public ModelResponse(String content, List<ToolCall> toolCalls) {
        this(content, toolCalls, ModelUsage.unknown(), inferred(toolCalls));
    }

    public ModelResponse(String content, List<ToolCall> toolCalls, ModelUsage usage) {
        this(content, toolCalls, usage, inferred(toolCalls));
    }

    /** 部分中转会在没有最终答案或完整工具调用时发成功终态，不能将其报告为任务完成。 */
    ModelResponse requireOutput() {
        if ((finishReason == FinishReason.STOP && content.isBlank() || finishReason == FinishReason.TOOL_CALLS)
            && toolCalls.isEmpty()) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "模型未返回可用正文或完整工具调用，当前任务尚未完成");
        }
        return this;
    }

    private static FinishReason inferred(List<ToolCall> calls) {
        return calls == null || calls.isEmpty() ? FinishReason.STOP : FinishReason.TOOL_CALLS;
    }
}
