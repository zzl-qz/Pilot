package com.pilot.core.tool.file;

import com.pilot.core.tool.file.ExactEditMatcher.Match;
import com.pilot.core.tool.file.ExactEditTextSupport.LineSpan;
import com.pilot.core.tool.runtime.ReadGuard.LineChange;
import com.pilot.core.tool.runtime.ReadGuard.LineRange;
import com.pilot.kit.util.Checks;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 负责单文件的一处或多处精确替换：解析参数、逐项校验唯一性与无重叠，再一次性拼出新文本。
 */
final class ExactEditBatch {

    static final double MIN_EXCERPT_SIMILARITY = ExactEditExcerptFinder.MIN_EXCERPT_SIMILARITY; // 最接近片段相似度门槛

    private static final int MAX_EDITS_PER_FILE = 64; // 单文件单次批量编辑最大替换项数

    record Edit(String oldText, String newText, Integer startLine, Integer endLine, boolean replaceAll,
            boolean indexed) {
        Edit(String oldText, String newText) {
            this(oldText, newText, null, null, false, false);
        }

        Edit(String oldText, String newText, Integer startLine, Integer endLine, boolean replaceAll) {
            this(oldText, newText, startLine, endLine, replaceAll, false);
        }
    }

    record Applied(String content, int count, int oldLines, int newLines, int tolerantMatches,
            List<LineRange> postEditRanges, List<LineChange> changes) {
        List<String> lineRanges() {
            return postEditRanges.stream()
                    .map(r -> r.start() == r.end() ? "L" + r.start() : "L" + r.start() + "-L" + r.end()).toList();
        }
    }

    record PreviewTarget(String displayPath, String content, List<LineRange> ranges) {
    }

    private ExactEditBatch() {
    }

