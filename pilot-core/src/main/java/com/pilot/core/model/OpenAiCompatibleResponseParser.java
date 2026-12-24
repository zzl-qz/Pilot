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

    // 解析非流式 Chat Completions 整包 JSON：抽取正文/思考、校验 finish_reason 并汇总工具调用与用量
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

    // 请求分段返回却一次拿到了整个回答，也要调用原先的回调，否则页面上看不到结果
    static ModelResponse handleNonSseJsonResponse(ObjectMapper objectMapper, ModelAdapter adapter, String source,
            String raw, List<Message> messages, Consumer<String> textDelta, Consumer<String> reasoningDelta) {
        // 1. 解析非 SSE 原文：HTML 代理页按瞬态故障处理，其余损坏 JSON 按不完整响应处理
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

        // 2. 拦截服务端错误体或空 choices，再走标准整包解析并把正文/思考一次性吐给流回调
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

    // 绑定思考内容与来源指纹；严格回放厂商（如 DeepSeek）即使空思考也必须记下归属，防下轮缺字段
    static String bindReasoning(ModelAdapter adapter, String source, String reasoning) {
        if ((reasoning == null || reasoning.isBlank()) && adapter.requiresStrictReasoningReplay()) {
            return ReasoningEnvelope.bindAttribution("", source);
        }
        return ReasoningEnvelope.bind(reasoning, source);
    }

    // 解析 choices[0].message.tool_calls 数组，校验工具名与 JSON 参数并去重
    static List<ToolCall> toolCalls(ObjectMapper objectMapper, JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }

        // 逐条抽取 id、function.name 与 arguments，最后统一走 uniqueCalls 去重并补缺省 ID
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

        // 同 ID 同参数去重；同 ID 不同参数直接判畸形拒绝；缺失 ID 时自动生成不重名的本地 call_N_name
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

    // 优先采用服务端上报的 usage，未上报时回落本地 Token 粗估
    static ModelUsage usage(ObjectMapper objectMapper, JsonNode node, List<Message> messages, String content,
            List<ToolCall> calls) {
        ModelUsage reported = reportedUsage(node);
        return reported == null ? estimatedUsage(objectMapper, messages, content, calls) : reported;
    }

    static ModelUsage reportedUsage(JsonNode node) {
        return ModelUsageParser.parse(node);
    }

    // 本地粗估非精确用量（计入输入消息、输出正文与工具调用入参）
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

    // 将流式或响应体内的 error 对象分类为上下文溢出、坏图、欠费永久错或可重试瞬态错
    static ModelClientException streamError(JsonNode error, String raw) {
        String detail = error.isObject() ? ModelHttp.text(error.get("message")) : ModelHttp.text(error);
        String errType = error.isObject() ? ModelHttp.text(error.get("type")) : "";
        String errCode = error.isObject() ? ModelHttp.text(error.get("code")) : "";
        boolean explicitRetryable = error.isObject() && error.path("retryable").asBoolean(false);
        String fullText = detail.isBlank() ? (raw == null ? "" : raw) : detail;
        String summary = detail.isBlank() ? ModelHttp.snippet(raw) : ModelHttp.snippet(detail);
        String probe = (errType + " " + errCode + " " + fullText).toLowerCase(Locale.ROOT);

        // 先拦上下文超限、图片异常和欠费（这些绝不该重试），再判是否属于瞬态限流/节点抖动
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

        // 依次兼容 DeepSeek/OpenAI 的 reasoning_content、content 数组里的 thinking 块与 OpenRouter 的 reasoning 字段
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

    // 提取结构化 content 数组中 type=thinking 的思考文本块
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
