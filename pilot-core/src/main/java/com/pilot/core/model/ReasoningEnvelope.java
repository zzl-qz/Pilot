package com.pilot.core.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
    static final String ANTHROPIC_BLOCKS_PREFIX = "\u001e[pilot:anthropic-blocks]";
    static final String OPENAI_REASONING_PREFIX = "\u001e[pilot:openai-reasoning]";
    static final String GEMINI_THOUGHT_PREFIX = "\u001e[pilot:gemini-thought]";
    private static final JsonMapper FALLBACK_MAPPER = JsonMapper.builder().build();

    private ReasoningEnvelope() {
    }

    /** 提取适合界面展示及透传给 OpenAI 兼容层 {@code reasoning_content} 的纯人类可读推理文本。 */
    public static String displayText(String stored) {
        if (stored == null || stored.isEmpty()) {
            return "";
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
        return stored;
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

    /** 将 Anthropic 响应中的 thinking / redacted_thinking 块列表编码到单字符串字段中。 */
    public static String encodeAnthropicBlocks(ObjectMapper mapper, List<Map<String, Object>> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return "";
        }
        return ANTHROPIC_BLOCKS_PREFIX + mapper.writeValueAsString(blocks);
    }

    /** 将保存的 Anthropic 思考数据解码为可直接回传的 content 块列表（跳过非 Anthropic 协议的数据）。 */
    public static List<Map<String, Object>> decodeAnthropicBlocks(ObjectMapper mapper, String stored) {
        if (stored == null || !stored.startsWith(ANTHROPIC_BLOCKS_PREFIX)) {
            return List.of();
        }
        String raw = stored.substring(ANTHROPIC_BLOCKS_PREFIX.length());
        try {
            JsonNode array = mapper.readTree(raw);
            if (array == null || !array.isArray()) {
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode item : array) {
                String type = ModelHttp.text(item.get("type"));
                if ("thinking".equals(type)) {
                    String sig = ModelHttp.text(item.get("signature"));
                    if (!sig.isBlank()) {
                        Map<String, Object> block = new LinkedHashMap<>();
                        block.put("type", "thinking");
                        block.put("thinking", ModelHttp.text(item.get("thinking")));
                        block.put("signature", sig);
                        out.add(block);
                    }
                } else if ("redacted_thinking".equals(type)) {
                    String data = ModelHttp.text(item.get("data"));
                    if (!data.isBlank()) {
                        Map<String, Object> block = new LinkedHashMap<>();
                        block.put("type", "redacted_thinking");
                        block.put("data", data);
                        out.add(block);
                    }
                }
            }
            return List.copyOf(out);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    /** 将 OpenAI Responses 响应中的 reasoning 输出项列表编码保存，供后续轮次回放。 */
    public static String encodeOpenAiReasoningItems(ObjectMapper mapper, List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        return OPENAI_REASONING_PREFIX + mapper.writeValueAsString(items);
    }

    /** 将保存的 OpenAI Responses 推理项解码为 input 数组元素（跳过非 OpenAI 协议的数据）。 */
    public static List<Map<String, Object>> decodeOpenAiReasoningItems(ObjectMapper mapper, String stored) {
        if (stored == null || !stored.startsWith(OPENAI_REASONING_PREFIX)) {
            return List.of();
        }
        String raw = stored.substring(OPENAI_REASONING_PREFIX.length());
        try {
            JsonNode array = mapper.readTree(raw);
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
            if (array == null || !array.isArray()) {
                return "";
            }
            StringBuilder out = new StringBuilder();
            for (JsonNode item : array) {
                if (openAiFormat) {
                    JsonNode summary = item.path("summary");
                    if (summary.isArray()) {
                        for (JsonNode part : summary) {
                            String piece = ModelHttp.text(part.get("text"));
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
}
