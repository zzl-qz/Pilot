package com.pilot.core.tool.file;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import com.pilot.core.tool.runtime.ReadGuard.LineChange;
import com.pilot.core.tool.runtime.ReadGuard.LineRange;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/**
 * 一次验证并应用同一文件里的多个替换；任何一处失败都不产生部分修改。
 *
 * <p>匹配优先级（每档均要求唯一命中，命中多处一律报错并给出最小区分上下文，绝不猜测）：
 * <ol>
 *   <li>精确逐字符匹配；</li>
 *   <li>整行忽略行尾空白匹配；</li>
 *   <li>整行保持相对缩进一致的整体缩进偏移匹配（自动按目标缩进对齐 {@code new_string}）；</li>
 *   <li>整行忽略首尾空白 / Unicode 智能引号与破折号归一化 / 非空行序列匹配；</li>
 *   <li>单处唯一空白/换行/Unicode 智能引号归一化匹配（仅当全文件严格唯一命中时生效，绝不猜测多处命中）。</li>
 * </ol>
 */
final class ExactEditBatch {
    static final double MIN_EXCERPT_SIMILARITY = 0.35;
    private static final int LARGE_FILE_LINE_THRESHOLD = 2_000;
    private static final int MAX_FUNNEL_TOKENS = 6;
    private static final int MAX_FUNNEL_HITS = 120;
    private static final int MAX_FUNNEL_CANDIDATES = 1_200;
    private static final int MAX_ANCHORS = 12;
    private static final int MAX_EXCERPT_LINES = 40;
    private static final int EXCERPT_CONTEXT_BEFORE = 10;
    private static final int EXCERPT_CONTEXT_AFTER = 10;
    private static final int MAX_AMBIGUOUS_HITS = 32;
    private static final int MAX_AMBIGUOUS_PREVIEW = 8;
    private static final int AMBIGUOUS_CONTEXT_LINES = 3;
    private static final int LINE_HINT_CLOSE_PROXIMITY = 5;
    private static final int LINE_HINT_MAX_PROXIMITY = 30;
    private static final int LINE_HINT_MIN_MARGIN = 15;
    private static final int LINE_HINT_RATIO_FACTOR = 2;
    private static final int MAX_PREVIEW_LINE_CHARS = 100;
    private static final int MAX_TRIGRAM_CHARS = 160;
    private static final int POST_EDIT_CONTEXT_RADIUS = 2;
    private static final int MAX_POST_EDIT_LINES_PER_FILE = 24;
    private static final int MAX_POST_EDIT_LINES_TOTAL = 32;
    private static final int MAX_POST_EDIT_LINE_CHARS = 160;
    private static final int HINT_WINDOW_RADIUS = 7;
    private static final int HINT_WINDOW_MAX_LINES = 15;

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

    private record PreviewChunk(String text, int linesRendered, boolean truncated) {
    }

    private record Match(int start, int end, int startLine, int endLine, String replacement, boolean tolerant) {
    }

    private record MatchContext(List<String> sourceLines, int editIndex, int matchLines, String modeLabel, Edit edit) {
    }

    private record LineSpan(int start, int end, String text, boolean hasNewline) {
    }

    private record Anchor(String text, String lowerText, long[] trigrams, int weight) {
    }

    private record ScoredCandidate(int line, int hits) {
    }

    private record CollapsedText(String text, int[] startOffsets, int[] endOffsets) {
    }

    private record CollapsedQuery(String normalized, List<LineSpan> spans, String search, String[] needleLines,
        boolean endsWithNewline, String replacement, Edit edit, int editIndex, String displayPath) {
    }

    private ExactEditBatch() {
    }

