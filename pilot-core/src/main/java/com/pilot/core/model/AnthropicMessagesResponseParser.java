package com.pilot.core.model;

import com.pilot.core.message.ToolCall;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Anthropic Messages 整包响应解析、服务端工具引用收集与错误分类工具
 */
final class AnthropicMessagesResponseParser {

    private AnthropicMessagesResponseParser() {
    }

    static ModelResponse emitBufferedJson(ObjectMapper mapper, ModelAdapter adapter, String source, String raw,
            Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        JsonNode root = ModelHttp.parseJson(mapper, raw);
        ModelResponse parsed = parseJsonResponse(mapper, adapter, source, root);
        String displayReasoning = ReasoningEnvelope.displayText(parsed.reasoningContent());
        if (!displayReasoning.isEmpty()) {
            ModelHttp.emit(reasoningDelta, displayReasoning);
        } else {
            StringBuilder rawThinking = new StringBuilder();
            for (JsonNode block : root.path("content")) {
                if ("thinking".equals(ModelHttp.text(block.get("type")))) {
                    rawThinking.append(ModelHttp.text(block.get("thinking")));
                }
            }
            if (!rawThinking.isEmpty()) {
                ModelHttp.emit(reasoningDelta, rawThinking.toString());
            }
        }
        ModelHttp.emit(textDelta, parsed.content());
        return parsed;
    }

    static ModelResponse parseJsonResponse(ObjectMapper mapper, ModelAdapter adapter, String source, JsonNode root) {
        if (root.hasNonNull("error")) {
            throw classifyAnthropicError(root);
        }
        Checks.isTrue(root.path("content").isArray(), () -> new ModelClientException(ModelFailureKind.INCOMPLETE,
                "模型响应缺少 content：" + ModelHttp.snippet(root.toString())));

        ModelResponse.FinishReason reason = finishReason(ModelHttp.text(root.get("stop_reason")));
        StringBuilder text = new StringBuilder();
        List<Map<String, Object>> thinkingBlocks = new ArrayList<>();
        List<ToolCall> calls = new ArrayList<>();
        LinkedHashMap<String, String> citations = new LinkedHashMap<>();

        for (JsonNode block : root.path("content")) {
            String type = ModelHttp.text(block.get("type"));
            if ("thinking".equals(type)) {
                String sig = ModelHttp.text(block.get("signature"));
                if (!sig.isBlank() || adapter.providerThinking()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("type", "thinking");
                    item.put("thinking", ModelHttp.text(block.get("thinking")));
                    if (!sig.isBlank()) {
                        item.put("signature", sig);
                    }
                    thinkingBlocks.add(item);
                }
            } else if ("redacted_thinking".equals(type)) {
                String data = ModelHttp.text(block.get("data"));
                if (!data.isBlank()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("type", "redacted_thinking");
                    item.put("data", data);
                    thinkingBlocks.add(item);
                }
            } else if ("text".equals(type)) {
                String blockText = ModelHttp.text(block.get("text"));
                text.append(blockText);
                thinkingBlocks.add(AnthropicMessagesRequestEncoder.textBlock(blockText));
                collectCitations(block.get("citations"), citations);
            } else if ("tool_use".equals(type)
                    && (reason == ModelResponse.FinishReason.STOP || reason == ModelResponse.FinishReason.TOOL_CALLS)) {
                String id = ModelHttp.text(block.get("id"));
                String name = ModelHttp.text(block.get("name"));
                Checks.isTrue(!id.isBlank() && !name.isBlank(),
                        () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                                "模型返回的 tool_use 缺少 id 或 name"));
                thinkingBlocks.add(Map.of("type", "tool_use", "id", id));
                ModelHttp.addNativeToolCall(calls,
                        new ToolCall(id, name, ModelHttp.parseToolArgs(mapper, block.get("input"), name)));
            } else if (type.startsWith("web_search") || type.startsWith("web_fetch")) {
                handleServerToolBlock(block, text, citations);
            }
        }

