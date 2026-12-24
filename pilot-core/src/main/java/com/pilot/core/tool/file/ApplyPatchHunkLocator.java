package com.pilot.core.tool.file;

import com.pilot.core.tool.file.ApplyPatchHeaderScope.HeaderScope;
import com.pilot.core.tool.file.ApplyPatchPlanner.PatchException;
import com.pilot.core.tool.file.PatchParser.Hunk;
import com.pilot.core.util.Texts;
import lombok.Getter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * 补丁 hunk 多档匹配定位器：按 5 档 Codex V4A 容错规则唯一定位目标区间并在失配时生成诊断提示
 */
final class ApplyPatchHunkLocator {

    private static final int NON_BLANK_DRIFT_MIN_LINES = 3; // 档位 5 忽略空行漂移的最小非空行数

    private ApplyPatchHunkLocator() {
    }

    /**
     * 5 档 Codex V4A 容错唯一命中：精确 -> 忽略行尾空白 -> 相对缩进偏移 -> 忽略首尾空白/Unicode 归一化 -> 非空行序列漂移
     */
    static LocatedHunk locate(List<String> lines, Hunk hunk, HeaderScope scope, String shown, int number) {
        List<String> wanted = hunk.oldLines();
        int from = scope.getStart();

        // 1. 档位 1 & 2：精确匹配、忽略行尾空白
        LocatedHunk exactOrTrailing = locateByNormalizedModes(
                new ModeQuery(lines, wanted, hunk.endOfFile(), scope, shown, number, false),
                List.of(UnaryOperator.identity(), String::stripTrailing));
        if (exactOrTrailing != null) {
            return exactOrTrailing;
        }

        // 2. 档位 3：整体缩进偏移（与 ExactEditBatch 共享逻辑，自动对齐新增行缩进）
        LocatedHunk relativeIndent = locateByRelativeIndent(lines, wanted, hunk.endOfFile(), scope, shown, number);
        if (relativeIndent != null) {
            return relativeIndent;
        }

        // 3. 档位 4：忽略首尾空白（对 Python/YAML 禁用）与 Unicode 标点/内部连续空白归一化
        boolean indentSensitive = ExactEditTextSupport.isIndentSensitivePath(shown);
        List<UnaryOperator<String>> tier4Modes = indentSensitive
                ? List.of(s -> ExactEditTextSupport.normalizeUnicodePunctuation(s).stripTrailing())
                : List.of(String::strip, s -> ExactEditTextSupport.normalizeUnicodePunctuation(s).strip(),
                        ExactEditTextSupport::collapseInlineWhitespaceAndUnicode);
        LocatedHunk fuzzy = locateByNormalizedModes(
                new ModeQuery(lines, wanted, hunk.endOfFile(), scope, shown, number, !indentSensitive), tier4Modes);
        if (fuzzy != null) {
            return fuzzy;
        }

        // 4. 档位 5：多行非空行序列唯一匹配（容忍空行增删漂移，对 Python/YAML 禁用）
        LocatedHunk nonBlank = locateByNonBlankLines(lines, wanted, hunk.endOfFile(), scope, shown, number);
        if (nonBlank != null) {
            return nonBlank;
        }

        // 5. 全部档位失配：汇总前置顺序提示、@@ 锚点窗口与最接近片段供调用方一轮修正
        int earlier = from > 0 ? findEarlierMatch(lines, wanted, from) : -1;
        String orderHint = earlier >= 0
                ? "\n注意：匹配内容实际出现在第 " + (earlier + 1) + " 行，位于当前 @@ 或上一 hunk 起点之前，请检查 hunk 顺序或 @@ 头。"
                : "";
        Integer hintLine = scope.getPreferredLine() > 0 ? Integer.valueOf(scope.getPreferredLine())
                : earlier >= 0 ? Integer.valueOf(earlier + 1) : null;
        String anchorWindow = ApplyPatchHeaderScope.formatAnchorWindow(lines, hunk, scope);
        String anchorPart = anchorWindow.isEmpty() ? "" : "\n" + anchorWindow;
        String firstLine = wanted.getFirst();
        String excerpt = ExactEditExcerptFinder.closestExcerpt(lines, wanted);
        String headerMsg = shown + " 的 hunk " + number + " 没有找到对应原文";
        if (excerpt.isEmpty()) {
            throw new PatchException(headerMsg + "（文件内未找到高相似度片段，请先 read_file 核对；首行："
                    + Texts.oneLine(firstLine, 80) + "）" + orderHint + anchorPart, hintLine);
        }
        String prefix = anchorPart.isEmpty() ? headerMsg + "。最接近的文件片段：\n"
                : headerMsg + "。" + anchorPart + "\n最接近的文件片段：\n";
        throw new PatchException(
                prefix + excerpt + orderHint + "\n请基于该片段重写 hunk（首行：" + Texts.oneLine(firstLine, 80) + "）",
                hintLine);
    }

