package com.pilot.core.message;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.List;

/**
 * 模型对话消息，对应 OpenAI 兼容协议的 messages 元素
 */
public record Message(
        String role,
        String content,
        List<ToolCall> toolCalls,
        String toolCallId,
        List<Attachment> attachments,
        List<Integer> imagePositions,
        String reasoningContent) {

    public static final String TOOL_IMAGE_MARKER = "[工具图片]"; // 工具产出图片的消息前缀，压缩与修剪据此识别
    public static final String SYSTEM_REMINDER_PREFIX = "<system-reminder>"; // 运行时以 user 角色注入的状态提醒前缀
    public static final String RUNTIME_INJECTION_PREFIX = "[系统"; // 运行时会话提示（收尾要求等）前缀
    public static final String MODEL_SWITCH_MARKER = "[模型切换]"; // 模型切换提醒前缀
    public static final String RUNTIME_CHECKPOINT_MARKER = "[运行时检查点]"; // 运行时行为检查点提醒前缀
    public static final String EPHEMERAL_CONTEXT_MARKER = "[Runtime ephemeral context]"; // 单次请求尾部临时运行上下文标记
    public static final String SKILL_ACTIVATION_PREFIX = "（用户为本任务指定了技能 "; // 显式激活技能时注入的指引文本前缀
    public static final String SKILL_UNAVAILABLE_PREFIX = "（用户指定了技能 "; // 显式指定不可用技能时的系统提示前缀

    private static final String RUNTIME_CONTEXT_MARKER = "[Runtime task context]";

    // 统一做空值归一与协议约束检查：图片位置数要跟图片附件对齐，tool 消息必须带 toolCallId
    public Message {
        Checks.isNotBlank(role, "role 不能为空");
        content = Copies.text(content);
        toolCalls = Copies.list(toolCalls);
        attachments = Copies.list(attachments);
        imagePositions = Copies.list(imagePositions);
        reasoningContent = Copies.text(reasoningContent);

        long imageCount = attachments.stream().filter(Attachment::image).count();
        Checks.isTrue(imagePositions.isEmpty() || imagePositions.size() == imageCount,
                "图片位置数量必须与图片附件数量一致");
        Checks.isTrue(!"tool".equals(role) || (toolCallId != null && !toolCallId.isBlank()),
                "tool 消息必须提供 toolCallId");
    }

    public Message(String role, String content, List<ToolCall> toolCalls, String toolCallId,
                   List<Attachment> attachments, List<Integer> imagePositions) {
        this(role, content, toolCalls, toolCallId, attachments, imagePositions, "");
    }

    public Message(String role, String content, List<ToolCall> toolCalls, String toolCallId,
                   List<Attachment> attachments) {
        this(role, content, toolCalls, toolCallId, attachments, List.of(), "");
    }

    public Message(String role, String content, List<ToolCall> toolCalls, String toolCallId) {
        this(role, content, toolCalls, toolCallId, List.of(), List.of(), "");
    }

    public Message(String role, String content) {
        this(role, content, List.of(), null, List.of(), List.of(), "");
    }

    public static Message system(String text) {
        return new Message("system", text);
    }

    public static Message user(String text) {
        return new Message("user", text);
    }

    public static Message user(String text, List<Attachment> attachments) {
        return new Message("user", text, List.of(), null, attachments);
    }

    public static Message user(String text, List<Attachment> attachments, List<Integer> imagePositions) {
        return new Message("user", text, List.of(), null, attachments, imagePositions);
    }

    public static Message assistant(String text, List<ToolCall> toolCalls) {
        return assistant(text, toolCalls, "");
    }

    /**
     * 思考模型在同一次工具调用链里需带回 reasoning_content，新的用户消息之后不再发送
     */
    public static Message assistant(String text, List<ToolCall> toolCalls, String reasoningContent) {
        return new Message("assistant", text, toolCalls, null, List.of(), List.of(), reasoningContent);
    }

    public static Message tool(String toolCallId, String content) {
        return new Message("tool", content, List.of(), toolCallId);
    }

    /**
     * 构造仅作用于当前模型请求的尾部临时上下文（使用 user 提醒以避免破坏前缀缓存）
     */
    public static Message ephemeralRuntime(String text) {
        String body = Copies.trimmed(text);
        return Message.user(
                SYSTEM_REMINDER_PREFIX + "\n" + EPHEMERAL_CONTEXT_MARKER + "\n" + body + "\n</system-reminder>");
    }

    /**
     * 是否为仅作用于当前请求的尾部瞬态运行上下文（不入历史、不置缓存断点）
     */
    public boolean isEphemeralRuntimeContext() {
        return "user".equals(role) && isEphemeralRuntimeText(content);
    }

    // 判断文本是不是仅用于本次请求的临时运行上下文（发完即弃，不进历史和缓存断点）
    public static boolean isEphemeralRuntimeText(String text) {
        String trimmed = Copies.text(text).stripLeading();
        return trimmed.startsWith(RUNTIME_CHECKPOINT_MARKER)
                || (trimmed.startsWith(SYSTEM_REMINDER_PREFIX) && trimmed.contains(EPHEMERAL_CONTEXT_MARKER));
    }

    /**
     * 构造工具产出图片消息（OpenAI 兼容协议的 tool 消息仅承载文本，图片跟在 tool 结果后的 user 消息里）
     */
    public static Message toolImages(String description, List<Attachment> images) {
        String text = TOOL_IMAGE_MARKER + " " + Copies.trimmed(description);
        return new Message("user", text, List.of(), null, images);
    }

    public boolean isToolImages() {
        return "user".equals(role) && content.startsWith(TOOL_IMAGE_MARKER);
    }

    /**
     * 是否为运行时以 user 角色注入的内部消息（状态提醒、工具截图、会话提示或模型切换提醒）
     */
    public boolean isInternalUserMessage() {
        return "user".equals(role) && isInternalUserText(content);
    }

    /**
     * 运行时注入的 user 文本前缀判断（压缩与上下文固定共用同一份判定规则）
     */
    public static boolean isInternalUserText(String text) {
        String trimmed = Copies.text(text).stripLeading();
        return trimmed.startsWith(TOOL_IMAGE_MARKER)
                || trimmed.startsWith(SYSTEM_REMINDER_PREFIX)
                || trimmed.startsWith(RUNTIME_INJECTION_PREFIX)
                || trimmed.startsWith(MODEL_SWITCH_MARKER)
                || trimmed.startsWith(RUNTIME_CHECKPOINT_MARKER)
                || trimmed.startsWith(SKILL_ACTIVATION_PREFIX)
                || trimmed.startsWith(SKILL_UNAVAILABLE_PREFIX)
                || trimmed.contains(RUNTIME_CONTEXT_MARKER);
    }

    /**
     * 是否为用户真实发起的一轮输入（思考字段回传边界按此切分）
     */
    public boolean isRealUserTurn() {
        return "user".equals(role) && !isInternalUserMessage();
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }

    /**
     * 返回最后一条真实用户消息的下标，无真实用户输入时返回 -1
     */
    public static int lastRealUserTurnIndex(List<Message> messages) {
        for (int index = messages.size() - 1; index >= 0; index--) {
            if (messages.get(index).isRealUserTurn()) {
                return index;
            }
        }
        return -1;
    }

    public boolean hasAttachments() {
        return !attachments.isEmpty();
    }

    /**
     * 是否携带可继续任务的内容（非空文本或附件）
     */
    public boolean hasInput() {
        return !content.isBlank() || hasAttachments();
    }
}