        NativeModelCitations.append(text, citations, url -> url.replace("(", "%28").replace(")", "%29"));
        String reasoning = ReasoningEnvelope.encodeAnthropicOutput(mapper, thinkingBlocks, text.toString(), calls,
                source);
        return new ModelResponse(text.toString(), calls, ModelUsageParser.parse(root.get("usage")), reason, reasoning)
                .requireOutput();
    }

    static ModelClientException classifyAnthropicError(JsonNode root) {
        JsonNode error = root.path("error");
        String errType = ModelHttp.text(error.get("type"));
        String message = ModelHttp.text(error.get("message"));
        String rawDetail = errType.isBlank() ? root.toString() : errType + ": " + message;
        String detail = ModelHttp.snippet(rawDetail);
        Checks.isTrue(!NativeToolRejectedException.rejected(400, rawDetail),
                () -> new NativeToolRejectedException("服务端拒绝原生工具或协议"));

        if ("rate_limit_error".equals(errType)) {
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, -1L, "模型流返回限流错误：" + detail);
        }
        if ("overloaded_error".equals(errType) || "api_error".equals(errType)) {
            int status = "overloaded_error".equals(errType) ? 529 : 500;
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, status, -1L, "模型流返回临时错误：" + detail);
        }
        if ("request_too_large".equals(errType)) {
            return ModelClientException.httpError(ModelFailureSignals.statusKind(413, rawDetail), 413, -1L,
                    "模型流返回请求过大：" + detail);
        }
        boolean explicitRetryable = error.isObject() && error.path("retryable").asBoolean(false);
        if (ModelFailureSignals.transientStreamError(ModelHttp.text(error.get("code")), errType, rawDetail,
                explicitRetryable)) {
            return ModelClientException.httpError(ModelFailureKind.TRANSIENT, 503, -1L, "模型流返回临时错误：" + detail);
        }
        ModelFailureKind kind = "invalid_request_error".equals(errType)
                ? ModelFailureSignals.statusKind(400, rawDetail)
                : (ModelFailureSignals.contextOverflow(400, rawDetail) ? ModelFailureKind.CONTEXT_OVERFLOW
                : (ModelFailureSignals.invalidImage(400, rawDetail) ? ModelFailureKind.INVALID_IMAGE
                : ModelFailureKind.PERMANENT));
        return new ModelClientException(kind, "模型流返回错误：" + detail);
    }

    static ModelResponse.FinishReason finishReason(String stopReason) {
        return switch (stopReason == null ? "" : stopReason) {
            case "max_tokens", "model_context_window_exceeded", "pause_turn" -> ModelResponse.FinishReason.LENGTH;
            case "tool_use" -> ModelResponse.FinishReason.TOOL_CALLS;
            case "end_turn", "stop_sequence" -> ModelResponse.FinishReason.STOP;
            case "refusal" -> ModelResponse.FinishReason.CONTENT_FILTER;
            default -> throw new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应缺少有效 stop_reason，未提交本次输出或执行工具");
        };
    }

    static void handleServerToolBlock(JsonNode block, StringBuilder text, Map<String, String> citations) {
        JsonNode result = block.path("content");
        if (result.path("type").asString().endsWith("_error")) {
            String code = result.path("error_code").asString();
            Checks.isTrue(!NativeToolRejectedException.rejected(400, block.toString()),
                    () -> new NativeToolRejectedException("服务端执行时拒绝原生工具"));
            text.append("\n原生工具未成功完成：").append(code).append('\n');
        }
        collectCitations(block, citations);
    }

    static void collectCitations(JsonNode value, Map<String, String> citations) {
        if (value == null || value.isNull()) {
            return;
        }
        if (value.isArray()) {
            for (JsonNode item : value) {
                collectCitations(item, citations);
            }
            return;
        }
        if (!value.isObject()) {
            return;
        }
        NativeModelCitations.add(ModelHttp.text(value.get("url")), ModelHttp.text(value.get("title")), citations);
        value.properties().forEach(entry -> collectCitations(entry.getValue(), citations));
    }
}
