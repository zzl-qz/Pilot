package com.pilot.core.tool.file;

import com.pilot.core.tool.runtime.ReadGuard.LineRange;
import com.pilot.core.util.Texts;
import lombok.Getter;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 精确替换与补丁共用的修改后预览、多处命中区分上下文及可操作错误提示格式化工具
 */
final class ExactEditFormatter {

    static final int MAX_AMBIGUOUS_HITS = 32; // 多处命中列表的最大展开数

    private static final int MAX_AMBIGUOUS_PREVIEW = 8; // 默认多处命中上下文最大展示数
    private static final int AMBIGUOUS_CONTEXT_LINES = 3; // 默认多处命中前后附带上下文行数
    private static final int MAX_PREVIEW_LINE_CHARS = 100; // 多处命中预览单行截断长度
    private static final int POST_EDIT_CONTEXT_RADIUS = 2; // 修改后预览片段的前后扩展行数
    private static final int MAX_POST_EDIT_LINES_PER_FILE = 24; // 单文件修改后预览最大行数
    private static final int MAX_POST_EDIT_LINES_TOTAL = 32; // 多文件批量修改后预览总行数上限
    private static final int MAX_POST_EDIT_LINE_CHARS = 160; // 修改后预览与行号窗口单行截断长度
    private static final int HINT_WINDOW_RADIUS = 7; // 行号提示附近回显半径
    private static final int HINT_WINDOW_MAX_LINES = 15; // 行号提示附近回显最大行数

    private ExactEditFormatter() {
    }

    /** 生成“新旧文本完全一致”的空操作报错，附带首末行摘要方便排查是不是重复改了。 */
    static String formatNoOpSameError(String subject, String normalizedText) {
        String prefix = subject == null ? "" : subject + " 的 ";
        String snippet = summarizeNoOpSnippet(normalizedText);
        String snippetPart = snippet.isEmpty() ? "" : "（片段：" + snippet + "）";
        return prefix + "old_string 与 new_string 完全相同（空操作，未产生任何实际改动）" + snippetPart
                + "。若该改动此前已生效，请用 git_diff 核对后直接继续；否则请只提供实际变化附近的最短唯一片段并确认 new_string 已包含真实修改。";
    }

    /** 对非空文件传空 old_string 时给出引导文案，大文件提示先查锚点，小文件可建议改用 write_file。 */
    static String formatEmptyOldStringError(int index, String fileTag, String normalized) {
        long lineCount = normalized.lines().count();
        if (lineCount > EditFileTool.SMALL_FILE_WRITE_HINT_MAX_LINES) {
            return "edits[" + index + "]" + fileTag + " 的 old_string 不能为空（目标文件共 " + lineCount
                    + " 行）。请先用 read_file 查看目标插入位置附近原文，在 old_string 中提供相邻 1–3 行上下文作为锚点，并在 new_string 中保留这些锚点行及新增内容。";
        }
        return "edits[" + index + "]" + fileTag
                + " 的 old_string 不能为空（目标文件非空）。要在非空文件中插入内容，请在 old_string 中包含插入点相邻的 1–3 行上下文作为锚点，并在 new_string 中保留这些锚点行及新增内容；如需整文件重写，请改用 write_file。";
    }

    /** 组装未找到 old_string 的诊断报错，同时附带提示行号附近原文与最相似片段。 */
    static String formatNotFoundError(List<String> sourceLines, String search, ExactEditBatch.Edit edit, int index) {
        String hintExcerpt = formatLinesAroundHint(sourceLines, edit.startLine(), edit.endLine());
        String excerpt = ExactEditExcerptFinder.closestExcerpt(sourceLines, List.of(search.split("\n", -1)));
        if (excerpt.isEmpty()) {
            String base = "edits[" + index + "] 未找到 old_string（文件内未找到高相似度片段，请确认目标文件或用 search_text / read_file 核对）。";
            return hintExcerpt.isEmpty() ? base : base + "\n" + hintExcerpt;
        }
        if (hintExcerpt.isEmpty()) {
            return "edits[" + index + "] 未找到 old_string。最接近的文件片段：\n" + excerpt + "\n请基于该片段提供更精确的旧内容。";
        }
        return "edits[" + index + "] 未找到 old_string。\n" + hintExcerpt + "\n最接近的文件片段：\n" + excerpt
                + "\n请基于该片段提供更精确的旧内容。";
    }

