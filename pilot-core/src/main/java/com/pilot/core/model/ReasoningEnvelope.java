package com.pilot.core.model;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.util.Sha256;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 跨模型思考/推理块的安全信封编解码：
 * <ul>
 *   <li>Anthropic 思考与 {@code redacted_thinking} 统一编码为结构化块数组，杜绝签名拼接损坏或丢失；</li>
 *   <li>OpenAI Responses 推理项保留 {@code id}/{@code summary}/{@code encrypted_content} 供无状态多轮回放；</li>
 *   <li>{@link #displayText(String)} 始终剥离签名与加密密文，防止信封头或密文泄露到界面或切换后的其他供应商。</li>
 * </ul>
 */
public final class ReasoningEnvelope {
    private static final String SOURCE_PREFIX = "\u001e[pilot:source]";
    private static final int SOURCE_END = SOURCE_PREFIX.length() + 64;
    static final String ANTHROPIC_BLOCKS_PREFIX = "\u001e[pilot:anthropic-blocks]";
    static final String OPENAI_REASONING_PREFIX = "\u001e[pilot:openai-reasoning]";
    static final String GEMINI_THOUGHT_PREFIX = "\u001e[pilot:gemini-thought]";
    private static final JsonMapper FALLBACK_MAPPER = JsonMapper.builder().build();

    private ReasoningEnvelope() {
    }

    /** 同一协议的不同租户也可能使用相同模型名。持久化只保留摘要，不另存路由或凭证。 */
    public static String source(URI endpoint, String protocol, String provider, String model, String apiKey) {
        return Sha256.hex(
            Jsons.mapper().writeValueAsBytes(List.of(endpoint.normalize().toString(), Objects.toString(protocol, ""),
                Objects.toString(provider, ""), Objects.toString(model, ""), Objects.toString(apiKey, "").strip())));
    }

    public static String bind(String stored, String source) {
        if (stored == null || stored.isBlank()) {
            return "";
        }
        if (source == null || !source.matches("[0-9a-f]{64}") || bound(stored)) {
            throw new IllegalArgumentException("无效的推理来源或重复绑定");
        }
        return SOURCE_PREFIX + source + ":" + stored;
    }

    /**
     * 为自适应思考可能返回空推理的同源模型保留来源归属，避免空 {@code reasoning_content}
     * 在下一轮被误判为异源缺失思考而锁死关闭思考。
     */
    public static String bindAttribution(String stored, String source) {
        String payload = stored == null ? "" : stored;
        if (source == null || !source.matches("[0-9a-f]{64}") || bound(payload)) {
            throw new IllegalArgumentException("无效的推理来源或重复绑定");
        }
        return SOURCE_PREFIX + source + ":" + payload;
    }

    public static boolean bound(String stored) {
        return stored != null && stored.startsWith(SOURCE_PREFIX);
    }

    /** 判断推理字段是否明确归属于同一来源（含同源但内容为空的自适应思考轮次）。 */
    public static boolean sameSource(String stored, String source) {
        if (!bound(stored) || source == null || source.length() != 64 || stored.length() <= SOURCE_END
            || stored.charAt(SOURCE_END) != ':' || !stored.startsWith(source, SOURCE_PREFIX.length())) {
            return false;
        }
        return !bound(stored.substring(SOURCE_END + 1));
    }

    /** 未绑定的旧记录仍可显示，但不得猜测其原始模型、凭证或服务地址。 */
    public static String forSource(String stored, String source) {
        if (!bound(stored) || source == null || source.length() != 64
            || !stored.startsWith(source, SOURCE_PREFIX.length())) {
            return "";
        }
        return unbound(stored);
    }

    private static String unbound(String stored) {
        if (stored.length() <= SOURCE_END || stored.charAt(SOURCE_END) != ':') {
            return "";
        }
        String payload = stored.substring(SOURCE_END + 1);
        return bound(payload) ? "" : payload;
    }

    /** 提取适合界面展示及透传给 OpenAI 兼容层 {@code reasoning_content} 的纯人类可读推理文本。 */
    public static String displayText(String stored) {
        if (stored == null || stored.isEmpty()) {
            return "";
        }
        if (bound(stored)) {
            stored = unbound(stored);
        }
        if (stored.startsWith(ANTHROPIC_BLOCKS_PREFIX)) {
            return extractJsonText(stored.substring(ANTHROPIC_BLOCKS_PREFIX.length()), false);
        }
        if (stored.startsWith(OPENAI_REASONING_PREFIX)) {
            return extractJsonText(stored.substring(OPENAI_REASONING_PREFIX.length()), true);
        }
        if (stored.startsWith(GEMINI_THOUGHT_PREFIX)) {
            return extractGeminiText(stored.substring(GEMINI_THOUGHT_PREFIX.length()));
        }
        return stored.startsWith("\u001e[pilot:") ? "" : stored;
    }

    /** 将 Gemini 思考文本与 functionCall 的 thoughtSignature 映射编码到单字符串字段中，供多轮无损回放。 */
    public static String encodeGeminiThought(ObjectMapper mapper, String thinking, Map<String, String> signatures) {
        String cleanThinking = thinking == null ? "" : thinking;
        if (signatures == null || signatures.isEmpty()) {
            return cleanThinking;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("thinking", cleanThinking);
        payload.put("signatures", signatures);
        return GEMINI_THOUGHT_PREFIX + mapper.writeValueAsString(payload);
    }

    /** 提取保存的 Gemini functionCall thoughtSignature（callId -> signature）；非 Gemini 信封返回空映射。 */
    public static Map<String, String> decodeGeminiSignatures(ObjectMapper mapper, String stored) {
        if (stored == null || !stored.startsWith(GEMINI_THOUGHT_PREFIX)) {
            return Map.of();
        }
        try {
            JsonNode root = mapper.readTree(stored.substring(GEMINI_THOUGHT_PREFIX.length()));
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

    private static String extractGeminiText(String rawJson) {
        try {
            JsonNode root = FALLBACK_MAPPER.readTree(rawJson);
            return root == null ? "" : ModelHttp.text(root.get("thinking"));
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    /** 在保持来源绑定的前提下，按 callId 映射表重映射 Gemini thoughtSignature 键。 */
    static String remapGeminiSignatures(ObjectMapper mapper, String stored, Map<String, String> idMap) {
        if (stored == null || stored.isEmpty() || idMap == null || idMap.isEmpty()) {
            return stored == null ? "" : stored;
        }
        String source = bound(stored) && stored.length() > SOURCE_END && stored.charAt(SOURCE_END) == ':'
            ? stored.substring(SOURCE_PREFIX.length(), SOURCE_END) : null;
        String payload = source == null ? stored : unbound(stored);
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
        String reencoded = encodeGeminiThought(mapper, displayText(payload), updated);
        return source == null ? reencoded : bind(reencoded, source);
    }

    /** 将 Anthropic 响应中的 thinking / redacted_thinking 块列表编码到单字符串字段中。 */
    public static String encodeAnthropicBlocks(ObjectMapper mapper, List<Map<String, Object>> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return "";
        }
        return ANTHROPIC_BLOCKS_PREFIX + mapper.writeValueAsString(blocks);
    }

    /** 只读提取已签名和脱敏块。发送请求时用 decodeAnthropicOutput 核对来源、附属消息及顺序。 */
    public static List<Map<String, Object>> decodeAnthropicBlocks(ObjectMapper mapper, String stored) {
        if (bound(stored)) {
            stored = unbound(stored);
        }
        if (stored == null || !stored.startsWith(ANTHROPIC_BLOCKS_PREFIX)) {
            return List.of();
        }
        String raw = stored.substring(ANTHROPIC_BLOCKS_PREFIX.length());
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

    /** 保留签名块相对正文、工具的顺序。正文及工具输入由 Message 提供，不存第二份。 */
    public static String encodeAnthropicOutput(ObjectMapper mapper, List<Map<String, Object>> orderedBlocks,
        String text, List<ToolCall> calls, String source) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (var block : orderedBlocks) {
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
                    // 原生服务端操作不映射成本地工具调用。
                }
            }
        }
        if (items.isEmpty() || (items.size() == 1 && "text".equals(items.getFirst().get("type")))) {
            return "";
        }
        var payload = Map.of("items", items, "digest", outputDigest(mapper, text, calls));
        return bind(ANTHROPIC_BLOCKS_PREFIX + mapper.writeValueAsString(payload), source);
    }

    public static List<Map<String, Object>> decodeAnthropicOutput(ObjectMapper mapper, Message message, String source,
        boolean allowUnsigned) {
        JsonNode items = decodeOutput(mapper, message, source, ANTHROPIC_BLOCKS_PREFIX);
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

    /** 将 OpenAI Responses 响应中的 reasoning 输出项列表编码保存，供后续轮次回放。 */
    public static String encodeOpenAiReasoningItems(ObjectMapper mapper, List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        return OPENAI_REASONING_PREFIX + mapper.writeValueAsString(items);
    }

    /** 只存消息分段和调用顺序，正文及参数仍以 Message 为准，压缩过的正文不会被旧信封恢复。 */
    static String encodeOpenAiOutput(ObjectMapper mapper, List<Map<String, Object>> items, String text,
        List<ToolCall> calls, String source) {
        if (items.isEmpty()) {
            return "";
        }
        var payload = Map.of("items", items, "digest", outputDigest(mapper, text, calls));
        return bind(OPENAI_REASONING_PREFIX + mapper.writeValueAsString(payload), source);
    }

    private static String outputDigest(ObjectMapper mapper, String text, List<ToolCall> calls) {
        var arguments = calls.stream()
            .map(call -> List.of(call.callId(), call.name(), call.args() == null ? Map.of() : call.args())).toList();
        return Sha256.hex(mapper.writeValueAsBytes(CanonicalJson.ordered(List.of(text, arguments))));
    }

    static JsonNode decodeOpenAiOutput(ObjectMapper mapper, Message message, String source) {
        return decodeOutput(mapper, message, source, OPENAI_REASONING_PREFIX);
    }

    private static JsonNode decodeOutput(ObjectMapper mapper, Message message, String source, String prefix) {
        String stored = forSource(message.reasoningContent(), source);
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
            // 历史损坏或版本不同，保留可见消息和现存的工具链。
            return null;
        }
        return null;
    }

    /** 只读提取 Responses 推理项。发送请求时用 decodeOpenAiOutput 核对来源及附属消息。 */
    public static List<Map<String, Object>> decodeOpenAiReasoningItems(ObjectMapper mapper, String stored) {
        if (bound(stored)) {
            stored = unbound(stored);
        }
        if (stored == null || !stored.startsWith(OPENAI_REASONING_PREFIX)) {
            return List.of();
        }
        String raw = stored.substring(OPENAI_REASONING_PREFIX.length());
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

    private static String extractJsonText(String rawJson, boolean openAiFormat) {
        try {
            JsonNode array = new JsonMapper().readTree(rawJson);
            if (array != null && array.isObject()) {
                array = array.path("items");
            }
            if (array == null || !array.isArray()) {
                return "";
            }
            StringBuilder out = new StringBuilder();
            for (JsonNode item : array) {
                if (openAiFormat) {
                    boolean deepSeek = "deepseek_reasoning".equals(ModelHttp.text(item.get("type")));
                    if (!deepSeek && !"reasoning".equals(ModelHttp.text(item.get("type")))) {
                        continue;
                    }
                    JsonNode summary = item.path(deepSeek ? "content" : "summary");
                    if (summary.isArray()) {
                        for (JsonNode part : summary) {
                            if (!part.path("text").isString()
                                || (part.has("type") && !(deepSeek ? "reasoning_text" : "summary_text")
                                    .equals(ModelHttp.text(part.get("type"))))) {
                                continue;
                            }
                            String piece = part.path("text").asString();
                            if (!piece.isEmpty()) {
                                if (!out.isEmpty()) {
                                    out.append('\n');
                                }
                                out.append(piece);
                            }
                        }
                    }
                } else if ("thinking".equals(ModelHttp.text(item.get("type")))) {
                    String piece = ModelHttp.text(item.get("thinking"));
                    if (!piece.isEmpty()) {
                        if (!out.isEmpty()) {
                            out.append('\n');
                        }
                        out.append(piece);
                    }
                }
            }
            return out.toString();
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    /**
     * 跨模型/跨阶段切换时过滤对端模型不兼容的协议级推理块（Gemini {@code thoughtSignature}、
     * OpenAI Responses {@code reasoning.encrypted_content}、Anthropic 签名思考块及异源绑定信封），
     * 保留可见正文、工具调用与附件不变，避免对端返回 HTTP 400 或错误透传密文。
     */
    public static List<Message> stripIncompatibleForModelSwitch(List<Message> messages, ModelProfile targetProfile) {
        if (messages == null || messages.isEmpty()) {
            return messages;
        }
        boolean changed = false;
        List<Message> sanitized = new ArrayList<>(messages.size());
        for (Message msg : messages) {
            if (msg != null && "assistant".equals(msg.role())
                && hasOpaqueCrossModelReasoning(msg.reasoningContent(), targetProfile)) {
                sanitized.add(new Message(msg.role(), msg.content(), msg.toolCalls(), msg.toolCallId(),
                    msg.attachments(), msg.imagePositions(), ""));
                changed = true;
            } else {
                sanitized.add(msg);
            }
        }
        return changed ? List.copyOf(sanitized) : messages;
    }

    private static boolean hasOpaqueCrossModelReasoning(String stored, ModelProfile targetProfile) {
        if (stored == null || stored.isBlank()) {
            return false;
        }
        String payload = bound(stored) ? unbound(stored) : stored;
        if (payload.startsWith(GEMINI_THOUGHT_PREFIX) || payload.startsWith(OPENAI_REASONING_PREFIX)
            || payload.startsWith(ANTHROPIC_BLOCKS_PREFIX) || stored.startsWith(SOURCE_PREFIX)) {
            return true;
        }
        return targetProfile != null && (payload.contains("thoughtSignature") || payload.contains("encrypted_content"));
    }

    /** 跨模型切换时过滤不兼容协议推理块并按需追加单条模型切换提醒（避免内外包装重复注入）。 */
    static List<Message> prepareForModelSwitch(List<Message> messages, ModelProfile targetProfile, String targetModel) {
        List<Message> sanitized = stripIncompatibleForModelSwitch(messages, targetProfile);
        if (hasTrailingSwitchMarker(sanitized)) {
            return sanitized;
        }
        List<Message> outbound = new ArrayList<>(sanitized);
        outbound.add(Message.user(Message.MODEL_SWITCH_MARKER + " 模型已切换为 " + targetModel + "。按新模型继续，不要重做已完成的步骤。"));
        return outbound;
    }

    private static boolean hasTrailingSwitchMarker(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        Message last = messages.getLast();
        return "user".equals(last.role()) && last.content() != null
            && last.content().stripLeading().startsWith(Message.MODEL_SWITCH_MARKER);
    }

    /** 只估算可回放块，跳过本地来源摘要、正文位置和工具参数。Responses 的原生历史项可跨用户轮保留。 */
    static int replayTokens(Message message, String source, boolean includeThinking) {
        String stored = message.reasoningContent();
        if (stored == null || stored.isBlank()) {
            return 0;
        }
        boolean tagged = bound(stored);
        String raw = tagged ? (source == null ? unbound(stored) : forSource(stored, source)) : stored;
        boolean responses = raw.startsWith(OPENAI_REASONING_PREFIX);
        if (!includeThinking && !(tagged && responses)) {
            return 0;
        }
        if (!responses && !raw.startsWith(ANTHROPIC_BLOCKS_PREFIX)) {
            return TokenEstimate
                .of(raw.startsWith(GEMINI_THOUGHT_PREFIX) ? raw.substring(GEMINI_THOUGHT_PREFIX.length()) : raw);
        }
        try {
            String prefix = responses ? OPENAI_REASONING_PREFIX : ANTHROPIC_BLOCKS_PREFIX;
            JsonNode items;
            if (tagged) {
                // 预算预检还没有选定路由时，按原来源核对正文与调用摘要；发送前再校验实际路由。
                String origin = source == null ? stored.substring(SOURCE_PREFIX.length(), SOURCE_END) : source;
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
                        // 正文和本地工具已由 ContextComposition 计入。
                    }
                }
            }
            return tokens;
        } catch (RuntimeException ignored) {
            // 与协议解码保持一致，无法还原的信封不会下发。
            return 0;
        }
    }
}
