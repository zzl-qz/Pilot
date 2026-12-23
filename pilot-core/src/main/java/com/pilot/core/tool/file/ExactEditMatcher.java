package com.pilot.core.tool.file;

import com.pilot.core.tool.file.ExactEditDisambiguator.MatchContext;
import com.pilot.core.tool.file.ExactEditTextSupport.CollapsedText;
import com.pilot.core.tool.file.ExactEditTextSupport.LineSpan;
import com.pilot.core.util.Texts;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;

/**
 * 精确替换的多档定位引擎：依次执行精确匹配、行尾空白容错、相对缩进对齐、首尾空白/Unicode 归一化、
 * 非空行序列漂移及单处唯一折叠空白匹配
 */
final class ExactEditMatcher {

    private ExactEditMatcher() {
    }

    /**
     * 档位 1：精确逐字符匹配
     */
    static List<Match> locateExact(String normalized, String search, String replacement, ExactEditBatch.Edit edit,
            int editIndex) {
        int start = normalized.indexOf(search);
        if (start < 0) {
            return List.of();
        }
        int matchLines = Math.max(1, (int) search.lines().count());
        int second = normalized.indexOf(search, start + search.length());
        if (second < 0) {
            int lineNo = Texts.lineNumberAt(normalized, start);
            return List.of(new Match(start, start + search.length(), lineNo, lineNo + matchLines - 1, replacement,
                    false));
        }
        List<Match> candidates = new ArrayList<>();
        int pos = start;
        int prevPos = 0;
        int lineNo = 1;
        while (pos >= 0) {
            lineNo += ExactEditTextSupport.countNewlinesBetween(normalized, prevPos, pos);
            candidates.add(new Match(pos, pos + search.length(), lineNo, lineNo + matchLines - 1, replacement, false));
            prevPos = pos;
            pos = normalized.indexOf(search, pos + Math.max(1, search.length()));
        }
        List<String> sourceLines = ExactEditTextSupport.splitNormalizedLines(normalized);
        return ExactEditDisambiguator.resolveCandidates(candidates, edit,
                new MatchContext(sourceLines, editIndex, matchLines, "", edit));
    }

