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
 * 不管回答是一次返回还是分段发来，最后都按 Responses 给出的顺序整理正文、引用和工具调用。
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

    // 先确认服务按约定返回了 Responses 格式，再读回答。不能把接口不匹配报成模型一句话都没说
    static ModelResponse parseJsonResponse(ObjectMapper mapper, String source, boolean deepSeek, JsonNode root,
            String rawBody) {
        // 有些代理接了 Responses 请求却回了聊天接口的 choices，告诉上层可以改用聊天接口
        Checks.isTrue(root.path("output").isArray() || !root.path("choices").isArray(),
                () -> new NativeToolRejectedException("端点忽略了 Responses 协议，已返回聊天协议响应", true));
        Checks.isTrue(!"failed".equals(root.path("status").asString()) && !root.hasNonNull("error"),
                () -> classifyResponsesFailure(root.get("error"), rawBody));
        Checks.isTrue(root.path("output").isArray(),
                () -> new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应缺少 output：" + ModelHttp.snippet(rawBody)));

        // 先去掉重复项，剩下的按服务返回的顺序处理，尤其不能多执行一次相同的工具调用
        OpenAiResponsesOutputAssembler output =
                new OpenAiResponsesOutputAssembler(mapper, source, deepSeek, finishReasonOf(root));
        for (JsonNode item : distinctOutput(root.path("output"))) {
            output.accept(item);
        }
        return output.result(root);
    }

    // 同一个 id 的内容完全相同就只收一次，内容不同则无法判断该用哪一份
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

    // 回答没写完时，还要看服务说它为什么停下来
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

    // 根据服务给出的原因决定下一步，有些错误换个参数就行，有些需要用户处理
    static ModelClientException classifyResponsesFailure(JsonNode errorNode, String fallbackRaw) {
        // 不同服务把原因放在不同字段里，合起来看才知道是不是拒绝了内置工具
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

        // 欠费、对话太长、图片损坏这些问题，原样重发也解决不了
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

    // DeepSeek 把思考文字放在 reasoning_text 里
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

    // 页面展示的是摘要，下一轮发回给模型时还可能需要原来的加密内容
    static Map<String, Object> extractReasoningItem(JsonNode item) {
        // 两样都没拿到就没有东西值得保留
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

        // 只留下一轮请求能接收的字段，不能把这轮的状态信息也照搬过去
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

    // 每读到一项就记下它的位置，下一轮才能还原文字、思考和工具调用穿插的顺序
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
                // 不认识的输出不能直接拼到下一轮请求里
            }
        }
    }

    // 同一次工具调用只记一个位置，既保留调用编号，也记住它在回复里的原始编号
    void call(ToolCall call, String itemId) {
        int count = calls.size();
        ModelHttp.addNativeToolCall(calls, call);
        if (calls.size() != count) {
            items.add(Map.of("type", "function_call", "call_id", call.callId(), "id", itemId));
            preserve |= !itemId.isBlank();
        }
    }

    // 有的代理只零散发来摘要，最后没再给完整内容。确认确实缺了才补，避免显示两遍
    void prependFallbackSummaryIfMissing(String summaryText) {
        if (summaryText.isEmpty() || hasReasoningSummary()) {
            return;
        }
        // 只有摘要时就只存摘要，不补造服务没给的密文
        items.addFirst(deepSeek
                ? Map.of("type", "deepseek_reasoning", "content",
                        List.of(Map.of("type", "reasoning_text", "text", summaryText)))
                : Map.of("type", "reasoning", "summary",
                        List.of(Map.of("type", "summary_text", "text", summaryText))));
        preserve = true;
    }

    // 结束消息可能省略前面已经发过的文字，只把缺失的部分从已收到的片段里补回来
    void fillFallbackTextAndRefusal(CharSequence fallbackText, CharSequence fallbackRefusal) {
        if (text.isEmpty()) {
            text.append(fallbackText);
        }
        if (refusal.isEmpty()) {
            refusal.append(fallbackRefusal);
        }
    }

    // 把能展示的内容交给用户，另外保留下一轮模型需要的原始顺序
    ModelResponse result(JsonNode root) {
        // 模型可能只说了拒绝回答的原因，先找这段话，再判断是否真的没有输出
        prependInlineReasoningIfMissing();

        ModelResponse.FinishReason finish = applyRefusalFallback();
        if (finish == ModelResponse.FinishReason.STOP && calls.isEmpty() && text.toString().isBlank()) {
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "完成响应缺少有效正文或工具调用，未提交本次输出");
        }

        // 列完参考链接再保存这轮内容。调用工具也算模型正常返回，但主循环还要接着执行工具
        NativeModelCitations.append(text, citations, UnaryOperator.identity());
        String content = text.toString();
        String envelope = preserve && reason == ModelResponse.FinishReason.STOP
                ? ReasoningEnvelope.encodeOpenAiOutput(mapper, items, content, calls, source) : "";
        if (reason == ModelResponse.FinishReason.STOP && !calls.isEmpty()) {
            finish = ModelResponse.FinishReason.TOOL_CALLS;
        }
        return new ModelResponse(content, calls, ModelUsageParser.parse(root.get("usage")), finish, envelope);
    }

    // 回答被截断时，工具参数可能只写了一半，不能拿去执行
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

    // 有的模型把思考夹在正文里。单独的摘要已经有了，就不用把拆出来的那份再加一遍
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

    // 没有正文但有拒答理由时，把理由展示给用户，别让页面只剩一片空白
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

    // 只记这一段有多长以及是进度说明还是最终回答，下一轮可以从原文中切出来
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

    // 正文和拒绝回答的原因分开存，最后再决定显示哪一份
    private void acceptMessagePart(JsonNode part) {
        String partType = ModelHttp.text(part.get("type"));
        if ("output_text".equals(partType)) {
            appendOutputText(ModelHttp.text(part.get("text")));
            collectCitations(part.path("annotations"), citations);
            return;
        }
        if ("refusal".equals(partType)) refusal.append(ModelHttp.text(part.get("refusal")));
    }

    // 遇到正文里的 <think> 标记时，把里面的思考单独记下来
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

    // 只有工具明确完成并给出了参数，才交给后面执行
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
