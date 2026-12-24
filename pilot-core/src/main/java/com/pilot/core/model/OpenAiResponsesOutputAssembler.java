package com.pilot.core.model;

import com.pilot.core.message.ToolCall;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * OpenAI Responses API 输出装配器与错误分类器：整包 JSON、伪流与 SSE 统一复用同一条输出装配路径
 */
class OpenAiResponsesOutputAssembler {

    private final ObjectMapper mapper;
    private final String source;
    private final boolean deepSeek;
    private final ModelResponse.FinishReason reason;

    private final StringBuilder text = new StringBuilder();
    private final StringBuilder inlineReasoning = new StringBuilder();
    private final StringBuilder refusal = new StringBuilder();
    private final List<ToolCall> calls = new ArrayList<>();
    private final LinkedHashMap<String, String> citations = new LinkedHashMap<>();
    private final List<Map<String, Object>> items = new ArrayList<>();
    private boolean preserve;

    OpenAiResponsesOutputAssembler(ObjectMapper mapper, String source, boolean deepSeek,
            ModelResponse.FinishReason reason) {
        this.mapper = mapper;
        this.source = source;
        this.deepSeek = deepSeek;
        this.reason = reason;
    }

    static ModelResponse parseJsonResponse(ObjectMapper mapper, String source, boolean deepSeek, JsonNode root,
            String rawBody) {
        Checks.isTrue(root.path("output").isArray() || !root.path("choices").isArray(),
                () -> new NativeToolRejectedException("端点忽略了 Responses 协议，已返回聊天协议响应", true));
        Checks.isTrue(!"failed".equals(root.path("status").asString()) && !root.hasNonNull("error"),
                () -> classifyResponsesFailure(root.get("error"), rawBody));
        Checks.isTrue(root.path("output").isArray(),
                () -> new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应缺少 output：" + ModelHttp.snippet(rawBody)));

        OpenAiResponsesOutputAssembler output =
                new OpenAiResponsesOutputAssembler(mapper, source, deepSeek, finishReasonOf(root));
        for (JsonNode item : distinctOutput(root.path("output"))) {
            output.accept(item);
        }
        return output.result(root);
    }

    static List<JsonNode> distinctOutput(JsonNode output) {
        List<JsonNode> items = new ArrayList<>();
        Map<String, JsonNode> ids = new HashMap<>();
        for (JsonNode item : output) {
            String id = ModelHttp.text(item.get("id"));
            JsonNode previous = id.isBlank() ? null : ids.putIfAbsent(id, item);
            if (previous == null) {
                items.add(item);
            } else if (!previous.equals(item)) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "同一输出项标识的内容冲突，未执行工具");
            }
        }
        return items;
    }

    static ModelResponse.FinishReason finishReasonOf(JsonNode root) {
        return switch (ModelHttp.text(root.get("status"))) {
            case "completed" -> ModelResponse.FinishReason.STOP;
            case "incomplete" -> switch (ModelHttp.text(root.path("incomplete_details").get("reason"))) {
                case "max_output_tokens" -> ModelResponse.FinishReason.LENGTH;
                case "content_filter" -> ModelResponse.FinishReason.CONTENT_FILTER;
                default -> ModelResponse.FinishReason.ERROR;
            };
            case "failed", "cancelled" -> ModelResponse.FinishReason.ERROR;
            default -> throw new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应尚未完成或缺少有效 status，未提交本次输出或执行工具");
        };
    }

    static ModelClientException classifyResponsesFailure(JsonNode errorNode, String fallbackRaw) {
        String code = errorNode == null ? "" : ModelHttp.text(errorNode.get("code"));
        String type = errorNode == null ? "" : ModelHttp.text(errorNode.get("type"));
        String message = errorNode == null ? "" : ModelHttp.text(errorNode.get("message"));
        boolean explicitRetryable = errorNode != null && errorNode.isObject()
                && errorNode.path("retryable").asBoolean(false);
        String rawDetail = (code + " " + type + " " + message).strip();
        if (rawDetail.isBlank()) {
            rawDetail = fallbackRaw == null ? "" : fallbackRaw;
        }
        String finalDetail = rawDetail;
        Checks.isTrue(!NativeToolRejectedException.rejected(400, finalDetail),
                () -> new NativeToolRejectedException("服务端执行时拒绝原生工具"));

        String lower = finalDetail.toLowerCase(Locale.ROOT);
        if (ModelFailureSignals.billingOrQuota(finalDetail)) {
            return new ModelClientException(ModelFailureKind.PERMANENT,
                    "服务端未完成模型请求（" + ModelHttp.snippet(finalDetail) + "）");
        }
        if ("context_length_exceeded".equals(code) || ModelFailureSignals.contextOverflow(400, finalDetail)) {
            return new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW,
                    "模型上下文超限：" + ModelHttp.snippet(finalDetail));
        }
        if (ModelFailureSignals.invalidImage(400, finalDetail)) {
            return new ModelClientException(ModelFailureKind.INVALID_IMAGE,
                    "模型请求包含损坏或无法解码的图片：" + ModelHttp.snippet(finalDetail));
        }
        if (ModelFailureSignals.transientStreamError(code, type, finalDetail, explicitRetryable)) {
            int status = "rate_limit_exceeded".equals(code) || lower.contains("rate_limit") ? 429 : 503;
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, status, -1L,
                    "服务端暂时无法完成模型请求（" + ModelHttp.snippet(finalDetail) + "）");
        }
        return new ModelClientException(ModelFailureKind.PERMANENT, "服务端未完成模型请求：" + ModelHttp.snippet(finalDetail));
    }

    static Map<String, Object> deepSeekReasoning(JsonNode item) {
        List<Map<String, Object>> parts = new ArrayList<>();
        JsonNode content = item.path("content");
        if (content.isString() && !content.asString().isBlank()) {
            parts.add(Map.of("type", "reasoning_text", "text", content.asString()));
        }
        for (JsonNode part : content) {
            if (part.path("text").isString() && "reasoning_text".equals(ModelHttp.text(part.get("type")))) {
                parts.add(Map.of("type", "reasoning_text", "text", part.path("text").asString()));
            }
        }
        return parts.isEmpty() ? null : Map.of("type", "deepseek_reasoning", "content", parts);
    }

    static Map<String, Object> extractReasoningItem(JsonNode item) {
        String encrypted = item.path("encrypted_content").isString() ? item.path("encrypted_content").asString() : "";
        List<Map<String, Object>> parts = new ArrayList<>();
        for (JsonNode part : item.path("summary")) {
            if (part.path("text").isString()
                    && (!part.has("type") || "summary_text".equals(ModelHttp.text(part.get("type"))))) {
                parts.add(Map.of("type", "summary_text", "text", part.path("text").asString()));
            }
        }
        if (encrypted.isBlank() && parts.isEmpty()) {
            return null;
        }
        Map<String, Object> preserved = new LinkedHashMap<>();
        preserved.put("type", "reasoning");
        if (item.path("id").isString() && !item.path("id").asString().isBlank()) {
            preserved.put("id", item.path("id").asString());
        }
        preserved.put("summary", parts);
        if (!encrypted.isBlank()) {
            preserved.put("encrypted_content", encrypted);
        }
        return preserved;
    }

    ModelResponse.FinishReason finishReason() {
        return reason;
    }

    void addCitations(Map<String, String> extra) {
        citations.putAll(extra);
    }

    void accept(JsonNode item) {
        switch (ModelHttp.text(item.get("type"))) {
            case "message" -> message(item);
            case "reasoning" -> {
                Map<String, Object> reasoning = deepSeek ? deepSeekReasoning(item) : extractReasoningItem(item);
                if (reasoning != null) {
                    items.add(reasoning);
                    preserve = true;
                }
            }
            case "function_call" -> acceptFunctionCall(item);
            case "web_search_call" -> {
                if (item.path("id").isString() && item.path("action").isObject()
                        && "completed".equals(ModelHttp.text(item.get("status")))) {
                    items.add(Map.of("type", "web_search_call", "id", item.path("id").asString(), "action",
                            ModelHttp.toObjectMap(mapper, item.path("action")), "status", "completed"));
                    preserve = true;
                }
            }
            default -> {
                // 未声明的输出类型不能作为下一轮输入透传
            }
        }
    }

    void call(ToolCall call, String itemId) {
        int count = calls.size();
        ModelHttp.addNativeToolCall(calls, call);
        if (calls.size() != count) {
            items.add(Map.of("type", "function_call", "call_id", call.callId(), "id", itemId));
            preserve |= !itemId.isBlank();
        }
    }

    void prependFallbackSummaryIfMissing(String summaryText) {
        if (summaryText.isEmpty() || hasReasoningSummary()) {
            return;
        }
        // 纯增量网关仅提供可见推理摘要，不能为其虚构密文
        items.addFirst(deepSeek
                ? Map.of("type", "deepseek_reasoning", "content",
                        List.of(Map.of("type", "reasoning_text", "text", summaryText)))
                : Map.of("type", "reasoning", "summary",
                        List.of(Map.of("type", "summary_text", "text", summaryText))));
        preserve = true;
    }

    void fillFallbackTextAndRefusal(CharSequence fallbackText, CharSequence fallbackRefusal) {
        if (text.isEmpty()) {
            text.append(fallbackText);
        }
        if (refusal.isEmpty()) {
            refusal.append(fallbackRefusal);
        }
    }

    ModelResponse result(JsonNode root) {
        prependInlineReasoningIfMissing();

        ModelResponse.FinishReason finish = applyRefusalFallback();
        if (finish == ModelResponse.FinishReason.STOP && calls.isEmpty() && text.toString().isBlank()) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "完成响应缺少有效正文或工具调用，未提交本次输出");
        }

        NativeModelCitations.append(text, citations, UnaryOperator.identity());
        String content = text.toString();
        String envelope = preserve && reason == ModelResponse.FinishReason.STOP
                ? ReasoningEnvelope.encodeOpenAiOutput(mapper, items, content, calls, source) : "";
        if (reason == ModelResponse.FinishReason.STOP && !calls.isEmpty()) {
            finish = ModelResponse.FinishReason.TOOL_CALLS;
        }
        return new ModelResponse(content, calls, ModelUsageParser.parse(root.get("usage")), finish, envelope);
    }

    private void acceptFunctionCall(JsonNode item) {
        if (reason != ModelResponse.FinishReason.STOP) return;
        requireCompletedCall(item);
        String id = ModelHttp.text(item.get("call_id"));
        String name = ModelHttp.text(item.get("name"));
        Checks.isTrue(!id.isBlank() && !name.isBlank(),
                () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                        "模型返回的 function_call 缺少 call_id 或 name"));
        call(new ToolCall(id, name, ModelHttp.parseToolArgs(mapper, item.get("arguments"), name)),
                ModelHttp.text(item.get("id")));
    }

    private void prependInlineReasoningIfMissing() {
        if (inlineReasoning.isEmpty() || hasReasoningSummary()) return;
        String normalized = InlineThoughtSplitter.normalizeReasoningMarkdown(inlineReasoning.toString());
        items.addFirst(deepSeek
                ? Map.of("type", "deepseek_reasoning", "content",
                        List.of(Map.of("type", "reasoning_text", "text", normalized)))
                : Map.of("type", "reasoning", "summary",
                        List.of(Map.of("type", "summary_text", "text", normalized))));
        preserve = true;
    }

    private ModelResponse.FinishReason applyRefusalFallback() {
        if (!text.isEmpty() || refusal.isEmpty()) return reason;
        text.append(refusal);
        return calls.isEmpty() && reason == ModelResponse.FinishReason.STOP
                ? ModelResponse.FinishReason.CONTENT_FILTER : reason;
    }

    private boolean hasReasoningSummary() {
        return items.stream().anyMatch(item -> "deepseek_reasoning".equals(item.get("type"))
                || (item.get("summary") instanceof List<?> parts && !parts.isEmpty()));
    }

    private void message(JsonNode item) {
        int start = text.length();
        for (JsonNode part : item.path("content")) {
            acceptMessagePart(part);
        }
        if (text.length() <= start) return;
        String phase = ModelHttp.text(item.get("phase"));
        boolean known = "commentary".equals(phase) || "final_answer".equals(phase);
        preserve |= known || !items.isEmpty();
        items.add(Map.of("type", "message", "size", text.length() - start, "phase", known ? phase : ""));
    }

    private void acceptMessagePart(JsonNode part) {
        String partType = ModelHttp.text(part.get("type"));
        if ("output_text".equals(partType)) {
            appendOutputText(ModelHttp.text(part.get("text")));
            collectCitations(part.path("annotations"), citations);
            return;
        }
        if ("refusal".equals(partType)) refusal.append(ModelHttp.text(part.get("refusal")));
    }

    private void appendOutputText(String raw) {
        if (!InlineThoughtSplitter.containsOpeningTag(raw)) {
            text.append(raw);
            return;
        }
        InlineThoughtSplitter split = new InlineThoughtSplitter();
        split.accept(raw, text::append, inlineReasoning::append);
        split.finish(text::append, inlineReasoning::append);
    }

    private static void collectCitations(JsonNode annotations, Map<String, String> citations) {
        if (annotations == null || !annotations.isArray()) {
            return;
        }
        for (JsonNode annotation : annotations) {
            if (!"url_citation".equals(ModelHttp.text(annotation.get("type")))) {
                continue;
            }
            NativeModelCitations.add(ModelHttp.text(annotation.get("url")), ModelHttp.text(annotation.get("title")),
                    citations);
        }
    }

    private static void requireCompletedCall(JsonNode item) {
        String status = ModelHttp.text(item.get("status"));
        if (!status.isBlank() && !"completed".equals(status)) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "工具项尚未完成，未执行本次调用");
        }
        if (!item.hasNonNull("arguments")) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "工具项缺少参数，未执行本次调用");
        }
    }
}
