package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.util.Sha256;
import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 推理信封的各厂商结构化块编解码器：负责 Gemini thoughtSignature、Anthropic thinking/redacted_thinking
 * 与 OpenAI Responses reasoning 项的编码、摘要验签回放、可读文本抽取及可回放 Token 估算
 */
final class ReasoningEnvelopeCodec {

    private ReasoningEnvelopeCodec() {
    }

    /**
     * 将 Gemini 思考文本与 functionCall 的 thoughtSignature 映射编码到单字符串字段中
     */
    static String encodeGeminiThought(ObjectMapper mapper, String thinking, Map<String, String> signatures) {
        String cleanThinking = thinking == null ? "" : thinking;
        if (signatures == null || signatures.isEmpty()) {
            return cleanThinking;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("thinking", cleanThinking);
        payload.put("signatures", signatures);
        return ReasoningEnvelope.GEMINI_THOUGHT_PREFIX + mapper.writeValueAsString(payload);
    }

    /**
     * 提取保存的 Gemini functionCall thoughtSignature（callId -> signature）；非 Gemini 信封返回空映射
     */
    static Map<String, String> decodeGeminiSignatures(ObjectMapper mapper, String stored) {
        if (stored == null || !stored.startsWith(ReasoningEnvelope.GEMINI_THOUGHT_PREFIX)) {
            return Map.of();
        }
        try {
            JsonNode root = mapper.readTree(stored.substring(ReasoningEnvelope.GEMINI_THOUGHT_PREFIX.length()));
            JsonNode sigs = root == null ? null : root.get("signatures");
            if (sigs == null || !sigs.isObject()) {
                return Map.of();
            }
            Map<String, String> out = new LinkedHashMap<>();
            sigs.properties().forEach(entry -> {
                String value = ModelHttp.text(entry.getValue());
                if (!entry.getKey().isBlank() && !value.isBlank()) {
                    out.put(entry.getKey(), value);
                }
            });
            return Map.copyOf(out);
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }

    /**
     * 从 Gemini 思考信封中抽取纯文本思考内容
     */
    static String extractGeminiText(String rawJson) {
        try {
            JsonNode root = Jsons.mapper().readTree(rawJson);
            return root == null ? "" : ModelHttp.text(root.get("thinking"));
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    /**
     * 在保持来源绑定的前提下，按 callId 映射表重映射 Gemini thoughtSignature 键
     */
    static String remapGeminiSignatures(ObjectMapper mapper, String stored, Map<String, String> idMap) {
        if (stored == null || stored.isEmpty() || idMap == null || idMap.isEmpty()) {
            return stored == null ? "" : stored;
        }
        String source = ReasoningEnvelope.extractBoundSource(stored);
        String payload = source == null ? stored : ReasoningEnvelope.unbound(stored);
        Map<String, String> signatures = decodeGeminiSignatures(mapper, payload);
        if (signatures.isEmpty()) {
            return stored;
        }
        boolean remappedAny = false;
        Map<String, String> updated = new LinkedHashMap<>(signatures.size());
        for (Map.Entry<String, String> entry : signatures.entrySet()) {
            String mappedKey = idMap.getOrDefault(entry.getKey(), entry.getKey());
            if (!mappedKey.equals(entry.getKey())) {
                remappedAny = true;
            }
            updated.put(mappedKey, entry.getValue());
        }
        if (!remappedAny) {
            return stored;
        }
        String reencoded = encodeGeminiThought(mapper, ReasoningEnvelope.displayText(payload), updated);
        return source == null ? reencoded : ReasoningEnvelope.bind(reencoded, source);
    }

    /**
     * 将 Anthropic 响应中的 thinking / redacted_thinking 块列表编码到单字符串字段中
     */
    static String encodeAnthropicBlocks(ObjectMapper mapper, List<Map<String, Object>> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return "";
        }
        return ReasoningEnvelope.ANTHROPIC_BLOCKS_PREFIX + mapper.writeValueAsString(blocks);
    }

    /**
     * 只读提取已签名和脱敏块；发送请求时应通过 decodeAnthropicOutput 核对来源、附属消息及顺序
     */
    static List<Map<String, Object>> decodeAnthropicBlocks(ObjectMapper mapper, String stored) {
        if (ReasoningEnvelope.bound(stored)) {
            stored = ReasoningEnvelope.unbound(stored);
        }
        if (stored == null || !stored.startsWith(ReasoningEnvelope.ANTHROPIC_BLOCKS_PREFIX)) {
            return List.of();
        }
        String raw = stored.substring(ReasoningEnvelope.ANTHROPIC_BLOCKS_PREFIX.length());
        try {
            JsonNode array = mapper.readTree(raw);
            if (array != null && array.isObject()) {
                array = array.path("items");
            }
            if (array == null || !array.isArray()) {
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode item : array) {
                appendThinking(out, item, false);
            }
            return List.copyOf(out);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    /**
     * 保留签名块相对正文与工具的顺序；正文及工具输入仍以 Message 为准，不存第二份
     */
    static String encodeAnthropicOutput(ObjectMapper mapper, List<Map<String, Object>> orderedBlocks, String text,
            List<ToolCall> calls, String source) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> block : orderedBlocks) {
            switch (Objects.toString(block.get("type"), "")) {
                case "text" -> {
                    String part = Objects.toString(block.get("text"), "");
                    if (!part.isEmpty()) {
                        items.add(Map.of("type", "text", "size", part.length()));
                    }
                }
                case "tool_use" -> items.add(Map.of("type", "tool_use", "id", Objects.toString(block.get("id"), "")));
                case "thinking", "redacted_thinking" -> items.add(block);
                default -> {
                    // 原生服务端操作不映射成本地工具调用
                }
            }
        }
        if (items.isEmpty() || (items.size() == 1 && "text".equals(items.getFirst().get("type")))) {
            return "";
        }
        Map<String, Object> payload = Map.of("items", items, "digest", outputDigest(mapper, text, calls));
        return ReasoningEnvelope.bind(ReasoningEnvelope.ANTHROPIC_BLOCKS_PREFIX + mapper.writeValueAsString(payload),
                source);
    }

    /**
     * 按同源摘要校验并按原始块顺序还原 Anthropic 思考、正文与工具调用块序列
     */
    static List<Map<String, Object>> decodeAnthropicOutput(ObjectMapper mapper, Message message, String source,
            boolean allowUnsigned) {
        JsonNode items = decodeOutput(mapper, message, source, ReasoningEnvelope.ANTHROPIC_BLOCKS_PREFIX);
        if (items == null) {
            return List.of();
        }
        List<Map<String, Object>> blocks = new ArrayList<>();
        int offset = 0;
        int nextCall = 0;
        for (JsonNode item : items) {
            switch (ModelHttp.text(item.get("type"))) {
                case "text" -> {
                    int size = item.path("size").asInt(-1);
                    if (size <= 0 || size > message.content().length() - offset) {
                        return List.of();
                    }
                    blocks.add(Map.of("type", "text", "text", message.content().substring(offset, offset + size)));
                    offset += size;
                }
                case "tool_use" -> {
                    if (nextCall >= message.toolCalls().size()) {
                        return List.of();
                    }
                    ToolCall call = message.toolCalls().get(nextCall++);
                    if (!call.callId().equals(ModelHttp.text(item.get("id")))) {
                        return List.of();
                    }
                    blocks.add(Map.of("type", "tool_use", "id", call.callId(), "name", call.name(), "input",
                            call.args() == null ? Map.of() : call.args()));
                }
                default -> appendThinking(blocks, item, allowUnsigned);
            }
        }
        if (nextCall != message.toolCalls().size()) {
            return List.of();
        }
        if (offset < message.content().length()) {
            blocks.add(Map.of("type", "text", "text", message.content().substring(offset)));
        }
        return List.copyOf(blocks);
    }

    /**
     * 将 OpenAI Responses 响应中的 reasoning 输出项列表编码保存，供后续轮次回放
     */
    static String encodeOpenAiReasoningItems(ObjectMapper mapper, List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        return ReasoningEnvelope.OPENAI_REASONING_PREFIX + mapper.writeValueAsString(items);
    }

    /**
     * 仅存消息分段和调用顺序，正文及参数仍以 Message 为准，压缩过的正文不会被旧信封恢复
     */
    static String encodeOpenAiOutput(ObjectMapper mapper, List<Map<String, Object>> items, String text,
            List<ToolCall> calls, String source) {
        if (items.isEmpty()) {
            return "";
        }
        Map<String, Object> payload = Map.of("items", items, "digest", outputDigest(mapper, text, calls));
        return ReasoningEnvelope.bind(ReasoningEnvelope.OPENAI_REASONING_PREFIX + mapper.writeValueAsString(payload),
                source);
    }

    /**
     * 按同源摘要校验并还原 OpenAI Responses 的原生输出项数组
     */
    static JsonNode decodeOpenAiOutput(ObjectMapper mapper, Message message, String source) {
        return decodeOutput(mapper, message, source, ReasoningEnvelope.OPENAI_REASONING_PREFIX);
    }

    /**
     * 只读提取 Responses 推理项；发送请求时应使用 decodeOpenAiOutput 核对来源及附属消息
     */
    static List<Map<String, Object>> decodeOpenAiReasoningItems(ObjectMapper mapper, String stored) {
        if (ReasoningEnvelope.bound(stored)) {
            stored = ReasoningEnvelope.unbound(stored);
        }
        if (stored == null || !stored.startsWith(ReasoningEnvelope.OPENAI_REASONING_PREFIX)) {
            return List.of();
        }
        String raw = stored.substring(ReasoningEnvelope.OPENAI_REASONING_PREFIX.length());
        try {
            JsonNode array = mapper.readTree(raw);
            if (array != null && array.isObject()) {
                array = array.path("items");
            }
            if (array == null || !array.isArray()) {
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode item : array) {
                if (!item.isObject() || !"reasoning".equals(ModelHttp.text(item.get("type")))) {
                    continue;
                }
                out.add(ModelHttp.toObjectMap(mapper, item));
            }
            return List.copyOf(out);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    /**
     * 从 Anthropic 或 OpenAI Responses 推理信封 JSON 中提取纯可读文本，剥离签名与密文
     */
    static String extractJsonText(String rawJson, boolean openAiFormat) {
        try {
            JsonNode array = Jsons.mapper().readTree(rawJson);
            if (array != null && array.isObject()) {
                array = array.path("items");
            }
            if (array == null || !array.isArray()) {
                return "";
            }
            StringBuilder out = new StringBuilder();
            for (JsonNode item : array) {
                if (openAiFormat) {
                    appendOpenAiReadableText(out, item);
                } else if ("thinking".equals(ModelHttp.text(item.get("type")))) {
                    appendLine(out, ModelHttp.text(item.get("thinking")));
                }
            }
            return out.toString();
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    /**
     * 仅估算可回放块，跳过本地来源摘要、正文位置和工具参数；Responses 的原生历史项可跨用户轮保留
     */
    static int replayTokens(Message message, String source, boolean includeThinking) {
        String stored = message.reasoningContent();
        if (stored == null || stored.isBlank()) {
            return 0;
        }
        boolean tagged = ReasoningEnvelope.bound(stored);
        String raw = tagged
                ? (source == null ? ReasoningEnvelope.unbound(stored) : ReasoningEnvelope.forSource(stored, source))
                : stored;
        boolean responses = raw.startsWith(ReasoningEnvelope.OPENAI_REASONING_PREFIX);
        if (!includeThinking && !(tagged && responses)) {
            return 0;
        }
        if (!responses && !raw.startsWith(ReasoningEnvelope.ANTHROPIC_BLOCKS_PREFIX)) {
            String geminiPrefix = ReasoningEnvelope.GEMINI_THOUGHT_PREFIX;
            return TokenEstimate.of(raw.startsWith(geminiPrefix) ? raw.substring(geminiPrefix.length()) : raw);
        }
        try {
            String prefix = responses
                    ? ReasoningEnvelope.OPENAI_REASONING_PREFIX
                    : ReasoningEnvelope.ANTHROPIC_BLOCKS_PREFIX;
            JsonNode items;
            if (tagged) {
                // 预算预检尚未选定路由时，按原来源核对正文与调用摘要；发送前再校验实际路由
                String origin = source == null ? ReasoningEnvelope.extractBoundSource(stored) : source;
                items = decodeOutput(Jsons.mapper(), message, origin, prefix);
                if (items == null) {
                    return 0;
                }
            } else {
                JsonNode root = Jsons.mapper().readTree(raw.substring(prefix.length()));
                items = root.isArray() ? root : root.path("items");
            }
            int tokens = 0;
            for (JsonNode item : items) {
                switch (ModelHttp.text(item.get("type"))) {
                    case "reasoning", "deepseek_reasoning", "thinking", "redacted_thinking", "web_search_call" ->
                        tokens += TokenEstimate.of(item.toString());
                    default -> {
                        // 正文和本地工具已由 ContextComposition 计入
                    }
                }
            }
            return tokens;
        } catch (RuntimeException ignored) {
            // 与协议解码保持一致，无法还原的信封不会下发
            return 0;
        }
    }

    private static void appendThinking(List<Map<String, Object>> blocks, JsonNode item, boolean allowUnsigned) {
        String type = ModelHttp.text(item.get("type"));
        if ("thinking".equals(type)) {
            String sig = ModelHttp.text(item.get("signature"));
            String text = ModelHttp.text(item.get("thinking"));
            if (!sig.isBlank()) {
                blocks.add(Map.of("type", type, "thinking", text, "signature", sig));
            } else if (allowUnsigned && !text.isBlank()) {
                blocks.add(Map.of("type", type, "thinking", text));
            }
        } else if ("redacted_thinking".equals(type)) {
            String data = ModelHttp.text(item.get("data"));
            if (!data.isBlank()) {
                blocks.add(Map.of("type", type, "data", data));
            }
        }
    }

    private static void appendOpenAiReadableText(StringBuilder out, JsonNode item) {
        String type = ModelHttp.text(item.get("type"));
        boolean deepSeek = "deepseek_reasoning".equals(type);
        if (!deepSeek && !"reasoning".equals(type)) {
            return;
        }
        JsonNode summary = item.path(deepSeek ? "content" : "summary");
        if (!summary.isArray()) {
            return;
        }
        String expectedType = deepSeek ? "reasoning_text" : "summary_text";
        for (JsonNode part : summary) {
            if (!part.path("text").isString()
                    || (part.has("type") && !expectedType.equals(ModelHttp.text(part.get("type"))))) {
                continue;
            }
            appendLine(out, part.path("text").asString());
        }
    }

    private static void appendLine(StringBuilder out, String piece) {
        if (piece.isEmpty()) {
            return;
        }
        if (!out.isEmpty()) {
            out.append('\n');
        }
        out.append(piece);
    }

    private static String outputDigest(ObjectMapper mapper, String text, List<ToolCall> calls) {
        List<List<Object>> arguments = calls.stream()
                .map(call -> List.of(call.callId(), call.name(), call.args() == null ? Map.of() : call.args()))
                .toList();
        return Sha256.hex(mapper.writeValueAsBytes(CanonicalJson.ordered(List.of(text, arguments))));
    }

    private static JsonNode decodeOutput(ObjectMapper mapper, Message message, String source, String prefix) {
        String stored = ReasoningEnvelope.forSource(message.reasoningContent(), source);
        if (!stored.startsWith(prefix) || !message.attachments().isEmpty()) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(stored.substring(prefix.length()));
            if (root != null && root.isArray()) {
                return root;
            }
            if (root != null && root.path("items").isArray()
                    && outputDigest(mapper, message.content(), message.toolCalls())
                            .equals(root.path("digest").asString())) {
                return root.path("items");
            }
        } catch (RuntimeException ignored) {
            // 历史损坏或版本不同，保留可见消息和现存的工具链
            return null;
        }
        return null;
    }
}
