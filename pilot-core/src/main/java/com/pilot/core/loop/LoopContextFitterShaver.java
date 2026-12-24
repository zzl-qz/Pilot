package com.pilot.core.loop;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;

import com.pilot.core.message.Message;

/**
 * 极端超窗兜底裁剪工具：当摘要与整组丢弃后仍无法装入窗口时，按从长到短掐中留头尾并保护元数据块与未发送用户原话
 */
final class LoopContextFitterShaver {

    private static final int MAX_SHAVE_ITERATIONS = 24; // 单次超窗兜底裁剪最大迭代次数
    private static final int MIN_SHAVE_LENGTH = 400; // 低于该长度的消息不再参与掐中截断
    private static final int MIN_SHAVE_SAVING = 80; // 至少省下该字符数才视为有效截断

    private LoopContextFitterShaver() {
    }

    // 在条件仍未满足时循环兜底瘦身：优先掐短最长消息，实在缩不动了再淘汰最早已观察图片
    static void shaveWhile(List<Message> messages, int observedThroughIndex, BooleanSupplier unmet) {
        int guard = MAX_SHAVE_ITERATIONS;
        while (guard-- > 0 && unmet.getAsBoolean()) {
            if (shaveLongestMessage(messages, observedThroughIndex)) {
                continue;
            }
            if (!LoopContextFitterImages.dropOldestImage(messages, observedThroughIndex)) {
                return;
            }
        }
    }

    static boolean shaveLongestMessage(List<Message> messages, int observedThroughIndex) {
        return shaveLongestMessage(messages, observedThroughIndex, ContextPins::shaveHandoff);
    }

    /** 按从长到短挑非 system、非本轮未发送提问的消息掐掉中间留头尾；缩不动的消息跳过试次长 */
    static boolean shaveLongestMessage(List<Message> messages, int observedThroughIndex,
        BiFunction<String, Integer, String> handoffShaver) {
        boolean[] skipped = new boolean[messages.size()];
        while (true) {
            int index = longestShrinkable(messages, observedThroughIndex, skipped);
            if (index < 0) {
                return false;
            }

            // 每次目标砍半（保底 400 字）；含元数据块的交接消息交由专用 shaver，避免把 JSON 标签劈破
            Message message = messages.get(index);
            String content = message.content();
            int keep = Math.max(MIN_SHAVE_LENGTH, content.length() / 2);
            String shavedHandoff = handoffShaver.apply(content, keep);
            String replacement;
            if (shavedHandoff != null) {
                replacement = shavedHandoff.isEmpty() || shavedHandoff.length() >= content.length() - MIN_SHAVE_SAVING
                    ? null : shavedHandoff;
            } else {
                int tail = Math.max(120, keep / 3);
                int head = Math.max(120, keep - tail);
                replacement = head + tail >= content.length() - MIN_SHAVE_SAVING ? null
                    : content.substring(0, head) + "\n[中间已截断以留出上下文]\n" + content.substring(content.length() - tail);
            }

            // 省不下足够字符就记入 skipped 换下一长消息；成功替换立刻返回，让外层重算预算
            if (replacement == null) {
                skipped[index] = true;
                continue;
            }
            messages.set(index, new Message(message.role(), replacement, message.toolCalls(), message.toolCallId(),
                message.attachments(), message.imagePositions(), message.reasoningContent()));
            return true;
        }
    }

    /** 跳过 system 提示、已跳过项及尚未发送给模型的最新用户提问，避免截坏用户刚说的话 */
    private static int longestShrinkable(List<Message> messages, int observedThroughIndex, boolean[] skipped) {
        int index = -1;
        int length = MIN_SHAVE_LENGTH;
        for (int i = 1; i < messages.size(); i++) {
            Message message = messages.get(i);
            if (skipped[i] || "system".equals(message.role()) || message.content().length() <= length
                || (i >= observedThroughIndex && message.isRealUserTurn())) {
                continue;
            }
            length = message.content().length();
            index = i;
        }
        return index;
    }
}
