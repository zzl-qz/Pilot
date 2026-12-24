package com.pilot.core.tool.file;

import lombok.Getter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 精确替换与补丁定位共用的文本归一化、行跨度切分、缩进对齐及 Unicode 标点归一化工具
 */
final class ExactEditTextSupport {

    private ExactEditTextSupport() {
    }

    /**
     * 统计正文中占主导地位的换行符（CRLF / CR / LF），保留目标文件原有跨平台换行约定
     */
    static String dominantEol(String body) {
        // 单趟计数三种换行符，遇到 CRLF 时跳两格以免把 \n 重复算进 LF
        int crlf = 0;
        int lf = 0;
        int cr = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\r' && i + 1 < body.length() && body.charAt(i + 1) == '\n') {
                crlf++;
                i++;
            } else if (c == '\r') {
                cr++;
            } else if (c == '\n') {
                lf++;
            }
        }

        // 平手时优先保留 CRLF，其次 LF，无换行时默认返回 LF
        if (crlf > 0 && crlf >= lf && crlf >= cr) {
            return "\r\n";
        }
        if (cr > 0 && cr > lf) {
            return "\r";
        }
        return "\n";
    }

    static String normalizeEol(String value) {
        return value.replace("\r\n", "\n").replace('\r', '\n');
    }

    static int countNewlines(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    static int countNewlinesBetween(String text, int from, int to) {
        int count = 0;
        for (int i = from; i < to; i++) {
            if (text.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    /** 把归一化后的 LF 正文切成带字符偏移的行跨度列表，空文件补一条空跨度方便统一处理。 */
    static List<LineSpan> splitLineSpans(String text) {
        List<LineSpan> spans = new ArrayList<>();
        int start = 0;
        int len = text.length();

        // 逐个换行符切出每行的起止偏移与正文，记录末尾是否紧跟 '\n'
        while (start < len) {
            int nl = text.indexOf('\n', start);
            if (nl < 0) {
                spans.add(new LineSpan(start, len, text.substring(start, len), false));
                break;
            }
            spans.add(new LineSpan(start, nl, text.substring(start, nl), true));
            start = nl + 1;
        }
        if (len == 0) {
            spans.add(new LineSpan(0, 0, "", false));
        }
        return spans;
    }

    static List<String> spanTexts(List<LineSpan> spans) {
        List<String> lines = new ArrayList<>(spans.size());
        for (LineSpan span : spans) {
            lines.add(span.getText());
        }
        return lines;
    }

    static List<String> splitContentLines(String content) {
        String body = content.startsWith("\uFEFF") ? content.substring(1) : content;
        return splitNormalizedLines(normalizeEol(body));
    }

    /** 把 LF 正文拆成行列表；若末尾以换行结束则丢掉最后一个虚拟空元素，和编辑器行号一致。 */
    static List<String> splitNormalizedLines(String normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return List.of();
        }
        // split(-1) 会给末尾换行多产出一个空串，这里裁掉避免行总数多算一行
        String[] parts = normalized.split("\n", -1);
        int len = normalized.endsWith("\n") ? parts.length - 1 : parts.length;
        if (len <= 0) {
            return List.of();
        }
        List<String> result = new ArrayList<>(len);
        for (int i = 0; i < len; i++) {
            result.add(parts[i]);
        }
        return result;
    }

    /** 二分查找字符偏移量落在哪一行（0-based），用于把折叠匹配反映射回行号。 */
    static int findSpanIndex(List<LineSpan> spans, int offset) {
        int low = 0;
        int high = spans.size() - 1;
        // 每行覆盖区间含末尾换行符 1 个字符，落在区间内即命中
        while (low <= high) {
            int mid = (low + high) >>> 1;
            LineSpan span = spans.get(mid);
            int limit = span.getEnd() + (span.isHasNewline() ? 1 : 0);
            if (offset < span.getStart()) {
                high = mid - 1;
            } else if (offset >= limit && mid < spans.size() - 1) {
                low = mid + 1;
            } else {
                return mid;
            }
        }
        return Math.max(0, Math.min(spans.size() - 1, low));
    }

    static boolean isIndentSensitivePath(String path) {
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".py") || lower.endsWith(".yaml") || lower.endsWith(".yml");
    }

    static boolean hasNonBlankLine(String[] lines) {
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                return true;
            }
        }
        return false;
    }

    static String leadingWhitespace(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return line.substring(0, i);
    }

    static String firstNonBlankIndent(List<LineSpan> spans, int start, int count) {
        for (int j = 0; j < count; j++) {
            String text = spans.get(start + j).getText();
            if (!text.isBlank()) {
                return leadingWhitespace(text);
            }
        }
        return "";
    }

    static String firstNonBlankIndent(String[] lines) {
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                return leadingWhitespace(line);
            }
        }
        return "";
    }

    static String firstNonBlankIndent(List<String> lines) {
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                return leadingWhitespace(line);
            }
        }
        return "";
    }

    /**
     * 校验窗口各行与去缩进模板的相对缩进是否完全一致；一致时返回目标窗口的基础缩进，否则返回 null
     */
    static String matchRelativeIndentWindow(String[] window, String[] dedentedNeedle) {
        // 先求候选窗口自身的公共最浅缩进并剥离，再逐行核对去缩进后的内容
        String fileBaseIndent = commonMinIndent(window);
        if (fileBaseIndent == null) {
            return null;
        }
        String[] dedentedWindow = dedentLines(window, fileBaseIndent);
        if (dedentedWindow == null) {
            return null;
        }
        for (int j = 0; j < dedentedNeedle.length; j++) {
            if (!dedentedWindow[j].equals(dedentedNeedle[j])) {
                return null;
            }
        }
        return fileBaseIndent;
    }

    /**
     * 计算多行中所有非空行的最短公共前导空白；全为空白行或缩进混用不兼容时返回 null
     */
    static String commonMinIndent(String[] lines) {
        // 先找出非空行里最短的前导空白串
        String min = null;
        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            String indent = leadingWhitespace(line);
            if (min == null || indent.length() < min.length()) {
                min = indent;
            }
        }
        if (min == null) {
            return null;
        }

        // 再确认所有非空行都以这个最短缩进开头（防 Tab 与空格混用）
        for (String line : lines) {
            if (!line.isBlank() && !line.startsWith(min)) {
                return null;
            }
        }
        return min;
    }

    /** 按给定的公共缩进前缀逐行去缩进并删行尾空白；有任一行不以该前缀开头则返回 null。 */
    static String[] dedentLines(String[] lines, String baseIndent) {
        String[] result = new String[lines.length];
        int stripLen = baseIndent.length();
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].isBlank()) {
                result[i] = "";
                continue;
            }
            if (!lines[i].startsWith(baseIndent)) return null;
            result[i] = lines[i].substring(stripLen).stripTrailing();
        }
        return result;
    }

    /** 按原文件与搜索片段的缩进差，把替换文本整体平移到目标缩进，保留原有的末尾换行。 */
    static String reindentReplacement(String replacement, String searchBaseIndent, String fileBaseIndent) {
        if (replacement.isEmpty() || searchBaseIndent.equals(fileBaseIndent)) {
            return replacement;
        }
        // 先摘下末尾换行再逐行改缩进，最后原样补回，避免末行多出一截空缩进
        boolean trailingNewline = replacement.endsWith("\n");
        String core = trailingNewline ? replacement.substring(0, replacement.length() - 1) : replacement;
        String[] lines = core.split("\n", -1);
        StringBuilder out = new StringBuilder(replacement.length() + 16);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                out.append('\n');
            }
            out.append(reindentLine(lines[i], searchBaseIndent, fileBaseIndent));
        }
        if (trailingNewline) {
            out.append('\n');
        }
        return out.toString();
    }

    /** 把单行文本的前导缩进从 searchBaseIndent 平移成 fileBaseIndent，空行保持原样。 */
    static String reindentLine(String line, String searchBaseIndent, String fileBaseIndent) {
        if (line.isBlank() || searchBaseIndent.equals(fileBaseIndent)) {
            return line;
        }
        if (!searchBaseIndent.isEmpty() && line.startsWith(searchBaseIndent)) {
            return fileBaseIndent + line.substring(searchBaseIndent.length());
        }
        if (searchBaseIndent.isEmpty()) {
            return fileBaseIndent + line;
        }
        return line;
    }

    /**
     * 将单行文本的 Unicode 智能引号、破折号、空白及内部连续空白归一化为单空格并去首尾空白（线性单趟，无正则）
     */
    static String collapseInlineWhitespaceAndUnicode(String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        return collapseWhitespaceAndUnicode(line).getText();
    }

    /** 把文本里的连续空白/换行压成单个空格、标点转为 ASCII，并同步记录每个输出字符对应的原始起止偏移。 */
    static CollapsedText collapseWhitespaceAndUnicode(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new CollapsedText("", new int[0], new int[0]);
        }
        int length = raw.length();
        StringBuilder out = new StringBuilder(length);
        int[] startOffsets = new int[length];
        int[] endOffsets = new int[length];
        int outLen = 0;
        int spaceRunStart = -1;

        // 遇到空白只记起点，等碰到下一个非空白字符时再刷出一个空格，顺带自动去掉首尾空白
        for (int i = 0; i < length; i++) {
            char mapped = mapUnicodeChar(raw.charAt(i));
            if (isCollapsibleWhitespace(mapped)) {
                spaceRunStart = (outLen > 0 && spaceRunStart < 0) ? i : spaceRunStart;
                continue;
            }
            outLen = flushCollapsedSpace(out, startOffsets, endOffsets, outLen, spaceRunStart, i);
            spaceRunStart = -1;
            out.append(mapped);
            startOffsets[outLen] = i;
            endOffsets[outLen] = i + 1;
            outLen++;
        }
        return new CollapsedText(out.toString(), Arrays.copyOf(startOffsets, outLen),
                Arrays.copyOf(endOffsets, outLen));
    }

    private static int flushCollapsedSpace(StringBuilder out, int[] startOffsets, int[] endOffsets, int outLen,
            int spaceRunStart, int currentIdx) {
        if (spaceRunStart < 0) return outLen;
        out.append(' ');
        startOffsets[outLen] = spaceRunStart;
        endOffsets[outLen] = currentIdx;
        return outLen + 1;
    }

    /**
     * 将常见弯引号、Unicode 破折号与不间断空格归一化为 ASCII（线性单趟，无正则）
     */
    static String normalizeUnicodePunctuation(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        // 懒分配 StringBuilder：整串全是普通 ASCII 时零拷贝直接返回原串
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            char mapped = mapUnicodeChar(c);
            if (mapped == c && out == null) continue;
            if (out == null) {
                out = new StringBuilder(text.length());
                out.append(text, 0, i);
            }
            out.append(mapped);
        }
        return out == null ? text : out.toString();
    }

    static boolean isCollapsibleWhitespace(char ch) {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\f' || ch == '\u000B';
    }

    static char mapUnicodeChar(char c) {
        return switch (c) {
            case '\u2018', '\u2019', '\u201A', '\u201B' -> '\'';
            case '\u201C', '\u201D', '\u201E', '\u201F' -> '"';
            case '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2015', '\u2212' -> '-';
            case '\u00A0', '\u2002', '\u2003', '\u2004', '\u2005', '\u2006', '\u2007', '\u2008', '\u2009', '\u200A',
                    '\u202F', '\u205F', '\u3000' -> ' ';
            default -> c;
        };
    }

    @Getter
    static class LineSpan {

        private final int start; // 行正文在归一化文本中的起始偏移
        private final int end; // 行正文结束偏移（不含换行符）
        private final String text; // 去除换行符后的行内容
        private final boolean hasNewline; // 该行末尾是否紧跟换行符

        LineSpan(int start, int end, String text, boolean hasNewline) {
            this.start = start;
            this.end = end;
            this.text = text;
            this.hasNewline = hasNewline;
        }
    }

    @Getter
    static class CollapsedText {

        private final String text; // 折叠连续空白并归一化 Unicode 标点后的文本
        private final int[] startOffsets; // 折叠后每个字符对应原文本的起始偏移
        private final int[] endOffsets; // 折叠后每个字符对应原文本的结束偏移

        CollapsedText(String text, int[] startOffsets, int[] endOffsets) {
            this.text = text;
            this.startOffsets = startOffsets;
            this.endOffsets = endOffsets;
        }
    }
}
