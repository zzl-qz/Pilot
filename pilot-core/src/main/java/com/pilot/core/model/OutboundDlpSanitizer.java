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

        // 按需写时拷贝：冻结的系统指令/工具字段直接放行，消息数组走首条冻结扫描，无命中时零分配返回原对象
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
            WireMessage cleanMsg = i == 0 && isSystemRole(msg.getRole()) ? msg : sanitizeWireMessage(msg, ctx);
            if (cleanMsg != msg && updated == null) updated = copyPrefixList(messages, i);
            if (updated != null) updated.add(cleanMsg);
        }
        return updated == null ? messages : List.copyOf(updated);
    }

    // 扫描并脱敏单条 WireMessage 的文本正文与工具调用入参，未改动时复用原对象
    private static WireMessage sanitizeWireMessage(WireMessage msg, ScanContext ctx) {
        String cleanContent = sanitizeString(msg.getContent(), ctx);
        boolean changed = !cleanContent.equals(msg.getContent());
        List<WireToolCall> calls = msg.getToolCalls();
        List<WireToolCall> updatedCalls = sanitizeWireToolCalls(calls, ctx);
        if (!changed && updatedCalls == calls) return msg;
        return new WireMessage(msg.getRole(), cleanContent, updatedCalls, msg.getToolCallId(), msg.getReasoning(),
                msg.getAttachments());
    }

    // 扫描 WireToolCall 参数表（不动 thoughtSignature，防止破坏签名校验）
    @SuppressWarnings("unchecked")
    private static List<WireToolCall> sanitizeWireToolCalls(List<WireToolCall> calls, ScanContext ctx) {
        List<WireToolCall> updated = null;
        for (int i = 0; i < calls.size(); i++) {
            WireToolCall call = calls.get(i);
            Object cleanArgsObj = sanitizeValue(call.getArgs(), ctx);
            WireToolCall cleanCall = cleanArgsObj == call.getArgs() ? call
                    : new WireToolCall(call.getCallId(), call.getName(),
                            (Map<String, Object>) cleanArgsObj, call.getThoughtSignature());
            if (cleanCall != call && updated == null) updated = copyPrefixList(calls, i);
            if (updated != null) updated.add(cleanCall);
        }
        return updated == null ? calls : List.copyOf(updated);
    }

    // 扫描 messages / input 列表：首条 system/developer 保持原样守住前缀缓存，其余逐条脱敏
    private static List<?> sanitizeMessageList(List<?> messages, ScanContext ctx) {
        List<Object> copy = null;
        for (int i = 0; i < messages.size(); i++) {
            Object item = messages.get(i);
            Object sanitized = i == 0 && isFrozenSystemMessage(item) ? item : sanitizeValue(item, ctx);
            if (sanitized != item && copy == null) copy = copyPrefixList(messages, i);
            if (copy != null) copy.add(sanitized);
        }
        return copy == null ? messages : copy;
    }

    // 判断消息对象是不是首条应冻结的 system 或 developer 角色消息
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

    // 按值类型分发递归脱敏（String / Map / List / JsonNode），其他标量直接透传
    private static Object sanitizeValue(Object value, ScanContext ctx) {
        if (value == null) {
            return null;
        }

        // 分别处理字符串、集合映射和 Jackson 树节点，数字布尔等原生标量无需扫描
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

    // 写时拷贝脱敏 Map：跳过不透明签名、图片 Base64 与 thinking 块，其余递归脱敏
    private static Object sanitizeMap(Map<?, ?> map, ScanContext ctx) {
        Map<Object, Object> copy = null;
        int index = 0;

        // 仅在真正有字段被脱敏替换时才延迟分配新 LinkedHashMap 并补拷前半截条目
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

    // 写时拷贝脱敏 List：全部元素未变时直接返回原列表引用
    private static Object sanitizeList(List<?> list, ScanContext ctx) {
        List<Object> copy = null;
        for (int i = 0; i < list.size(); i++) {
            Object original = list.get(i);
            Object sanitized = sanitizeValue(original, ctx);
            if (sanitized != original && copy == null) copy = copyPrefixList(list, i);
            if (copy != null) copy.add(sanitized);
        }
        return copy == null ? list : copy;
    }

    // 递归脱敏 Jackson JsonNode（文本节点、对象节点与数组节点）
    private static JsonNode sanitizeJsonNode(JsonNode node, ScanContext ctx) {
        if (node.isString()) {
            String original = node.asString();
            String clean = sanitizeString(original, ctx);
            return clean.equals(original) ? node : JsonNodeFactory.instance.stringNode(clean);
        }
        if (node.isObject()) return sanitizeObjectNode((ObjectNode) node, ctx);
        if (node.isArray()) return sanitizeArrayNode((ArrayNode) node, ctx);
        return node;
    }

    // 写时拷贝脱敏 ObjectNode，跳过签名、密文与图片 Base64 字段
    private static JsonNode sanitizeObjectNode(ObjectNode obj, ScanContext ctx) {
        ObjectNode copy = null;
        for (String field : obj.propertyNames()) {
            JsonNode child = obj.get(field);
            JsonNode clean = shouldSkipJsonField(field, child, obj) ? child : sanitizeJsonNode(child, ctx);
            if (clean == child) continue;
            if (copy == null) copy = obj.deepCopy();
            copy.set(field, clean);
        }
        return copy == null ? obj : copy;
    }

    // 写时拷贝脱敏 ArrayNode，无变更时返回原节点
    private static JsonNode sanitizeArrayNode(ArrayNode arr, ScanContext ctx) {
        ArrayNode copy = null;
        for (int i = 0; i < arr.size(); i++) {
            JsonNode child = arr.get(i);
            JsonNode clean = sanitizeJsonNode(child, ctx);
            if (clean == child) continue;
            if (copy == null) copy = arr.deepCopy();
            copy.set(i, clean);
        }
        return copy == null ? arr : copy;
    }

    // 签名、密文和图片编码一旦被替换就无法再用，这几类字段需要单独识别
    private static boolean shouldSkipMapField(String key, Object value, Map<?, ?> parent) {
        String lower = key.toLowerCase(Locale.ROOT);
        if (OPAQUE_REPLAY_KEYS.contains(lower)) return true;
        if ("thinking".equals(lower) && isAnthropicThinkingBlock(parent)) return true;
        if ("url".equals(lower) && value instanceof String text && text.startsWith("data:image/")) return true;
        if (!"data".equals(lower)) return false;
        Object type = parent.get("type");
        if ("base64".equals(type) || "redacted_thinking".equals(type)) return true;
        return parent.containsKey("mimeType") || parent.containsKey("mime_type") || parent.containsKey("media_type");
    }

    // 与 shouldSkipMapField 口径一致的 ObjectNode 豁免判断
    private static boolean shouldSkipJsonField(String key, JsonNode value, ObjectNode parent) {
        String lower = key.toLowerCase(Locale.ROOT);
        if (OPAQUE_REPLAY_KEYS.contains(lower)) return true;
        if ("thinking".equals(lower) && isAnthropicThinkingJsonBlock(parent)) return true;
        if ("url".equals(lower) && value != null && value.isString() && value.asString().startsWith("data:image/")) {
            return true;
        }
        if (!"data".equals(lower)) return false;
        String type = parent.path("type").asString("");
        if ("base64".equals(type) || "redacted_thinking".equals(type)) return true;
        return parent.has("mimeType") || parent.has("mime_type") || parent.has("media_type");
    }

    // 判断父 Map 是否为 Anthropic 带签名的思考块（修改 thinking 文本会让服务端签名校验 400）
    private static boolean isAnthropicThinkingBlock(Map<?, ?> parent) {
        if ("thinking".equals(parent.get("type"))) {
            return true;
        }
        return parent.get("signature") instanceof String sig && !sig.isBlank();
    }

    // 与 isAnthropicThinkingBlock 一致的 JsonNode 判断
    private static boolean isAnthropicThinkingJsonBlock(ObjectNode parent) {
        if ("thinking".equals(parent.path("type").asString(""))) {
            return true;
        }
        JsonNode sig = parent.get("signature");
        return sig != null && sig.isString() && !sig.asString("").isBlank();
    }

    // 对单个字符串跑出站密钥扫描，命中时累加计数与类别并返回打码后文本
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

    // 写时拷贝辅助：把原列表前 count 个未变更元素先拷进新列表
    private static <T> List<T> copyPrefixList(List<? extends T> source, int count) {
        List<T> copy = new ArrayList<>(source.size());
        for (int j = 0; j < count; j++) {
            copy.add(source.get(j));
        }
        return copy;
    }

    // 写时拷贝辅助：把原 Map 前 count 个未变更键值对先拷进新 LinkedHashMap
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
