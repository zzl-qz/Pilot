package com.pilot.core.model;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 跨模型思考/推理块的安全信封门面：负责来源摘要绑定、归属判定、切换清洗，
 * 并将各厂商结构化块编解码委托给同包协作类 ReasoningEnvelopeCodec
 */
public final class ReasoningEnvelope {

    private static final String SOURCE_PREFIX = "\u001e[pilot:source]"; // 推理来源绑定前缀
    private static final int SOURCE_END = SOURCE_PREFIX.length() + 64; // 64 位 SHA-256 来源摘要结束下标
    static final String ANTHROPIC_BLOCKS_PREFIX = "\u001e[pilot:anthropic-blocks]";
    static final String OPENAI_REASONING_PREFIX = "\u001e[pilot:openai-reasoning]";
    static final String GEMINI_THOUGHT_PREFIX = "\u001e[pilot:gemini-thought]";

    private ReasoningEnvelope() {
    }

    /**
     * 计算推理来源摘要：同一协议的不同租户也可能使用相同模型名，持久化仅保留摘要，不另存路由或凭证
     */
    public static String source(URI endpoint, String protocol, String provider, String model, String apiKey) {
        return Sha256.hex(Jsons.mapper().writeValueAsBytes(List.of(endpoint.normalize().toString(),
                Objects.toString(protocol, ""), Objects.toString(provider, ""), Objects.toString(model, ""),
                Objects.toString(apiKey, "").strip())));
    }

    /**
     * 为非空推理内容绑定来源摘要，拒绝非法摘要或重复绑定
     */
    public static String bind(String stored, String source) {
        if (stored == null || stored.isBlank()) {
            return "";
        }
        Checks.isTrue(source != null && source.matches("[0-9a-f]{64}") && !bound(stored), "无效的推理来源或重复绑定");
        return SOURCE_PREFIX + source + ":" + stored;
    }

    /**
     * 为自适应思考可能返回空推理的同源模型保留来源归属，避免空 reasoning_content 在下一轮被误判为异源缺失思考
     */
    public static String bindAttribution(String stored, String source) {
        String payload = stored == null ? "" : stored;
        Checks.isTrue(source != null && source.matches("[0-9a-f]{64}") && !bound(payload), "无效的推理来源或重复绑定");
        return SOURCE_PREFIX + source + ":" + payload;
    }

    public static boolean bound(String stored) {
        return stored != null && stored.startsWith(SOURCE_PREFIX);
    }

    /**
     * 判断推理字段是否明确归属于同一来源（含同源但内容为空的自适应思考轮次）
     */
    public static boolean sameSource(String stored, String source) {
        if (!bound(stored) || source == null || source.length() != 64 || stored.length() <= SOURCE_END
                || stored.charAt(SOURCE_END) != ':' || !stored.startsWith(source, SOURCE_PREFIX.length())) {
            return false;
        }
        return !bound(stored.substring(SOURCE_END + 1));
    }

    /**
     * 按来源提取未绑定的载荷；未绑定的旧记录仍可显示，但不得猜测其原始模型、凭证或服务地址
     */
    public static String forSource(String stored, String source) {
        if (!bound(stored) || source == null || source.length() != 64
                || !stored.startsWith(source, SOURCE_PREFIX.length())) {
            return "";
        }
        return unbound(stored);
    }

    // 提取信封头里绑定的 64 位 SHA-256 来源指纹，未绑定时返回 null
    static String extractBoundSource(String stored) {
        if (bound(stored) && stored.length() > SOURCE_END && stored.charAt(SOURCE_END) == ':') {
            return stored.substring(SOURCE_PREFIX.length(), SOURCE_END);
        }
        return null;
    }

    // 重新标记来源之前先去掉旧标记，避免每过一轮就多包一层
    static String unbound(String stored) {
        if (stored.length() <= SOURCE_END || stored.charAt(SOURCE_END) != ':') {
            return "";
        }
        String payload = stored.substring(SOURCE_END + 1);
        return bound(payload) ? "" : payload;
    }

    /**
     * 提取适合界面展示及透传给 OpenAI 兼容层 reasoning_content 的纯人类可读推理文本
     */
    public static String displayText(String stored) {
        if (stored == null || stored.isEmpty()) {
            return "";
        }

        // 先剥来源绑定外壳，再按各厂商信封前缀提取纯可读思考文本，不认识的内部协议前缀一律隐藏
        if (bound(stored)) {
            stored = unbound(stored);
        }
        if (stored.startsWith(ANTHROPIC_BLOCKS_PREFIX)) {
            return ReasoningEnvelopeCodec.extractJsonText(stored.substring(ANTHROPIC_BLOCKS_PREFIX.length()), false);
        }
        if (stored.startsWith(OPENAI_REASONING_PREFIX)) {
            return ReasoningEnvelopeCodec.extractJsonText(stored.substring(OPENAI_REASONING_PREFIX.length()), true);
        }
        if (stored.startsWith(GEMINI_THOUGHT_PREFIX)) {
            return ReasoningEnvelopeCodec.extractGeminiText(stored.substring(GEMINI_THOUGHT_PREFIX.length()));
        }
        return stored.startsWith("\u001e[pilot:") ? "" : stored;
    }

