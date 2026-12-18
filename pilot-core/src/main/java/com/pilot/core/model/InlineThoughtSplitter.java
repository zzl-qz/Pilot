package com.pilot.core.model;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * 将正文中混入的 {@code <think>} / {@code <thinking>} / {@code <thought>} 推理块改道到推理通道，
 * 避免模型或中转把原始思考标签泄漏到可见正文并打碎过程折叠组。
 *
 * <p>全部采用线性扫描（零递归正则），跳过 Markdown 代码围栏与反引号行内代码，并兼容跨流式分片被拆开的标签。
 */
final class InlineThoughtSplitter {
    private static final String FENCE = "```";
    private static final List<TagPair> TAGS = List.of(new TagPair("<think>", "</think>"),
        new TagPair("<thinking>", "</thinking>"), new TagPair("<thought>", "</thought>"));

    private TagPair activeTag;
    private boolean inFence;
    private String held = "";

    private record TagPair(String open, String close) {
    }

    static boolean containsOpeningTag(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (TagPair tag : TAGS) {
            if (lower.contains(tag.open)) {
                return true;
            }
        }
        return false;
    }

    /** 修复部分中转把连续粗体思考小标题无缝拼接成 {@code **Title1****Title2**} 导致粘连的问题。 */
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
        while (!held.isEmpty()) {
            if (activeTag != null) {
                int at = indexOfIgnoreCase(held, activeTag.close);
                if (at < 0) {
                    int keep = unfinishedIgnoreCase(held, activeTag.close);
                    emitReasoning(reasoning, held.substring(0, held.length() - keep));
                    held = held.substring(held.length() - keep);
                    return;
                }
                emitReasoning(reasoning, held.substring(0, at));
                held = held.substring(at + activeTag.close.length());
                activeTag = null;
                continue;
            }
            if (inFence) {
                int fenceAt = held.indexOf(FENCE);
                if (fenceAt < 0) {
                    int keep = unfinishedExact(held, FENCE);
                    ModelHttp.emit(answer, held.substring(0, held.length() - keep));
                    held = held.substring(held.length() - keep);
                    return;
                }
                ModelHttp.emit(answer, held.substring(0, fenceAt + FENCE.length()));
                held = held.substring(fenceAt + FENCE.length());
                inFence = false;
                continue;
            }
            int fenceAt = held.indexOf(FENCE);
            TagMatch openMatch = findEarliestOpen(held);
            if (fenceAt < 0 && openMatch == null) {
                int keep = maxUnfinishedOpenOrFence(held);
                ModelHttp.emit(answer, held.substring(0, held.length() - keep));
                held = held.substring(held.length() - keep);
                return;
            }
            if (fenceAt >= 0 && (openMatch == null || fenceAt < openMatch.index)) {
                ModelHttp.emit(answer, held.substring(0, fenceAt + FENCE.length()));
                held = held.substring(fenceAt + FENCE.length());
                inFence = true;
                continue;
            }
            int openAt = openMatch.index;
            TagPair tag = openMatch.tag;
            if (openAt > 0 && held.charAt(openAt - 1) == '`') {
                ModelHttp.emit(answer, held.substring(0, openAt + tag.open.length()));
                held = held.substring(openAt + tag.open.length());
                continue;
            }
            ModelHttp.emit(answer, held.substring(0, openAt));
            held = held.substring(openAt + tag.open.length());
            activeTag = tag;
        }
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

    private record TagMatch(int index, TagPair tag) {
    }

    private static TagMatch findEarliestOpen(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        TagMatch best = null;
        for (TagPair tag : TAGS) {
            int at = lower.indexOf(tag.open);
            if (at >= 0 && (best == null || at < best.index)) {
                best = new TagMatch(at, tag);
            }
        }
        return best;
    }

    private static int maxUnfinishedOpenOrFence(String text) {
        int keep = unfinishedExact(text, FENCE);
        String lower = text.toLowerCase(Locale.ROOT);
        for (TagPair tag : TAGS) {
            keep = Math.max(keep, unfinishedExact(lower, tag.open));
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
