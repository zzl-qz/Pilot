package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Anthropic Messages 请求体编码器：负责交替会话整理、扩展/自适应思考配置、尾部瞬态引导合并与显式缓存断点标记
 */
final class AnthropicMessagesRequestEncoder {

    private AnthropicMessagesRequestEncoder() {
    }

    // 编码完整 Anthropic Messages 请求体（保持 500 行内精简注释）
    static Map<String, Object> encode(ObjectMapper mapper, String model, ModelProfile profile,
            Set<NativeCapability> nativeCapabilities, ModelAdapter adapter, ModelParameterState parameters,
            ModelCapacity capacity, String source, AnthropicMessagesModelClient.ThinkingConfig thinkingConfig,
            List<Message> messages, List<ToolDefinition> definitions, boolean stream) {
        // 先执行上下文预算裁剪和 Anthropic 协议轮次净化
        messages = RequestBudget.enforce(messages, definitions, capacity, source,
                adapter.preservesThinking(definitions != null && !definitions.isEmpty()));
        messages = ConversationProtocolSanitizer.sanitize(messages,
                ConversationProtocolSanitizer.ProviderKind.ANTHROPIC);

        String topSystem = messages.isEmpty() || !"system".equals(messages.getFirst().role())
                ? "" : messages.getFirst().content();
        ModelRequestScope.State scope = ModelRequestScope.current();
        boolean toolsDisabled = scope.toolsDisabled();
        boolean hasDefinitions = definitions != null && !definitions.isEmpty();
        Set<NativeCapability> activeNative = NativeCapability.permitted(nativeCapabilities);
        List<Map<String, Object>> requestTools = buildRequestTools(definitions, !toolsDisabled || hasDefinitions,
                activeNative);
        int customToolsEnd = countCustomTools(definitions, activeNative);
        boolean sendTools = !requestTools.isEmpty() && (!toolsDisabled
                || (hasDefinitions && adapter.allowsToolChoiceNoneWithTools() && !parameters.disabled("tool_choice")));

        List<String> tailGuidance = new ArrayList<>();
        List<Map<String, Object>> conversation = encodeConversation(mapper, adapter, source, messages, tailGuidance,
                sendTools);

        // 组装顶层请求字段、思考预算与显式缓存断点
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        int maxTokens = capacity.outputTokens();
        if (!adapter.providerThinking()) {
            applyThinkingConfig(body, parameters, thinkingConfig, maxTokens, toolsDisabled);
        }
        body.put("max_tokens", body.containsKey("max_tokens") ? body.get("max_tokens") : maxTokens);

        Map<String, Object> cacheMarker = explicitCacheMarker(parameters, profile);
        if (!topSystem.isBlank()) {
            body.put("system", systemPayload(topSystem, cacheMarker));
        }

        applyCacheMarkers(sendTools ? requestTools : List.of(), customToolsEnd, conversation, cacheMarker,
                "compaction".equals(scope.purpose()));
        // 临时引导跨轮易变，必须在对话尾部缓存断点落位后再追加
        appendTailGuidance(conversation, tailGuidance);
        body.put("messages", conversation);

        applyRequestTools(body, requestTools, sendTools, toolsDisabled);
        if (stream) {
            body.put("stream", true);
        }
        adapter.applyMessages(body, toolsDisabled);
        parameters.project(body, toolsDisabled, cacheMarker != null);
        return body;
    }

    // 合并调用栈覆盖的推理力度与客户端默认思考配置（xhigh 映射到 Anthropic 的 max）
    static AnthropicMessagesModelClient.ThinkingConfig resolveEffectiveThinking(
            AnthropicMessagesModelClient.ThinkingConfig baseConfig) {
        String scoped = ModelRequestScope.current().reasoningEffort();
        if (scoped == null || scoped.isBlank()) {
            return baseConfig;
        }
        // off/none 显式关闭思考；其余合法档位切到 adaptive 模式
        String normalized = scoped.strip().toLowerCase(Locale.ROOT);
        if ("off".equals(normalized) || "none".equals(normalized)) {
            return AnthropicMessagesModelClient.ThinkingConfig.OFF;
        }
        String mapped = "xhigh".equals(normalized) ? "max" : normalized;
        if (AnthropicMessagesModelClient.VALID_EFFORTS.contains(mapped)) {
            return AnthropicMessagesModelClient.ThinkingConfig.adaptive(mapped);
        }
        return baseConfig;
    }