    /** 把可选的起止行号格式化为 L10-L20 / L10 / L1-L20 标签。 */
    static String formatHintRange(Integer startLine, Integer endLine) {
        if (startLine != null && endLine != null) {
            return "L" + startLine + "-L" + endLine;
        }
        if (startLine != null) {
            return "L" + startLine;
        }
        return "L1-L" + endLine;
    }

    /** 回显 start_line/end_line 附近最多 15 行真实内容，并标出请求行越界时的文件末尾。 */
    static String formatLinesAroundHint(List<String> sourceLines, Integer startLine, Integer endLine) {
        if (sourceLines == null || sourceLines.isEmpty() || (startLine == null && endLine == null)) {
            return "";
        }

        // 把请求行号夹进合法范围，以它为中心向前后各扩 7 行并确保窗口贴边时不缩水
        int total = sourceLines.size();
        int requested = startLine != null ? startLine : endLine;
        String label = startLine != null ? "start_line=" + startLine : "end_line=" + endLine;
        int anchor = Math.max(1, Math.min(total, requested));
        int maxLines = Math.min(total, HINT_WINDOW_MAX_LINES);
        int from = Math.max(1, anchor - HINT_WINDOW_RADIUS);
        int to = Math.min(total, from + maxLines - 1);
        from = Math.max(1, to - maxLines + 1);

        // 输出窗口头部说明与带行号代码，目标行用 ">" 高亮标出
        StringBuilder out = new StringBuilder();
        out.append("当前文件第 ").append(from).append('-').append(to).append(" 行（").append(label);
        if (requested > total) {
            out.append(" 超出文件总行数 ").append(total).append("，以下为末尾实际内容）：");
        } else {
            out.append(" 附近实际内容）：");
        }
        for (int line = from; line <= to; line++) {
            out.append(line == anchor && requested <= total ? "\n> " : "\n  ").append(line).append(": ")
                    .append(clipLine(sourceLines.get(line - 1), MAX_POST_EDIT_LINE_CHARS));
        }
        return out.toString();
    }

    /** 生成单文件修改后的带行号预览片段，超出行数上限时追加省略提示。 */
    static String formatPostEditPreview(String content, List<LineRange> editedRanges) {
        PreviewChunk chunk = renderFilePreview(content, editedRanges, MAX_POST_EDIT_LINES_PER_FILE);
        if (chunk.getLinesRendered() == 0) {
            return "";
        }
        String suffix = chunk.isTruncated() ? "\n…（其余修改片段已省略，可用 read_file 查看）" : "";
        return "修改后片段：\n" + chunk.getText() + suffix;
    }

    /** 在总行数预算内依次渲染多文件修改后的预览片段，防止批量 patch 返回刷屏。 */
    static String formatMultiFilePostEditPreview(List<ExactEditBatch.PreviewTarget> targets) {
        if (targets == null || targets.isEmpty()) {
            return "";
        }

        // 逐个文件消耗剩余行预算，预算用完后仅标记省略不再继续拼接
        int remaining = MAX_POST_EDIT_LINES_TOTAL;
        boolean omitted = false;
        StringBuilder out = new StringBuilder();
        for (ExactEditBatch.PreviewTarget target : targets) {
            if (target == null || target.content() == null || target.ranges() == null || target.ranges().isEmpty()) {
                continue;
            }
            if (remaining <= 0) {
                omitted = true;
                continue;
            }
            int budget = Math.min(MAX_POST_EDIT_LINES_PER_FILE, remaining);
            PreviewChunk chunk = renderFilePreview(target.content(), target.ranges(), budget);
            if (chunk.getLinesRendered() == 0) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append("修改后片段（").append(target.displayPath()).append("）：\n").append(chunk.getText());
            remaining -= chunk.getLinesRendered();
            if (chunk.isTruncated()) {
                omitted = true;
            }
        }

        // 全部为空返回空串，有截断则在末尾补一句查看提示
        if (out.isEmpty()) {
            return "";
        }
        if (omitted) {
            out.append("\n…（其余修改片段已省略，可用 read_file 查看）");
        }
        return out.toString();
    }

