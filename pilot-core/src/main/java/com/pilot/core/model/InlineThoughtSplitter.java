package com.pilot.core.model;

import lombok.Getter;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * 将正文中混入的 think / thinking / thought 推理块改道到推理通道，避免原始思考标签泄漏到可见正文；
 * 全程采用线性扫描（零递归正则），跳过 Markdown 代码围栏与反引号行内代码，并兼容跨流式分片被拆开的标签
 */
class InlineThoughtSplitter {

    private static final String FENCE = "```";
    private static final List<TagPair> TAGS = List.of(
            new TagPair("<think>", "</think>"),
            new TagPair("<thinking>", "</thinking>"),
            new TagPair("<thought>", "</thought>"));

    private TagPair activeTag; // 当前已进入的思考标签对（为 null 表示处于正文区）
    private boolean inFence; // 当前是否处于 Markdown 围栏代码块内
    private String held = ""; // 尚未确定归属的尾部分片缓冲

    @Getter
    private static class TagPair {
        private final String open; // 开始标签（小写）
        private final String close; // 结束标签（小写）

        private TagPair(String open, String close) {
            this.open = open;
            this.close = close;
        }
    }

    @Getter
    private static class TagMatch {
        private final int index; // 命中的标签起始下标
        private final TagPair tag; // 命中的标签对

        private TagMatch(int index, TagPair tag) {
            this.index = index;
            this.tag = tag;
        }
    }

    static boolean containsOpeningTag(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (TagPair tag : TAGS) {
            if (lower.contains(tag.getOpen())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 修复部分中转将连续粗体思考小标题无缝拼接成 **Title1****Title2** 导致粘连的问题
     */
    static String normalizeReasoningMarkdown(String text) {
        if (text == null || text.length() < 6 || !text.contains("****")) {
            return text == null ? "" : text;
        }
        StringBuilder out = new StringBuilder(text.length() + 16);
        int i = 0;
        while (i < text.length()) {
            if (i > 0 && i + 4 < text.length() && text.startsWith("****", i)
                    && !Character.isWhitespace(text.charAt(i - 1)) && text.charAt(i - 1) != '*'
                    && !Character.isWhitespace(text.charAt(i + 4)) && text.charAt(i + 4) != '*') {
                out.append("**\n\n**");
                i += 4;
                continue;
            }
            out.append(text.charAt(i));
            i++;
        }
        return out.toString();
    }

    void accept(String chunk, Consumer<String> answer, Consumer<String> reasoning) {
        held += chunk == null ? "" : chunk;
        while (!held.isEmpty() && advance(answer, reasoning)) {
            // 按当前状态逐步消费缓冲，直到需要等待下一个分片或缓冲清空
        }
    }

    private boolean advance(Consumer<String> answer, Consumer<String> reasoning) {
        if (activeTag != null) return consumeActiveTag(reasoning);
        if (inFence) return consumeFence(answer);
        return consumePlainText(answer);
    }

    private boolean consumeActiveTag(Consumer<String> reasoning) {
        int at = indexOfIgnoreCase(held, activeTag.getClose());
        if (at < 0) {
            int keep = unfinishedIgnoreCase(held, activeTag.getClose());
            emitReasoning(reasoning, held.substring(0, held.length() - keep));
            held = held.substring(held.length() - keep);
            return false;
        }
        emitReasoning(reasoning, held.substring(0, at));
        held = held.substring(at + activeTag.getClose().length());
        activeTag = null;
        return true;
    }

    private boolean consumeFence(Consumer<String> answer) {
        int fenceAt = held.indexOf(FENCE);
        if (fenceAt < 0) {
            int keep = unfinishedExact(held, FENCE);
            ModelHttp.emit(answer, held.substring(0, held.length() - keep));
            held = held.substring(held.length() - keep);
            return false;
        }
        ModelHttp.emit(answer, held.substring(0, fenceAt + FENCE.length()));
        held = held.substring(fenceAt + FENCE.length());
        inFence = false;
        return true;
    }

    private boolean consumePlainText(Consumer<String> answer) {
        int fenceAt = held.indexOf(FENCE);
        TagMatch openMatch = findEarliestOpen(held);
        if (fenceAt < 0 && openMatch == null) {
            int keep = maxUnfinishedOpenOrFence(held);
            ModelHttp.emit(answer, held.substring(0, held.length() - keep));
            held = held.substring(held.length() - keep);
            return false;
        }
        if (fenceAt >= 0 && (openMatch == null || fenceAt < openMatch.getIndex())) {
            ModelHttp.emit(answer, held.substring(0, fenceAt + FENCE.length()));
            held = held.substring(fenceAt + FENCE.length());
            inFence = true;
            return true;
        }
        int openAt = openMatch.getIndex();
        TagPair tag = openMatch.getTag();
        if (openAt > 0 && held.charAt(openAt - 1) == '`') {
            ModelHttp.emit(answer, held.substring(0, openAt + tag.getOpen().length()));
            held = held.substring(openAt + tag.getOpen().length());
            return true;
        }
        ModelHttp.emit(answer, held.substring(0, openAt));
        held = held.substring(openAt + tag.getOpen().length());
        activeTag = tag;
        return true;
    }

    void finish(Consumer<String> answer, Consumer<String> reasoning) {
        if (activeTag != null) {
            emitReasoning(reasoning, held);
        } else {
            ModelHttp.emit(answer, held);
        }
        held = "";
    }

    private static void emitReasoning(Consumer<String> reasoning, String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        ModelHttp.emit(reasoning, normalizeReasoningMarkdown(chunk));
    }

    private static TagMatch findEarliestOpen(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        TagMatch best = null;
        for (TagPair tag : TAGS) {
            int at = lower.indexOf(tag.getOpen());
            if (at >= 0 && (best == null || at < best.getIndex())) {
                best = new TagMatch(at, tag);
            }
        }
        return best;
    }

    private static int maxUnfinishedOpenOrFence(String text) {
        int keep = unfinishedExact(text, FENCE);
        String lower = text.toLowerCase(Locale.ROOT);
        for (TagPair tag : TAGS) {
            keep = Math.max(keep, unfinishedExact(lower, tag.getOpen()));
        }
        return keep;
    }

    private static int indexOfIgnoreCase(String text, String needleLower) {
        return text.toLowerCase(Locale.ROOT).indexOf(needleLower);
    }

    private static int unfinishedIgnoreCase(String text, String tagLower) {
        return unfinishedExact(text.toLowerCase(Locale.ROOT), tagLower);
    }

    private static int unfinishedExact(String text, String tag) {
        int max = Math.min(text.length(), tag.length() - 1);
        for (int length = max; length > 0; length--) {
            if (tag.startsWith(text.substring(text.length() - length))) {
                return length;
            }
        }
        return 0;
    }
}