    /**
     * 档位 2–7：按由严到宽顺序尝试整行容错与单处唯一归一化匹配
     */
    static List<Match> locateTolerant(String normalized, List<LineSpan> spans, String search, String replacement,
            ExactEditBatch.Edit edit, int editIndex, String displayPath) {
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

    static boolean matchesNonBlankSeq(List<String> fileNonBlank, int start, List<String> needleNonBlank) {
        for (int j = 0; j < needleNonBlank.size(); j++) {
            if (!fileNonBlank.get(start + j).equals(needleNonBlank.get(j))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 档位 2：逐行忽略行尾空白
     */
    private static List<Match> locateByTrailingWhitespace(List<LineSpan> spans, String[] needleLines,
            boolean endsWithNewline, String replacement, ExactEditBatch.Edit edit, int editIndex) {
        int windowSize = needleLines.length;
        List<Match> candidates = new ArrayList<>();
        for (int i = 0; i <= spans.size() - windowSize; i++) {
            if (endsWithNewline && !spans.get(i + windowSize - 1).isHasNewline()) {
                continue;
            }
            if (matchesTrimmedTrailing(spans, i, needleLines)) {
                candidates.add(tolerantSpanMatch(spans, i, windowSize, endsWithNewline, replacement));
            }
        }
        return ExactEditDisambiguator.resolveCandidates(candidates, edit,
                new MatchContext(ExactEditTextSupport.spanTexts(spans), editIndex, windowSize, "忽略行尾空白后", edit));
    }

    /**
     * 档位 3：整体缩进偏移（至少包含一行非空内容，相对缩进必须完全一致）
     */
    private static List<Match> locateByRelativeIndent(List<LineSpan> spans, String[] needleLines,
            boolean endsWithNewline, String replacement, ExactEditBatch.Edit edit, int editIndex) {
        String searchBaseIndent = ExactEditTextSupport.commonMinIndent(needleLines);
        if (searchBaseIndent == null) {
            return List.of();
        }
        String[] dedentedNeedle = ExactEditTextSupport.dedentLines(needleLines, searchBaseIndent);
        if (dedentedNeedle == null) {
            return List.of();
        }
        int windowSize = needleLines.length;
        String firstNeedleStripped = dedentedNeedle[0].strip();
        List<Match> candidates = new ArrayList<>();
        for (int i = 0; i <= spans.size() - windowSize; i++) {
            if (endsWithNewline && !spans.get(i + windowSize - 1).isHasNewline()) {
                continue;
            }
            if (!spans.get(i).getText().strip().equals(firstNeedleStripped)) {
                continue;
            }
            String fileIndent = matchRelativeIndent(spans, i, dedentedNeedle);
            if (fileIndent != null) {
                String aligned = ExactEditTextSupport.reindentReplacement(replacement, searchBaseIndent, fileIndent);
                candidates.add(tolerantSpanMatch(spans, i, windowSize, endsWithNewline, aligned));
            }
        }
        return ExactEditDisambiguator.resolveCandidates(candidates, edit,
                new MatchContext(ExactEditTextSupport.spanTexts(spans), editIndex, windowSize, "忽略整体缩进差异后", edit));
    }

    /**
     * 档位 4：逐行忽略首尾空白（对 Python/YAML 等缩进敏感文件禁用）
     */
    private static List<Match> locateByTrimmedLines(List<LineSpan> spans, String[] needleLines, boolean endsWithNewline,
            String replacement, ExactEditBatch.Edit edit, int editIndex, String displayPath) {
        if (ExactEditTextSupport.isIndentSensitivePath(displayPath) || !ExactEditTextSupport.hasNonBlankLine(needleLines)) {
            return List.of();
        }
        int windowSize = needleLines.length;
        String searchIndent = ExactEditTextSupport.firstNonBlankIndent(needleLines);
        List<Match> candidates = new ArrayList<>();
        for (int i = 0; i <= spans.size() - windowSize; i++) {
            if (endsWithNewline && !spans.get(i + windowSize - 1).isHasNewline()) {
                continue;
            }
            if (matchesTrimmedBoth(spans, i, needleLines)) {
                String aligned = ExactEditTextSupport.reindentReplacement(replacement, searchIndent,
                        ExactEditTextSupport.firstNonBlankIndent(spans, i, windowSize));
                candidates.add(tolerantSpanMatch(spans, i, windowSize, endsWithNewline, aligned));
            }
        }
        return ExactEditDisambiguator.resolveCandidates(candidates, edit,
                new MatchContext(ExactEditTextSupport.spanTexts(spans), editIndex, windowSize, "忽略首尾空白后", edit));
    }

    /**
     * 档位 5：Unicode 弯引号/破折号/不间断空格归一化与空白容错（与 Codex V4A 对齐）
     */
    private static List<Match> locateByUnicodePunctuation(List<LineSpan> spans, String[] needleLines,
            boolean endsWithNewline, String replacement, ExactEditBatch.Edit edit, int editIndex, String displayPath) {
        if (!ExactEditTextSupport.hasNonBlankLine(needleLines)) {
            return List.of();
        }
        boolean indentSensitive = ExactEditTextSupport.isIndentSensitivePath(displayPath);
        int windowSize = needleLines.length;
        String[] normNeedle = new String[windowSize];
        for (int j = 0; j < windowSize; j++) {
            String p = ExactEditTextSupport.normalizeUnicodePunctuation(needleLines[j]);
            normNeedle[j] = indentSensitive ? p.stripTrailing() : p.strip();
        }
        String[] normSpans = new String[spans.size()];
        for (int i = 0; i < spans.size(); i++) {
            String normalizedLine = ExactEditTextSupport.normalizeUnicodePunctuation(spans.get(i).getText());
            normSpans[i] = indentSensitive ? normalizedLine.stripTrailing() : normalizedLine.strip();
        }
        String searchIndent = ExactEditTextSupport.firstNonBlankIndent(needleLines);
        List<Match> candidates = new ArrayList<>();
        for (int i = 0; i <= spans.size() - windowSize; i++) {
            if (endsWithNewline && !spans.get(i + windowSize - 1).isHasNewline()) {
                continue;
            }
            if (matchesPreNormalized(normSpans, i, normNeedle)) {
                String aligned = indentSensitive ? replacement
                        : ExactEditTextSupport.reindentReplacement(replacement, searchIndent,
                                ExactEditTextSupport.firstNonBlankIndent(spans, i, windowSize));
                candidates.add(tolerantSpanMatch(spans, i, windowSize, endsWithNewline, aligned));
            }
        }
        return ExactEditDisambiguator.resolveCandidates(candidates, edit, new MatchContext(
                ExactEditTextSupport.spanTexts(spans), editIndex, windowSize, "归一化 Unicode 标点与空白后", edit));
    }

    /**
     * 档位 6：多行非空行序列唯一匹配（容忍空行增删漂移，对 Python/YAML 等缩进敏感文件禁用，至少 3 个非空行才启用）
     */
    private static List<Match> locateByNonBlankLines(List<LineSpan> spans, String[] needleLines,
            boolean endsWithNewline, String replacement, ExactEditBatch.Edit edit, int editIndex, String displayPath) {
        if (ExactEditTextSupport.isIndentSensitivePath(displayPath)) {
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
            String trimmed = spans.get(i).getText().strip();
            if (!trimmed.isEmpty()) {
                fileNonBlankIdx.add(i);
                fileNonBlankText.add(trimmed);
            }
        }
        int need = needleNonBlank.size();
        if (need > fileNonBlankText.size()) {
            return List.of();
        }
        String searchIndent = ExactEditTextSupport.firstNonBlankIndent(needleLines);
        List<Match> candidates = new ArrayList<>();
        for (int i = 0; i <= fileNonBlankText.size() - need; i++) {
            if (!matchesNonBlankSeq(fileNonBlankText, i, needleNonBlank)) {
                continue;
            }
            int firstSpan = fileNonBlankIdx.get(i);
            int lastSpan = fileNonBlankIdx.get(i + need - 1);
            int spanCount = lastSpan - firstSpan + 1;
            if (endsWithNewline && !spans.get(lastSpan).isHasNewline()) {
                continue;
            }
            String aligned = ExactEditTextSupport.reindentReplacement(replacement, searchIndent,
                    ExactEditTextSupport.firstNonBlankIndent(spans, firstSpan, spanCount));
            candidates.add(tolerantSpanMatch(spans, firstSpan, spanCount, endsWithNewline, aligned));
        }
        return ExactEditDisambiguator.resolveCandidates(candidates, edit, new MatchContext(
                ExactEditTextSupport.spanTexts(spans), editIndex, needleLines.length, "忽略空行差异后", edit));
    }

    /**
     * 档位 7：单处唯一空白/换行/Unicode 智能引号归一化匹配；多处命中一律按歧义拒绝，绝不猜测
     */
    private static List<Match> locateByCollapsedWhitespaceAndUnicode(CollapsedQuery query) {
        boolean indentSensitive = ExactEditTextSupport.isIndentSensitivePath(query.getDisplayPath());
        if (indentSensitive && query.getNeedleLines().length > 1) {
            return List.of();
        }
        CollapsedText collapsedNeedle = ExactEditTextSupport.collapseWhitespaceAndUnicode(query.getSearch());
        if (collapsedNeedle.getText().isEmpty()) {
            return List.of();
        }
        CollapsedText collapsedSource = ExactEditTextSupport.collapseWhitespaceAndUnicode(query.getNormalized());
        List<Match> candidates =
                collectCollapsedCandidates(query, collapsedSource, collapsedNeedle.getText(), indentSensitive);
        if (candidates.isEmpty()) {
            return List.of();
        }
        if (candidates.size() == 1) {
            return candidates;
        }
        throw ExactEditDisambiguator.ambiguousMatchError(candidates, new MatchContext(
                ExactEditTextSupport.spanTexts(query.getSpans()), query.getEditIndex(),
                Math.max(1, query.getNeedleLines().length), "归一化空白/换行/Unicode 标点后", query.getEdit()), null, false);
    }

    private static List<Match> collectCollapsedCandidates(CollapsedQuery query, CollapsedText source, String needle,
            boolean indentSensitive) {
        List<Match> candidates = new ArrayList<>();
        String haystack = source.getText();
        int needleLen = needle.length();
        int cursor = haystack.indexOf(needle);
        while (cursor >= 0) {
            int rawStart = source.getStartOffsets()[cursor];
            int rawEnd = source.getEndOffsets()[cursor + needleLen - 1];
            Match candidate = buildCollapsedMatch(query, rawStart, rawEnd, indentSensitive);
            if (candidate != null) {
                candidates.add(candidate);
                if (candidates.size() > ExactEditFormatter.MAX_AMBIGUOUS_HITS) {
                    break;
                }
            }
            cursor = haystack.indexOf(needle, cursor + needleLen);
        }
        return candidates;
    }

    private static Match buildCollapsedMatch(CollapsedQuery query, int rawStart, int rawEnd, boolean indentSensitive) {
        List<LineSpan> spans = query.getSpans();
        int startLineIdx = ExactEditTextSupport.findSpanIndex(spans, rawStart);
        int endLineIdx = ExactEditTextSupport.findSpanIndex(spans, Math.max(rawStart, rawEnd - 1));
        if (indentSensitive && startLineIdx != endLineIdx) {
            return null;
        }
        if (!indentSensitive
                && isWholeLineContentMatch(query.getNormalized(), spans, startLineIdx, endLineIdx, rawStart, rawEnd)) {
            int windowSize = endLineIdx - startLineIdx + 1;
            String aligned = ExactEditTextSupport.reindentReplacement(query.getReplacement(),
                    ExactEditTextSupport.firstNonBlankIndent(query.getNeedleLines()),
                    ExactEditTextSupport.firstNonBlankIndent(spans, startLineIdx, windowSize));
            LineSpan last = spans.get(endLineIdx);
            boolean includeNewline = query.isEndsWithNewline() && last.isHasNewline();
            if (query.isEndsWithNewline() && !last.isHasNewline() && aligned.endsWith("\n")) {
                aligned = aligned.substring(0, aligned.length() - 1);
            }
            return new Match(spans.get(startLineIdx).getStart(), last.getEnd() + (includeNewline ? 1 : 0),
                    startLineIdx + 1, endLineIdx + 1, aligned, true);
        }
        String inlineReplacement = trimInlineReplacementEdge(query.getSearch(), query.getReplacement());
        return new Match(rawStart, rawEnd, startLineIdx + 1, endLineIdx + 1, inlineReplacement, true);
    }

    private static String trimInlineReplacementEdge(String search, String replacement) {
        String searchLead = ExactEditTextSupport.leadingWhitespace(search);
        if (!searchLead.isEmpty() && replacement.startsWith(searchLead)) {
            return replacement.substring(searchLead.length());
        }
        return replacement;
    }

    private static boolean isWholeLineContentMatch(String normalized, List<LineSpan> spans, int startLineIdx,
            int endLineIdx, int rawStart, int rawEnd) {
        int lineStart = spans.get(startLineIdx).getStart();
        for (int i = lineStart; i < rawStart; i++) {
            if (!ExactEditTextSupport.isCollapsibleWhitespace(ExactEditTextSupport.mapUnicodeChar(normalized.charAt(i)))) {
                return false;
            }
        }
        int lineEnd = spans.get(endLineIdx).getEnd();
        for (int i = rawEnd; i < lineEnd; i++) {
            if (!ExactEditTextSupport.isCollapsibleWhitespace(ExactEditTextSupport.mapUnicodeChar(normalized.charAt(i)))) {
                return false;
            }
        }
        return true;
    }

    private static Match tolerantSpanMatch(List<LineSpan> spans, int matchStart, int windowSize,
            boolean endsWithNewline, String replacement) {
        int startOffset = spans.get(matchStart).getStart();
        LineSpan last = spans.get(matchStart + windowSize - 1);
        int endOffset = last.getEnd() + (endsWithNewline ? 1 : 0);
        return new Match(startOffset, endOffset, matchStart + 1, matchStart + windowSize, replacement, true);
    }

    private static boolean matchesPreNormalized(String[] normSpans, int start, String[] normNeedle) {
        for (int j = 0; j < normNeedle.length; j++) {
            if (!normSpans[start + j].equals(normNeedle[j])) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesTrimmedTrailing(List<LineSpan> spans, int start, String[] needleLines) {
        for (int j = 0; j < needleLines.length; j++) {
            if (!spans.get(start + j).getText().stripTrailing().equals(needleLines[j].stripTrailing())) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesTrimmedBoth(List<LineSpan> spans, int start, String[] needleLines) {
        for (int j = 0; j < needleLines.length; j++) {
            if (!spans.get(start + j).getText().strip().equals(needleLines[j].strip())) {
                return false;
            }
        }
        return true;
    }

    private static String matchRelativeIndent(List<LineSpan> spans, int start, String[] dedentedNeedle) {
        String[] window = new String[dedentedNeedle.length];
        for (int j = 0; j < dedentedNeedle.length; j++) {
            String line = spans.get(start + j).getText();
            if (line.isBlank() != dedentedNeedle[j].isEmpty()) {
                return null;
            }
            window[j] = line;
        }
        return ExactEditTextSupport.matchRelativeIndentWindow(window, dedentedNeedle);
    }

    @Getter
    static class Match {

        private final int start; // 命中区间起始字符偏移
        private final int end; // 命中区间结束字符偏移
        private final int startLine; // 命中起始行号（1-based）
        private final int endLine; // 命中结束行号（1-based）
        private final String replacement; // 对齐缩进后的替换文本
        private final boolean tolerant; // 是否经由容错档位命中

        Match(int start, int end, int startLine, int endLine, String replacement, boolean tolerant) {
            this.start = start;
            this.end = end;
            this.startLine = startLine;
            this.endLine = endLine;
            this.replacement = replacement;
            this.tolerant = tolerant;
        }
    }

    @Getter
    private static class CollapsedQuery {

        private final String normalized; // 归一化 LF 后的文件正文
        private final List<LineSpan> spans; // 文件行跨度列表
        private final String search; // 归一化 LF 后的搜索原文
        private final String[] needleLines; // 去除尾换行后拆分出的搜索行数组
        private final boolean endsWithNewline; // 搜索原文是否以换行结尾
        private final String replacement; // 归一化 LF 后的替换文本
        private final ExactEditBatch.Edit edit; // 当前替换项定义
        private final int editIndex; // 当前替换项下标
        private final String displayPath; // 文件展示路径（用于判断缩进敏感类型）

        private CollapsedQuery(String normalized, List<LineSpan> spans, String search, String[] needleLines,
                boolean endsWithNewline, String replacement, ExactEditBatch.Edit edit, int editIndex,
                String displayPath) {
            this.normalized = normalized;
            this.spans = spans;
            this.search = search;
            this.needleLines = needleLines;
            this.endsWithNewline = endsWithNewline;
            this.replacement = replacement;
            this.edit = edit;
            this.editIndex = editIndex;
            this.displayPath = displayPath;
        }
    }
}
