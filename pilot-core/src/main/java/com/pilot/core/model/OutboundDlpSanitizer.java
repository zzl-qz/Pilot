package com.pilot.core.model;

import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.provider.model.WireMessage;
import com.pilot.kit.provider.model.WireToolCall;
import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 出站 DLP 门禁的结构化请求体与 Wire 消息遍历脱敏器：
 * 保持顶层冻结前缀、首条系统指令、图片 Base64 与不透明协议签名块原样不变，仅对变更路径按需写时拷贝
 */
final class OutboundDlpSanitizer {

    // 顶层冻结前缀与控制字段：不参与出站正文脱敏，保障跨协议 KV-Cache 字节级前缀稳定
    private static final Set<String> FROZEN_TOP_LEVEL_KEYS = Set.of("system", "instructions", "systemInstruction",
            "system_instruction", "tools", "tool_choice", "toolConfig", "model", "prompt_cache_key", "metadata");
    // 会话消息数组字段名（OpenAI Chat / Anthropic / OpenAI Responses）
    private static final Set<String> MESSAGE_LIST_KEYS = Set.of("messages", "input");
    // 协议内部不透明签名或加密回放字段：不扫描以免破坏厂商校验
    private static final Set<String> OPAQUE_REPLAY_KEYS =
            Set.of("signature", "thoughtsignature", "thought_signature", "encrypted_content");

    @Getter
    static class ScanContext {
        private int hits; // 累计命中的明文凭据数量
        private final Set<String> categories = new LinkedHashSet<>(); // 命中的凭据类别集合

        void record(int count, Set<String> foundCategories) {
            hits += count;
            categories.addAll(foundCategories);
        }
    }

    private OutboundDlpSanitizer() {
    }

