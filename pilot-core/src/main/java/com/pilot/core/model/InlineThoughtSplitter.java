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

    // 快速预检文本里是否出现任意思考开始标签（大小写不敏感）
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

        // 只在两个非空白非星号字符夹着四个星号时断行，避免误拆普通 Markdown 分割线或强调语法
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

    // 喂入一段新到达的流式正文分片，驱动状态机把已确定归属的内容实时吐给对应回调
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

    // 处于思考标签内部时：找到闭合标签就退出思考区，没找全就把可能是半截闭合标签的尾巴留在 held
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

    // 处于 ``` 代码围栏内时原样吐给正文，直到碰到闭合围栏，防止代码里的 <think> 示例被误拆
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

    // 处于普通正文区时：谁先出现就按谁切状态（围栏 > 思考标签），并放行反引号包裹的行内代码标签
    private boolean consumePlainText(Consumer<String> answer) {
        int fenceAt = held.indexOf(FENCE);
        TagMatch openMatch = findEarliestOpen(held);

        // 1. 既没围栏也没思考标签：把确定安全的前缀发给正文，仅扣留末尾可能凑成半截标签的几字符
        if (fenceAt < 0 && openMatch == null) {
            int keep = maxUnfinishedOpenOrFence(held);
            ModelHttp.emit(answer, held.substring(0, held.length() - keep));
            held = held.substring(held.length() - keep);
            return false;
        }

        // 2. 先碰到代码块围栏：切入围栏态，内部不再识别思考标签
        if (fenceAt >= 0 && (openMatch == null || fenceAt < openMatch.getIndex())) {
            ModelHttp.emit(answer, held.substring(0, fenceAt + FENCE.length()));
            held = held.substring(fenceAt + FENCE.length());
            inFence = true;
            return true;
        }

        // 3. 碰到思考开始标签：紧跟在反引号后面的是行内代码示例原样放行，否则切入思考通道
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

    // 流式结束时把 held 里扣留的尾巴全部冲出，防止漏掉最后几个字符
    void finish(Consumer<String> answer, Consumer<String> reasoning) {
        if (activeTag != null) {
            emitReasoning(reasoning, held);
        } else {
            ModelHttp.emit(answer, held);
        }
        held = "";
    }

    // 推送思考增量前顺手修复粘连的粗体小标题
    private static void emitReasoning(Consumer<String> reasoning, String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        ModelHttp.emit(reasoning, normalizeReasoningMarkdown(chunk));
    }

    // 扫描三种思考开始标签，返回最靠前的一次命中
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

    // 计算文本末尾最多可能与任意开始标签或 ``` 围栏构成前缀匹配的长度，用来决定扣留几字节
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

    // 从最长可能前缀往下试，找出 text 末尾正好是 tag 真前缀的最大长度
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
