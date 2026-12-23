package com.pilot.core.model;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.provider.WireMiddleware;
import com.pilot.kit.provider.model.WireMessage;
import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireToolCall;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 外部 LLM 出站 DLP（Data Loss Prevention）门禁。
 *
 * <p>在请求体序列化发往远端 LLM 前执行轻量级明文凭据扫描与确定性脱敏/阻断：
 * <ul>
 *   <li>支持 {@code redact}（默认）/ {@code block} / {@code off} 三种模式，由环境变量
 *       {@code PILOT_OUTBOUND_DLP_MODE}（或系统属性 {@code pilot.outbound.dlp.mode}）控制；</li>
 *   <li>仅对非回环远端端点生效，本机 {@code 127.0.0.1}/{@code localhost}/{@code ::1} 服务零干扰放行；</li>
 *   <li>严格守住 KV-Cache 前缀稳定性（ADR-108）：不篡改冻结的顶层系统指令（{@code system} / {@code instructions} /
 *       {@code systemInstruction}）、工具定义（{@code tools}）以及首条冻结系统消息，且脱敏占位符完全确定性。</li>
 * </ul>
 */
public final class OutboundDlpGate {
    private static final Logger LOGGER = LoggerFactory.getLogger(OutboundDlpGate.class);

    public static final String ENV_MODE = "PILOT_OUTBOUND_DLP_MODE";
    public static final String PROP_MODE = "pilot.outbound.dlp.mode";

    /** 顶层冻结前缀与控制字段：不参与出站正文脱敏，保障跨协议 KV-Cache 字节级前缀稳定。 */
    private static final Set<String> FROZEN_TOP_LEVEL_KEYS = Set.of("system", "instructions", "systemInstruction",
        "system_instruction", "tools", "tool_choice", "toolConfig", "model", "prompt_cache_key", "metadata");
    /** 会话消息数组字段名（OpenAI Chat / Anthropic / OpenAI Responses）。 */
    private static final Set<String> MESSAGE_LIST_KEYS = Set.of("messages", "input");
    /** 协议内部不透明签名或加密回放字段：不扫描以免破坏厂商校验。 */
    private static final Set<String> OPAQUE_REPLAY_KEYS =
        Set.of("signature", "thoughtsignature", "thought_signature", "encrypted_content");

    public enum Mode {
        REDACT, BLOCK, OFF
    }

    public record GateResult(Object payload, boolean triggered, Mode mode, int hitCount, Set<String> categories) {
    }

    private static volatile Mode modeOverride;

    private OutboundDlpGate() {
    }

    /** 供测试或受控运行时覆写模式；传 {@code null} 恢复按系统属性与环境变量解析。 */
    public static void setModeOverride(Mode mode) {
        modeOverride = mode;
    }

