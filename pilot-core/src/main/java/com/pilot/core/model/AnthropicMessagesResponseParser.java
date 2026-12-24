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

    // 有些代理一次回了整份 JSON，也得各通知一次思考和正文回调，否则前端看不到回答
    static ModelResponse emitBufferedJson(ObjectMapper mapper, ModelAdapter adapter, String source, String raw,
            Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        JsonNode root = ModelHttp.parseJson(mapper, raw);
        ModelResponse parsed = parseJsonResponse(mapper, adapter, source, root);
        String displayReasoning = ReasoningEnvelope.displayText(parsed.reasoningContent());
        String reasoning = displayReasoning.isEmpty() ? extractRawThinking(root) : displayReasoning;
        if (!reasoning.isEmpty()) ModelHttp.emit(reasoningDelta, reasoning);
        ModelHttp.emit(textDelta, parsed.content());
        return parsed;
    }

    // 未带签名被过滤掉时，从原始 content 数组捞出裸 thinking 文本仅作前端展示
    private static String extractRawThinking(JsonNode root) {
        StringBuilder rawThinking = new StringBuilder();
        for (JsonNode block : root.path("content")) {
            if (!"thinking".equals(ModelHttp.text(block.get("type")))) continue;
            rawThinking.append(ModelHttp.text(block.get("thinking")));
        }
        return rawThinking.toString();
    }

    // 解析整包 Anthropic JSON 响应：逐块拆出思考/正文/工具调用/服务端引用，并打包回放信封
    static ModelResponse parseJsonResponse(ObjectMapper mapper, ModelAdapter adapter, String source, JsonNode root) {
        if (root.hasNonNull("error")) {
            throw classifyAnthropicError(root);
        }
        Checks.isTrue(root.path("content").isArray(), () -> new ModelClientException(ModelFailureKind.INCOMPLETE,
                "模型响应缺少 content：" + ModelHttp.snippet(root.toString())));

        // 1. 解析停止原因并逐块收集思考块、正文、工具调用与网页引用
        ModelResponse.FinishReason reason = finishReason(ModelHttp.text(root.get("stop_reason")));
        StringBuilder text = new StringBuilder();
        List<Map<String, Object>> thinkingBlocks = new ArrayList<>();
        List<ToolCall> calls = new ArrayList<>();
        LinkedHashMap<String, String> citations = new LinkedHashMap<>();

        for (JsonNode block : root.path("content")) {
            processContentBlock(mapper, adapter, reason, block, text, thinkingBlocks, calls, citations);
        }

        // 2. 把服务端网页引用追加到正文末尾，并把块序列封进 ReasoningEnvelope 供后续轮次原样回放
        NativeModelCitations.append(text, citations, url -> url.replace("(", "%28").replace(")", "%29"));
        String reasoning = ReasoningEnvelope.encodeAnthropicOutput(mapper, thinkingBlocks, text.toString(), calls,
                source);
        return new ModelResponse(text.toString(), calls, ModelUsageParser.parse(root.get("usage")), reason, reasoning)
                .requireOutput();
    }

    // 按块类型分发解析：思考块保留签名用于回放，被长度截断的残缺 tool_use 不予采纳
    private static void processContentBlock(ObjectMapper mapper, ModelAdapter adapter,
            ModelResponse.FinishReason reason, JsonNode block, StringBuilder text,
            List<Map<String, Object>> thinkingBlocks, List<ToolCall> calls, Map<String, String> citations) {
        String type = ModelHttp.text(block.get("type"));

        // 1. 思考与加密思考块：原样保留供多轮回放校验
        if ("thinking".equals(type)) {
            appendThinkingBlock(adapter, block, thinkingBlocks);
            return;
        }
        if ("redacted_thinking".equals(type)) {
            appendRedactedThinkingBlock(block, thinkingBlocks);
            return;
        }

        // 2. 正文块：累积文本、保留块位序并摘出网页引用
        if ("text".equals(type)) {
            String blockText = ModelHttp.text(block.get("text"));
            text.append(blockText);
            thinkingBlocks.add(AnthropicMessagesRequestEncoder.textBlock(blockText));
            collectCitations(block.get("citations"), citations);
            return;
        }

        // 3. 工具调用块仅在正常结束或明确 tool_use 停止时采纳；长度截断时参数可能残缺直接忽略
        if ("tool_use".equals(type)
                && (reason == ModelResponse.FinishReason.STOP || reason == ModelResponse.FinishReason.TOOL_CALLS)) {
            appendToolUseBlock(mapper, block, thinkingBlocks, calls);
            return;
        }
        if (type.startsWith("web_search") || type.startsWith("web_fetch")) {
            handleServerToolBlock(block, text, citations);
        }
    }

    // 收集可回放的 thinking 块；原生 Anthropic 要求必须有 signature，无签名直接跳过防下轮 400
    private static void appendThinkingBlock(ModelAdapter adapter, JsonNode block,
            List<Map<String, Object>> thinkingBlocks) {
        String sig = ModelHttp.text(block.get("signature"));
        if (sig.isBlank() && !adapter.providerThinking()) return;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "thinking");
        item.put("thinking", ModelHttp.text(block.get("thinking")));
        if (!sig.isBlank()) item.put("signature", sig);
        thinkingBlocks.add(item);
    }

    // 收集加密思考密文块，后续轮次必须原样带回
    private static void appendRedactedThinkingBlock(JsonNode block, List<Map<String, Object>> thinkingBlocks) {
        String data = ModelHttp.text(block.get("data"));
        if (data.isBlank()) return;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "redacted_thinking");
        item.put("data", data);
        thinkingBlocks.add(item);
    }

    // 解析单个 tool_use 块并在思考回放序列里留占位标记，保证原顺序不乱
    private static void appendToolUseBlock(ObjectMapper mapper, JsonNode block,
            List<Map<String, Object>> thinkingBlocks, List<ToolCall> calls) {
        String id = ModelHttp.text(block.get("id"));
        String name = ModelHttp.text(block.get("name"));
        Checks.isTrue(!id.isBlank() && !name.isBlank(),
                () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "模型返回的 tool_use 缺少 id 或 name"));
        thinkingBlocks.add(Map.of("type", "tool_use", "id", id));
        ModelHttp.addNativeToolCall(calls,
                new ToolCall(id, name, ModelHttp.parseToolArgs(mapper, block.get("input"), name)));
    }

    // 把 Anthropic 错误体映射为统一异常分类（区分限流/过载可重试、上下文溢出、非法图片与原生工具被拒）
    static ModelClientException classifyAnthropicError(JsonNode root) {
        JsonNode error = root.path("error");
        String errType = ModelHttp.text(error.get("type"));
        String message = ModelHttp.text(error.get("message"));
        String rawDetail = errType.isBlank() ? root.toString() : errType + ": " + message;
        String detail = ModelHttp.snippet(rawDetail);

        // 1. 优先识别原生工具/协议被代理拒绝，方便上层自动降级关闭原生能力重试
        Checks.isTrue(!NativeToolRejectedException.rejected(400, rawDetail),
                () -> new NativeToolRejectedException("服务端拒绝原生工具或协议"));

        // 2. 限流、过载、服务端临时错误与明确标 retryable 的流错误一律归 TRANSIENT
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

        // 3. 其余错误按上下文超限、坏图或永久错误细分类
        ModelFailureKind kind = "invalid_request_error".equals(errType)
                ? ModelFailureSignals.statusKind(400, rawDetail)
                : (ModelFailureSignals.contextOverflow(400, rawDetail) ? ModelFailureKind.CONTEXT_OVERFLOW
                : (ModelFailureSignals.invalidImage(400, rawDetail) ? ModelFailureKind.INVALID_IMAGE
                : ModelFailureKind.PERMANENT));
        return new ModelClientException(kind, "模型流返回错误：" + detail);
    }

    // 映射 Anthropic stop_reason 到统一 FinishReason；缺失或未知停止原因视为截断不提交输出
    static ModelResponse.FinishReason finishReason(String stopReason) {
        return switch (stopReason == null ? "" : stopReason) {
            case "max_tokens", "model_context_window_exceeded", "pause_turn" -> ModelResponse.FinishReason.LENGTH;
            case "tool_use" -> ModelResponse.FinishReason.TOOL_CALLS;
            case "end_turn", "stop_sequence" -> ModelResponse.FinishReason.STOP;
            case "refusal" -> ModelResponse.FinishReason.CONTENT_FILTER;
            default -> throw new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应缺少有效 stop_reason，未提交本次输出或执行工具");
        };
    }

    // 处理服务端托管网页搜索/抓取结果块：报错则附提示（或触发原生工具降级），并提取引用链接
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

    // 递归扫描 JSON 树中的 url/title 引用对，兼容不同服务端工具版本的嵌套返回结构
    static void collectCitations(JsonNode value, Map<String, String> citations) {
        if (value == null || value.isNull()) {
            return;
        }

        // 数组逐项递归，对象先采当前层的 url/title 再深搜全部子字段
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