    /**
     * 扫描并按需脱敏顶层请求体对象（保留冻结系统指令与工具定义字段）
     */
    static Object sanitizeTopLevel(Object payload, ScanContext ctx) {
        if (!(payload instanceof Map<?, ?> map)) {
            return sanitizeValue(payload, ctx);
        }
        Map<Object, Object> copy = null;
        int index = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object original = entry.getValue();
            Object sanitized;
            if (FROZEN_TOP_LEVEL_KEYS.contains(key)) {
                sanitized = original;
            } else if (MESSAGE_LIST_KEYS.contains(key) && original instanceof List<?> list) {
                sanitized = sanitizeMessageList(list, ctx);
            } else {
                sanitized = sanitizeValue(original, ctx);
            }
            if (sanitized != original && copy == null) {
                copy = copyPrefixEntries(map, index);
            }
            if (copy != null) {
                copy.put(entry.getKey(), sanitized);
            }
            index++;
        }
        return copy == null ? payload : copy;
    }

    /**
     * 扫描并按需脱敏 WireMessage 列表（首条系统指令保持原样，守住 KV-Cache 前缀稳定性）
     */
    static List<WireMessage> sanitizeWireMessages(List<WireMessage> messages, ScanContext ctx) {
        List<WireMessage> updated = null;
        for (int i = 0; i < messages.size(); i++) {
            WireMessage msg = messages.get(i);
            if (i == 0 && isSystemRole(msg.getRole())) {
                if (updated != null) {
                    updated.add(msg);
                }
                continue;
            }
            WireMessage cleanMsg = sanitizeWireMessage(msg, ctx);
            if (cleanMsg != msg && updated == null) {
                updated = new ArrayList<>(messages.size());
                for (int j = 0; j < i; j++) {
                    updated.add(messages.get(j));
                }
            }
            if (updated != null) {
                updated.add(cleanMsg);
            }
        }
        return updated == null ? messages : List.copyOf(updated);
    }

    @SuppressWarnings("unchecked")
    private static WireMessage sanitizeWireMessage(WireMessage msg, ScanContext ctx) {
        String cleanContent = sanitizeString(msg.getContent(), ctx);
        boolean changed = !cleanContent.equals(msg.getContent());
        List<WireToolCall> calls = msg.getToolCalls();
        List<WireToolCall> updatedCalls = null;
        for (int i = 0; i < calls.size(); i++) {
            WireToolCall call = calls.get(i);
            Object cleanArgsObj = sanitizeValue(call.getArgs(), ctx);
            if (cleanArgsObj != call.getArgs()) {
                if (updatedCalls == null) {
                    updatedCalls = new ArrayList<>(calls.size());
                    for (int j = 0; j < i; j++) {
                        updatedCalls.add(calls.get(j));
                    }
                }
                updatedCalls.add(new WireToolCall(call.getCallId(), call.getName(),
                        (Map<String, Object>) cleanArgsObj, call.getThoughtSignature()));
                changed = true;
            } else if (updatedCalls != null) {
                updatedCalls.add(call);
            }
        }
        if (!changed) {
            return msg;
        }
        return new WireMessage(msg.getRole(), cleanContent,
                updatedCalls == null ? calls : List.copyOf(updatedCalls), msg.getToolCallId(), msg.getReasoning(),
                msg.getAttachments());
    }

    private static List<?> sanitizeMessageList(List<?> messages, ScanContext ctx) {
        List<Object> copy = null;
        for (int i = 0; i < messages.size(); i++) {
            Object item = messages.get(i);
            Object sanitized = i == 0 && isFrozenSystemMessage(item) ? item : sanitizeValue(item, ctx);
            if (sanitized != item && copy == null) {
                copy = new ArrayList<>(messages.size());
                for (int j = 0; j < i; j++) {
                    copy.add(messages.get(j));
                }
            }
            if (copy != null) {
                copy.add(sanitized);
            }
        }
        return copy == null ? messages : copy;
    }

    private static boolean isFrozenSystemMessage(Object item) {
        if (item instanceof Map<?, ?> map) {
            Object role = map.get("role");
            return role instanceof String text && isSystemRole(text);
        }
        if (item instanceof JsonNode node && node.isObject()) {
            JsonNode role = node.get("role");
            return role != null && role.isString() && isSystemRole(role.asString());
        }
        return false;
    }

    private static boolean isSystemRole(String role) {
        if (role == null) {
            return false;
        }
        String lower = role.strip().toLowerCase(Locale.ROOT);
        return "system".equals(lower) || "developer".equals(lower);
    }

    private static Object sanitizeValue(Object value, ScanContext ctx) {
        if (value == null) {
            return null;
        }
        if (value instanceof String text) {
            return sanitizeString(text, ctx);
        }
        if (value instanceof Map<?, ?> map) {
            return sanitizeMap(map, ctx);
        }
        if (value instanceof List<?> list) {
            return sanitizeList(list, ctx);
        }
        if (value instanceof JsonNode node) {
            return sanitizeJsonNode(node, ctx);
        }
        return value;
    }

    private static Object sanitizeMap(Map<?, ?> map, ScanContext ctx) {
        Map<Object, Object> copy = null;
        int index = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object original = entry.getValue();
            Object sanitized = shouldSkipMapField(key, original, map) ? original : sanitizeValue(original, ctx);
            if (sanitized != original && copy == null) {
                copy = copyPrefixEntries(map, index);
            }
            if (copy != null) {
                copy.put(entry.getKey(), sanitized);
            }
            index++;
        }
        return copy == null ? map : copy;
    }

    private static Object sanitizeList(List<?> list, ScanContext ctx) {
        List<Object> copy = null;
        for (int i = 0; i < list.size(); i++) {
            Object original = list.get(i);
            Object sanitized = sanitizeValue(original, ctx);
            if (sanitized != original && copy == null) {
                copy = new ArrayList<>(list.size());
                for (int j = 0; j < i; j++) {
                    copy.add(list.get(j));
                }
            }
            if (copy != null) {
                copy.add(sanitized);
            }
        }
        return copy == null ? list : copy;
    }

    private static JsonNode sanitizeJsonNode(JsonNode node, ScanContext ctx) {
        if (node.isString()) {
            String original = node.asString();
            String clean = sanitizeString(original, ctx);
            return clean.equals(original) ? node : JsonNodeFactory.instance.stringNode(clean);
        }
        if (node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            ObjectNode copy = null;
            for (String field : obj.propertyNames()) {
                JsonNode child = obj.get(field);
                JsonNode clean = shouldSkipJsonField(field, child, obj) ? child : sanitizeJsonNode(child, ctx);
                if (clean != child) {
                    if (copy == null) {
                        copy = obj.deepCopy();
                    }
                    copy.set(field, clean);
                }
            }
            return copy == null ? node : copy;
        }
        if (node.isArray()) {
            ArrayNode arr = (ArrayNode) node;
            ArrayNode copy = null;
            for (int i = 0; i < arr.size(); i++) {
                JsonNode child = arr.get(i);
                JsonNode clean = sanitizeJsonNode(child, ctx);
                if (clean != child) {
                    if (copy == null) {
                        copy = arr.deepCopy();
                    }
                    copy.set(i, clean);
                }
            }
            return copy == null ? node : copy;
        }
        return node;
    }

    private static boolean shouldSkipMapField(String key, Object value, Map<?, ?> parent) {
        String lower = key.toLowerCase(Locale.ROOT);
        if (OPAQUE_REPLAY_KEYS.contains(lower)) {
            return true;
        }
        if ("thinking".equals(lower) && isAnthropicThinkingBlock(parent)) {
            return true;
        }
        if ("url".equals(lower) && value instanceof String text && text.startsWith("data:image/")) {
            return true;
        }
        if ("data".equals(lower)) {
            Object type = parent.get("type");
            if ("base64".equals(type) || "redacted_thinking".equals(type)) {
                return true;
            }
            return parent.containsKey("mimeType") || parent.containsKey("mime_type")
                    || parent.containsKey("media_type");
        }
        return false;
    }

    private static boolean shouldSkipJsonField(String key, JsonNode value, ObjectNode parent) {
        String lower = key.toLowerCase(Locale.ROOT);
        if (OPAQUE_REPLAY_KEYS.contains(lower)) {
            return true;
        }
        if ("thinking".equals(lower) && isAnthropicThinkingJsonBlock(parent)) {
            return true;
        }
        if ("url".equals(lower) && value != null && value.isString() && value.asString().startsWith("data:image/")) {
            return true;
        }
        if ("data".equals(lower)) {
            String type = parent.path("type").asString("");
            if ("base64".equals(type) || "redacted_thinking".equals(type)) {
                return true;
            }
            return parent.has("mimeType") || parent.has("mime_type") || parent.has("media_type");
        }
        return false;
    }

    private static boolean isAnthropicThinkingBlock(Map<?, ?> parent) {
        if ("thinking".equals(parent.get("type"))) {
            return true;
        }
        return parent.get("signature") instanceof String sig && !sig.isBlank();
    }

    private static boolean isAnthropicThinkingJsonBlock(ObjectNode parent) {
        if ("thinking".equals(parent.path("type").asString(""))) {
            return true;
        }
        JsonNode sig = parent.get("signature");
        return sig != null && sig.isString() && !sig.asString("").isBlank();
    }

    private static String sanitizeString(String text, ScanContext ctx) {
        if (text == null || text.length() < 8) {
            return text;
        }
        SecretScrubber.OutboundScanResult scan = SecretScrubber.scrubForOutbound(text);
        if (scan.hitCount() <= 0) {
            return text;
        }
        ctx.record(scan.hitCount(), scan.categories());
        return scan.text();
    }

    private static Map<Object, Object> copyPrefixEntries(Map<?, ?> source, int count) {
        Map<Object, Object> copy = new LinkedHashMap<>(source.size());
        int copied = 0;
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (copied >= count) {
                break;
            }
            copy.put(entry.getKey(), entry.getValue());
            copied++;
        }
        return copy;
    }
}
