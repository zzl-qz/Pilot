package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * OpenAI 兼容 Chat Completions 响应解析器：处理非流式整包响应、工具调用去重、用量兜底估算与错误帧分类
 */
final class OpenAiCompatibleResponseParser {

    private OpenAiCompatibleResponseParser() {
    }

    static ModelResponse parseChatCompletion(ObjectMapper objectMapper, ModelAdapter adapter, String source,
            JsonNode root, List<Message> messages, String rawBody) {
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            JsonNode error = root.get("error");
            ModelFailureKind kind = error != null && !error.isNull()
                    ? streamError(error, rawBody).kind() : ModelFailureKind.INCOMPLETE;
            throw new ModelClientException(kind, "模型响应缺少 choices：" + ModelHttp.snippet(rawBody));
        }

        JsonNode message = choices.get(0).path("message");
        Checks.isTrue(!message.isMissingNode(), () -> new ModelClientException(ModelFailureKind.INCOMPLETE,
                "模型响应缺少 message：" + ModelHttp.snippet(rawBody)));

        // 提取正文与推理文本，若正文中内联了思考标签则拆分回独立推理通道
        String rawContent = answerText(message.get("content"));
        String explicitReasoning = InlineThoughtSplitter.normalizeReasoningMarkdown(reasoningText(message));
        String content;
        String reasoning;
        if (InlineThoughtSplitter.containsOpeningTag(rawContent)) {
            StringBuilder cleanContent = new StringBuilder();
            StringBuilder extractedReasoning = new StringBuilder(explicitReasoning);
            InlineThoughtSplitter split = new InlineThoughtSplitter();
            split.accept(rawContent, cleanContent::append, extractedReasoning::append);
            split.finish(cleanContent::append, extractedReasoning::append);
            content = cleanContent.toString();
            reasoning = InlineThoughtSplitter.normalizeReasoningMarkdown(extractedReasoning.toString());
        } else {
            content = rawContent;
            reasoning = explicitReasoning;
        }

        ModelResponse.FinishReason finishReason =
                ModelResponse.FinishReason.fromWire(ModelHttp.text(choices.get(0).get("finish_reason")));
        Checks.isTrue(finishReason != ModelResponse.FinishReason.UNKNOWN,
                () -> new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应缺少有效 finish_reason，未提交本次输出"));

        List<ToolCall> calls = usable(finishReason) ? toolCalls(objectMapper, message.get("tool_calls")) : List.of();
        return new ModelResponse(content, calls, usage(objectMapper, root.get("usage"), messages, content, calls),
                finishReason, bindReasoning(adapter, source, reasoning)).requireOutput();
    }

    static ModelResponse handleNonSseJsonResponse(ObjectMapper objectMapper, ModelAdapter adapter, String source,
            String raw, List<Message> messages, Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (RuntimeException e) {
            ModelFailureKind kind = ModelHttp.looksLikeHtml(raw)
                    ? ModelFailureKind.TRANSIENT : ModelFailureKind.INCOMPLETE;
            throw new ModelClientException(kind, "流式模型端点返回了非 SSE 响应：" + ModelHttp.snippet(raw), e);
        }
        Checks.isTrue(root != null, () -> new ModelClientException(ModelFailureKind.INCOMPLETE,
                "流式模型端点返回了空 choices 或非 SSE 响应：" + ModelHttp.snippet(raw)));
        JsonNode error = root.get("error");
        Checks.isTrue(error == null || error.isNull(), () -> streamError(error, raw));
        JsonNode choices = root.path("choices");
        Checks.isTrue(choices.isArray() && !choices.isEmpty(), () -> new ModelClientException(
                ModelFailureKind.INCOMPLETE, "流式模型端点返回了空 choices 或非 SSE 响应：" + ModelHttp.snippet(raw)));
        ModelResponse parsed = parseChatCompletion(objectMapper, adapter, source, root, messages, raw);
        ModelHttp.emit(reasoningDelta, ReasoningEnvelope.displayText(parsed.reasoningContent()));
        ModelHttp.emit(textDelta, parsed.content());
        return parsed;
    }

    static boolean usable(ModelResponse.FinishReason reason) {
        return reason == ModelResponse.FinishReason.STOP || reason == ModelResponse.FinishReason.TOOL_CALLS;
    }

    static String bindReasoning(ModelAdapter adapter, String source, String reasoning) {
        if ((reasoning == null || reasoning.isBlank()) && adapter.requiresStrictReasoningReplay()) {
            return ReasoningEnvelope.bindAttribution("", source);
        }
        return ReasoningEnvelope.bind(reasoning, source);
    }