    /** 把工具入参解析成统一的编辑项列表，兼容单处 old_string/new_string 和多处 edits 数组两种写法。 */
    static List<Edit> parse(Map<String, Object> args) {
        Checks.isNotNull(args, "缺少编辑参数");

        // 两种传参方式互斥：没传 edits 就走单处编辑，传了就校验列表条数上限
        boolean legacy = hasOldOrNew(args);
        Object batch = args.get("edits");
        Checks.isTrue(batch == null || !legacy, "edits 与 old_string/new_string 不能同时提供");
        if (batch == null) {
            return List.of(parseSingleEdit(args, null, null, null));
        }
        Checks.isTrue(batch instanceof List<?> list && !list.isEmpty() && list.size() <= MAX_EDITS_PER_FILE,
                "edits 必须包含 1 到 64 个替换项");

        // edits 只有一项时，允许把顶层 start_line/end_line 当作兜底行号提示传进去
        List<?> entries = (List<?>) batch;
        Integer topStart = entries.size() == 1 ? parseOptionalLine(args.get("start_line"), "start_line") : null;
        Integer topEnd = entries.size() == 1 ? parseOptionalLine(args.get("end_line"), "end_line") : null;
        if (topStart != null && topEnd != null) {
            Checks.isTrue(topEnd >= topStart, "end_line(" + topEnd + ") 不能小于 start_line(" + topStart + ")");
        }

        // 逐项解析并校验每条替换规则
        List<Edit> edits = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            int index = i;
            Checks.isTrue(entries.get(i) instanceof Map<?, ?>,
                    () -> new IllegalArgumentException("edits[" + index + "] 需要非空 old_string 和字符串 new_string"));
            edits.add(parseSingleEdit((Map<?, ?>) entries.get(i), "edits[" + index + "]", topStart, topEnd));
        }
        return List.copyOf(edits);
    }

    static Applied apply(String original, List<Edit> edits) {
        return apply(original, edits, "");
    }

    /**
     * 在内存中验证并定位同一文件的全部替换项；任意一处失配、歧义、空操作或区间重叠均整体拒绝
     */
    static Applied apply(String original, List<Edit> edits, String displayPath) {
        // 1. 分离 BOM 并统一为 LF 进行定位，保留原文件主导换行符待最终还原
        String bom = original.startsWith("\uFEFF") ? "\uFEFF" : "";
        String body = bom.isEmpty() ? original : original.substring(1);
        String eol = ExactEditTextSupport.dominantEol(body);
        String normalized = ExactEditTextSupport.normalizeEol(body);
        String fileTag = displayPath == null || displayPath.isBlank() ? "" : "（文件 " + displayPath + "）";

        // 2. 逐项校验空操作/省略占位并按精确到容错的优先级唯一定位
        List<LineSpan> spans = null;
        List<Match> matches = new ArrayList<>(edits.size());
        int[] stats = new int[3]; // [0]=oldLines, [1]=newLines, [2]=tolerantMatches
        for (int i = 0; i < edits.size(); i++) {
            Edit edit = edits.get(i);
            String search = ExactEditTextSupport.normalizeEol(edit.oldText());
            String replacement = ExactEditTextSupport.normalizeEol(edit.newText());
            int index = i;
            Checks.isTrue(!search.equals(replacement), () -> new IllegalArgumentException(
                    ExactEditFormatter.formatNoOpSameError("edits[" + index + "]" + fileTag, search)));
            String placeholder = OmissionPlaceholderGuard.findPlaceholderLine(replacement, search);
            Checks.isTrue(placeholder == null, () -> new IllegalArgumentException(
                    OmissionPlaceholderGuard.formatError("edits[" + index + "]", placeholder)));

            if (search.isEmpty()) {
                matches.add(buildEmptyFileMatch(normalized, replacement, edits.size(), index, fileTag));
                stats[1] += (int) replacement.lines().count();
                continue;
            }

            List<Match> located = ExactEditMatcher.locateExact(normalized, search, replacement, edit, i);
            if (located.isEmpty()) {
                spans = spans != null ? spans : ExactEditTextSupport.splitLineSpans(normalized);
                located = ExactEditMatcher.locateTolerant(normalized, spans, search, replacement, edit, i, displayPath);
            }
            if (located.isEmpty()) {
                List<String> sourceLines = ExactEditTextSupport.spanTexts(
                        spans != null ? spans : ExactEditTextSupport.splitLineSpans(normalized));
                throw new IllegalArgumentException(ExactEditFormatter.formatNotFoundError(sourceLines, search, edit, index));
            }
            appendLocatedMatches(normalized, located, (int) search.lines().count(), matches, stats, index, fileTag);
        }

        // 3. 按起始位置排序并校验互不重叠，最后单趟拼接输出文本与行号变更记录
        matches.sort(Comparator.comparingInt(Match::getStart));
        for (int i = 1; i < matches.size(); i++) {
            Checks.isTrue(matches.get(i).getStart() >= matches.get(i - 1).getEnd(),
                    "edits 包含重叠或嵌套的 old_string；请合并相邻修改");
        }
        return renderApplied(normalized, bom, eol, matches, stats[0], stats[1], stats[2]);
    }

    /** 空文件允许用 old_string="" 初始化写入；非空文件必须给上下文锚点，防止误把插入写成整文件覆盖。 */
    private static Match buildEmptyFileMatch(String normalized, String replacement, int totalEdits, int index,
            String fileTag) {
        if (!normalized.isEmpty()) {
            throw new IllegalArgumentException(
                    ExactEditFormatter.formatEmptyOldStringError(index, fileTag, normalized));
        }
        Checks.isTrue(totalEdits == 1, () -> new IllegalArgumentException(
                "空文件" + fileTag + "初始化仅支持单个 old_string=\"\" 编辑项，请将全部内容合并到一条 new_string（或改用 write_file）。"));
        return new Match(0, 0, 1, 1, replacement, false);
    }

    /** 汇总本项命中的替换区间与行数统计，并拦截替换后与原文一字不差的空操作。 */
    private static void appendLocatedMatches(String normalized, List<Match> located, int searchLineCount,
            List<Match> matches, int[] stats, int index, String fileTag) {
        boolean anyEffectiveChange = false;
        for (Match item : located) {
            if (!item.getReplacement().equals(normalized.substring(item.getStart(), item.getEnd()))) {
                anyEffectiveChange = true;
            }
            if (item.isTolerant()) stats[2]++;
            matches.add(item);
            stats[0] += searchLineCount;
            stats[1] += (int) item.getReplacement().lines().count();
        }
        Checks.isTrue(anyEffectiveChange, () -> new IllegalArgumentException(
                "edits[" + index + "]" + fileTag + " 替换后内容与原文件完全一致（空操作，未产生任何实际改动），请检查 new_string 是否漏改。"));
    }

    static String dominantEol(String body) {
        return ExactEditTextSupport.dominantEol(body);
    }

    static boolean matchesNonBlankSeq(List<String> fileNonBlank, int start, List<String> needleNonBlank) {
        return ExactEditMatcher.matchesNonBlankSeq(fileNonBlank, start, needleNonBlank);
    }

    static String collapseInlineWhitespaceAndUnicode(String line) {
        return ExactEditTextSupport.collapseInlineWhitespaceAndUnicode(line);
    }

    static String normalizeUnicodePunctuation(String text) {
        return ExactEditTextSupport.normalizeUnicodePunctuation(text);
    }

    static String formatLinesAroundHint(List<String> sourceLines, Integer startLine, Integer endLine) {
        return ExactEditFormatter.formatLinesAroundHint(sourceLines, startLine, endLine);
    }

    static String formatPostEditPreview(String content, List<LineRange> editedRanges) {
        return ExactEditFormatter.formatPostEditPreview(content, editedRanges);
    }

    static String formatMultiFilePostEditPreview(List<PreviewTarget> targets) {
        return ExactEditFormatter.formatMultiFilePostEditPreview(targets);
    }

    static boolean isIndentSensitivePath(String path) {
        return ExactEditTextSupport.isIndentSensitivePath(path);
    }

    static String matchRelativeIndentWindow(String[] window, String[] dedentedNeedle) {
        return ExactEditTextSupport.matchRelativeIndentWindow(window, dedentedNeedle);
    }

    static String commonMinIndent(String[] lines) {
        return ExactEditTextSupport.commonMinIndent(lines);
    }

    static String[] dedentLines(String[] lines, String baseIndent) {
        return ExactEditTextSupport.dedentLines(lines, baseIndent);
    }

    static String reindentReplacement(String replacement, String searchBaseIndent, String fileBaseIndent) {
        return ExactEditTextSupport.reindentReplacement(replacement, searchBaseIndent, fileBaseIndent);
    }

    static String reindentLine(String line, String searchBaseIndent, String fileBaseIndent) {
        return ExactEditTextSupport.reindentLine(line, searchBaseIndent, fileBaseIndent);
    }

    static String formatAmbiguousMatches(List<String> sourceLines, List<Integer> zeroBasedStarts, int matchLineCount) {
        return ExactEditFormatter.formatAmbiguousMatches(sourceLines, zeroBasedStarts, matchLineCount);
    }

    static String formatAmbiguousMatches(List<String> sourceLines, List<Integer> zeroBasedStarts, int matchLineCount,
            int maxPreview, int contextLines) {
        return ExactEditFormatter.formatAmbiguousMatches(sourceLines, zeroBasedStarts, matchLineCount, maxPreview,
                contextLines);
    }

    static String closestExcerpt(String content, String search) {
        return ExactEditExcerptFinder.closestExcerpt(content, search);
    }

    static String closestExcerpt(List<String> sourceLines, List<String> searchLines) {
        return ExactEditExcerptFinder.closestExcerpt(sourceLines, searchLines);
    }

    static String formatLineNumbers(List<Integer> oneBasedLines) {
        return ExactEditFormatter.formatLineNumbers(oneBasedLines);
    }

    static String formatZeroBasedLines(List<Integer> zeroBasedLines) {
        return ExactEditFormatter.formatZeroBasedLines(zeroBasedLines);
    }

    private static boolean hasOldOrNew(Map<?, ?> map) {
        return map.containsKey("old_string") || map.containsKey("new_string") || map.containsKey("old_text")
                || map.containsKey("new_text");
    }

    /** 解析单条编辑项，顺带拦掉新旧内容完全相同的空改和非法行号范围。 */
    private static Edit parseSingleEdit(Map<?, ?> item, String label, Integer fallbackStart, Integer fallbackEnd) {
        // 兼容历史字段名 old_text/new_text，统一校验类型并拦截换行归一化后完全相同的空操作
        Object old = item.containsKey("old_string") ? item.get("old_string") : item.get("old_text");
        Object replacement = item.containsKey("new_string") ? item.get("new_string") : item.get("new_text");
        if (label == null) {
            Checks.isTrue(old instanceof String, "缺少参数 old_string 或 edits");
            Checks.isTrue(replacement instanceof String, "缺少参数 new_string");
        } else {
            Checks.isTrue(old instanceof String && replacement instanceof String,
                    () -> new IllegalArgumentException(label + " 需要字符串 old_string 和 new_string"));
        }
        String oldStr = (String) old;
        String newStr = (String) replacement;
        String normalizedOld = ExactEditTextSupport.normalizeEol(oldStr);
        Checks.isTrue(!normalizedOld.equals(ExactEditTextSupport.normalizeEol(newStr)),
                () -> new IllegalArgumentException(ExactEditFormatter.formatNoOpSameError(label, normalizedOld)));

        // 解析可选行号提示和 replace_all 开关；项内没填行号时回落到顶层兜底值
        String prefix = label == null ? "" : label + " 的 ";
        Integer startLine = parseOptionalLine(item.get("start_line"), prefix + "start_line");
        Integer endLine = parseOptionalLine(item.get("end_line"), prefix + "end_line");
        if (startLine == null && endLine == null) {
            startLine = fallbackStart;
            endLine = fallbackEnd;
        }
        if (startLine != null && endLine != null) {
            Integer resolvedStart = startLine;
            Integer resolvedEnd = endLine;
            Checks.isTrue(resolvedEnd >= resolvedStart, () -> new IllegalArgumentException(
                    prefix + "end_line(" + resolvedEnd + ") 不能小于 start_line(" + resolvedStart + ")"));
        }
        boolean replaceAll = parseOptionalBoolean(item.get("replace_all"), prefix + "replace_all");
        return new Edit(oldStr, newStr, startLine, endLine, replaceAll, label != null);
    }

    /** 解析可选的 1-based 行号参数，同时接受整数和数字字符串，拒绝小数、负数或 0。 */
    private static Integer parseOptionalLine(Object raw, String field) {
        if (raw == null) return null;

        // 数字类型要求是精确整数（防 JSON 传 1.5 被静默截断）
        if (raw instanceof Number number) {
            double val = number.doubleValue();
            int intVal = number.intValue();
            Checks.isTrue(Double.isFinite(val) && val == intVal && intVal >= 1,
                    () -> new IllegalArgumentException(field + " 必须是大于等于 1 的整数"));
            return intVal;
        }

        // 字符串类型去空白后按十进制整数解析
        if (!(raw instanceof String text) || text.strip().isEmpty()) {
            throw new IllegalArgumentException(field + " 必须是大于等于 1 的整数");
        }
        try {
            int parsed = Integer.parseInt(text.strip());
            Checks.isTrue(parsed >= 1, () -> new IllegalArgumentException(field + " 必须是大于等于 1 的整数"));
            return parsed;
        } catch (NumberFormatException parseError) {
            throw new IllegalArgumentException(field + " 必须是大于等于 1 的整数", parseError);
        }
    }

    /** 解析可选布尔参数，容忍工具调用把布尔值传成 "true"/"false" 字符串。 */
    private static boolean parseOptionalBoolean(Object raw, String field) {
        if (raw == null) return false;
        if (raw instanceof Boolean value) return value;
        if (!(raw instanceof String text)) throw new IllegalArgumentException(field + " 必须是布尔值");
        String trimmed = text.strip();
        if ("true".equalsIgnoreCase(trimmed)) return true;
        if ("false".equalsIgnoreCase(trimmed)) return false;
        throw new IllegalArgumentException(field + " 必须是布尔值");
    }

    /** 按顺序一次性拼接所有非重叠替换段，同步计算每处的新行号范围与旧行号偏移变化。 */
    private static Applied renderApplied(String normalized, String bom, String eol, List<Match> matches, int oldLines,
            int newLines, int tolerantMatches) {
        StringBuilder updated = new StringBuilder(normalized.length());
        List<LineRange> postEditRanges = new ArrayList<>(matches.size());
        List<LineChange> changes = new ArrayList<>(matches.size());
        int cursor = 0;
        int lineNumber = 1;
        int lineDelta = 0;

        // 依次拷入未改间隔与替换内容，累计 lineDelta 以便把新行号换算回原文件旧行号
        for (Match match : matches) {
            String gap = normalized.substring(cursor, match.getStart());
            updated.append(gap);
            lineNumber += ExactEditTextSupport.countNewlines(gap);
            int startLine = lineNumber;
            String repl = match.getReplacement();
            updated.append(repl);

            // 记录本次替换带来的行数增减（用于后续更新读守卫里的已读区间）
            int addedNewlines = ExactEditTextSupport.countNewlines(repl);
            int removedNewlines = ExactEditTextSupport.countNewlines(
                    normalized.substring(match.getStart(), match.getEnd()));
            int oldStart = startLine - lineDelta;
            boolean endsAtBreak = removedNewlines > 0 && normalized.charAt(match.getEnd() - 1) == '\n';
            int oldEnd = oldStart + removedNewlines - (endsAtBreak ? 1 : 0);
            changes.add(new LineChange(oldStart, oldEnd, addedNewlines - removedNewlines));
            lineDelta += addedNewlines - removedNewlines;

            // 记下替换后在结果文件中的起止行，供返回预览片段定位
            int endLine = repl.isEmpty() ? startLine
                    : startLine + Math.max(0, repl.endsWith("\n") ? addedNewlines - 1 : addedNewlines);
            postEditRanges.add(new LineRange(startLine, endLine));
            lineNumber += addedNewlines;
            cursor = match.getEnd();
        }

        // 补齐最后一段原文，并把统一后的 LF 还原回原文件的主导换行符与 BOM
        updated.append(normalized, cursor, normalized.length());
        String result = bom + updated.toString().replace("\n", eol);
        return new Applied(result, matches.size(), oldLines, newLines, tolerantMatches, List.copyOf(postEditRanges),
                List.copyOf(changes));
    }
}
