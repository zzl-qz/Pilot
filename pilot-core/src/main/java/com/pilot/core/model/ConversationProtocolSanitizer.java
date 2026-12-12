package com.pilot.core.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.util.Sha256;
import com.pilot.kit.wire.Jsons;

/**
 * 跨模型会话协议清洗器（借鉴 Pi {@code pi-ai} 的跨厂商会话变换策略）：
 * <ul>
 *   <li>跨供应商切换时按目标协议规范确定性归一化 {@code tool_call_id}（剥离 OpenAI Responses 复合 ID、
 *   Anthropic {@code ^[a-zA-Z0-9_-]{1,64}$} 与 OpenAI Chat {@code <= 40} 字符上限），合法 ID 原样保留以保护 KV 缓存；</li>
 *   <li>同步重映射助手 {@code toolCalls}、后续 {@code tool} 结果 {@code toolCallId} 及 {@link ReasoningEnvelope}
 *   中的 Gemini {@code thoughtSignature} 键；</li>
 *   <li>按轮次顺序扫描并修复中断/残缺工具调用，丢弃无归属的孤儿工具结果，防止切换供应商或压缩后触发 HTTP 400。</li>
 * </ul>
 */
public final class ConversationProtocolSanitizer {
    /** 合成中断错误结果前缀：匹配 {@code ToolResults.isError} 与 Anthropic {@code is_error=true} 约定。 */
    static final String INTERRUPTED_TOOL_ERROR = "ERROR: [工具执行被中断，未产生结果]";
    private static final int OPENAI_MAX_ID_LENGTH = 40;
    private static final int ANTHROPIC_MAX_ID_LENGTH = 64;
    private static final int HASH_SUFFIX_LENGTH = 8;

    public enum ProviderKind {
        OPENAI_CHAT, OPENAI_RESPONSES, ANTHROPIC, GEMINI, GENERIC
    }

    private ConversationProtocolSanitizer() {
    }

    /** 按目标供应商协议清洗消息序列：归一化工具调用 ID 并修复中断或孤立的工具调用/结果对。 */
    public static List<Message> sanitize(List<Message> messages, ProviderKind target) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        ProviderKind kind = target == null ? ProviderKind.GENERIC : target;
        List<Message> rebuilt = new ArrayList<>(messages.size());
        Map<String, String> usedIdOwners = new HashMap<>();
        Map<String, String> openTurnIdMap = new LinkedHashMap<>();
        Set<String> pendingCallIds = new LinkedHashSet<>();
        boolean changed = false;