    /**
     * 为多处命中生成前后最小区分上下文，帮助模型无需重读大文件即可一次补足唯一锚点
     */
    static String formatAmbiguousMatches(List<String> sourceLines, List<Integer> zeroBasedStarts, int matchLineCount) {
        return formatAmbiguousMatches(sourceLines, zeroBasedStarts, matchLineCount, MAX_AMBIGUOUS_PREVIEW,
                AMBIGUOUS_CONTEXT_LINES);
    }

    /** 展示前若干处歧义命中的首末行及其前后上下文，方便调用方快速挑出能区分位置的锚点。 */
    static String formatAmbiguousMatches(List<String> sourceLines, List<Integer> zeroBasedStarts, int matchLineCount,
            int maxPreview, int contextLines) {
        if (sourceLines == null || sourceLines.isEmpty() || zeroBasedStarts == null || zeroBasedStarts.isEmpty()) {
            return "";
        }
        int span = Math.max(1, matchLineCount);
        int previewLimit = Math.max(1, maxPreview);
        int ctx = Math.max(0, contextLines);
        int shown = Math.min(zeroBasedStarts.size(), previewLimit);

        // 逐处拼出“前文 -> > 命中首行 -> 命中末行 -> 后文”，中间长段落折叠显示总行数
        StringBuilder out = new StringBuilder();
        for (int idx = 0; idx < shown; idx++) {
            int start = zeroBasedStarts.get(idx);
            if (start < 0 || start >= sourceLines.size()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append("[命中 ").append(idx + 1).append(" @ L").append(start + 1).append(']');
            int beforeFrom = Math.max(0, start - ctx);
            for (int b = beforeFrom; b < start; b++) {
                out.append("\n  ").append(b + 1).append(": ").append(clipPreviewLine(sourceLines.get(b)));
            }
            out.append("\n> ").append(start + 1).append(": ").append(clipPreviewLine(sourceLines.get(start)));
            int endIdx = Math.min(sourceLines.size() - 1, start + span - 1);
            appendAmbiguousEndLines(out, sourceLines, start, endIdx, span);
            int afterTo = Math.min(sourceLines.size(), endIdx + 1 + ctx);
            for (int a = endIdx + 1; a < afterTo; a++) {
                out.append("\n  ").append(a + 1).append(": ").append(clipPreviewLine(sourceLines.get(a)));
            }
        }
        if (zeroBasedStarts.size() > shown) {
            out.append("\n… 仅展示前 ").append(shown).append(" 处上下文");
        }
        return out.toString();
    }

    /** 把 1-based 行号列表拼成中文顿号串，超过上限时截断并附上总命中数。 */
    static String formatLineNumbers(List<Integer> oneBasedLines) {
        if (oneBasedLines.size() <= MAX_AMBIGUOUS_HITS) {
            return oneBasedLines.stream().map(String::valueOf).collect(Collectors.joining("、"));
        }
        return oneBasedLines.stream().limit(MAX_AMBIGUOUS_HITS).map(String::valueOf).collect(Collectors.joining("、"))
                + " 等共 " + oneBasedLines.size() + " 处";
    }

    static String formatZeroBasedLines(List<Integer> zeroBasedLines) {
        return formatLineNumbers(zeroBasedLines.stream().map(i -> i + 1).toList());
    }

    /** 提取空操作片段的首末非空行做简短回显，避免把大段原文全塞进报错里。 */
    private static String summarizeNoOpSnippet(String normalizedText) {
        if (normalizedText == null || normalizedText.isBlank()) {
            return "";
        }
        // 去掉纯空行，单行直接展示，多行只展示首行和末行并标明总行数
        List<String> nonBlank = normalizedText.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        if (nonBlank.isEmpty()) {
            return "";
        }
        String first = Texts.oneLine(nonBlank.getFirst(), 60);
        if (nonBlank.size() == 1) {
            return "「" + first + "」";
        }
        String last = Texts.oneLine(nonBlank.getLast(), 60);
        return "首行「" + first + "」 … 末行「" + last + "」（共 " + nonBlank.size() + " 行）";
    }

    private static void appendAmbiguousEndLines(StringBuilder out, List<String> sourceLines, int start, int endIdx,
            int span) {
        if (endIdx <= start) return;
        if (endIdx - start > 1) out.append("\n  …（共 ").append(span).append(" 行）");
        out.append("\n  ").append(endIdx + 1).append(": ").append(clipPreviewLine(sourceLines.get(endIdx)));
    }

    /** 在行数预算内把各处修改区间扩成上下文窗口并合并，按顺序渲染带行号预览。 */
    private static PreviewChunk renderFilePreview(String content, List<LineRange> editedRanges, int lineBudget) {
        if (content == null || content.isEmpty() || editedRanges == null || editedRanges.isEmpty() || lineBudget <= 0) {
            return new PreviewChunk("", 0, false);
        }
        List<String> lines = ExactEditTextSupport.splitContentLines(content);
        if (lines.isEmpty()) {
            return new PreviewChunk("", 0, false);
        }

        // 先把相邻修改区间的上下文窗口合并去重，再按剩余行预算逐段输出
        List<LineRange> windows = expandAndMergePreviewWindows(editedRanges, lines.size());
        StringBuilder out = new StringBuilder();
        int rendered = 0;
        boolean truncated = false;
        for (int w = 0; w < windows.size(); w++) {
            if (rendered >= lineBudget) {
                truncated = true;
                break;
            }
            if (w > 0) out.append("\n  ...");
            LineRange window = windows.get(w);
            int windowLen = window.end() - window.start() + 1;
            int toRender = Math.min(windowLen, lineBudget - rendered);
            appendPreviewLines(out, lines, window.start(), window.start() + toRender - 1);
            rendered += toRender;
            if (toRender < windowLen) {
                truncated = true;
                break;
            }
        }
        return new PreviewChunk(out.toString(), rendered, truncated);
    }

    private static void appendPreviewLines(StringBuilder out, List<String> lines, int startLine, int endLine) {
        for (int line = startLine; line <= endLine; line++) {
            if (!out.isEmpty()) out.append('\n');
            out.append(line).append(": ").append(clipLine(lines.get(line - 1), MAX_POST_EDIT_LINE_CHARS));
        }
    }

    /** 把每个修改区间前后各扩 2 行并合并重叠窗口，保证相邻改动不会重复打印同一行。 */
    private static List<LineRange> expandAndMergePreviewWindows(List<LineRange> editedRanges, int totalLines) {
        List<LineRange> merged = List.of();
        for (LineRange range : editedRanges) {
            int clampedStart = Math.max(1, Math.min(totalLines, range.start()));
            int clampedEnd = Math.max(clampedStart, Math.min(totalLines, range.end()));
            int lo = Math.max(1, clampedStart - POST_EDIT_CONTEXT_RADIUS);
            int hi = Math.min(totalLines, clampedEnd + POST_EDIT_CONTEXT_RADIUS);
            merged = LineRange.merge(merged, new LineRange(lo, hi));
        }
        return merged;
    }

    private static String clipPreviewLine(String line) {
        return clipLine(line, MAX_PREVIEW_LINE_CHARS);
    }

    private static String clipLine(String line, int maxChars) {
        if (line == null) {
            return "";
        }
        if (line.length() <= maxChars) {
            return line;
        }
        return line.substring(0, maxChars) + "…";
    }

    @Getter
    private static class PreviewChunk {

        private final String text; // 已渲染的带行号片段文本
        private final int linesRendered; // 实际输出的正文行数
        private final boolean truncated; // 是否因预算上限省略了剩余片段

        private PreviewChunk(String text, int linesRendered, boolean truncated) {
            this.text = text;
            this.linesRendered = linesRendered;
            this.truncated = truncated;
        }
    }
}
