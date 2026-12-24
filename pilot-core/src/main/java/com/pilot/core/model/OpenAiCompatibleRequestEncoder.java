package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OpenAI 兼容 Chat Completions 请求体编码器：负责上下文裁剪、消息与工具序列化、思考回放及显式缓存标记
 */
final class OpenAiCompatibleRequestEncoder {

    private OpenAiCompatibleRequestEncoder() {
    }

    static Map<String, Object> encode(ObjectMapper objectMapper, String model, ModelProfile profile,
            ModelProfile activeProfile, ModelAdapter adapter, ModelParameterState parameters, ModelCapacity capacity,
            String source, List<Message> messages, List<ToolDefinition> definitions, boolean streaming,
            OpenAiCompatibleModelClient.ReasoningReplay replay, String outputParameter) {
        boolean preserve = adapter.preservesThinking(definitions != null && !definitions.isEmpty());
        // 严格推理回放模式下处理历史缺失推理的助手消息，避免服务端直接 400
        boolean strictMismatch = adapter.requiresStrictReasoningReplay()
                && hasAssistantWithoutReasoning(messages, source);
        boolean disableThinking = strictMismatch && hasMissingReasoningAfterLastUser(messages, source);
        if (strictMismatch && !disableThinking) {
            messages = withoutUnreplayableReasoning(messages, source);
        }

        // 执行上下文预算裁剪与协议轮次净化
        messages = RequestBudget.enforce(messages, definitions, capacity, source,
                preserve || replay == OpenAiCompatibleModelClient.ReasoningReplay.STORED);
        messages = ConversationProtocolSanitizer.sanitize(messages,
                ModelProfile.PROVIDER_OPENAI.equals(profile.provider())
                        ? ConversationProtocolSanitizer.ProviderKind.OPENAI_CHAT
                        : ConversationProtocolSanitizer.ProviderKind.GENERIC);

        List<Map<String, Object>> items = messageItems(objectMapper, adapter, source, messages,
                preserve ? OpenAiCompatibleModelClient.ReasoningReplay.STORED : replay);
        List<Map<String, Object>> tools = definitions == null ? new ArrayList<>()
                : new ArrayList<>(definitions.stream().map(OpenAiCompatibleRequestEncoder::toolPayload)
                .map(LinkedHashMap::new).toList());

        // 组装顶层请求体与流式/工具参数
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        Checks.isTrue(OpenAiCompatibleModelClient.OUTPUT_PARAMETERS.contains(outputParameter), "无效的输出上限参数名称");
        // 个别兼容网关把 max_tokens 当成写满目标而诱发复读，允许通过开关关闭
        if (OpenAiCompatibleModelClient.sendOutputLimit()) {
            body.put(outputParameter, capacity.outputTokens());
        }
        body.put("messages", items);

        applyStreamingOptions(body, streaming, activeProfile);
        applyToolsOptions(body, tools, streaming);

        // 写入提示词缓存键与厂商思考参数
        if (!ModelProfile.CACHE_NONE.equals(activeProfile.cacheMode()) && !parameters.disabled("prompt_cache_key")
                && !ModelRequestScope.current().cacheGroup().isBlank()
                && (activeProfile.cacheKey() || (ModelProfile.PROVIDER_GENERIC.equals(activeProfile.provider())
                && ModelProfile.supportsOpenAiCacheKey(model)))) {
            body.put("prompt_cache_key", ModelHttp.promptCacheKey(ModelRequestScope.current().cacheGroup()));
        }

        boolean disabled = ModelRequestScope.current().toolsDisabled();
        adapter.applyChat(body, streaming, disabled);
        disableThinkingInBody(body, items, disableThinking);

        applyCacheMarkers(parameters, profile, tools, items, messages);
        parameters.project(body, disabled, ModelProfile.CACHE_EXPLICIT.equals(profile.cacheMode()),
                adapter.chatToolsRequireOff() && body.containsKey("tools"));
        return body;
    }

    /**
     * 判断该助手消息是否携带可回放到当前端点的推理内容
     */
    static boolean hasReplayableReasoning(Message message, String source) {
        if (!"assistant".equals(message.role())) {
            return false;
        }
        String raw = message.reasoningContent();
        if (ReasoningEnvelope.bound(raw)) {
            return ReasoningEnvelope.sameSource(raw, source);
        }
        return raw != null && !raw.isBlank() && !raw.startsWith("\u001e[pilot:");
    }