    public static String encodeGeminiThought(ObjectMapper mapper, String thinking, Map<String, String> signatures) {
        return ReasoningEnvelopeCodec.encodeGeminiThought(mapper, thinking, signatures);
    }

    public static Map<String, String> decodeGeminiSignatures(ObjectMapper mapper, String stored) {
        return ReasoningEnvelopeCodec.decodeGeminiSignatures(mapper, stored);
    }

    static String remapGeminiSignatures(ObjectMapper mapper, String stored, Map<String, String> idMap) {
        return ReasoningEnvelopeCodec.remapGeminiSignatures(mapper, stored, idMap);
    }

    public static String encodeAnthropicBlocks(ObjectMapper mapper, List<Map<String, Object>> blocks) {
        return ReasoningEnvelopeCodec.encodeAnthropicBlocks(mapper, blocks);
    }

    public static List<Map<String, Object>> decodeAnthropicBlocks(ObjectMapper mapper, String stored) {
        return ReasoningEnvelopeCodec.decodeAnthropicBlocks(mapper, stored);
    }

    public static String encodeAnthropicOutput(ObjectMapper mapper, List<Map<String, Object>> orderedBlocks,
            String text, List<ToolCall> calls, String source) {
        return ReasoningEnvelopeCodec.encodeAnthropicOutput(mapper, orderedBlocks, text, calls, source);
    }

    public static List<Map<String, Object>> decodeAnthropicOutput(ObjectMapper mapper, Message message, String source,
            boolean allowUnsigned) {
        return ReasoningEnvelopeCodec.decodeAnthropicOutput(mapper, message, source, allowUnsigned);
    }

    public static String encodeOpenAiReasoningItems(ObjectMapper mapper, List<Map<String, Object>> items) {
        return ReasoningEnvelopeCodec.encodeOpenAiReasoningItems(mapper, items);
    }

    static String encodeOpenAiOutput(ObjectMapper mapper, List<Map<String, Object>> items, String text,
            List<ToolCall> calls, String source) {
        return ReasoningEnvelopeCodec.encodeOpenAiOutput(mapper, items, text, calls, source);
    }

    static JsonNode decodeOpenAiOutput(ObjectMapper mapper, Message message, String source) {
        return ReasoningEnvelopeCodec.decodeOpenAiOutput(mapper, message, source);
    }

    public static List<Map<String, Object>> decodeOpenAiReasoningItems(ObjectMapper mapper, String stored) {
        return ReasoningEnvelopeCodec.decodeOpenAiReasoningItems(mapper, stored);
    }

    /**
     * 跨模型/跨阶段切换时过滤对端模型不兼容的协议级推理块，保留可见正文、工具调用与附件不变，
     * 避免对端返回 HTTP 400 或错误透传密文
     */
    public static List<Message> stripIncompatibleForModelSwitch(List<Message> messages, ModelProfile targetProfile) {
        if (messages == null || messages.isEmpty()) {
            return messages;
        }

        // 仅清空跨模型不兼容的协议推理外壳，正文、工具调用与附件原封不动；全未改动时免拷贝返回原列表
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

    /**
     * 跨模型切换时过滤不兼容协议推理块并按需追加单条模型切换提醒（避免内外包装重复注入）
     */
    static List<Message> prepareForModelSwitch(List<Message> messages, ModelProfile targetProfile, String targetModel) {
        List<Message> sanitized = stripIncompatibleForModelSwitch(messages, targetProfile);
        if (hasTrailingSwitchMarker(sanitized)) {
            return sanitized;
        }
        List<Message> outbound = new ArrayList<>(sanitized);
        outbound.add(Message.user(Message.MODEL_SWITCH_MARKER + " 模型已切换为 " + targetModel + "。按新模型继续，不要重做已完成的步骤。"));
        return outbound;
    }

    static int replayTokens(Message message, String source, boolean includeThinking) {
        return ReasoningEnvelopeCodec.replayTokens(message, source, includeThinking);
    }

    // 判断推理字段是否包含厂商绑定信封、加密签名或密文（切模型时必须清空防 400）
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

    // 判断消息尾部是否已存在模型切换提醒，防内外两层客户端重复注入
    private static boolean hasTrailingSwitchMarker(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        Message last = messages.getLast();
        return "user".equals(last.role()) && last.content() != null
                && last.content().stripLeading().startsWith(Message.MODEL_SWITCH_MARKER);
    }
}