    static List<Edit> parse(Map<String, Object> args) {
        Checks.isNotNull(args, () -> new IllegalArgumentException("缺少编辑参数"));
        boolean legacy = hasOldOrNew(args);
        Object batch = args.get("edits");
        Checks.isTrue(batch == null || !legacy,
            () -> new IllegalArgumentException("edits 与 old_string/new_string 不能同时提供"));
        if (batch == null) {
            return List.of(parseSingleEdit(args, null, null, null));
        }
        Checks.isTrue(batch instanceof List<?> && !((List<?>)batch).isEmpty() && ((List<?>)batch).size() <= 64,
            () -> new IllegalArgumentException("edits 必须包含 1 到 64 个替换项"));
        List<?> entries = (List<?>)batch;
        Integer topStart = entries.size() == 1 ? parseOptionalLine(args.get("start_line"), "start_line") : null;
        Integer topEnd = entries.size() == 1 ? parseOptionalLine(args.get("end_line"), "end_line") : null;
        if (topStart != null && topEnd != null) {
            Checks.isTrue(topEnd >= topStart,
                () -> new IllegalArgumentException("end_line(" + topEnd + ") 不能小于 start_line(" + topStart + ")"));
        }
        List<Edit> edits = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            int index = i;
            Checks.isTrue(entries.get(i) instanceof Map<?, ?>,
                () -> new IllegalArgumentException("edits[" + index + "] 需要非空 old_string 和字符串 new_string"));
            edits.add(parseSingleEdit((Map<?, ?>)entries.get(i), "edits[" + index + "]", topStart, topEnd));
        }
        return List.copyOf(edits);
    }

    private static boolean hasOldOrNew(Map<?, ?> map) {
        return map.containsKey("old_string") || map.containsKey("new_string") || map.containsKey("old_text")
            || map.containsKey("new_text");
    }

    private static Edit parseSingleEdit(Map<?, ?> item, String label, Integer fallbackStart, Integer fallbackEnd) {
        Object old = item.containsKey("old_string") ? item.get("old_string") : item.get("old_text");
        Object replacement = item.containsKey("new_string") ? item.get("new_string") : item.get("new_text");
        if (label == null) {
            Checks.isTrue(old instanceof String, () -> new IllegalArgumentException("缺少参数 old_string 或 edits"));
            Checks.isTrue(replacement instanceof String, () -> new IllegalArgumentException("缺少参数 new_string"));
        } else {
            Checks.isTrue(old instanceof String && replacement instanceof String,
                () -> new IllegalArgumentException(label + " 需要字符串 old_string 和 new_string"));
        }
        String oldStr = (String)old;
        String newStr = (String)replacement;
        String normalizedOld = normalize(oldStr);
        Checks.isTrue(!normalizedOld.equals(normalize(newStr)),
            () -> new IllegalArgumentException(formatNoOpSameError(label, normalizedOld)));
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

    private static Integer parseOptionalLine(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            double val = number.doubleValue();
            int intVal = number.intValue();
            Checks.isTrue(Double.isFinite(val) && val == intVal && intVal >= 1,
                () -> new IllegalArgumentException(field + " 必须是大于等于 1 的整数"));
            return intVal;
        }
        if (raw instanceof String text) {
            String trimmed = text.strip();
            if (!trimmed.isEmpty()) {
                try {
                    int parsed = Integer.parseInt(trimmed);
                    Checks.isTrue(parsed >= 1, () -> new IllegalArgumentException(field + " 必须是大于等于 1 的整数"));
                    return parsed;
                } catch (NumberFormatException parseError) {
                    throw new IllegalArgumentException(field + " 必须是大于等于 1 的整数", parseError);
                }
            }
        }
        throw new IllegalArgumentException(field + " 必须是大于等于 1 的整数");
    }

    private static boolean parseOptionalBoolean(Object raw, String field) {
        if (raw == null) {
            return false;
        }
        if (raw instanceof Boolean value) {
            return value;
        }
        if (raw instanceof String text) {
            String trimmed = text.strip();
            if ("true".equalsIgnoreCase(trimmed)) {
                return true;
            }
            if ("false".equalsIgnoreCase(trimmed)) {
                return false;
            }
        }
        throw new IllegalArgumentException(field + " 必须是布尔值");
    }

    static Applied apply(String original, List<Edit> edits) {
        return apply(original, edits, "");
    }

    static Applied apply(String original, List<Edit> edits, String displayPath) {
        String bom = original.startsWith("\uFEFF") ? "\uFEFF" : "";
        String body = bom.isEmpty() ? original : original.substring(1);
        String eol = dominantEol(body);
        String normalized = normalize(body);
        List<LineSpan> spans = null;
        List<Match> matches = new ArrayList<>(edits.size());
        int oldLines = 0;
        int newLines = 0;
        int tolerantMatches = 0;
        for (int i = 0; i < edits.size(); i++) {
            Edit edit = edits.get(i);
            String search = normalize(edit.oldText());
            int index = i;
            String replacement = normalize(edit.newText());
            String fileTag = displayPath == null || displayPath.isBlank() ? "" : "（文件 " + displayPath + "）";
            Checks.isTrue(!search.equals(replacement),
                () -> new IllegalArgumentException(formatNoOpSameError("edits[" + index + "]" + fileTag, search)));
            String placeholder = OmissionPlaceholderGuard.findPlaceholderLine(replacement, search);
            Checks.isTrue(placeholder == null, () -> new IllegalArgumentException(
                OmissionPlaceholderGuard.formatError("edits[" + index + "]", placeholder)));
            if (search.isEmpty()) {
                if (!normalized.isEmpty()) {
                    throw new IllegalArgumentException(formatEmptyOldStringError(index, fileTag, normalized));
                }
                Checks.isTrue(edits.size() == 1, () -> new IllegalArgumentException(
                    "空文件" + fileTag + "初始化仅支持单个 old_string=\"\" 编辑项，请将全部内容合并到一条 new_string（或改用 write_file）。"));
                matches.add(new Match(0, 0, 1, 1, replacement, false));
                newLines += (int)replacement.lines().count();
                continue;
            }
            List<Match> located = locateExact(normalized, search, replacement, edit, i);
            if (located.isEmpty()) {
                if (spans == null) {
                    spans = splitLineSpans(normalized);
                }
                located = locateTolerant(normalized, spans, search, replacement, edit, i, displayPath);
            }
            if (located.isEmpty()) {
                List<String> sourceLines = spanTexts(spans != null ? spans : splitLineSpans(normalized));
                throw new IllegalArgumentException(formatNotFoundError(sourceLines, search, edit, index));
            }
            boolean anyEffectiveChange = false;
            int searchLineCount = (int)search.lines().count();
            for (Match item : located) {
                if (!item.replacement().equals(normalized.substring(item.start(), item.end()))) {
                    anyEffectiveChange = true;
                }
                if (item.tolerant()) {
                    tolerantMatches++;
                }
                matches.add(item);
                oldLines += searchLineCount;
                newLines += (int)item.replacement().lines().count();
            }
            Checks.isTrue(anyEffectiveChange, () -> new IllegalArgumentException(
                "edits[" + index + "]" + fileTag + " 替换后内容与原文件完全一致（空操作，未产生任何实际改动），请检查 new_string 是否漏改。"));
        }
        matches.sort(Comparator.comparingInt(Match::start));
        for (int i = 1; i < matches.size(); i++) {
            Checks.isTrue(matches.get(i).start() >= matches.get(i - 1).end(),
                () -> new IllegalArgumentException("edits 包含重叠或嵌套的 old_string；请合并相邻修改"));
        }
        return renderApplied(normalized, bom, eol, matches, oldLines, newLines, tolerantMatches);
    }

    private static String formatEmptyOldStringError(int index, String fileTag, String normalized) {
        long lineCount = normalized.lines().count();
        if (lineCount > EditFileTool.SMALL_FILE_WRITE_HINT_MAX_LINES) {
            return "edits[" + index + "]" + fileTag + " 的 old_string 不能为空（目标文件共 " + lineCount
                + " 行）。请先用 read_file 查看目标插入位置附近原文，在 old_string 中提供相邻 1–3 行上下文作为锚点，并在 new_string 中保留这些锚点行及新增内容。";
        }
        return "edits[" + index + "]" + fileTag
            + " 的 old_string 不能为空（目标文件非空）。要在非空文件中插入内容，请在 old_string 中包含插入点相邻的 1–3 行上下文作为锚点，并在 new_string 中保留这些锚点行及新增内容；如需整文件重写，请改用 write_file。";
    }

    private static String formatNotFoundError(List<String> sourceLines, String search, Edit edit, int index) {
        String hintExcerpt = formatLinesAroundHint(sourceLines, edit.startLine(), edit.endLine());
        String excerpt = closestExcerpt(sourceLines, List.of(search.split("\n", -1)));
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

    private static Applied renderApplied(String normalized, String bom, String eol, List<Match> matches, int oldLines,
        int newLines, int tolerantMatches) {
        StringBuilder updated = new StringBuilder(normalized.length());
        List<LineRange> postEditRanges = new ArrayList<>(matches.size());
        List<LineChange> changes = new ArrayList<>(matches.size());
        int cursor = 0;
        int lineNumber = 1;
        int lineDelta = 0;
        for (Match match : matches) {
            String gap = normalized.substring(cursor, match.start());
            updated.append(gap);
            lineNumber += countNewlines(gap);
            int startLine = lineNumber;
            String repl = match.replacement();
            updated.append(repl);
            int addedNewlines = countNewlines(repl);
            int removedNewlines = countNewlines(normalized.substring(match.start(), match.end()));
            int oldStart = startLine - lineDelta;
            boolean endsAtBreak = removedNewlines > 0 && normalized.charAt(match.end() - 1) == '\n';
            int oldEnd = oldStart + removedNewlines - (endsAtBreak ? 1 : 0);
            changes.add(new LineChange(oldStart, oldEnd, addedNewlines - removedNewlines));
            lineDelta += addedNewlines - removedNewlines;
            int endLine = repl.isEmpty() ? startLine
                : startLine + Math.max(0, repl.endsWith("\n") ? addedNewlines - 1 : addedNewlines);
            postEditRanges.add(new LineRange(startLine, endLine));
            lineNumber += addedNewlines;
            cursor = match.end();
        }
        updated.append(normalized, cursor, normalized.length());
        String result = bom + updated.toString().replace("\n", eol);
        return new Applied(result, matches.size(), oldLines, newLines, tolerantMatches, List.copyOf(postEditRanges),
            List.copyOf(changes));
    }

    static String dominantEol(String body) {
        int crlf = 0;
        int lf = 0;
        int cr = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\r') {
                if (i + 1 < body.length() && body.charAt(i + 1) == '\n') {
                    crlf++;
                    i++;
                } else {
                    cr++;
                }
            } else if (c == '\n') {
                lf++;
            }
        }
        if (crlf > 0 && crlf >= lf && crlf >= cr) {
            return "\r\n";
        }
        if (cr > 0 && cr > lf) {
            return "\r";
        }
        return "\n";
    }

    private static int countNewlines(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    private static List<Match> locateExact(String normalized, String search, String replacement, Edit edit,
        int editIndex) {
        int start = normalized.indexOf(search);
        if (start < 0) {
            return List.of();
        }
        int matchLines = Math.max(1, (int)search.lines().count());
        int second = normalized.indexOf(search, start + search.length());
        if (second < 0) {
            int lineNo = Texts.lineNumberAt(normalized, start);
            return List
                .of(new Match(start, start + search.length(), lineNo, lineNo + matchLines - 1, replacement, false));
        }
        List<Match> candidates = new ArrayList<>();
        int pos = start;
        int prevPos = 0;
        int lineNo = 1;
        while (pos >= 0) {
            lineNo += countNewlinesBetween(normalized, prevPos, pos);
            candidates.add(new Match(pos, pos + search.length(), lineNo, lineNo + matchLines - 1, replacement, false));
            prevPos = pos;
            pos = normalized.indexOf(search, pos + Math.max(1, search.length()));
        }
        List<String> sourceLines = splitNormalizedLines(normalized);
        return resolveCandidates(candidates, edit, new MatchContext(sourceLines, editIndex, matchLines, "", edit));
    }

    private static int countNewlinesBetween(String text, int from, int to) {
        int count = 0;
        for (int i = from; i < to; i++) {
            if (text.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    private static List<Match> locateTolerant(String normalized, List<LineSpan> spans, String search,
        String replacement, Edit edit, int editIndex, String displayPath) {
        boolean endsWithNewline = search.endsWith("\n");
        String core = endsWithNewline ? search.substring(0, search.length() - 1) : search;
        if (core.isEmpty()) {
            return List.of();
        }
        String[] needleLines = core.split("\n", -1);
        if (needleLines.length <= spans.size()) {
            List<Match> trailing =
                locateByTrailingWhitespace(spans, needleLines, endsWithNewline, replacement, edit, editIndex);
            if (!trailing.isEmpty()) {
                return trailing;
            }
            List<Match> relative =
                locateByRelativeIndent(spans, needleLines, endsWithNewline, replacement, edit, editIndex);
            if (!relative.isEmpty()) {
                return relative;
            }
            List<Match> trimmed =
                locateByTrimmedLines(spans, needleLines, endsWithNewline, replacement, edit, editIndex, displayPath);
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
            List<Match> unicode = locateByUnicodePunctuation(spans, needleLines, endsWithNewline, replacement, edit,
                editIndex, displayPath);
            if (!unicode.isEmpty()) {
                return unicode;
            }
            List<Match> nonBlank =
                locateByNonBlankLines(spans, needleLines, endsWithNewline, replacement, edit, editIndex, displayPath);
            if (!nonBlank.isEmpty()) {
                return nonBlank;
            }
        }
        return locateByCollapsedWhitespaceAndUnicode(new CollapsedQuery(normalized, spans, search, needleLines,
            endsWithNewline, replacement, edit, editIndex, displayPath));
    }

    /** 档位 6：多行非空行序列唯一匹配（容忍空行增删漂移，对 Python/YAML 等缩进敏感文件禁用，至少 3 个非空行才启用）。 */
    private static List<Match> locateByNonBlankLines(List<LineSpan> spans, String[] needleLines,
        boolean endsWithNewline, String replacement, Edit edit, int editIndex, String displayPath) {
        if (isIndentSensitivePath(displayPath)) {
            return List.of();
        }
        List<String> needleNonBlank = new ArrayList<>();
        for (String line : needleLines) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                needleNonBlank.add(trimmed);
            }
        }
        if (needleNonBlank.size() < 3) {
            return List.of();
        }
        List<Integer> fileNonBlankIdx = new ArrayList<>();
        List<String> fileNonBlankText = new ArrayList<>();
        for (int i = 0; i < spans.size(); i++) {
            String trimmed = spans.get(i).text().strip();
            if (!trimmed.isEmpty()) {
                fileNonBlankIdx.add(i);
                fileNonBlankText.add(trimmed);
            }
        }
        int need = needleNonBlank.size();
        if (need > fileNonBlankText.size()) {
            return List.of();
        }
        String searchIndent = firstNonBlankIndent(needleLines);
        List<Match> candidates = new ArrayList<>();
        for (int i = 0; i <= fileNonBlankText.size() - need; i++) {
            if (!matchesNonBlankSeq(fileNonBlankText, i, needleNonBlank)) {
                continue;
            }
            int firstSpan = fileNonBlankIdx.get(i);
            int lastSpan = fileNonBlankIdx.get(i + need - 1);
            int spanCount = lastSpan - firstSpan + 1;
            if (endsWithNewline && !spans.get(lastSpan).hasNewline()) {
                continue;
            }
            String aligned =
                reindentReplacement(replacement, searchIndent, firstNonBlankIndent(spans, firstSpan, spanCount));
            candidates.add(tolerantSpanMatch(spans, firstSpan, spanCount, endsWithNewline, aligned));
        }
        return resolveCandidates(candidates, edit,
            new MatchContext(spanTexts(spans), editIndex, needleLines.length, "忽略空行差异后", edit));
    }

    static boolean matchesNonBlankSeq(List<String> fileNonBlank, int start, List<String> needleNonBlank) {
        for (int j = 0; j < needleNonBlank.size(); j++) {
            if (!fileNonBlank.get(start + j).equals(needleNonBlank.get(j))) {
                return false;
            }
        }
        return true;
    }

    /** 档位 2：逐行忽略行尾空白。 */
    private static List<Match> locateByTrailingWhitespace(List<LineSpan> spans, String[] needleLines,
        boolean endsWithNewline, String replacement, Edit edit, int editIndex) {
        int windowSize = needleLines.length;
        List<Match> candidates = new ArrayList<>();
        for (int i = 0; i <= spans.size() - windowSize; i++) {
            if (endsWithNewline && !spans.get(i + windowSize - 1).hasNewline()) {
                continue;
            }
            if (matchesTrimmedTrailing(spans, i, needleLines)) {
                candidates.add(tolerantSpanMatch(spans, i, windowSize, endsWithNewline, replacement));
            }
        }
        return resolveCandidates(candidates, edit,
            new MatchContext(spanTexts(spans), editIndex, windowSize, "忽略行尾空白后", edit));
    }

    /** 档位 3：整体缩进偏移（至少包含一行非空内容，相对缩进必须完全一致）。 */
    private static List<Match> locateByRelativeIndent(List<LineSpan> spans, String[] needleLines,
        boolean endsWithNewline, String replacement, Edit edit, int editIndex) {
        String searchBaseIndent = commonMinIndent(needleLines);
        if (searchBaseIndent == null) {
            return List.of();
        }
        String[] dedentedNeedle = dedentLines(needleLines, searchBaseIndent);
        if (dedentedNeedle == null) {
            return List.of();
        }
        int windowSize = needleLines.length;
        String firstNeedleStripped = dedentedNeedle[0].strip();
        List<Match> candidates = new ArrayList<>();
        for (int i = 0; i <= spans.size() - windowSize; i++) {
            if (endsWithNewline && !spans.get(i + windowSize - 1).hasNewline()) {
                continue;
            }
            if (!spans.get(i).text().strip().equals(firstNeedleStripped)) {
                continue;
            }
            String fileIndent = matchRelativeIndent(spans, i, dedentedNeedle);
            if (fileIndent != null) {
                String aligned = reindentReplacement(replacement, searchBaseIndent, fileIndent);
                candidates.add(tolerantSpanMatch(spans, i, windowSize, endsWithNewline, aligned));
            }
        }
        return resolveCandidates(candidates, edit,
            new MatchContext(spanTexts(spans), editIndex, windowSize, "忽略整体缩进差异后", edit));
    }

    /** 档位 4：逐行忽略首尾空白（对 Python/YAML 等缩进敏感文件禁用）。 */
    private static List<Match> locateByTrimmedLines(List<LineSpan> spans, String[] needleLines, boolean endsWithNewline,
        String replacement, Edit edit, int editIndex, String displayPath) {
        if (isIndentSensitivePath(displayPath) || !hasNonBlankLine(needleLines)) {
            return List.of();
        }
        int windowSize = needleLines.length;
        String searchIndent = firstNonBlankIndent(needleLines);
        List<Match> candidates = new ArrayList<>();
        for (int i = 0; i <= spans.size() - windowSize; i++) {
            if (endsWithNewline && !spans.get(i + windowSize - 1).hasNewline()) {
                continue;
            }
            if (matchesTrimmedBoth(spans, i, needleLines)) {
                String aligned =
                    reindentReplacement(replacement, searchIndent, firstNonBlankIndent(spans, i, windowSize));
                candidates.add(tolerantSpanMatch(spans, i, windowSize, endsWithNewline, aligned));
            }
        }
        return resolveCandidates(candidates, edit,
            new MatchContext(spanTexts(spans), editIndex, windowSize, "忽略首尾空白后", edit));
    }

    /** 档位 5：Unicode 弯引号/破折号/不间断空格归一化 + 空白容错（与 Codex V4A 对齐）。 */
    private static List<Match> locateByUnicodePunctuation(List<LineSpan> spans, String[] needleLines,
        boolean endsWithNewline, String replacement, Edit edit, int editIndex, String displayPath) {
        if (!hasNonBlankLine(needleLines)) {
            return List.of();
        }
        boolean indentSensitive = isIndentSensitivePath(displayPath);
        int windowSize = needleLines.length;
        String[] normNeedle = new String[windowSize];
        for (int j = 0; j < windowSize; j++) {
            String p = normalizeUnicodePunctuation(needleLines[j]);
            normNeedle[j] = indentSensitive ? p.stripTrailing() : p.strip();
        }
        String[] normSpans = new String[spans.size()];
        for (int i = 0; i < spans.size(); i++) {
            String normalizedLine = normalizeUnicodePunctuation(spans.get(i).text());
            normSpans[i] = indentSensitive ? normalizedLine.stripTrailing() : normalizedLine.strip();
        }
        String searchIndent = firstNonBlankIndent(needleLines);
        List<Match> candidates = new ArrayList<>();
        for (int i = 0; i <= spans.size() - windowSize; i++) {
            if (endsWithNewline && !spans.get(i + windowSize - 1).hasNewline()) {
                continue;
            }
            if (matchesPreNormalized(normSpans, i, normNeedle)) {
                String aligned = indentSensitive ? replacement
                    : reindentReplacement(replacement, searchIndent, firstNonBlankIndent(spans, i, windowSize));
                candidates.add(tolerantSpanMatch(spans, i, windowSize, endsWithNewline, aligned));
            }
        }
        return resolveCandidates(candidates, edit,
            new MatchContext(spanTexts(spans), editIndex, windowSize, "归一化 Unicode 标点与空白后", edit));
    }

    private static boolean matchesPreNormalized(String[] normSpans, int start, String[] normNeedle) {
        for (int j = 0; j < normNeedle.length; j++) {
            if (!normSpans[start + j].equals(normNeedle[j])) {
                return false;
            }
        }
        return true;
    }

    /**
     * 单处唯一空白/换行/Unicode 智能引号归一化匹配：将连续空白与换行折叠为单空格并归一化智能引号/破折号/不间断空格，
     * 仅在全文件严格唯一命中时生效；多处命中一律按歧义拒绝，绝不猜测。
     */
    private static List<Match> locateByCollapsedWhitespaceAndUnicode(CollapsedQuery query) {
        boolean indentSensitive = isIndentSensitivePath(query.displayPath());
        if (indentSensitive && query.needleLines().length > 1) {
            return List.of();
        }
        CollapsedText collapsedNeedle = collapseWhitespaceAndUnicode(query.search());
        if (collapsedNeedle.text().isEmpty()) {
            return List.of();
        }
        CollapsedText collapsedSource = collapseWhitespaceAndUnicode(query.normalized());
        List<Match> candidates =
            collectCollapsedCandidates(query, collapsedSource, collapsedNeedle.text(), indentSensitive);
        if (candidates.isEmpty()) {
            return List.of();
        }
        if (candidates.size() == 1) {
            return candidates;
        }
        throw ambiguousMatchError(candidates, new MatchContext(spanTexts(query.spans()), query.editIndex(),
            Math.max(1, query.needleLines().length), "归一化空白/换行/Unicode 标点后", query.edit()), null, false);
    }

    private static List<Match> collectCollapsedCandidates(CollapsedQuery query, CollapsedText source, String needle,
        boolean indentSensitive) {
        List<Match> candidates = new ArrayList<>();
        String haystack = source.text();
        int needleLen = needle.length();
        int cursor = haystack.indexOf(needle);
        while (cursor >= 0) {
            int rawStart = source.startOffsets()[cursor];
            int rawEnd = source.endOffsets()[cursor + needleLen - 1];
            Match candidate = buildCollapsedMatch(query, rawStart, rawEnd, indentSensitive);
            if (candidate != null) {
                candidates.add(candidate);
                if (candidates.size() > MAX_AMBIGUOUS_HITS) {
                    break;
                }
            }
            cursor = haystack.indexOf(needle, cursor + needleLen);
        }
        return candidates;
    }

    private static Match buildCollapsedMatch(CollapsedQuery query, int rawStart, int rawEnd, boolean indentSensitive) {
        List<LineSpan> spans = query.spans();
        int startLineIdx = findSpanIndex(spans, rawStart);
        int endLineIdx = findSpanIndex(spans, Math.max(rawStart, rawEnd - 1));
        if (indentSensitive && startLineIdx != endLineIdx) {
            return null;
        }
        if (!indentSensitive
            && isWholeLineContentMatch(query.normalized(), spans, startLineIdx, endLineIdx, rawStart, rawEnd)) {
            int windowSize = endLineIdx - startLineIdx + 1;
            String aligned = reindentReplacement(query.replacement(), firstNonBlankIndent(query.needleLines()),
                firstNonBlankIndent(spans, startLineIdx, windowSize));
            LineSpan last = spans.get(endLineIdx);
            boolean includeNewline = query.endsWithNewline() && last.hasNewline();
            if (query.endsWithNewline() && !last.hasNewline() && aligned.endsWith("\n")) {
                aligned = aligned.substring(0, aligned.length() - 1);
            }
            return new Match(spans.get(startLineIdx).start(), last.end() + (includeNewline ? 1 : 0), startLineIdx + 1,
                endLineIdx + 1, aligned, true);
        }
        String inlineReplacement = trimInlineReplacementEdge(query.search(), query.replacement());
        return new Match(rawStart, rawEnd, startLineIdx + 1, endLineIdx + 1, inlineReplacement, true);
    }

    private static String trimInlineReplacementEdge(String search, String replacement) {
        String searchLead = leadingWhitespace(search);
        if (!searchLead.isEmpty() && replacement.startsWith(searchLead)) {
            return replacement.substring(searchLead.length());
        }
        return replacement;
    }

    private static boolean isWholeLineContentMatch(String normalized, List<LineSpan> spans, int startLineIdx,
        int endLineIdx, int rawStart, int rawEnd) {
        int lineStart = spans.get(startLineIdx).start();
        for (int i = lineStart; i < rawStart; i++) {
            if (!isCollapsibleWhitespace(mapUnicodeChar(normalized.charAt(i)))) {
                return false;
            }
        }
        int lineEnd = spans.get(endLineIdx).end();
        for (int i = rawEnd; i < lineEnd; i++) {
            if (!isCollapsibleWhitespace(mapUnicodeChar(normalized.charAt(i)))) {
                return false;
            }
        }
        return true;
    }

    private static int findSpanIndex(List<LineSpan> spans, int offset) {
        int low = 0;
        int high = spans.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            LineSpan span = spans.get(mid);
            int limit = span.end() + (span.hasNewline() ? 1 : 0);
            if (offset < span.start()) {
                high = mid - 1;
            } else if (offset >= limit && mid < spans.size() - 1) {
                low = mid + 1;
            } else {
                return mid;
            }
        }
        return Math.max(0, Math.min(spans.size() - 1, low));
    }

    /** 将单行文本的 Unicode 智能引号/破折号/空白及内部连续空白归一化为单空格并去首尾空白（线性单趟，无正则）。 */
    static String collapseInlineWhitespaceAndUnicode(String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        return collapseWhitespaceAndUnicode(line).text();
    }

    private static CollapsedText collapseWhitespaceAndUnicode(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new CollapsedText("", new int[0], new int[0]);
        }
        int length = raw.length();
        StringBuilder out = new StringBuilder(length);
        int[] startOffsets = new int[length];
        int[] endOffsets = new int[length];
        int outLen = 0;
        int spaceRunStart = -1;
        for (int i = 0; i < length; i++) {
            char mapped = mapUnicodeChar(raw.charAt(i));
            if (isCollapsibleWhitespace(mapped)) {
                if (outLen > 0 && spaceRunStart < 0) {
                    spaceRunStart = i;
                }
                continue;
            }
            if (spaceRunStart >= 0) {
                out.append(' ');
                startOffsets[outLen] = spaceRunStart;
                endOffsets[outLen] = i;
                outLen++;
                spaceRunStart = -1;
            }
            out.append(mapped);
            startOffsets[outLen] = i;
            endOffsets[outLen] = i + 1;
            outLen++;
        }
        return new CollapsedText(out.toString(), Arrays.copyOf(startOffsets, outLen),
            Arrays.copyOf(endOffsets, outLen));
    }

    private static boolean isCollapsibleWhitespace(char ch) {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\f' || ch == '\u000B';
    }

    /** 将常见弯引号、Unicode 破折号与不间断空格归一化为 ASCII（线性单趟，无正则）。 */
    static String normalizeUnicodePunctuation(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            char mapped = mapUnicodeChar(c);
            if (mapped != c) {
                if (out == null) {
                    out = new StringBuilder(text.length());
                    out.append(text, 0, i);
                }
                out.append(mapped);
            } else if (out != null) {
                out.append(c);
            }
        }
        return out == null ? text : out.toString();
    }

    private static char mapUnicodeChar(char c) {
        return switch (c) {
            case '\u2018', '\u2019', '\u201A', '\u201B' -> '\'';
            case '\u201C', '\u201D', '\u201E', '\u201F' -> '"';
            case '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2015', '\u2212' -> '-';
            case '\u00A0', '\u2002', '\u2003', '\u2004', '\u2005', '\u2006', '\u2007', '\u2008', '\u2009', '\u200A',
                '\u202F', '\u205F', '\u3000' -> ' ';
            default -> c;
        };
    }

    private static List<Match> resolveCandidates(List<Match> candidates, Edit edit, MatchContext ctx) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        if (edit.replaceAll()) {
            return selectForReplaceAll(candidates, edit, ctx);
        }
        if (candidates.size() == 1) {
            return candidates;
        }
        if (edit.startLine() != null || edit.endLine() != null) {
            return disambiguateByLineHint(candidates, edit.startLine(), edit.endLine(), ctx);
        }
        throw ambiguousMatchError(candidates, ctx, null, false);
    }

    private static List<Match> selectForReplaceAll(List<Match> candidates, Edit edit, MatchContext ctx) {
        if (edit.startLine() == null && edit.endLine() == null) {
            return candidates;
        }
        int lo = edit.startLine() == null ? 1 : edit.startLine();
        int hi = edit.endLine() == null ? Integer.MAX_VALUE : edit.endLine();
        List<Match> filtered = candidates.stream().filter(m -> m.startLine() >= lo && m.startLine() <= hi).toList();
        if (filtered.isEmpty()) {
            String rangeLabel = formatHintRange(edit.startLine(), edit.endLine());
            throw ambiguousMatchError(candidates, ctx,
                "在指定行范围 " + rangeLabel + " 内未命中（文件其他位置共 " + candidates.size() + " 处命中）", true);
        }
        return filtered;
    }

    private static List<Match> disambiguateByLineHint(List<Match> candidates, Integer startLine, Integer endLine,
        MatchContext ctx) {
        if (startLine != null && endLine == null) {
            return disambiguateByStartLine(candidates, startLine, ctx);
        }
        int lo = startLine == null ? 1 : startLine;
        int hi = endLine == null ? Integer.MAX_VALUE : endLine;
        List<Match> contained = candidates.stream().filter(m -> m.startLine() >= lo && m.endLine() <= hi).toList();
        if (contained.size() == 1) {
            return contained;
        }
        List<Match> startsIn = candidates.stream().filter(m -> m.startLine() >= lo && m.startLine() <= hi).toList();
        if (startsIn.size() == 1) {
            return startsIn;
        }
        List<Match> overlaps = candidates.stream().filter(m -> m.endLine() >= lo && m.startLine() <= hi).toList();
        if (overlaps.size() == 1) {
            return overlaps;
        }
        String rangeLabel = formatHintRange(startLine, endLine);
        if (!overlaps.isEmpty()) {
            throw ambiguousMatchError(overlaps, ctx, "在指定行范围 " + rangeLabel + " 内仍匹配到多处", false);
        }
        throw ambiguousMatchError(candidates, ctx,
            "在指定行范围 " + rangeLabel + " 内未命中（文件其他位置共 " + candidates.size() + " 处命中）", true);
    }

    private static List<Match> disambiguateByStartLine(List<Match> candidates, int startLine, MatchContext ctx) {
        List<Match> exact = candidates.stream().filter(m -> m.startLine() == startLine).toList();
        if (exact.size() == 1) {
            return exact;
        }
        List<Match> byDistance =
            candidates.stream().sorted(Comparator.comparingInt((Match m) -> Math.abs(m.startLine() - startLine))
                .thenComparingInt(Match::startLine)).toList();
        int nearestDist = Math.abs(byDistance.get(0).startLine() - startLine);
        int secondDist = Math.abs(byDistance.get(1).startLine() - startLine);
        boolean closeUnique = nearestDist <= LINE_HINT_CLOSE_PROXIMITY && secondDist > LINE_HINT_CLOSE_PROXIMITY;
        boolean adaptiveUnique = nearestDist <= LINE_HINT_MAX_PROXIMITY
            && secondDist >= nearestDist * LINE_HINT_RATIO_FACTOR && (secondDist - nearestDist) >= LINE_HINT_MIN_MARGIN;
        if (closeUnique || adaptiveUnique) {
            return List.of(byDistance.get(0));
        }
        List<Match> near =
            candidates.stream().filter(m -> Math.abs(m.startLine() - startLine) <= LINE_HINT_MAX_PROXIMITY).toList();
        if (near.size() > 1) {
            throw ambiguousMatchError(near, ctx, "在 start_line=" + startLine + " 附近仍匹配到多处", false);
        }
        throw ambiguousMatchError(candidates, ctx,
            "在 start_line=" + startLine + " 附近未命中（文件其他位置共 " + candidates.size() + " 处命中）", true);
    }

    private static String formatNoOpSameError(String subject, String normalizedText) {
        String prefix = subject == null ? "" : subject + " 的 ";
        String snippet = summarizeNoOpSnippet(normalizedText);
        String snippetPart = snippet.isEmpty() ? "" : "（片段：" + snippet + "）";
        return prefix + "old_string 与 new_string 完全相同（空操作，未产生任何实际改动）" + snippetPart
            + "。若该改动此前已生效，请用 git_diff 核对后直接继续；否则请只提供实际变化附近的最短唯一片段并确认 new_string 已包含真实修改。";
    }

    private static String summarizeNoOpSnippet(String normalizedText) {
        if (normalizedText == null || normalizedText.isBlank()) {
            return "";
        }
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

    private static String formatHintRange(Integer startLine, Integer endLine) {
        if (startLine != null && endLine != null) {
            return "L" + startLine + "-L" + endLine;
        }
        if (startLine != null) {
            return "L" + startLine;
        }
        return "L1-L" + endLine;
    }

    private static IllegalArgumentException ambiguousMatchError(List<Match> hits, MatchContext ctx, String detail,
        boolean showHintWindow) {
        List<Integer> oneBased = hits.stream().map(Match::startLine).toList();
        List<Integer> zeroBased = hits.stream().map(m -> m.startLine() - 1).toList();
        String modePart = ctx.modeLabel() == null || ctx.modeLabel().isEmpty() ? "" : "（" + ctx.modeLabel() + "）";
        String reason = detail != null ? detail : "匹配到多处";
        int firstLine = oneBased.getFirst();
        String locationAdvice;
        if (ctx.edit().indexed()) {
            String itemPrefix = "edits[" + ctx.editIndex() + "]";
            locationAdvice = "请扩大上下文，或在该项中指定 " + itemPrefix + ".start_line / " + itemPrefix + ".end_line（例如 "
                + itemPrefix + ".start_line: " + firstLine + "）：";
        } else {
            locationAdvice = "请扩大上下文，或指定 start_line（例如 start_line: " + firstLine + "）：";
        }
        StringBuilder message = new StringBuilder();
        message.append("edits[").append(ctx.editIndex()).append("] 的 old_string").append(modePart).append(reason)
            .append("（第 ").append(formatLineNumbers(oneBased)).append(" 行），无法唯一定位。").append(locationAdvice);
        if (showHintWindow) {
            String actualWindow =
                formatLinesAroundHint(ctx.sourceLines(), ctx.edit().startLine(), ctx.edit().endLine());
            if (!actualWindow.isEmpty()) {
                message.append('\n').append(actualWindow).append("\n文件其他位置的命中：");
            }
        }
        message.append('\n').append(formatAmbiguousMatches(ctx.sourceLines(), zeroBased, ctx.matchLines()));
        return new IllegalArgumentException(message.toString());
    }

    static String formatLinesAroundHint(List<String> sourceLines, Integer startLine, Integer endLine) {
        if (sourceLines == null || sourceLines.isEmpty() || (startLine == null && endLine == null)) {
            return "";
        }
        int total = sourceLines.size();
        int requested = startLine != null ? startLine : endLine;
        String label = startLine != null ? "start_line=" + startLine : "end_line=" + endLine;
        int anchor = Math.max(1, Math.min(total, requested));
        int maxLines = Math.min(total, HINT_WINDOW_MAX_LINES);
        int from = Math.max(1, anchor - HINT_WINDOW_RADIUS);
        int to = Math.min(total, from + maxLines - 1);
        from = Math.max(1, to - maxLines + 1);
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

    static String formatPostEditPreview(String content, List<LineRange> editedRanges) {
        PreviewChunk chunk = renderFilePreview(content, editedRanges, MAX_POST_EDIT_LINES_PER_FILE);
        if (chunk.linesRendered() == 0) {
            return "";
        }
        String suffix = chunk.truncated() ? "\n…（其余修改片段已省略，可用 read_file 查看）" : "";
        return "修改后片段：\n" + chunk.text() + suffix;
    }

    static String formatMultiFilePostEditPreview(List<PreviewTarget> targets) {
        if (targets == null || targets.isEmpty()) {
            return "";
        }
        int remaining = MAX_POST_EDIT_LINES_TOTAL;
        boolean omitted = false;
        StringBuilder out = new StringBuilder();
        for (PreviewTarget target : targets) {
            if (target == null || target.content() == null || target.ranges() == null || target.ranges().isEmpty()) {
                continue;
            }
            if (remaining <= 0) {
                omitted = true;
                continue;
            }
            int budget = Math.min(MAX_POST_EDIT_LINES_PER_FILE, remaining);
            PreviewChunk chunk = renderFilePreview(target.content(), target.ranges(), budget);
            if (chunk.linesRendered() == 0) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append("修改后片段（").append(target.displayPath()).append("）：\n").append(chunk.text());
            remaining -= chunk.linesRendered();
            if (chunk.truncated()) {
                omitted = true;
            }
        }
        if (out.isEmpty()) {
            return "";
        }
        if (omitted) {
            out.append("\n…（其余修改片段已省略，可用 read_file 查看）");
        }
        return out.toString();
    }

    private static PreviewChunk renderFilePreview(String content, List<LineRange> editedRanges, int lineBudget) {
        if (content == null || content.isEmpty() || editedRanges == null || editedRanges.isEmpty() || lineBudget <= 0) {
            return new PreviewChunk("", 0, false);
        }
        List<String> lines = splitContentLines(content);
        if (lines.isEmpty()) {
            return new PreviewChunk("", 0, false);
        }
        List<LineRange> windows = expandAndMergePreviewWindows(editedRanges, lines.size());
        StringBuilder out = new StringBuilder();
        int rendered = 0;
        boolean truncated = false;
        for (int w = 0; w < windows.size(); w++) {
            LineRange window = windows.get(w);
            if (rendered >= lineBudget) {
                truncated = true;
                break;
            }
            if (w > 0) {
                out.append("\n  ...");
            }
            for (int line = window.start(); line <= window.end(); line++) {
                if (rendered >= lineBudget) {
                    truncated = true;
                    break;
                }
                if (!out.isEmpty()) {
                    out.append('\n');
                }
                out.append(line).append(": ").append(clipLine(lines.get(line - 1), MAX_POST_EDIT_LINE_CHARS));
                rendered++;
            }
        }
        return new PreviewChunk(out.toString(), rendered, truncated);
    }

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

    private static List<String> splitContentLines(String content) {
        String body = content.startsWith("\uFEFF") ? content.substring(1) : content;
        return splitNormalizedLines(normalize(body));
    }

    private static List<String> splitNormalizedLines(String normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return List.of();
        }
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

    private static Match tolerantSpanMatch(List<LineSpan> spans, int matchStart, int windowSize,
        boolean endsWithNewline, String replacement) {
        int startOffset = spans.get(matchStart).start();
        LineSpan last = spans.get(matchStart + windowSize - 1);
        int endOffset = last.end() + (endsWithNewline ? 1 : 0);
        return new Match(startOffset, endOffset, matchStart + 1, matchStart + windowSize, replacement, true);
    }

    private static boolean matchesTrimmedBoth(List<LineSpan> spans, int start, String[] needleLines) {
        for (int j = 0; j < needleLines.length; j++) {
            if (!spans.get(start + j).text().strip().equals(needleLines[j].strip())) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasNonBlankLine(String[] lines) {
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static String firstNonBlankIndent(List<LineSpan> spans, int start, int count) {
        for (int j = 0; j < count; j++) {
            String text = spans.get(start + j).text();
            if (!text.isBlank()) {
                return leadingWhitespace(text);
            }
        }
        return "";
    }

    private static String firstNonBlankIndent(String[] lines) {
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                return leadingWhitespace(line);
            }
        }
        return "";
    }

    static boolean isIndentSensitivePath(String path) {
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".py") || lower.endsWith(".yaml") || lower.endsWith(".yml");
    }

    private static boolean matchesTrimmedTrailing(List<LineSpan> spans, int start, String[] needleLines) {
        for (int j = 0; j < needleLines.length; j++) {
            if (!spans.get(start + j).text().stripTrailing().equals(needleLines[j].stripTrailing())) {
                return false;
            }
        }
        return true;
    }

    private static String matchRelativeIndent(List<LineSpan> spans, int start, String[] dedentedNeedle) {
        String[] window = new String[dedentedNeedle.length];
        for (int j = 0; j < dedentedNeedle.length; j++) {
            String line = spans.get(start + j).text();
            if (line.isBlank() != dedentedNeedle[j].isEmpty()) {
                return null;
            }
            window[j] = line;
        }
        return matchRelativeIndentWindow(window, dedentedNeedle);
    }

    /** 校验窗口各行与去缩进模板的相对缩进是否完全一致；一致时返回目标窗口的基础缩进，否则返回 {@code null}。 */
    static String matchRelativeIndentWindow(String[] window, String[] dedentedNeedle) {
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

    /** 计算多行中所有非空行的最短公共前导空白；全为空白行或缩进混用不兼容时返回 null。 */
    static String commonMinIndent(String[] lines) {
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
        for (String line : lines) {
            if (!line.isBlank() && !line.startsWith(min)) {
                return null;
            }
        }
        return min;
    }

    static String[] dedentLines(String[] lines, String baseIndent) {
        String[] result = new String[lines.length];
        int stripLen = baseIndent.length();
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].isBlank()) {
                result[i] = "";
            } else {
                if (!lines[i].startsWith(baseIndent)) {
                    return null;
                }
                result[i] = lines[i].substring(stripLen).stripTrailing();
            }
        }
        return result;
    }

    static String reindentReplacement(String replacement, String searchBaseIndent, String fileBaseIndent) {
        if (replacement.isEmpty() || searchBaseIndent.equals(fileBaseIndent)) {
            return replacement;
        }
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

    private static String leadingWhitespace(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return line.substring(0, i);
    }

    private static List<LineSpan> splitLineSpans(String text) {
        List<LineSpan> spans = new ArrayList<>();
        int start = 0;
        int len = text.length();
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

    private static List<String> spanTexts(List<LineSpan> spans) {
        List<String> lines = new ArrayList<>(spans.size());
        for (LineSpan span : spans) {
            lines.add(span.text());
        }
        return lines;
    }

    private static String normalize(String value) {
        return value.replace("\r\n", "\n").replace('\r', '\n');
    }

    /**
     * 为多处命中生成前后最小区分上下文，帮助模型无需重读大文件即可一次补足唯一锚点。
     */
    static String formatAmbiguousMatches(List<String> sourceLines, List<Integer> zeroBasedStarts, int matchLineCount) {
        return formatAmbiguousMatches(sourceLines, zeroBasedStarts, matchLineCount, MAX_AMBIGUOUS_PREVIEW,
            AMBIGUOUS_CONTEXT_LINES);
    }

    static String formatAmbiguousMatches(List<String> sourceLines, List<Integer> zeroBasedStarts, int matchLineCount,
        int maxPreview, int contextLines) {
        if (sourceLines == null || sourceLines.isEmpty() || zeroBasedStarts == null || zeroBasedStarts.isEmpty()) {
            return "";
        }
        int span = Math.max(1, matchLineCount);
        int previewLimit = Math.max(1, maxPreview);
        int ctx = Math.max(0, contextLines);
        int shown = Math.min(zeroBasedStarts.size(), previewLimit);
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
            if (endIdx > start) {
                if (endIdx - start > 1) {
                    out.append("\n  …（共 ").append(span).append(" 行）");
                }
                out.append("\n  ").append(endIdx + 1).append(": ").append(clipPreviewLine(sourceLines.get(endIdx)));
            }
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

    /** 多行滑动窗口打分：支持基于 3-gram Dice 的抗首词变化模糊锚点定位，低于阈值返回空串防止胡乱推荐。 */
    static String closestExcerpt(String content, String search) {
        return closestExcerpt(List.of(content.split("\\R", -1)), List.of(search.split("\\R", -1)));
    }

    static String closestExcerpt(List<String> sourceLines, List<String> searchLines) {
        if (sourceLines == null || sourceLines.isEmpty() || searchLines == null || searchLines.isEmpty()) {
            return "";
        }
        List<Anchor> anchors = buildAnchors(searchLines);
        if (anchors.isEmpty()) {
            return "";
        }
        int totalWeight = 0;
        for (Anchor anchor : anchors) {
            totalWeight += anchor.weight();
        }
        if (totalWeight <= 0) {
            return "";
        }
        int lineCount = sourceLines.size();
        int windowSpan = Math.max(4, Math.min(24, searchLines.size() + 4));
        int[] candidateStarts = selectCandidateStarts(sourceLines, anchors, windowSpan);
        if (candidateStarts.length == 0) {
            return "";
        }
        String[] strippedCache = new String[lineCount];
        String[] lowerCache = new String[lineCount];
        long[][] trigramCache = new long[lineCount][];
        int bestLine = -1;
        double bestRawScore = 0.0;
        double bestEffectiveScore = 0.0;
        for (int start : candidateStarts) {
            int end = Math.min(lineCount, start + windowSpan);
            double weightedSum = 0.0;
            int searchCursor = start;
            for (Anchor anchor : anchors) {
                double lineBest = 0.0;
                int matchedAt = -1;
                for (int j = searchCursor; j < end; j++) {
                    String candidate = strippedAt(sourceLines, strippedCache, j);
                    if (candidate.isEmpty()) {
                        continue;
                    }
                    double sim = lineSimilarity(candidate, lowerCache, trigramCache, j, anchor);
                    if (sim > lineBest) {
                        lineBest = sim;
                        matchedAt = j;
                        if (sim >= 0.99) {
                            break;
                        }
                    }
                }
                if (lineBest > 0.0) {
                    weightedSum += lineBest * anchor.weight();
                    if (matchedAt >= 0 && lineBest >= 0.45) {
                        searchCursor = Math.min(end, matchedAt + 1);
                    }
                }
            }
            double rawScore = weightedSum / totalWeight;
            double effectiveScore = rawScore;
            if (rawScore >= MIN_EXCERPT_SIMILARITY) {
                String startCandidate = strippedAt(sourceLines, strippedCache, start);
                double firstSim = startCandidate.isEmpty() ? 0.0
                    : lineSimilarity(startCandidate, lowerCache, trigramCache, start, anchors.getFirst());
                effectiveScore = rawScore + 0.03 * firstSim;
            }
            if (effectiveScore > bestEffectiveScore) {
                bestEffectiveScore = effectiveScore;
                bestRawScore = rawScore;
                bestLine = start;
            }
        }
        if (bestLine < 0 || bestRawScore < MIN_EXCERPT_SIMILARITY) {
            return "";
        }
        int matchSpan = Math.max(1, Math.min(18, searchLines.size()));
        int from = Math.max(0, bestLine - EXCERPT_CONTEXT_BEFORE);
        int to = Math.min(lineCount, bestLine + matchSpan + EXCERPT_CONTEXT_AFTER);
        if (to - from > MAX_EXCERPT_LINES) {
            to = Math.min(lineCount, from + MAX_EXCERPT_LINES);
        }
        StringBuilder out = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(i + 1).append(": ").append(sourceLines.get(i));
        }
        String mismatch = firstMismatchHint(sourceLines, bestLine, searchLines, anchors.getFirst(), strippedCache,
            lowerCache, trigramCache);
        if (!mismatch.isEmpty()) {
            out.append('\n').append(mismatch);
        }
        return out.toString();
    }

    private static List<Anchor> buildAnchors(List<String> searchLines) {
        List<Anchor> anchors = new ArrayList<>();
        for (String line : searchLines) {
            String trimmed = line == null ? "" : line.strip();
            if (!trimmed.isEmpty()) {
                anchors.add(new Anchor(trimmed, trimmed.toLowerCase(Locale.ROOT), sortedTrigrams(trimmed),
                    Math.min(trimmed.length(), 40)));
                if (anchors.size() >= MAX_ANCHORS) {
                    break;
                }
            }
        }
        return anchors;
    }

    /** 小文件全量评估；超过 2000 行的大文件先单趟 O(N) 特征词预筛候选窗口，确保毫秒级返回。 */
    private static int[] selectCandidateStarts(List<String> sourceLines, List<Anchor> anchors, int windowSpan) {
        int n = sourceLines.size();
        if (n <= LARGE_FILE_LINE_THRESHOLD) {
            int[] all = new int[n];
            for (int i = 0; i < n; i++) {
                all[i] = i;
            }
            return all;
        }
        List<String> tokens = extractFunnelTokens(anchors);
        if (tokens.isEmpty()) {
            int step = Math.max(1, n / MAX_FUNNEL_CANDIDATES);
            List<Integer> sampled = new ArrayList<>(MAX_FUNNEL_CANDIDATES);
            for (int i = 0; i < n && sampled.size() < MAX_FUNNEL_CANDIDATES; i += step) {
                sampled.add(i);
            }
            return sampled.stream().mapToInt(Integer::intValue).toArray();
        }
        List<ScoredCandidate> hits = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String raw = sourceLines.get(i);
            if (raw == null || raw.isBlank()) {
                continue;
            }
            int matched = 0;
            for (String token : tokens) {
                if (Texts.containsIgnoreCase(raw, token)) {
                    matched++;
                }
            }
            if (matched > 0) {
                hits.add(new ScoredCandidate(i, matched));
            }
        }
        if (hits.isEmpty()) {
            return new int[0];
        }
        hits.sort(Comparator.comparingInt(ScoredCandidate::hits).reversed().thenComparingInt(ScoredCandidate::line));
        int topCount = Math.min(hits.size(), MAX_FUNNEL_HITS);
        boolean[] mark = new boolean[n];
        int selectedCount = 0;
        int lookback = Math.max(4, windowSpan - 1);
        for (int i = 0; i < topCount && selectedCount < MAX_FUNNEL_CANDIDATES; i++) {
            int line = hits.get(i).line();
            int lo = Math.max(0, line - lookback);
            int hi = Math.min(n - 1, line + 1);
            for (int pos = lo; pos <= hi && selectedCount < MAX_FUNNEL_CANDIDATES; pos++) {
                if (!mark[pos]) {
                    mark[pos] = true;
                    selectedCount++;
                }
            }
        }
        int[] starts = new int[selectedCount];
        int idx = 0;
        for (int i = 0; i < n && idx < selectedCount; i++) {
            if (mark[i]) {
                starts[idx++] = i;
            }
        }
        return starts;
    }

    private static List<String> extractFunnelTokens(List<Anchor> anchors) {
        List<Anchor> longestFirst = new ArrayList<>(anchors);
        longestFirst.sort(Comparator.comparingInt((Anchor a) -> a.text().length()).reversed());
        List<String> tokens = new ArrayList<>(MAX_FUNNEL_TOKENS);
        int limit = Math.min(3, longestFirst.size());
        for (int i = 0; i < limit && tokens.size() < MAX_FUNNEL_TOKENS; i++) {
            String text = longestFirst.get(i).text();
            List<String> words = new ArrayList<>();
            int pos = 0;
            while (pos < text.length()) {
                while (pos < text.length() && !isTokenChar(text.charAt(pos))) {
                    pos++;
                }
                int start = pos;
                while (pos < text.length() && isTokenChar(text.charAt(pos))) {
                    pos++;
                }
                if (pos - start >= 4) {
                    words.add(text.substring(start, pos).toLowerCase(Locale.ROOT));
                }
            }
            words.sort(Comparator.comparingInt(String::length).reversed());
            int addedForAnchor = 0;
            for (String w : words) {
                if (!tokens.contains(w)) {
                    tokens.add(w);
                    addedForAnchor++;
                    if (addedForAnchor >= 2 || tokens.size() >= MAX_FUNNEL_TOKENS) {
                        break;
                    }
                }
            }
            if (addedForAnchor == 0 && text.length() >= 4) {
                String fallback = text.substring(0, Math.min(16, text.length())).toLowerCase(Locale.ROOT);
                if (!tokens.contains(fallback)) {
                    tokens.add(fallback);
                }
            }
        }
        return tokens;
    }

    private static boolean isTokenChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static String strippedAt(List<String> sourceLines, String[] cache, int index) {
        String cached = cache[index];
        if (cached == null) {
            String raw = sourceLines.get(index);
            cached = raw == null ? "" : raw.strip();
            cache[index] = cached;
        }
        return cached;
    }

    private static String lowerAt(String candidate, String[] lowerCache, int index) {
        String cached = lowerCache[index];
        if (cached == null) {
            cached = candidate.toLowerCase(Locale.ROOT);
            lowerCache[index] = cached;
        }
        return cached;
    }

    /** 归一到 [0.0, 1.0] 的混合行相似度：3-gram Dice + 按长度比例门控的子串包含 + 轻量前缀加成，彻底摆脱首词变化归零与短行误报。 */
    private static double lineSimilarity(String candidate, String[] lowerCache, long[][] trigramCache, int lineIndex,
        Anchor anchor) {
        String needle = anchor.text();
        if (candidate.isEmpty() || needle.isEmpty()) {
            return 0.0;
        }
        if (candidate.equals(needle)) {
            return 1.0;
        }
        if (candidate.equalsIgnoreCase(needle)) {
            return 0.97;
        }
        int candLen = candidate.length();
        int needleLen = needle.length();
        int minLen = Math.min(candLen, needleLen);
        int maxLen = Math.max(candLen, needleLen);
        if (minLen < 3 || minLen * 3 < maxLen) {
            return 0.0;
        }
        double containsScore = 0.0;
        if (minLen >= 4) {
            boolean contained = candLen > needleLen ? Texts.containsIgnoreCase(candidate, anchor.lowerText())
                : (candLen < needleLen && Texts.containsIgnoreCase(needle, lowerAt(candidate, lowerCache, lineIndex)));
            if (contained) {
                containsScore = 0.25 + 0.70 * ((double)minLen / maxLen);
            }
        }
        long[] candGrams = trigramCache[lineIndex];
        if (candGrams == null) {
            candGrams = sortedTrigrams(candidate);
            trigramCache[lineIndex] = candGrams;
        }
        double dice = sortedTrigramDice(candGrams, anchor.trigrams());
        double prefixBonus = 0.05 * ((double)commonPrefix(candidate, needle) / maxLen);
        return Math.min(0.98, Math.max(containsScore, dice + prefixBonus));
    }

    private static long[] sortedTrigrams(String text) {
        int len = Math.min(text.length(), MAX_TRIGRAM_CHARS);
        if (len < 3) {
            return new long[0];
        }
        long[] grams = new long[len - 2];
        for (int i = 0; i < grams.length; i++) {
            long c0 = Character.toLowerCase(text.charAt(i));
            long c1 = Character.toLowerCase(text.charAt(i + 1));
            long c2 = Character.toLowerCase(text.charAt(i + 2));
            grams[i] = (c0 << 32) | (c1 << 16) | c2;
        }
        Arrays.sort(grams);
        return grams;
    }

    private static double sortedTrigramDice(long[] left, long[] right) {
        if (left.length == 0 || right.length == 0) {
            return 0.0;
        }
        int i = 0;
        int j = 0;
        int common = 0;
        while (i < left.length && j < right.length) {
            if (left[i] == right[j]) {
                common++;
                i++;
                j++;
            } else if (left[i] < right[j]) {
                i++;
            } else {
                j++;
            }
        }
        return (2.0 * common) / (left.length + right.length);
    }

    /** 对比最接近片段与传入 old_string，对齐首行后指出首次字符级不一致的精确行列与局部片段。 */
    private static String firstMismatchHint(List<String> sourceLines, int bestLine, List<String> searchLines,
        Anchor firstAnchor, String[] strippedCache, String[] lowerCache, long[][] trigramCache) {
        int startOffset = 0;
        while (startOffset < searchLines.size() && searchLines.get(startOffset).isBlank()) {
            startOffset++;
        }
        int alignedStart = bestLine;
        double bestAlign = -1.0;
        int alignLo = Math.max(0, bestLine - 1);
        int alignHi = Math.min(sourceLines.size(), bestLine + 3);
        for (int pos = alignLo; pos < alignHi; pos++) {
            String candidate = strippedAt(sourceLines, strippedCache, pos);
            double sim =
                candidate.isEmpty() ? 0.0 : lineSimilarity(candidate, lowerCache, trigramCache, pos, firstAnchor);
            if (sim > bestAlign || (sim == bestAlign && pos == bestLine)) {
                bestAlign = sim;
                alignedStart = pos;
            }
        }
        int limit = Math.min(searchLines.size() - startOffset, sourceLines.size() - alignedStart);
        for (int k = 0; k < limit; k++) {
            String actual = sourceLines.get(alignedStart + k);
            String expected = searchLines.get(startOffset + k);
            if (!actual.equals(expected)) {
                int col = commonPrefix(actual, expected);
                return "首次不一致：第 " + (alignedStart + k + 1) + " 行第 " + (col + 1) + " 列\n  文件："
                    + snippetAround(actual, col) + "\n  传入：" + snippetAround(expected, col);
            }
        }
        return "";
    }

    private static String snippetAround(String line, int column) {
        int start = Math.max(0, column - 20);
        int end = Math.min(line.length(), column + 40);
        String prefix = start > 0 ? "…" : "";
        String suffix = end < line.length() ? "…" : "";
        return prefix + line.substring(start, end) + suffix;
    }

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

    private static int commonPrefix(String left, String right) {
        int limit = Math.min(left.length(), right.length());
        int i = 0;
        while (i < limit && left.charAt(i) == right.charAt(i)) {
            i++;
        }
        return i;
    }
}