    /**
     * 带图片附件的 user 消息按多模态数组发送；其余情况保持纯文本，避免不兼容多模态的端点报错
     */
    static Object contentFor(Message message) {
        List<ModelHttp.ContentPart> parts = ModelHttp.contentParts(message);
        if (parts.isEmpty()) {
            return message.content();
        }
        return parts.stream().map(part -> switch (part) {
            case ModelHttp.TextPart text -> Map.<String, Object>of("type", "text", "text", text.text());
            case ModelHttp.ImagePart image ->
                Map.<String, Object>of("type", "image_url", "image_url", Map.of("url", image.dataUrl()));
        }).toList();
    }

    private static List<Map<String, Object>> messageItems(ObjectMapper objectMapper, ModelAdapter adapter,
            String source, List<Message> messages, OpenAiCompatibleModelClient.ReasoningReplay replay) {
        int lastUser = Message.lastRealUserTurnIndex(messages);
        List<Map<String, Object>> items = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            items.add(messagePayload(objectMapper, adapter, source, messages.get(i),
                    replay == OpenAiCompatibleModelClient.ReasoningReplay.STORED || i > lastUser));
        }
        return items;
    }

    private static Map<String, Object> messagePayload(ObjectMapper objectMapper, ModelAdapter adapter, String source,
            Message message, boolean includeReasoning) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("role", message.role());
        if (message.hasToolCalls()) {
            payload.put("content",
                    message.content().isBlank() ? (adapter.providerThinking() ? "" : null) : message.content());
            payload.put("tool_calls", message.toolCalls().stream()
                    .map(call -> Map.of("id", call.callId(), "type", "function", "function",
                            Map.of("name", call.name(), "arguments", objectMapper.writeValueAsString(
                                    CanonicalJson.ordered(call.args() == null ? Map.of() : call.args())))))
                    .toList());
        } else {
            payload.put("content", contentFor(message));
        }
        if (message.toolCallId() != null && !message.toolCallId().isBlank()) {
            payload.put("tool_call_id", message.toolCallId());
        }
        if (!includeReasoning) return payload;
        String reasoning = storedReasoning(message, source);
        if (!reasoning.isBlank()) {
            payload.put("reasoning_content", reasoning);
        } else if ("assistant".equals(message.role()) && adapter.requiresStrictReasoningReplay()
                && ReasoningEnvelope.sameSource(message.reasoningContent(), source)) {
            payload.put("reasoning_content", "");
        }
        return payload;
    }

    private static void applyStreamingOptions(Map<String, Object> body, boolean streaming, ModelProfile activeProfile) {
        if (!streaming) return;
        body.put("stream", true);
        if (activeProfile.streamUsage()) body.put("stream_options", Map.of("include_usage", true));
    }

    private static void applyToolsOptions(Map<String, Object> body, List<Map<String, Object>> tools,
            boolean streaming) {
        if (tools.isEmpty()) return;
        body.put("tools", tools);
        if (ModelRequestScope.current().toolsDisabled()) {
            body.put("tool_choice", "none");
        } else if (streaming) {
            body.put("tool_choice", "auto");
        }
    }

    private static void disableThinkingInBody(Map<String, Object> body, List<Map<String, Object>> items,
            boolean disableThinking) {
        if (!disableThinking) return;
        body.put("thinking", Map.of("type", "disabled"));
        body.remove("reasoning_effort");
        body.remove("output_config");
        for (Map<String, Object> item : items) {
            item.remove("reasoning_content");
        }
    }

    private static boolean hasMissingReasoningAfterLastUser(List<Message> messages, String source) {
        int lastUser = Message.lastRealUserTurnIndex(messages);
        for (int i = lastUser + 1; i < messages.size(); i++) {
            Message message = messages.get(i);
            if ("assistant".equals(message.role()) && !hasReplayableReasoning(message, source)) return true;
        }
        return false;
    }

    private static Map<String, Object> toolPayload(ToolDefinition tool) {
        return Map.of("type", "function", "function",
                Map.of("name", tool.name(), "description", tool.description(), "parameters", tool.parameters()));
    }

    private static boolean hasAssistantWithoutReasoning(List<Message> messages, String source) {
        for (Message message : messages) {
            if ("assistant".equals(message.role()) && !hasReplayableReasoning(message, source)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 思考模式无法回放异源或旧版 assistant 推理时，剥离这些助手消息及其对应的工具结果以规避 400
     */
    private static List<Message> withoutUnreplayableReasoning(List<Message> messages, String source) {
        List<Message> kept = new ArrayList<>(messages.size());
        Set<String> droppedCalls = new HashSet<>();
        for (Message message : messages) {
            if ("assistant".equals(message.role()) && !hasReplayableReasoning(message, source)) {
                collectDroppedCallIds(message, droppedCalls);
                continue;
            }
            if ("tool".equals(message.role()) && message.toolCallId() != null
                    && droppedCalls.contains(message.toolCallId())) {
                continue;
            }
            kept.add(message);
        }
        return kept;
    }

    private static void collectDroppedCallIds(Message message, Set<String> droppedCalls) {
        for (ToolCall call : message.toolCalls()) {
            droppedCalls.add(call.callId());
        }
    }

    private static String storedReasoning(Message message, String source) {
        if (!"assistant".equals(message.role())) {
            return "";
        }
        String raw = message.reasoningContent();
        if (ReasoningEnvelope.bound(raw)) {
            return ReasoningEnvelope.forSource(raw, source);
        }
        // 旧版 Chat 未绑定的纯文本仍可用，其他协议的签名、摘要和密文不能当作原始推理
        return raw == null || raw.startsWith("\u001e[pilot:") ? "" : raw;
    }

    /**
     * 在工具尾部、固定 system 与最近稳定对话位置设置显式缓存断点，避免标记数量随轮次膨胀
     */
    private static void applyCacheMarkers(ModelParameterState parameters, ModelProfile profile,
            List<Map<String, Object>> tools, List<Map<String, Object>> items, List<Message> messages) {
        if (parameters.disabled("cache_control") || !profile.cacheMode().equals(ModelProfile.CACHE_EXPLICIT)) {
            return;
        }
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("type", "ephemeral");
        if (!profile.cacheTtl().isBlank()) {
            marker.put("ttl", profile.cacheTtl());
        }
        if (!tools.isEmpty()) {
            tools.getLast().put("cache_control", marker);
        }
        if (!items.isEmpty() && messages.getFirst().role().equals("system")) {
            markMessage(items.getFirst(), marker, true);
        }
        markConversationBreakpoint(items, messages, marker, "compaction".equals(ModelRequestScope.current().purpose()));
    }

    private static void markConversationBreakpoint(List<Map<String, Object>> items, List<Message> messages,
            Map<String, Object> marker, boolean compaction) {
        int tailStable = items.size() - 1;
        while (tailStable > 0 && isTrailingEphemeral(messages.get(tailStable))) {
            tailStable--;
        }
        int firstConversation = !messages.isEmpty() && "system".equals(messages.getFirst().role()) ? 1 : 0;
        if (tailStable < firstConversation) {
            return;
        }
        int preferred = compaction && tailStable > firstConversation ? tailStable - 1 : tailStable;
        for (int index = preferred; index >= firstConversation; index--) {
            if (!isTrailingEphemeral(messages.get(index)) && markMessage(items.get(index), marker, false)) {
                return;
            }
        }
        for (int index = tailStable; index > preferred; index--) {
            if (!isTrailingEphemeral(messages.get(index)) && markMessage(items.get(index), marker, false)) {
                return;
            }
        }
    }

    private static boolean isTrailingEphemeral(Message message) {
        return "system".equals(message.role()) || message.isEphemeralRuntimeContext();
    }

    private static boolean markMessage(Map<String, Object> payload, Map<String, Object> marker, boolean stableSystem) {
        Object content = payload.get("content");
        if (content instanceof String text && !text.isBlank()) {
            int boundary = stableSystem ? ContextComposition.dynamicBoundaryIndex(text) : -1;
            if (boundary > 0) {
                payload.put("content",
                        List.of(Map.of("type", "text", "text", text.substring(0, boundary), "cache_control", marker),
                                Map.of("type", "text", "text", text.substring(boundary))));
            } else {
                payload.put("content", List.of(Map.of("type", "text", "text", text, "cache_control", marker)));
            }
            return true;
        }
        if (!(content instanceof List<?> blocks)) return false;
        List<Object> changed = new ArrayList<>(blocks);
        for (int i = changed.size() - 1; i >= 0; i--) {
            if (!(changed.get(i) instanceof Map<?, ?> part) || !isNonBlankTextBlock(part)) continue;
            Map<String, Object> copy = new LinkedHashMap<>();
            part.forEach((key, value) -> copy.put(String.valueOf(key), value));
            copy.put("cache_control", marker);
            changed.set(i, copy);
            payload.put("content", changed);
            return true;
        }
        return false;
    }

    private static boolean isNonBlankTextBlock(Map<?, ?> part) {
        return "text".equals(part.get("type")) && part.get("text") instanceof String text && !text.isBlank();
    }
}
