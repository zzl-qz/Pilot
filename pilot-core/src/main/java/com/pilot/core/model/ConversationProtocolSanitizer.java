package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.util.Sha256;
import com.pilot.kit.wire.Jsons;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 跨模型会话协议清洗器：按目标供应商规范确定性归一化 tool_call_id，
 * 同步重映射助手工具调用、后续工具结果及 Gemini thoughtSignature 键，并修复中断调用与孤儿结果
 */
public final class ConversationProtocolSanitizer {

    // 合成中断错误结果前缀：匹配 ToolResults.isError 与 Anthropic is_error=true 约定
    static final String INTERRUPTED_TOOL_ERROR = "ERROR: [工具执行被中断，未产生结果]";
    private static final int OPENAI_MAX_ID_LENGTH = 40;
    private static final int ANTHROPIC_MAX_ID_LENGTH = 64;
    private static final int HASH_SUFFIX_LENGTH = 8;

    public enum ProviderKind {
        OPENAI_CHAT, OPENAI_RESPONSES, ANTHROPIC, GEMINI, GENERIC
    }

    private ConversationProtocolSanitizer() {
    }

    /**
     * 按目标供应商协议清洗消息序列：归一化工具调用 ID 并修复中断或孤立的工具调用/结果对
     */
    public static List<Message> sanitize(List<Message> messages, ProviderKind target) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }

        // 维护整场对话的 ID 占用表、当前助手轮的旧->新 ID 映射与尚未闭合的待配对 callId
        ProviderKind kind = target == null ? ProviderKind.GENERIC : target;
        List<Message> rebuilt = new ArrayList<>(messages.size());
        Map<String, String> usedIdOwners = new HashMap<>();
        Map<String, String> openTurnIdMap = new LinkedHashMap<>();
        Set<String> pendingCallIds = new LinkedHashSet<>();
        boolean changed = false;

        // 顺扫消息流：tool 结果尝试配对挂起调用；遇到非 tool 消息前必须先给悬空调用补合成错误闭合
        for (Message msg : messages) {
            if ("tool".equals(msg.role())) {
                changed |= appendMatchedToolResult(rebuilt, msg, openTurnIdMap, pendingCallIds);
                continue;
            }
            if (!pendingCallIds.isEmpty()) {
                flushInterruptedErrors(rebuilt, pendingCallIds);
                openTurnIdMap.clear();
                changed = true;
            }
            changed |= appendNonToolMessage(rebuilt, msg, kind, usedIdOwners, openTurnIdMap, pendingCallIds);
        }

        // 末尾如果还有未闭合的调用，补齐中断错误，无任何改动时直接返回原列表免拷贝
        if (!pendingCallIds.isEmpty()) {
            flushInterruptedErrors(rebuilt, pendingCallIds);
            changed = true;
        }
        return changed ? List.copyOf(rebuilt) : messages;
    }

    // 把原始 callId 洗成目标供应商允许的字符集与长度上限，改写或超长时拼 8 位哈希防撞车
    static String normalizeId(String rawId, ProviderKind kind, Map<String, String> usedIdOwners) {
        int maxLen = kind == ProviderKind.ANTHROPIC ? ANTHROPIC_MAX_ID_LENGTH : OPENAI_MAX_ID_LENGTH;

        // 1. 先剥掉 Responses 复合 ID（call_xxx|fc_yyy）里的后半段，再按目标供应商字符白名单清洗
        String candidate = stripResponsesCompound(rawId);
        String cleaned;
        boolean needsHash;
        if (kind == ProviderKind.ANTHROPIC) {
            cleaned = sanitizeAnthropicChars(candidate);
            needsHash = cleaned.length() > maxLen;
        } else {
            cleaned = sanitizeGenericChars(candidate);
            needsHash = !cleaned.equals(candidate) || cleaned.length() > maxLen;
        }
        if (cleaned.isEmpty()) {
            cleaned = "call";
            needsHash = true;
        }

        // 2. 截断或清洗过就附确定性哈希，最后在整场会话内占坑防重名
        String base = needsHash ? withHash(cleaned, rawId, maxLen) : cleaned;
        return reserveUniqueId(base, rawId, maxLen, usedIdOwners);
    }

    // 把匹配到的 tool 结果加入重建列表，孤儿或重复结果直接丢弃并标记 changed
    private static boolean appendMatchedToolResult(List<Message> rebuilt, Message msg,
            Map<String, String> openTurnIdMap, Set<String> pendingCallIds) {
        Message matched = matchPendingToolResult(msg, openTurnIdMap, pendingCallIds);
        if (matched == null) return true;
        rebuilt.add(matched);
        return matched != msg;
    }

    // 写入非 tool 消息：带工具调用的助手轮需清洗 ID 并登记待配对集合，其余原样透传
    private static boolean appendNonToolMessage(List<Message> rebuilt, Message msg, ProviderKind kind,
            Map<String, String> usedIdOwners, Map<String, String> openTurnIdMap, Set<String> pendingCallIds) {
        if (!"assistant".equals(msg.role()) || !msg.hasToolCalls()) {
            rebuilt.add(msg);
            return false;
        }
        Message normalized = normalizeAssistantTurn(msg, kind, usedIdOwners, openTurnIdMap, pendingCallIds);
        rebuilt.add(normalized);
        return normalized != msg;
    }

    // 给上一轮缺失结果的悬空工具调用补发合成中断错误，防止发给模型直接 400
    private static void flushInterruptedErrors(List<Message> rebuilt, Set<String> pendingCallIds) {
        for (String missingId : pendingCallIds) {
            rebuilt.add(Message.tool(missingId, INTERRUPTED_TOOL_ERROR));
        }
        pendingCallIds.clear();
    }

    // 查找 tool 消息对应的归一化 callId；孤儿或重复回传的结果返回 null 丢弃
    private static Message matchPendingToolResult(Message msg, Map<String, String> openTurnIdMap,
            Set<String> pendingCallIds) {
        if (pendingCallIds.isEmpty()) {
            return null;
        }
        String rawId = msg.toolCallId();
        if (rawId == null || rawId.isBlank()) {
            return null;
        }

        // 先拿原编号查新编号，也兼容已经改过的编号。配对成功就移走，避免重复发送同一份结果
        String mappedId = openTurnIdMap.get(rawId);
        if (mappedId == null && pendingCallIds.contains(rawId)) {
            mappedId = rawId;
        }
        if (mappedId == null || !pendingCallIds.remove(mappedId)) {
            return null;
        }

        // ID 没变就复用原消息对象，变了才重建一份带新 toolCallId 的消息
        if (mappedId.equals(rawId)) {
            return msg;
        }
        return new Message(msg.role(), msg.content(), msg.toolCalls(), mappedId, msg.attachments(),
                msg.imagePositions(), msg.reasoningContent());
    }

    // 清洗一轮助手工具调用的所有 callId，并同步重映射 Gemini thoughtSignature 里的关联键
    private static Message normalizeAssistantTurn(Message msg, ProviderKind kind, Map<String, String> usedIdOwners,
            Map<String, String> openTurnIdMap, Set<String> pendingCallIds) {
        openTurnIdMap.clear();
        List<ToolCall> originalCalls = msg.toolCalls();
        List<ToolCall> normalizedCalls = new ArrayList<>(originalCalls.size());
        boolean callsChanged = false;

        // 1. 逐个归一化有效且未重复的 callId，登记进本轮映射表和待配对集合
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

        // 2. 如果 callId 改名了，顺带把 Gemini 思考签名里的旧键同步换掉，避免切模型丢签名
        String updatedReasoning = ReasoningEnvelope.remapGeminiSignatures(Jsons.mapper(), msg.reasoningContent(),
                openTurnIdMap);
        boolean reasoningChanged = !updatedReasoning.equals(msg.reasoningContent());
        if (!callsChanged && !reasoningChanged) {
            return msg;
        }
        return new Message(msg.role(), msg.content(), List.copyOf(normalizedCalls), msg.toolCallId(), msg.attachments(),
                msg.imagePositions(), updatedReasoning);
    }

    // 拆掉 OpenAI Responses 协议拼出来的 "call_xxx|fc_yyy" 复合 ID，仅保留通用前缀部分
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

    // 通用字符清洗：把空白、控制字符和竖线替成下划线，免分配路径下无非法字符直接返回原串
    private static String sanitizeGenericChars(String candidate) {
        StringBuilder sb = null;
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            boolean unsafe = Character.isWhitespace(c) || Character.isISOControl(c) || c == '|';
            if (!unsafe && sb == null) continue;
            if (sb == null) sb = new StringBuilder(candidate.length()).append(candidate, 0, i);
            sb.append(unsafe ? '_' : c);
        }
        return sb == null ? candidate : sb.toString();
    }

    // Anthropic 严格字符白名单清洗：只保留 [a-zA-Z0-9_-]，其余一律替换成下划线
    private static String sanitizeAnthropicChars(String candidate) {
        StringBuilder sb = null;
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-';
            if (valid && sb == null) continue;
            if (sb == null) sb = new StringBuilder(candidate.length()).append(candidate, 0, i);
            sb.append(valid ? c : '_');
        }
        return sb == null ? candidate : sb.toString();
    }

    // 截断前缀并拼接原始 ID 的 8 位 SHA-256 哈希，确保超长 ID 裁剪后仍可区分
    private static String withHash(String base, String rawId, int maxLen) {
        String hash = Sha256.hex(rawId).substring(0, HASH_SUFFIX_LENGTH);
        int prefixMax = Math.max(1, maxLen - hash.length() - 1);
        String prefix = base.length() > prefixMax ? base.substring(0, prefixMax) : base;
        return prefix + "_" + hash;
    }

    // 在整场对话内抢占唯一归一化 ID：撞名时先挂哈希，再撞就顺序追加 _2 / _3 ...
    private static String reserveUniqueId(String candidate, String rawId, int maxLen,
            Map<String, String> usedIdOwners) {
        // 1. 没人占或者原本就归同一个 rawId，直接复用
        String owner = usedIdOwners.get(candidate);
        if (owner == null || owner.equals(rawId)) {
            usedIdOwners.put(candidate, rawId);
            return candidate;
        }

        // 2. 与别的 rawId 撞名，优先用带哈希的确定性候选名
        String hashed = withHash(candidate, rawId, maxLen);
        String hashedOwner = usedIdOwners.get(hashed);
        if (hashedOwner == null || hashedOwner.equals(rawId)) {
            usedIdOwners.put(hashed, rawId);
            return hashed;
        }

        // 加了摘要还重名，就依次试数字后缀，直到找到没用过的编号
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