    static List<ToolCall> toolCalls(ObjectMapper objectMapper, JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode item : node) {
            String callId = ModelHttp.text(item.get("id")).strip();
            JsonNode function = item.get("function");
            String name = Checks.isNotBlank(function == null ? "" : ModelHttp.text(function.get("name")),
                    () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                            "模型返回的 tool_call 缺少 function.name"));
            calls.add(new ToolCall(callId, name, ModelHttp.parseToolArgs(objectMapper, function.get("arguments"), name)));
        }
        return uniqueCalls(calls);
    }

    /**
     * 兼容网关有时漏发 ID 或复用 ID：完全相同的重复调用去重，ID 冲突但参数不同时拒绝执行
     */
    static List<ToolCall> uniqueCalls(List<ToolCall> raw) {
        Set<String> usedIds = new HashSet<>();
        Set<ToolCall> seen = new HashSet<>();
        List<ToolCall> result = new ArrayList<>();
        for (ToolCall call : raw) {
            if (!call.callId().isBlank() && !seen.add(call)) {
                continue;
            }
            Checks.isTrue(call.callId().isBlank() || !usedIds.contains(call.callId()),
                    () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "相同工具 ID 对应多个不同调用，已取消执行"));
            String base = call.callId().isBlank() ? "call_" + (result.size() + 1) + "_" + call.name() : call.callId();
            String candidate = base;
            int suffix = 2;
            while (!usedIds.add(candidate)) {
                candidate = base + "_" + suffix++;
            }
            result.add(new ToolCall(candidate, call.name(), call.args()));
        }
        return List.copyOf(result);
    }

    static ModelUsage usage(ObjectMapper objectMapper, JsonNode node, List<Message> messages, String content,
            List<ToolCall> calls) {
        ModelUsage reported = reportedUsage(node);
        return reported == null ? estimatedUsage(objectMapper, messages, content, calls) : reported;
    }

    static ModelUsage reportedUsage(JsonNode node) {
        return ModelUsageParser.parse(node);
    }

    static ModelUsage estimatedUsage(ObjectMapper objectMapper, List<Message> messages, String content,
            List<ToolCall> calls) {
        long output = TokenEstimate.of(content);
        for (ToolCall call : calls == null ? List.<ToolCall>of() : calls) {
            output += TokenEstimate.of(call.name());
            output += TokenEstimate.of(objectMapper.writeValueAsString(
                    CanonicalJson.ordered(call.args() == null ? Map.of() : call.args())));
        }
        return new ModelUsage(TokenEstimate.of(messages), output, 0, false);
    }

    static ModelClientException streamError(JsonNode error, String raw) {
        String detail = error.isObject() ? ModelHttp.text(error.get("message")) : ModelHttp.text(error);
        String errType = error.isObject() ? ModelHttp.text(error.get("type")) : "";
        String errCode = error.isObject() ? ModelHttp.text(error.get("code")) : "";
        boolean explicitRetryable = error.isObject() && error.path("retryable").asBoolean(false);
        String fullText = detail.isBlank() ? (raw == null ? "" : raw) : detail;
        String summary = detail.isBlank() ? ModelHttp.snippet(raw) : ModelHttp.snippet(detail);
        String probe = (errType + " " + errCode + " " + fullText).toLowerCase(Locale.ROOT);

        if (ModelFailureSignals.contextOverflow(400, probe)) {
            return new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "流式模型返回错误帧：" + summary);
        }
        if (ModelFailureSignals.invalidImage(400, probe)) {
            return new ModelClientException(ModelFailureKind.INVALID_IMAGE, "流式模型返回错误帧：" + summary);
        }
        if (ModelFailureSignals.billingOrQuota(probe)) {
            return new ModelClientException(ModelFailureKind.PERMANENT, "流式模型返回错误帧：" + summary);
        }
        if (ModelFailureSignals.transientStreamError(errCode, errType, fullText, explicitRetryable)) {
            int status = probe.contains("rate_limit") || probe.contains("too many requests") ? 429 : 503;
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, status, -1L, "流式模型返回错误帧：" + summary);
        }
        return new ModelClientException(ModelFailureKind.PERMANENT, "流式模型返回错误帧：" + summary);
    }

    /**
     * 兼容端点可能发送结构化内容数组，只拼接正文文本块，推理块走独立通道
     */
    static String answerText(JsonNode content) {
        if (content == null || !content.isArray()) {
            return ModelHttp.text(content);
        }
        StringBuilder answer = new StringBuilder();
        for (JsonNode block : content) {
            String type = ModelHttp.text(block.get("type"));
            if ("text".equals(type) || "output_text".equals(type)) {
                answer.append(ModelHttp.text(block.get("text")));
            }
        }
        return answer.toString();
    }

    /**
     * 从兼容端点的 reasoning_content、thinking 内容块或 reasoning 字段中提取推理文本
     */
    static String reasoningText(JsonNode delta) {
        if (delta == null) {
            return "";
        }
        String direct = ModelHttp.text(delta.get("reasoning_content"));
        if (!direct.isEmpty()) {
            return direct;
        }
        String contentThoughts = contentThinkingText(delta.path("content"));
        if (!contentThoughts.isEmpty()) return contentThoughts;
        JsonNode reasoning = delta.get("reasoning");
        if (reasoning == null || reasoning.isNull()) {
            return "";
        }
        if (reasoning.isTextual()) {
            return reasoning.asString();
        }
        String nested = ModelHttp.text(reasoning.get("content"));
        return nested.isEmpty() ? ModelHttp.text(reasoning.get("text")) : nested;
    }

    private static String contentThinkingText(JsonNode content) {
        if (!content.isArray()) return "";
        StringBuilder thoughts = new StringBuilder();
        for (JsonNode part : content) {
            if (!"thinking".equals(ModelHttp.text(part.get("type")))) continue;
            thoughts.append(answerText(part.get("thinking")));
        }
        return thoughts.toString();
    }
}