    /** 在 limitExclusive 之前忽略行尾空白找最早匹配点，用来判断是不是 hunk 顺序写颠倒了 */
    static int findEarlierMatch(List<String> lines, List<String> wanted, int limitExclusive) {
        int wantedSize = wanted.size();
        int maxStart = Math.min(limitExclusive - 1, lines.size() - wantedSize);
        if (maxStart < 0) {
            return -1;
        }

        // 先对目标行预裁行尾空白，再从文件头扫描到 limitExclusive 前
        String[] strippedWanted = new String[wantedSize];
        for (int i = 0; i < wantedSize; i++) {
            strippedWanted[i] = wanted.get(i).stripTrailing();
        }
        for (int at = 0; at <= maxStart; at++) {
            if (matchesStrippedAt(lines, strippedWanted, at)) return at;
        }
        return -1;
    }

    private static boolean matchesStrippedAt(List<String> lines, String[] strippedWanted, int at) {
        for (int j = 0; j < strippedWanted.length; j++) {
            if (!lines.get(at + j).stripTrailing().equals(strippedWanted[j])) return false;
        }
        return true;
    }

    /**
     * 档位 5：忽略空行差异的非空行序列唯一匹配，与 ExactEditBatch 档位 6 语义对齐
     */
    private static LocatedHunk locateByNonBlankLines(List<String> lines, List<String> wanted, boolean endOfFile,
            HeaderScope scope, String shown, int number) {
        // 1. 缩进敏感语言（Python/YAML）禁用空行漂移；非空行不足 3 行时也跳过防误配
        if (ExactEditTextSupport.isIndentSensitivePath(shown)) {
            return null;
        }
        List<String> wantedNonBlank = wanted.stream()
                .map(ExactEditTextSupport::collapseInlineWhitespaceAndUnicode)
                .filter(s -> !s.isEmpty()).toList();
        if (wantedNonBlank.size() < NON_BLANK_DRIFT_MIN_LINES) {
            return null;
        }

        // 2. 把文件从 scope 起点往后的非空行压缩出来并记下原行下标，方便回算真实覆盖跨度
        List<Integer> fileNonBlankIdx = new ArrayList<>();
        List<String> fileNonBlankText = new ArrayList<>();
        for (int i = scope.getStart(); i < lines.size(); i++) {
            String trimmed = ExactEditTextSupport.collapseInlineWhitespaceAndUnicode(lines.get(i));
            if (!trimmed.isEmpty()) {
                fileNonBlankIdx.add(i);
                fileNonBlankText.add(trimmed);
            }
        }
        int need = wantedNonBlank.size();
        if (need > fileNonBlankText.size()) {
            return null;
        }

        // 3. 在非空序列里收集所有连续命中区间，并按 @@ 作用域/行号消歧确认唯一命中
        List<Integer> hits = new ArrayList<>();
        Map<Integer, Integer> spanCounts = new HashMap<>();
        int startIdx = endOfFile ? fileNonBlankText.size() - need : 0;
        for (int i = startIdx; i <= fileNonBlankText.size() - need; i++) {
            if (!ExactEditMatcher.matchesNonBlankSeq(fileNonBlankText, i, wantedNonBlank)) {
                continue;
            }
            int firstSpan = fileNonBlankIdx.get(i);
            int lastSpan = fileNonBlankIdx.get(i + need - 1);
            hits.add(firstSpan);
            spanCounts.put(firstSpan, lastSpan - firstSpan + 1);
        }
        List<Integer> resolved = ApplyPatchHeaderScope.disambiguateHunkHits(hits, scope);
        if (resolved.size() > 1) {
            throw ApplyPatchHeaderScope.ambiguousHunk(lines, resolved, wanted.size(), shown, number);
        }
        if (resolved.size() != 1) {
            return null;
        }
        int pos = resolved.getFirst();
        int spanCount = spanCounts.get(pos);
        return new LocatedHunk(pos, spanCount, ExactEditTextSupport.firstNonBlankIndent(wanted),
                ExactEditTextSupport.firstNonBlankIndent(lines.subList(pos, pos + spanCount)), true);
    }

