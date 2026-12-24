package com.pilot.core.model;

import com.pilot.core.message.ToolCall;

import java.util.List;
import java.util.Locale;

/**
 * 单次模型调用的结构化响应：包含可见正文、工具调用、归一化用量、结束原因与推理内容
 */
public record ModelResponse(String content, List<ToolCall> toolCalls, ModelUsage usage, FinishReason finishReason,
        String reasoningContent) {

    public enum FinishReason {
        STOP, TOOL_CALLS, LENGTH, CONTENT_FILTER, ERROR, UNKNOWN;

        // 把 OpenAI / Anthropic / Gemini 各自的停止原因字符串统一映射成内部 FinishReason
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

    // 紧凑构造：把缺省用量、停止原因和推理内容归一为非空安全默认值
    public ModelResponse {
        usage = usage == null ? ModelUsage.unknown() : usage;
        finishReason = finishReason == null ? FinishReason.UNKNOWN : finishReason;
        reasoningContent = reasoningContent == null ? "" : reasoningContent;
    }

    public ModelResponse(String content, List<ToolCall> toolCalls, ModelUsage usage, FinishReason finishReason) {
        this(content, toolCalls, usage, finishReason, "");
    }

    /**
     * 兼容测试和第三方 ModelClient：没有 usage 时由调用方做本地估算
     */
    public ModelResponse(String content, List<ToolCall> toolCalls) {
        this(content, toolCalls, ModelUsage.unknown(), inferred(toolCalls));
    }

    public ModelResponse(String content, List<ToolCall> toolCalls, ModelUsage usage) {
        this(content, toolCalls, usage, inferred(toolCalls));
    }

    /**
     * 校验响应非空输出：部分中转在无正文也无完整工具调用时返回成功终态，不得报告为任务完成
     */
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