    /** 解析当前生效的出站 DLP 模式，默认 {@link Mode#REDACT}；非法配置 fail-closed 回落 {@link Mode#REDACT}。 */
    public static Mode resolveMode() {
        Mode override = modeOverride;
        if (override != null) {
            return override;
        }
        String raw = System.getProperty(PROP_MODE);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(ENV_MODE);
        }
        return parseMode(raw);
    }

    public static Mode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return Mode.REDACT;
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "redact" -> Mode.REDACT;
            case "block" -> Mode.BLOCK;
            case "off", "disabled", "none" -> Mode.OFF;
            default -> {
                LOGGER.warn("无效的 {} 配置值「{}」，按 fail-closed 回落为 redact 模式", ENV_MODE, normalized);
                yield Mode.REDACT;
            }
        };
    }

    /** 判断端点是否指向本机回环地址（{@code localhost}、{@code 127.0.0.0/8}、{@code ::1}）；零 DNS 查询。 */
    public static boolean isLoopbackEndpoint(URI endpoint) {
        if (endpoint == null) {
            return false;
        }
        String host = endpoint.getHost();
        if (host == null || host.isBlank()) {
            return false;
        }
        String normalized = host.strip().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]") && normalized.length() > 2) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        if ("localhost".equals(normalized) || normalized.endsWith(".localhost")) {
            return true;
        }
        if ("::1".equals(normalized) || "0:0:0:0:0:0:0:1".equals(normalized) || "::ffff:127.0.0.1".equals(normalized)
            || "0:0:0:0:0:ffff:127.0.0.1".equals(normalized)) {
            return true;
        }
        return isIpv4Loopback(normalized);
    }

    /** 对即将发往外部模型的 JSON 请求体对象执行出站 DLP 检查（不修改调用方入参）。 */
    public static Object guard(URI endpoint, Object payload) {
        return evaluate(endpoint, payload, resolveMode()).payload();
    }

    /** 使用显式模式评估并脱敏/阻断请求体（不修改调用方入参）。 */
    public static GateResult evaluate(URI endpoint, Object payload, Mode mode) {
        Mode effectiveMode = mode == null ? Mode.REDACT : mode;
        if (effectiveMode == Mode.OFF || payload == null || isLoopbackEndpoint(endpoint)) {
            return new GateResult(payload, false, effectiveMode, 0, Set.of());
        }
        ScanContext ctx = new ScanContext();
        Object sanitized = sanitizeTopLevel(payload, ctx);
        if (ctx.hits == 0) {
            return new GateResult(payload, false, effectiveMode, 0, Set.of());
        }
        Set<String> categories = reportOrBlockHit(endpoint, effectiveMode, ctx);
        return new GateResult(sanitized, true, effectiveMode, ctx.hits, categories);
    }

    /** 为 {@link WireModelClient}（如 Gemini 原生协议）提供统一的出站 DLP 中间件。 */
    public static WireMiddleware wireMiddleware(URI endpoint) {
        return (request, sink, next) -> next.proceed(guardWireRequest(endpoint, request, resolveMode()), sink);
    }

    static WireRequest guardWireRequest(URI endpoint, WireRequest request, Mode mode) {
        Mode effectiveMode = mode == null ? Mode.REDACT : mode;
        if (effectiveMode == Mode.OFF || request == null || isLoopbackEndpoint(endpoint)) {
            return request;
        }
        ScanContext ctx = new ScanContext();
        List<WireMessage> messages = request.getMessages();
        List<WireMessage> updated = null;
        for (int i = 0; i < messages.size(); i++) {
            WireMessage msg = messages.get(i);
            // 首条系统指令保持原样，守住 KV-Cache 前缀稳定性（ADR-108）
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
        if (ctx.hits == 0) {
            return request;
        }
        reportOrBlockHit(endpoint, effectiveMode, ctx);
        return new WireRequest(request.getModel(), updated == null ? messages : List.copyOf(updated),
            request.getTools(), request.getTimeout(), request.getIdleTimeout(), request.getAttributes());
    }

    private static Set<String> reportOrBlockHit(URI endpoint, Mode effectiveMode, ScanContext ctx) {
        Set<String> categories = Set.copyOf(ctx.categories);
        String safeEndpoint = sanitizeEndpoint(endpoint);
        if (effectiveMode == Mode.BLOCK) {
            LOGGER.warn("出站 DLP 门禁已阻断发往 {} 的模型请求（mode=block, hits={}, categories={}）", safeEndpoint, ctx.hits,
                categories);
            throw new ModelClientException(ModelFailureKind.PERMANENT,
                "出站 DLP 门禁已阻断发往外部模型的请求（endpoint=" + safeEndpoint + "，检测到 " + ctx.hits + " 处疑似明文凭据，类别="
                    + String.join(",", categories) + "）。请移除凭据，或调整 " + ENV_MODE + "=redact/off。");
        }
        LOGGER.warn("出站 DLP 门禁已对发往 {} 的模型请求执行脱敏（mode=redact, hits={}, categories={}）", safeEndpoint, ctx.hits,
            categories);
        return categories;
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
                    (Map<String, Object>)cleanArgsObj, call.getThoughtSignature()));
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

    private static Object sanitizeTopLevel(Object payload, ScanContext ctx) {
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
            ObjectNode obj = (ObjectNode)node;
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
            ArrayNode arr = (ArrayNode)node;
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
        ctx.hits += scan.hitCount();
        ctx.categories.addAll(scan.categories());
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

    private static boolean isIpv4Loopback(String host) {
        if (!host.startsWith("127.")) {
            return false;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            int value = 0;
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
                value = value * 10 + (c - '0');
            }
            if (value > 255) {
                return false;
            }
        }
        return true;
    }

    private static String sanitizeEndpoint(URI endpoint) {
        if (endpoint == null) {
            return "unknown";
        }
        try {
            return new URI(endpoint.getScheme(), null, endpoint.getHost(), endpoint.getPort(), endpoint.getPath(), null,
                null).toString();
        } catch (Exception ignored) {
            String host = endpoint.getHost();
            return host == null || host.isBlank() ? "remote" : host;
        }
    }

    private static final class ScanContext {
        private int hits;
        private final Set<String> categories = new LinkedHashSet<>();
    }
}