    // 构造标准文本内容块
    static Map<String, Object> textBlock(String text) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "text");
        block.put("text", text);
        return block;
    }

    // 写入 thinking 与 output_config；enabled 模式下 max_tokens 必须大于 budget_tokens 否则服务端 400
    private static void applyThinkingConfig(Map<String, Object> body, ModelParameterState parameters,
            AnthropicMessagesModelClient.ThinkingConfig thinkingConfig, int maxTokens, boolean toolsDisabled) {
        AnthropicMessagesModelClient.ThinkingConfig cfg = resolveEffectiveThinking(thinkingConfig);
        if (parameters.disabled("thinking") || cfg == null || !cfg.active()) {
            return;
        }
        // enabled 模式要求预算至少 1024 且小于总输出上限；adaptive 模式按需下发 effort
        if ("enabled".equals(cfg.mode())) {
            int budget = Math.max(AnthropicMessagesModelClient.MIN_THINKING_BUDGET, cfg.budgetTokens());
            int effectiveMax = maxTokens <= budget ? budget + 1024 : maxTokens;
            body.put("max_tokens", effectiveMax);
            body.put("thinking", Map.of("type", "enabled", "budget_tokens", budget));
        } else if ("adaptive".equals(cfg.mode())) {
            body.put("thinking", Map.of("type", "adaptive"));
            if (!toolsDisabled && AnthropicMessagesModelClient.VALID_EFFORTS.contains(cfg.effort())) {
                body.put("output_config", Map.of("effort", cfg.effort()));
            }
        }
    }

    // 将内部消息序列编码成 Anthropic 严格 user/assistant 交替数组，并把易变引导摘到 tailGuidance
    private static List<Map<String, Object>> encodeConversation(ObjectMapper mapper, ModelAdapter adapter,
            String source, List<Message> messages, List<String> tailGuidance, boolean allowToolBlocks) {
        List<Map<String, Object>> conversation = new ArrayList<>();
        int lastUser = adapter.preservesThinking(allowToolBlocks) ? -1 : Message.lastRealUserTurnIndex(messages);
        int ephemeralTailStart = trailingEphemeralStart(messages);

        for (int index = 0; index < messages.size(); index++) {
            Message message = messages.get(index);
            if (tryAppendDecodedAnthropicOutput(mapper, adapter, source, conversation, message, index > lastUser,
                    allowToolBlocks)) {
                continue;
            }
            // 仅首条 system 进顶层字段，非首位 system 与尾部瞬态上下文在缓存断点落位后再追加到尾部 user 块
            if ("system".equals(message.role()) && index == 0) continue;
            if ("system".equals(message.role()) || index >= ephemeralTailStart) {
                appendGuidanceIfPresent(tailGuidance, message);
                continue;
            }
            if ("tool".equals(message.role())) {
                index = appendToolResults(conversation, messages, index, allowToolBlocks);
                continue;
            }
            appendNonToolMessage(mapper, adapter, conversation, message, index > lastUser, allowToolBlocks);
        }
        return conversation;
    }

    private static void applyRequestTools(Map<String, Object> body, List<Map<String, Object>> requestTools,
            boolean sendTools, boolean toolsDisabled) {
        if (!sendTools) return;
        body.put("tools", requestTools);
        if (toolsDisabled) body.put("tool_choice", Map.of("type", "none"));
    }

    // 若该助手轮保留了原始 Anthropic 思考+输出信封，原样按块顺序回放以保签名校验通过
    private static boolean tryAppendDecodedAnthropicOutput(ObjectMapper mapper, ModelAdapter adapter, String source,
            List<Map<String, Object>> conversation, Message message, boolean replayThinking, boolean allowToolBlocks) {
        if (!"assistant".equals(message.role()) || !replayThinking || (message.hasToolCalls() && !allowToolBlocks)) {
            return false;
        }
        var ordered = ReasoningEnvelope.decodeAnthropicOutput(mapper, message, source, adapter.providerThinking());
        if (ordered.isEmpty()) return false;
        appendOrMergeMessage(conversation, "assistant", ordered);
        return true;
    }

    private static void appendGuidanceIfPresent(List<String> tailGuidance, Message message) {
        if (!message.content().isBlank()) tailGuidance.add(message.content());
    }

    // 把连续多条 tool 结果合并塞进一条 user 消息（Anthropic 协议要求 tool_result 挂在 user 下）
    private static int appendToolResults(List<Map<String, Object>> conversation, List<Message> messages,
            int startIndex, boolean allowToolBlocks) {
        List<Map<String, Object>> results = new ArrayList<>();
        int index = startIndex;
        while (index < messages.size() && "tool".equals(messages.get(index).role())) {
            results.add(toolResultBlock(messages.get(index++), allowToolBlocks));
        }
        appendOrMergeMessage(conversation, "user", results);
        return index - 1;
    }

    // 编码单条 tool_result；禁用工具时拍平成纯文本块防服务端校验报错
    private static Map<String, Object> toolResultBlock(Message result, boolean allowToolBlocks) {
        if (!allowToolBlocks) {
            return textBlock("[tool_result:" + result.toolCallId() + "]\n" + result.content());
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "tool_result");
        item.put("tool_use_id", result.toolCallId());
        item.put("content", result.content());
        if (result.content().startsWith("ERROR:")) item.put("is_error", true);
        return item;
    }

    private static void appendNonToolMessage(ObjectMapper mapper, ModelAdapter adapter,
            List<Map<String, Object>> conversation, Message message, boolean replayThinking, boolean allowToolBlocks) {
        if (message.hasToolCalls()) {
            var blocks = allowToolBlocks ? assistantToolUseBlocks(mapper, adapter, message, replayThinking)
                    : flattenToolUseBlocks(mapper, adapter, message, replayThinking);
            appendOrMergeMessage(conversation, "assistant", blocks);
            return;
        }
        if ("assistant".equals(message.role())) {
            appendAssistantTextMessage(mapper, adapter, conversation, message, replayThinking);
            return;
        }
        appendOrMergeMessage(conversation, message.role(), userContent(message));
    }

    // 编码普通助手文本消息：按需前置可回放 thinking 块，全空时补空格防 Anthropic 拒收空内容
    private static void appendAssistantTextMessage(ObjectMapper mapper, ModelAdapter adapter,
            List<Map<String, Object>> conversation, Message message, boolean replayThinking) {
        List<Map<String, Object>> blocks = new ArrayList<>();
        // 仅回放同源/未绑定来源的签名思考块，避免跨模型切换触发签名校验 400
        if (replayThinking && !ReasoningEnvelope.bound(message.reasoningContent()) && !adapter.providerThinking()) {
            blocks.addAll(ReasoningEnvelope.decodeAnthropicBlocks(mapper, message.reasoningContent()));
        }
        Object encoded = content(message);
        if (encoded instanceof String text && !text.isBlank()) {
            blocks.add(textBlock(text));
        } else if (encoded instanceof List<?> list) {
            appendCopiedMapBlocks(blocks, list);
        }
        if (blocks.isEmpty()) {
            blocks.add(textBlock(" "));
        }
        appendOrMergeMessage(conversation, "assistant", blocks);
    }

    private static void appendCopiedMapBlocks(List<Map<String, Object>> blocks, List<?> list) {
        for (Object part : list) {
            if (!(part instanceof Map<?, ?> map)) continue;
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(String.valueOf(k), v));
            blocks.add(copy);
        }
    }

    private static int trailingEphemeralStart(List<Message> messages) {
        int start = messages.size();
        while (start > 0 && messages.get(start - 1).isEphemeralRuntimeContext()) {
            start--;
        }
        return start;
    }

    /**
     * 合并连续同角色消息，满足 Anthropic 严格的 user/assistant 交替约束
     */
    private static void appendOrMergeMessage(List<Map<String, Object>> conversation, String role, Object content) {
        // 相邻同角色消息把 content 块拍成一个数组合并，否则 Anthropic 会直接报 400 角色不交替
        if (!conversation.isEmpty() && role.equals(conversation.getLast().get("role"))) {
            Map<String, Object> previous = conversation.removeLast();
            List<Object> merged = new ArrayList<>(blocksOf(previous.get("content")));
            merged.addAll(blocksOf(content));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("role", role);
            entry.put("content", merged);
            conversation.add(entry);
            return;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("role", role);
        entry.put("content", content);
        conversation.add(entry);
    }

    // 编码带工具调用的助手消息：先放思考块和说明文本，再按序追加 tool_use 块
    private static List<Map<String, Object>> assistantToolUseBlocks(ObjectMapper mapper, ModelAdapter adapter,
            Message message, boolean replayThinking) {
        List<Map<String, Object>> blocks = new ArrayList<>();
        // 顺序不能乱：Anthropic 要求 thinking 块必须排在同轮 text 和 tool_use 之前
        if (replayThinking && !ReasoningEnvelope.bound(message.reasoningContent()) && !adapter.providerThinking()) {
            blocks.addAll(ReasoningEnvelope.decodeAnthropicBlocks(mapper, message.reasoningContent()));
        }
        if (!message.content().isBlank()) {
            blocks.add(textBlock(message.content()));
        }
        for (ToolCall call : message.toolCalls()) {
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", "tool_use");
            block.put("id", call.callId());
            block.put("name", call.name());
            block.put("input", call.args() == null ? Map.of() : call.args());
            blocks.add(block);
        }
        return blocks;
    }

    // 禁用工具模式（如压缩摘要）下把历史 tool_use 拍平成纯文本，避免未传 tools 定义触发 400
    private static List<Map<String, Object>> flattenToolUseBlocks(ObjectMapper mapper, ModelAdapter adapter,
            Message message, boolean replayThinking) {
        List<Map<String, Object>> blocks = new ArrayList<>();
        if (replayThinking && !ReasoningEnvelope.bound(message.reasoningContent()) && !adapter.providerThinking()) {
            blocks.addAll(ReasoningEnvelope.decodeAnthropicBlocks(mapper, message.reasoningContent()));
        }
        // 参数经 CanonicalJson 排序保证文本形态确定，尽量少破坏前缀缓存
        StringBuilder out = new StringBuilder();
        if (!message.content().isBlank()) {
            out.append(message.content()).append('\n');
        }
        for (ToolCall call : message.toolCalls()) {
            out.append("[tool_use:").append(call.name()).append(" ").append(call.callId()).append("] ")
                    .append(mapper.writeValueAsString(
                            CanonicalJson.ordered(call.args() == null ? Map.of() : call.args())))
                    .append('\n');
        }
        blocks.add(textBlock(out.toString().strip()));
        return blocks;
    }

    private static int countCustomTools(List<ToolDefinition> definitions, Set<NativeCapability> activeNative) {
        if (definitions == null) {
            return 0;
        }
        return (int) definitions.stream()
                .filter(definition -> !NativeToolNames.isHidden(definition.name(), activeNative)).count();
    }

    // 拼装工具声明：先放自定义函数工具，再按授权附加服务端原生 web_search / web_fetch
    private static List<Map<String, Object>> buildRequestTools(List<ToolDefinition> definitions, boolean includeNative,
            Set<NativeCapability> activeNative) {
        List<Map<String, Object>> requestTools = new ArrayList<>();
        appendCustomTools(requestTools, definitions, activeNative);
        if (includeNative && activeNative.contains(NativeCapability.WEB_SEARCH)) {
            // 与后台实际验证使用同一基础工具版本，避免新版本依赖造成假阳性
            requestTools.add(Map.of("type", "web_search_20250305", "name", "web_search", "max_uses", 1));
        }
        if (includeNative && activeNative.contains(NativeCapability.WEB_FETCH)) {
            requestTools.add(Map.of("type", "web_fetch_20250910", "name", "web_fetch", "max_uses", 1));
        }
        return requestTools;
    }

    private static void appendCustomTools(List<Map<String, Object>> requestTools, List<ToolDefinition> definitions,
            Set<NativeCapability> activeNative) {
        if (definitions == null) return;
        for (ToolDefinition definition : definitions) {
            if (NativeToolNames.isHidden(definition.name(), activeNative)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", definition.name());
            item.put("description", definition.description());
            item.put("input_schema", definition.parameters());
            requestTools.add(item);
        }
    }

    // 构造显式缓存控制标记（含可选 TTL），未开显式缓存或服务端曾拒收时返回 null
    private static Map<String, Object> explicitCacheMarker(ModelParameterState parameters, ModelProfile profile) {
        if (parameters.disabled("cache_control") || !ModelProfile.CACHE_EXPLICIT.equals(profile.cacheMode())) {
            return null;
        }
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("type", "ephemeral");
        if (profile.cacheTtl() != null && !profile.cacheTtl().isBlank()) {
            marker.put("ttl", profile.cacheTtl());
        }
        return Map.copyOf(marker);
    }

    // 给 system 提示词落缓存断点：若含动态分界符只缓存前面稳定静态前缀
    private static Object systemPayload(String topSystem, Map<String, Object> marker) {
        if (marker == null) {
            return topSystem;
        }
        int boundary = ContextComposition.dynamicBoundaryIndex(topSystem);
        if (boundary > 0) {
            return List.of(cacheTextBlock(topSystem.substring(0, boundary), marker),
                    textBlock(topSystem.substring(boundary)));
        }
        return List.of(cacheTextBlock(topSystem, marker));
    }

    // 在最后一个自定义工具和对话尾部合适消息上打 cache_control 断点，最大化前缀缓存命中
    private static void applyCacheMarkers(List<Map<String, Object>> requestTools, int customToolsEnd,
            List<Map<String, Object>> conversation, Map<String, Object> marker, boolean compaction) {
        if (marker == null) {
            return;
        }
        if (customToolsEnd > 0 && customToolsEnd <= requestTools.size()) {
            requestTools.get(customToolsEnd - 1).put("cache_control", marker);
        }
        if (conversation.isEmpty()) {
            return;
        }
        // 压缩请求尾部是一次性摘要指令，将断点留在前一条历史消息上以命中主对话缓存
        int start = compaction && conversation.size() >= 2 ? conversation.size() - 2 : conversation.size() - 1;
        for (int index = start; index >= 0; index--) {
            if (markConversationMessage(conversation.get(index), marker)) {
                return;
            }
        }
        if (start < conversation.size() - 1) {
            markConversationMessage(conversation.getLast(), marker);
        }
    }

    // 在单条消息最后一个可缓存块（非空 text 或 tool_result）上拷贝并挂载 cache_control
    private static boolean markConversationMessage(Map<String, Object> message, Map<String, Object> marker) {
        Object content = message.get("content");
        if (content instanceof String text && !text.isBlank()) {
            message.put("content", List.of(cacheTextBlock(text, marker)));
            return true;
        }
        if (!(content instanceof List<?> blocks)) return false;
        // 倒序找最后一个可打断点的块并浅拷贝挂载 cache_control，避免改到共享不可变 Map
        List<Object> changed = new ArrayList<>(blocks);
        for (int i = changed.size() - 1; i >= 0; i--) {
            if (!(changed.get(i) instanceof Map<?, ?> part) || !isMarkableBlock(part)) continue;
            Map<String, Object> copy = new LinkedHashMap<>();
            part.forEach((key, value) -> copy.put(String.valueOf(key), value));
            copy.put("cache_control", marker);
            changed.set(i, copy);
            message.put("content", changed);
            return true;
        }
        return false;
    }

    private static boolean isMarkableBlock(Map<?, ?> part) {
        Object type = part.get("type");
        return "tool_result".equals(type)
                || ("text".equals(type) && part.get("text") instanceof String text && !text.isBlank());
    }

    private static Map<String, Object> cacheTextBlock(String text, Map<String, Object> marker) {
        Map<String, Object> block = textBlock(text);
        block.put("cache_control", marker);
        return block;
    }

    private static void appendTailGuidance(List<Map<String, Object>> conversation, List<String> guidance) {
        if (guidance.isEmpty()) {
            return;
        }
        appendOrMergeMessage(conversation, "user", List.of(textBlock(String.join("\n\n", guidance))));
    }

    private static List<Object> blocksOf(Object content) {
        if (content instanceof List<?> parts) {
            return new ArrayList<>(parts);
        }
        if (content == null || content.toString().isBlank()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(List.of(textBlock(content.toString())));
    }

    /**
     * user 消息统一使用 content 块数组，消除尾部引导出现/退场引起的字节形态漂移
     */
    private static List<Map<String, Object>> userContent(Message message) {
        List<ModelHttp.ContentPart> parts = ModelHttp.contentParts(message);
        if (parts.isEmpty()) {
            return List.of(textBlock(message.content().isEmpty() ? " " : message.content()));
        }
        return parts.stream().map(part -> switch (part) {
            case ModelHttp.TextPart text -> textBlock(text.text());
            case ModelHttp.ImagePart image -> Map.<String, Object>of("type", "image", "source",
                    Map.of("type", "base64", "media_type", image.mimeType(), "data", image.base64()));
        }).toList();
    }

    // 把内部 Message 转成 Anthropic content（纯文本直接字符串，带图片则转 base64 多模态块列表）
    private static Object content(Message message) {
        List<ModelHttp.ContentPart> parts = ModelHttp.contentParts(message);
        if (parts.isEmpty()) {
            return message.content();
        }
        return parts.stream().map(part -> switch (part) {
            case ModelHttp.TextPart text -> Map.<String, Object>of("type", "text", "text", text.text());
            case ModelHttp.ImagePart image -> Map.<String, Object>of("type", "image", "source",
                    Map.of("type", "base64", "media_type", image.mimeType(), "data", image.base64()));
        }).toList();
    }
}