    /** 依次尝试一组归一化函数，返回首个唯一命中的定位结果 */
    private static LocatedHunk locateByNormalizedModes(ModeQuery query, List<UnaryOperator<String>> modes) {
        for (UnaryOperator<String> mode : modes) {
            LocatedHunk found = locateSingleNormalizedMode(query, mode);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** 按单一归一化模式扫描全文：带 End of File 标记时只校验文件末尾，否则找全部命中并消歧 */
    private static LocatedHunk locateSingleNormalizedMode(ModeQuery q, UnaryOperator<String> mode) {
        // 先预计算目标旧行的归一化数组；带 End of File 标记时直接锚定文件末尾校验
        int wantedSize = q.getWanted().size();
        int from = q.getScope().getStart();
        String[] normWanted = new String[wantedSize];
        for (int i = 0; i < wantedSize; i++) {
            normWanted[i] = mode.apply(q.getWanted().get(i));
        }
        if (q.isEndOfFile()) {
            int at = q.getLines().size() - wantedSize;
            if (at >= from && matchesNormalized(q.getLines(), normWanted, at, mode)) {
                return buildNormalizedHit(q.getLines(), q.getWanted(), at, q.isReindent());
            }
            return null;
        }

        // 预归一化文件扫描区并收集全部候选起点，经 @@ 作用域与行号消歧后必须唯一
        String[] normLines = new String[q.getLines().size()];
        for (int i = from; i < q.getLines().size(); i++) {
            normLines[i] = mode.apply(q.getLines().get(i));
        }
        List<Integer> hits = new ArrayList<>();
        for (int at = from; at + wantedSize <= q.getLines().size(); at++) {
            if (matchesPreNormalized(normLines, normWanted, at)) {
                hits.add(at);
            }
        }
        List<Integer> resolved = ApplyPatchHeaderScope.disambiguateHunkHits(hits, q.getScope());
        if (resolved.size() > 1) {
            throw ApplyPatchHeaderScope.ambiguousHunk(q.getLines(), resolved, wantedSize, q.getShown(), q.getNumber());
        }
        return resolved.size() == 1
                ? buildNormalizedHit(q.getLines(), q.getWanted(), resolved.getFirst(), q.isReindent())
                : null;
    }

    private static LocatedHunk buildNormalizedHit(List<String> lines, List<String> wanted, int at, boolean reindent) {
        if (!reindent) {
            return LocatedHunk.exact(at, wanted.size());
        }
        return new LocatedHunk(at, wanted.size(), ExactEditTextSupport.firstNonBlankIndent(wanted),
                ExactEditTextSupport.firstNonBlankIndent(lines.subList(at, at + wanted.size())), false);
    }

    /** 档位 3：允许整块代码整体多缩进或少缩进若干空格，但块内相对缩进必须严丝合缝 */
    private static LocatedHunk locateByRelativeIndent(List<String> lines, List<String> wanted, boolean endOfFile,
            HeaderScope scope, String shown, int number) {
        // 1. 提取 hunk 旧行的公共最小缩进并统一去缩进，作为相对缩进模板
        int from = scope.getStart();
        int wantedSize = wanted.size();
        if (wantedSize > lines.size() - from) {
            return null;
        }
        String[] wantedArray = wanted.toArray(String[]::new);
        String searchBaseIndent = ExactEditTextSupport.commonMinIndent(wantedArray);
        if (searchBaseIndent == null) {
            return null;
        }
        String[] dedentedNeedle = ExactEditTextSupport.dedentLines(wantedArray, searchBaseIndent);
        if (dedentedNeedle == null) {
            return null;
        }
        if (endOfFile) {
            int at = lines.size() - wantedSize;
            String fileIndent = at >= from ? matchRelativeIndentAt(lines, at, dedentedNeedle) : null;
            return fileIndent == null ? null : new LocatedHunk(at, wantedSize, searchBaseIndent, fileIndent, false);
        }

        // 2. 用首行去空白文本做快筛，再逐窗口核对整块相对缩进一致，记录各候选的真实文件缩进
        String firstNeedleStripped = dedentedNeedle[0].strip();
        List<Integer> hits = new ArrayList<>();
        Map<Integer, String> indents = new HashMap<>();
        for (int at = from; at + wantedSize <= lines.size(); at++) {
            if (!lines.get(at).strip().equals(firstNeedleStripped)) {
                continue;
            }
            String fileIndent = matchRelativeIndentAt(lines, at, dedentedNeedle);
            if (fileIndent != null) {
                hits.add(at);
                indents.put(at, fileIndent);
            }
        }

        // 3. 经 @@ 作用域消歧确认唯一命中，并把基准缩进带回去供新增行自动对齐
        List<Integer> resolved = ApplyPatchHeaderScope.disambiguateHunkHits(hits, scope);
        if (resolved.size() > 1) {
            throw ApplyPatchHeaderScope.ambiguousHunk(lines, resolved, wantedSize, shown, number);
        }
        if (resolved.size() == 1) {
            int pos = resolved.getFirst();
            return new LocatedHunk(pos, wantedSize, searchBaseIndent, indents.get(pos), false);
        }
        return null;
    }

    private static String matchRelativeIndentAt(List<String> lines, int start, String[] dedentedNeedle) {
        String[] window = new String[dedentedNeedle.length];
        for (int j = 0; j < dedentedNeedle.length; j++) {
            String line = lines.get(start + j);
            if (line.isBlank() != dedentedNeedle[j].isEmpty()) {
                return null;
            }
            window[j] = line;
        }
        return ExactEditTextSupport.matchRelativeIndentWindow(window, dedentedNeedle);
    }

    private static boolean matchesPreNormalized(String[] normLines, String[] normWanted, int at) {
        for (int i = 0; i < normWanted.length; i++) {
            if (!normLines[at + i].equals(normWanted[i])) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesNormalized(List<String> lines, String[] normWanted, int at,
            UnaryOperator<String> mode) {
        for (int i = 0; i < normWanted.length; i++) {
            if (!mode.apply(lines.get(at + i)).equals(normWanted[i])) {
                return false;
            }
        }
        return true;
    }

    @Getter
    static class LocatedHunk {

        private final int position; // 命中的起始行索引（0-based）
        private final int matchedOldCount; // 在原文件中实际覆盖的旧行数
        private final String searchBaseIndent; // hunk 旧文本基准缩进
        private final String fileBaseIndent; // 原文件命中窗口基准缩进
        private final boolean nonBlankDrift; // 是否由档位 5 空行漂移匹配命中

        LocatedHunk(int position, int matchedOldCount, String searchBaseIndent, String fileBaseIndent,
                boolean nonBlankDrift) {
            this.position = position;
            this.matchedOldCount = matchedOldCount;
            this.searchBaseIndent = searchBaseIndent;
            this.fileBaseIndent = fileBaseIndent;
            this.nonBlankDrift = nonBlankDrift;
        }

        static LocatedHunk exact(int position, int oldCount) {
            return new LocatedHunk(position, oldCount, null, null, false);
        }

        boolean needsReindent() {
            return searchBaseIndent != null && fileBaseIndent != null && !searchBaseIndent.equals(fileBaseIndent);
        }
    }

    @Getter
    private static class ModeQuery {

        private final List<String> lines; // 当前行列表
        private final List<String> wanted; // hunk 期望匹配的旧行列表
        private final boolean endOfFile; // 是否携带 *** End of File 锚定标记
        private final HeaderScope scope; // @@ 定位作用域
        private final String shown; // 文件展示路径
        private final int number; // 当前 hunk 序号（1-based）
        private final boolean reindent; // 命中后是否按文件缩进自动对齐新增行

        private ModeQuery(List<String> lines, List<String> wanted, boolean endOfFile, HeaderScope scope, String shown,
                int number, boolean reindent) {
            this.lines = lines;
            this.wanted = wanted;
            this.endOfFile = endOfFile;
            this.scope = scope;
            this.shown = shown;
            this.number = number;
            this.reindent = reindent;
        }
    }
}
