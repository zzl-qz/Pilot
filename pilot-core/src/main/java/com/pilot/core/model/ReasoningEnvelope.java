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
 *   <li>Anthropic 单块非空思考继续沿用 {@code text + \u001e + signature}（与历史 SQLite 记录兼容）；</li>
 *   <li>Anthropic 多块思考、空文本带签名思考或 {@code redacted_thinking} 编码为结构化块数组，杜绝签名拼接损坏或丢失；</li>
 *   <li>OpenAI Responses 推理项保留 {@code id}/{@code summary}/{@code encrypted_content} 供无状态多轮回放；</li>
 *   <li>{@link #displayText(String)} 始终剥离签名与加密密文，防止原始 {@code \u001e} 或密文泄露到界面或切换后的其他供应商。</li>
 * </ul>
 */
public final class ReasoningEnvelope {
    /** 兼容既有单块 Anthropic 思考正文与签名的分隔符。 */
    public static final String THINKING_SPLIT = "\u001e";
    static final String ANTHROPIC_BLOCKS_PREFIX = "\u001e[pilot:anthropic-blocks]";
    static final String OPENAI_REASONING_PREFIX = "\u001e[pilot:openai-reasoning]";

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
        int split = stored.indexOf(THINKING_SPLIT);
        if (split >= 0) {
            return stored.substring(0, split);
        }
        return stored;
    }

    /** 将 Anthropic 响应中的 thinking / redacted_thinking 块列表编码到单字符串字段中。 */
    public static String encodeAnthropicBlocks(ObjectMapper mapper, List<Map<String, Object>> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return "";
        }
        if (blocks.size() == 1) {
            Map<String, Object> only = blocks.getFirst();
            if ("thinking".equals(only.get("type"))) {
                String text = only.get("thinking") == null ? "" : String.valueOf(only.get("thinking"));
                String sig = only.get("signature") == null ? "" : String.valueOf(only.get("signature"));
                if (!text.isEmpty() && !sig.isBlank() && !text.contains(THINKING_SPLIT)) {
                    return text + THINKING_SPLIT + sig;
                }
            }
        }
        return ANTHROPIC_BLOCKS_PREFIX + mapper.writeValueAsString(blocks);
    }

    /** 将保存的 Anthropic 思考数据解码为可直接回传的 content 块列表（跳过非 Anthropic 协议的数据）。 */
    public static List<Map<String, Object>> decodeAnthropicBlocks(ObjectMapper mapper, String stored) {
        if (stored == null || stored.isEmpty() || stored.startsWith(OPENAI_REASONING_PREFIX)) {
            return List.of();
        }
        if (stored.startsWith(ANTHROPIC_BLOCKS_PREFIX)) {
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
        int split = stored.indexOf(THINKING_SPLIT);
        if (split < 0 || split == stored.length() - 1) {
            return List.of();
        }
        String sig = stored.substring(split + THINKING_SPLIT.length());
        if (sig.isBlank()) {
            return List.of();
        }
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "thinking");
        block.put("thinking", stored.substring(0, split));
        block.put("signature", sig);
        return List.of(block);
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