        for (Message msg : messages) {
            if ("tool".equals(msg.role())) {
                Message matched = matchPendingToolResult(msg, openTurnIdMap, pendingCallIds);
                if (matched == null) {
                    changed = true;
                    continue;
                }
                if (matched != msg) {
                    changed = true;
                }
                rebuilt.add(matched);
                continue;
            }
            if (!pendingCallIds.isEmpty()) {
                flushInterruptedErrors(rebuilt, pendingCallIds);
                openTurnIdMap.clear();
                changed = true;
            }
            if ("assistant".equals(msg.role()) && msg.hasToolCalls()) {
                Message normalized = normalizeAssistantTurn(msg, kind, usedIdOwners, openTurnIdMap, pendingCallIds);
                if (normalized != msg) {
                    changed = true;
                }
                rebuilt.add(normalized);
            } else {
                rebuilt.add(msg);
            }
        }
        if (!pendingCallIds.isEmpty()) {
            flushInterruptedErrors(rebuilt, pendingCallIds);
            changed = true;
        }
        return changed ? List.copyOf(rebuilt) : messages;
    }

    private static void flushInterruptedErrors(List<Message> rebuilt, Set<String> pendingCallIds) {
        for (String missingId : pendingCallIds) {
            rebuilt.add(Message.tool(missingId, INTERRUPTED_TOOL_ERROR));
        }
        pendingCallIds.clear();
    }

    private static Message matchPendingToolResult(Message msg, Map<String, String> openTurnIdMap,
        Set<String> pendingCallIds) {
        if (pendingCallIds.isEmpty()) {
            return null;
        }
        String rawId = msg.toolCallId();
        if (rawId == null || rawId.isBlank()) {
            return null;
        }
        String mappedId = openTurnIdMap.get(rawId);
        if (mappedId == null && pendingCallIds.contains(rawId)) {
            mappedId = rawId;
        }
        if (mappedId == null || !pendingCallIds.remove(mappedId)) {
            return null;
        }
        if (mappedId.equals(rawId)) {
            return msg;
        }
        return new Message(msg.role(), msg.content(), msg.toolCalls(), mappedId, msg.attachments(),
            msg.imagePositions(), msg.reasoningContent());
    }

    private static Message normalizeAssistantTurn(Message msg, ProviderKind kind, Map<String, String> usedIdOwners,
        Map<String, String> openTurnIdMap, Set<String> pendingCallIds) {
        openTurnIdMap.clear();
        List<ToolCall> originalCalls = msg.toolCalls();
        List<ToolCall> normalizedCalls = new ArrayList<>(originalCalls.size());
        boolean callsChanged = false;
        for (ToolCall call : originalCalls) {
            String rawId = call.callId();
            if (rawId == null || rawId.isBlank() || openTurnIdMap.containsKey(rawId)) {
                callsChanged = true;
                continue;
            }
            String normId = normalizeId(rawId, kind, usedIdOwners);
            openTurnIdMap.put(rawId, normId);
            pendingCallIds.add(normId);
            if (!normId.equals(rawId)) {
                callsChanged = true;
                normalizedCalls.add(new ToolCall(normId, call.name(), call.args()));
            } else {
                normalizedCalls.add(call);
            }
        }
        String updatedReasoning = remapGeminiReasoning(msg.reasoningContent(), openTurnIdMap);
        boolean reasoningChanged = !updatedReasoning.equals(msg.reasoningContent());
        if (!callsChanged && !reasoningChanged) {
            return msg;
        }
        return new Message(msg.role(), msg.content(), List.copyOf(normalizedCalls), msg.toolCallId(), msg.attachments(),
            msg.imagePositions(), updatedReasoning);
    }

    private static String remapGeminiReasoning(String stored, Map<String, String> idMap) {
        if (stored == null || stored.isEmpty() || idMap.isEmpty()) {
            return stored == null ? "" : stored;
        }
        Map<String, String> signatures = ReasoningEnvelope.decodeGeminiSignatures(Jsons.mapper(), stored);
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
        String thinking = ReasoningEnvelope.displayText(stored);
        return ReasoningEnvelope.encodeGeminiThought(Jsons.mapper(), thinking, updated);
    }

    static String normalizeId(String rawId, ProviderKind kind, Map<String, String> usedIdOwners) {
        int maxLen = kind == ProviderKind.ANTHROPIC ? ANTHROPIC_MAX_ID_LENGTH : OPENAI_MAX_ID_LENGTH;
        String candidate = stripResponsesCompound(rawId);
        String cleaned;
        boolean needsHash;
        if (kind == ProviderKind.ANTHROPIC) {
            cleaned = sanitizeAnthropicChars(candidate);
            needsHash = cleaned.length() > maxLen;
        } else {
            StringBuilder sb = new StringBuilder(candidate.length());
            boolean hadUnsafe = false;
            for (int i = 0; i < candidate.length(); i++) {
                char c = candidate.charAt(i);
                if (Character.isWhitespace(c) || Character.isISOControl(c) || c == '|') {
                    sb.append('_');
                    hadUnsafe = true;
                } else {
                    sb.append(c);
                }
            }
            cleaned = sb.toString();
            needsHash = hadUnsafe || cleaned.length() > maxLen;
        }
        if (cleaned.isEmpty()) {
            cleaned = "call";
            needsHash = true;
        }
        String base = needsHash ? withHash(cleaned, rawId, maxLen) : cleaned;
        return reserveUniqueId(base, rawId, maxLen, usedIdOwners);
    }

    private static String stripResponsesCompound(String rawId) {
        int pipe = rawId.indexOf('|');
        if (pipe <= 0 || pipe >= rawId.length() - 1) {
            return rawId;
        }
        String left = rawId.substring(0, pipe);
        String right = rawId.substring(pipe + 1);
        if (left.startsWith("call_") || left.startsWith("call-") || right.startsWith("fc_")
            || right.startsWith("fc-")) {
            return left;
        }
        return rawId;
    }

    private static String sanitizeAnthropicChars(String candidate) {
        StringBuilder sb = null;
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            boolean valid =
                (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!valid) {
                if (sb == null) {
                    sb = new StringBuilder(candidate.length());
                    sb.append(candidate, 0, i);
                }
                sb.append('_');
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb == null ? candidate : sb.toString();
    }

    private static String withHash(String base, String rawId, int maxLen) {
        String hash = Sha256.hex(rawId).substring(0, HASH_SUFFIX_LENGTH);
        int prefixMax = Math.max(1, maxLen - hash.length() - 1);
        String prefix = base.length() > prefixMax ? base.substring(0, prefixMax) : base;
        return prefix + "_" + hash;
    }

    private static String reserveUniqueId(String candidate, String rawId, int maxLen,
        Map<String, String> usedIdOwners) {
        String owner = usedIdOwners.get(candidate);
        if (owner == null || owner.equals(rawId)) {
            usedIdOwners.put(candidate, rawId);
            return candidate;
        }
        String hashed = withHash(candidate, rawId, maxLen);
        String hashedOwner = usedIdOwners.get(hashed);
        if (hashedOwner == null || hashedOwner.equals(rawId)) {
            usedIdOwners.put(hashed, rawId);
            return hashed;
        }
        int seq = 2;
        while (true) {
            String suffix = "_" + seq;
            int prefixLen = Math.max(1, maxLen - suffix.length());
            String fallback = (hashed.length() > prefixLen ? hashed.substring(0, prefixLen) : hashed) + suffix;
            String fallbackOwner = usedIdOwners.get(fallback);
            if (fallbackOwner == null || fallbackOwner.equals(rawId)) {
                usedIdOwners.put(fallback, rawId);
                return fallback;
            }
            seq++;
        }
    }
}
