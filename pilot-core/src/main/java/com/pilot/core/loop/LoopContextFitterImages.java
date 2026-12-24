package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;

/**
 * 上下文图片附件裁剪工具：负责按预算淘汰最早已观察图片、按服务端报错消息/分段序号精准移除坏图，
 * 以及在纯文本模型下统一将图片降级为路径引用
 */
final class LoopContextFitterImages {

    private static final Pattern ERROR_MESSAGE_INDEX =
        Pattern.compile("(?i)(?:messages|input|contents)\\s*(?:\\[|\\.)\\s*(\\d+)"
            + "(?:\\]?\\s*\\.\\s*(?:content|parts)\\s*(?:\\[|\\.)\\s*(\\d+))?");

    private LoopContextFitterImages() {
    }

    /** 移除最早一条已观察消息中的图片附件；尚未发给模型看过的最新图片不在此静默移除 */
    static boolean dropOldestImage(List<Message> messages, int observedThroughIndex) {
        for (int i = 1; i < Math.min(observedThroughIndex, messages.size()); i++) {
            if (!hasImageAttachments(messages.get(i))) {
                continue;
            }
            stripImagesAt(messages, i, "\n[图片已从本次请求移除以留出上下文] [需要复看时可用 read_attachment 读取：", true);
            return true;
        }
        return false;
    }

    /** 服务端报图片无法解码时，优先解析报错序号精准剔除单张坏图；解析不到时退回删最近或全部图片 */
    static boolean stripRejectedImagesForServerError(List<Message> messages, String errorMessage, boolean stripAll) {
        if (messages == null || messages.size() <= 1) return false;
        if (!stripAll && errorMessage != null && stripByErrorHint(messages, errorMessage)) return true;
        return stripAll ? stripAllImageMessages(messages) : stripLatestImageMessage(messages);
    }

    // 清掉所有消息里的图片附件（二次重试依然报图片解码失败时的兜底）
    private static boolean stripAllImageMessages(List<Message> messages) {
        boolean stripped = false;
        for (int i = 1; i < messages.size(); i++) {
            if (!hasImageAttachments(messages.get(i))) continue;
            stripImagesAt(messages, i);
            stripped = true;
        }
        return stripped;
    }

    // 没从报错里解析出具体下标时，优先删掉最近一条带图消息（新传的图嫌疑最大）
    private static boolean stripLatestImageMessage(List<Message> messages) {
        for (int i = messages.size() - 1; i >= 1; i--) {
            if (!hasImageAttachments(messages.get(i))) continue;
            stripImagesAt(messages, i);
            return true;
        }
        return false;
    }

    /** 纯文本模型不支持图片输入时，将全部图片附件降级为可回读的文本路径引用 */
    static boolean stripAllImagesForTextOnlyModel(List<Message> messages) {
        if (messages == null || messages.size() <= 1) {
            return false;
        }
        boolean stripped = false;
        for (int i = 1; i < messages.size(); i++) {
            if (hasImageAttachments(messages.get(i))) {
                stripImagesAt(messages, i, "\n[当前模型不支持图片输入，已降级为纯文本引用：", true);
                stripped = true;
            }
        }
        return stripped;
    }

    // 从接口报错文案里抠出 messages[i].content[j] 序号，精准定位并移除坏图
    private static boolean stripByErrorHint(List<Message> messages, String errorMessage) {
        Matcher matcher = ERROR_MESSAGE_INDEX.matcher(errorMessage);
        if (!matcher.find()) return false;
        int hint;
        int part;
        try {
            hint = Integer.parseInt(matcher.group(1));
            part = matcher.group(2) == null ? -1 : Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException ignored) {
            // 忽略异常索引，交由调用方回退倒序清理最近图片消息
            return false;
        }
        // system 消息单独传递可能导致下标偏移，按 ±3 邻近窗口探测
        for (int delta : new int[] {0, 1, -1, 2, -2, 3, -3}) {
            int idx = hint + delta;
            if (idx < 1 || idx >= messages.size() || !hasImageAttachments(messages.get(idx))) continue;
            if (part < 0 || !stripImagePart(messages, idx, part)) stripImagesAt(messages, idx);
            return true;
        }
        return false;
    }

    private static boolean hasImageAttachments(Message message) {
        return message != null && message.attachments().stream().anyMatch(Attachment::image);
    }

    /** 按发送时的图文分段顺序匹配报错中的 part 下标，仅剔除损坏的那一张图片 */
    private static boolean stripImagePart(List<Message> messages, int index, int rejectedPart) {
        Message message = messages.get(index);
        List<Integer> positions = message.imagePositions();
        // 没记录插图位置且有正文时，正文固定占 part 0，图片从 part 1 开始排
        int part = positions.isEmpty() && !message.content().isBlank() ? 1 : 0;
        int cursor = 0;
        int image = 0;

        // 复原发请求时“文字段与图片段交替切片”的真实 part 编号，命中 rejectedPart 就只删那一张
        for (int i = 0; i < message.attachments().size(); i++) {
            Attachment attachment = message.attachments().get(i);
            if (!attachment.image()) continue;
            if (!positions.isEmpty()) {
                int position = Math.min(message.content().length(), positions.get(image));
                part += position > cursor ? 1 : 0;
                cursor = Math.max(cursor, position);
            }
            if (part == rejectedPart) {
                removeRejectedImageAttachment(messages, index, message, i, image, attachment);
                return true;
            }
            part++;
            image++;
        }
        return false;
    }

    // 删掉单张坏图附件及对应插入位置，并在正文末尾补上“未看到该图、勿猜测”的说明
    private static void removeRejectedImageAttachment(List<Message> messages, int index, Message message,
        int attachmentIndex, int imageIndex, Attachment attachment) {
        List<Attachment> remaining = new ArrayList<>(message.attachments());
        remaining.remove(attachmentIndex);
        List<Integer> keptPositions = new ArrayList<>(message.imagePositions());
        if (!keptPositions.isEmpty()) keptPositions.remove(imageIndex);
        String note = "\n[图片因模型接口无法解码已移除：" + attachment.name() + "。本轮未看到该图片，请勿推断其内容。]";
        messages.set(index, new Message(message.role(), ContextPins.appendBodyNote(message.content(), note),
            message.toolCalls(), message.toolCallId(), remaining, keptPositions, message.reasoningContent()));
    }

    private static void stripImagesAt(List<Message> messages, int index) {
        stripImagesAt(messages, index, "\n[图片因模型接口无法解码已移除：", false);
    }

    // 移除整条消息的全部图片附件，保留非图附件，并在正文末尾附带图片名（可选附路径）提示
    private static void stripImagesAt(List<Message> messages, int index, String notePrefix, boolean includePath) {
        Message message = messages.get(index);
        String summary = message.attachments().stream().filter(Attachment::image)
            .map(a -> includePath ? a.name() + " (" + a.path() + ")" : a.name()).collect(Collectors.joining(", "));
        List<Attachment> remaining = message.attachments().stream().filter(att -> !att.image()).toList();
        messages.set(index,
            new Message(message.role(),
                ContextPins.appendBodyNote(message.content(), notePrefix + summary + "。本轮未看到上述图片，请勿推断其内容。]"),
                message.toolCalls(), message.toolCallId(), remaining, List.of(), message.reasoningContent()));
    }
}
