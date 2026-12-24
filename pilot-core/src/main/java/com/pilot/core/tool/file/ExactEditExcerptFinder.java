package com.pilot.core.tool.file;

import com.pilot.core.util.Texts;
import lombok.Getter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** 失配诊断最接近片段检索器：用 3-gram Dice 相似度与大文件特征词预筛定位相近片段并指出首次字符差异。 */
final class ExactEditExcerptFinder {

    static final double MIN_EXCERPT_SIMILARITY = 0.35; // 最低片段相似度门槛，防止无关查询胡乱回显

    private static final int LARGE_FILE_LINE_THRESHOLD = 2_000; // 启用大文件特征词漏斗预筛的行数门槛
    private static final int MAX_FUNNEL_TOKENS = 6; // 特征词漏斗最多提取的关键词数
    private static final int MAX_FUNNEL_HITS = 120; // 特征词命中排序后保留的头部候选行数
    private static final int MAX_FUNNEL_CANDIDATES = 1_200; // 漏斗展开后的最大候选窗口起点数
    private static final int MAX_ANCHORS = 12; // 参与滑动窗口打分的最大非空锚点行数
    private static final int MAX_EXCERPT_LINES = 40; // 最接近片段最大输出行数
    private static final int EXCERPT_CONTEXT_BEFORE = 10; // 最接近片段前文保留行数
    private static final int EXCERPT_CONTEXT_AFTER = 10; // 最接近片段后文保留行数
    private static final int MAX_TRIGRAM_CHARS = 160; // 单行构建 3-gram 的最大字符数

    private ExactEditExcerptFinder() {
    }

    static String closestExcerpt(String content, String search) {
        return closestExcerpt(List.of(content.split("\\R", -1)), List.of(search.split("\\R", -1)));
    }

    /** 多行滑动窗口打分，在文件里找出与 old_string 最接近的片段；低于阈值返回空串防乱推荐。 */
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
            totalWeight += anchor.getWeight();
        }
        if (totalWeight <= 0) {
            return "";
        }

        // 1. 预筛候选窗口起点并初始化懒加载行缓存
        int lineCount = sourceLines.size();
        int windowSpan = Math.max(4, Math.min(24, searchLines.size() + 4));
        int[] candidateStarts = selectCandidateStarts(sourceLines, anchors, windowSpan);
        if (candidateStarts.length == 0) {
            return "";
        }
        String[] strippedCache = new String[lineCount];
        String[] lowerCache = new String[lineCount];
        long[][] trigramCache = new long[lineCount][];

        // 2. 逐候选窗口计算加权顺序相似度，选出得分最高的起始行
        int bestLine = -1;
        double bestRawScore = 0.0;
        double bestEffectiveScore = 0.0;
        for (int start : candidateStarts) {
            double[] scores = scoreWindow(sourceLines, start, Math.min(lineCount, start + windowSpan), anchors,
                    totalWeight, strippedCache, lowerCache, trigramCache);
            if (scores[1] > bestEffectiveScore) {
                bestEffectiveScore = scores[1];
                bestRawScore = scores[0];
                bestLine = start;
            }
        }
        if (bestLine < 0 || bestRawScore < MIN_EXCERPT_SIMILARITY) {
            return "";
        }

        // 3. 渲染最佳窗口带行号片段，并附带字符级首次不一致定位提示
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

    /** 计算单个候选窗口的加权顺序相似度，并给首行对齐更好的窗口一点小加分用于平手决胜。 */
    private static double[] scoreWindow(List<String> sourceLines, int start, int end, List<Anchor> anchors,
            int totalWeight, String[] strippedCache, String[] lowerCache, long[][] trigramCache) {
        // 按锚点顺序在窗口内推进搜索游标，命中高相似行就把游标往后移以保持行序
        double weightedSum = 0.0;
        int searchCursor = start;
        for (Anchor anchor : anchors) {
            double[] match = matchAnchorInWindow(sourceLines, searchCursor, end, anchor, strippedCache, lowerCache,
                    trigramCache);
            double lineBest = match[0];
            if (lineBest <= 0.0) continue;
            weightedSum += lineBest * anchor.getWeight();
            int matchedAt = (int) match[1];
            if (matchedAt >= 0 && lineBest >= 0.45) searchCursor = Math.min(end, matchedAt + 1);
        }

        // 原始分过门槛后叠加首行微调分，避免窗口起点往前多漂几行也拿到同分
        double rawScore = weightedSum / totalWeight;
        if (rawScore < MIN_EXCERPT_SIMILARITY) return new double[] {rawScore, rawScore};
        String startCandidate = strippedAt(sourceLines, strippedCache, start);
        double firstSim = startCandidate.isEmpty() ? 0.0
                : lineSimilarity(startCandidate, lowerCache, trigramCache, start, anchors.getFirst());
        return new double[] {rawScore, rawScore + 0.03 * firstSim};
    }

    /** 在窗口指定范围内为单条锚点找最相似的一行，遇到几乎完全一致的行提前结束。 */
    private static double[] matchAnchorInWindow(List<String> sourceLines, int from, int end, Anchor anchor,
            String[] strippedCache, String[] lowerCache, long[][] trigramCache) {
        double lineBest = 0.0;
        int matchedAt = -1;
        for (int j = from; j < end; j++) {
            String candidate = strippedAt(sourceLines, strippedCache, j);
            if (candidate.isEmpty()) continue;
            double sim = lineSimilarity(candidate, lowerCache, trigramCache, j, anchor);
            if (sim <= lineBest) continue;
            lineBest = sim;
            matchedAt = j;
            if (sim >= 0.99) break;
        }
        return new double[] {lineBest, matchedAt};
    }

    /** 从 old_string 里抽取最多 12 条非空行作为打分锚点，预先算好小写和 3-gram 指纹。 */
    private static List<Anchor> buildAnchors(List<String> searchLines) {
        List<Anchor> anchors = new ArrayList<>();
        for (String line : searchLines) {
            String trimmed = line == null ? "" : line.strip();
            if (trimmed.isEmpty()) continue;
            anchors.add(new Anchor(trimmed, trimmed.toLowerCase(Locale.ROOT), sortedTrigrams(trimmed),
                    Math.min(trimmed.length(), 40)));
            if (anchors.size() >= MAX_ANCHORS) break;
        }
        return anchors;
    }

    /** 小文件全量扫；超过 2000 行的大文件先按特征词预筛候选起点，避免全量滑动窗口拖慢报错。 */
    private static int[] selectCandidateStarts(List<String> sourceLines, List<Anchor> anchors, int windowSpan) {
        int n = sourceLines.size();
        if (n <= LARGE_FILE_LINE_THRESHOLD) {
            int[] all = new int[n];
            for (int i = 0; i < n; i++) {
                all[i] = i;
            }
            return all;
        }

        // 大文件先提关键词；实在提不出（如全是符号）就按步长均匀抽样兜底
        List<String> tokens = extractFunnelTokens(anchors);
        if (tokens.isEmpty()) {
            int step = Math.max(1, n / MAX_FUNNEL_CANDIDATES);
            List<Integer> sampled = new ArrayList<>(MAX_FUNNEL_CANDIDATES);
            for (int i = 0; i < n && sampled.size() < MAX_FUNNEL_CANDIDATES; i += step) {
                sampled.add(i);
            }
            return sampled.stream().mapToInt(Integer::intValue).toArray();
        }

        // 单趟统计每行命中了几个特征词，取命中最多的一批行并往前展开成候选窗口起点
        List<ScoredCandidate> hits = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String raw = sourceLines.get(i);
            if (raw == null || raw.isBlank()) continue;
            int matched = countMatchedTokens(raw, tokens);
            if (matched > 0) hits.add(new ScoredCandidate(i, matched));
        }
        if (hits.isEmpty()) {
            return new int[0];
        }
        hits.sort(Comparator.comparingInt(ScoredCandidate::getHits).reversed()
                .thenComparingInt(ScoredCandidate::getLine));
        int topCount = Math.min(hits.size(), MAX_FUNNEL_HITS);
        boolean[] mark = new boolean[n];
        int selectedCount = 0;
        int lookback = Math.max(4, windowSpan - 1);
        for (int i = 0; i < topCount && selectedCount < MAX_FUNNEL_CANDIDATES; i++) {
            int line = hits.get(i).getLine();
            selectedCount = markRange(mark, Math.max(0, line - lookback), Math.min(n - 1, line + 1), selectedCount);
        }

        // 把布尔标记压缩成有序的起点行号数组返回
        int[] starts = new int[selectedCount];
        int idx = 0;
        for (int i = 0; i < n && idx < selectedCount; i++) {
            if (mark[i]) starts[idx++] = i;
        }
        return starts;
    }

    private static int countMatchedTokens(String raw, List<String> tokens) {
        int matched = 0;
        for (String token : tokens) {
            if (Texts.containsIgnoreCase(raw, token)) matched++;
        }
        return matched;
    }

    private static int markRange(boolean[] mark, int lo, int hi, int selectedCount) {
        int count = selectedCount;
        for (int pos = lo; pos <= hi && count < MAX_FUNNEL_CANDIDATES; pos++) {
            if (mark[pos]) continue;
            mark[pos] = true;
            count++;
        }
        return count;
    }

    /** 从最长的几条锚点里提取高区分度特征词，用于大文件粗筛。 */
    private static List<String> extractFunnelTokens(List<Anchor> anchors) {
        List<Anchor> longestFirst = new ArrayList<>(anchors);
        longestFirst.sort(Comparator.comparingInt((Anchor a) -> a.getText().length()).reversed());
        List<String> tokens = new ArrayList<>(MAX_FUNNEL_TOKENS);
        int limit = Math.min(3, longestFirst.size());
        for (int i = 0; i < limit && tokens.size() < MAX_FUNNEL_TOKENS; i++) {
            addFunnelTokensFromText(longestFirst.get(i).getText(), tokens);
        }
        return tokens;
    }

    private static void addFunnelTokensFromText(String text, List<String> tokens) {
        List<String> words = extractLongWords(text);
        words.sort(Comparator.comparingInt(String::length).reversed());
        int addedForAnchor = 0;
        for (String w : words) {
            if (tokens.contains(w)) continue;
            tokens.add(w);
            addedForAnchor++;
            if (addedForAnchor >= 2 || tokens.size() >= MAX_FUNNEL_TOKENS) break;
        }
        if (addedForAnchor > 0 || text.length() < 4) return;
        String fallback = text.substring(0, Math.min(16, text.length())).toLowerCase(Locale.ROOT);
        if (!tokens.contains(fallback)) tokens.add(fallback);
    }

    private static List<String> extractLongWords(String text) {
        List<String> words = new ArrayList<>();
        int pos = 0;
        while (pos < text.length()) {
            while (pos < text.length() && !isTokenChar(text.charAt(pos))) pos++;
            int start = pos;
            while (pos < text.length() && isTokenChar(text.charAt(pos))) pos++;
            if (pos - start >= 4) words.add(text.substring(start, pos).toLowerCase(Locale.ROOT));
        }
        return words;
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

    /** 计算候选行与锚点行的综合相似度（0.0~1.0）：融合 3-gram Dice、子串包含和公共前缀。 */
    private static double lineSimilarity(String candidate, String[] lowerCache, long[][] trigramCache, int lineIndex,
            Anchor anchor) {
        // 完全相等或仅大小写不同直接给高分；长度相差超 3 倍直接判 0 防短词误匹配
        String needle = anchor.getText();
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

        // 综合子串包含分与懒缓存的 3-gram Dice 分，再叠加轻微前缀加权
        double containsScore = containsSimilarity(candidate, needle, candLen, needleLen, minLen, maxLen, lowerCache,
                lineIndex, anchor);
        long[] candGrams = trigramCache[lineIndex];
        if (candGrams == null) {
            candGrams = sortedTrigrams(candidate);
            trigramCache[lineIndex] = candGrams;
        }
        double dice = sortedTrigramDice(candGrams, anchor.getTrigrams());
        double prefixBonus = 0.05 * ((double) commonPrefix(candidate, needle) / maxLen);
        return Math.min(0.98, Math.max(containsScore, dice + prefixBonus));
    }

    private static double containsSimilarity(String candidate, String needle, int candLen, int needleLen, int minLen,
            int maxLen, String[] lowerCache, int lineIndex, Anchor anchor) {
        if (minLen < 4) return 0.0;
        boolean contained = candLen > needleLen ? Texts.containsIgnoreCase(candidate, anchor.getLowerText())
                : (candLen < needleLen && Texts.containsIgnoreCase(needle, lowerAt(candidate, lowerCache, lineIndex)));
        return contained ? 0.25 + 0.70 * ((double) minLen / maxLen) : 0.0;
    }

    /** 把单行文本压成排序后的 3-gram 整型指纹，便于后续用双指针快速求交集。 */
    private static long[] sortedTrigrams(String text) {
        int len = Math.min(text.length(), MAX_TRIGRAM_CHARS);
        if (len < 3) {
            return new long[0];
        }
        // 每 3 个小写字符拼进一个 long（各占 16 位），避免分配大量短 String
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

    /** 双指针统计两个有序 3-gram 指纹数组的交集数，计算 Dice 系数。 */
    private static double sortedTrigramDice(long[] left, long[] right) {
        if (left.length == 0 || right.length == 0) {
            return 0.0;
        }
        // 归并式线性扫描，同时正确计入重复出现的 3-gram 多重集交集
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

    /** 对齐最接近片段和 old_string 的首行后逐行比对，标出第一次出现差异的精确行列与前后字符。 */
    private static String firstMismatchHint(List<String> sourceLines, int bestLine, List<String> searchLines,
            Anchor firstAnchor, String[] strippedCache, String[] lowerCache, long[][] trigramCache) {
        // 跳过 old_string 开头空行，并在 bestLine 附近微调对齐真正对应的首行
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
            double sim = candidate.isEmpty() ? 0.0
                    : lineSimilarity(candidate, lowerCache, trigramCache, pos, firstAnchor);
            if (sim > bestAlign || (sim == bestAlign && pos == bestLine)) {
                bestAlign = sim;
                alignedStart = pos;
            }
        }

        // 逐行找到第一处原文与传入不一致的位置，截出差异列附近片段方便肉眼对照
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

    private static int commonPrefix(String left, String right) {
        int limit = Math.min(left.length(), right.length());
        int i = 0;
        while (i < limit && left.charAt(i) == right.charAt(i)) {
            i++;
        }
        return i;
    }

    @Getter
    private static class Anchor {

        private final String text; // 去除首尾空白后的锚点原文
        private final String lowerText; // 小写化锚点文本
        private final long[] trigrams; // 排序后的 3-gram 指纹数组
        private final int weight; // 锚点长度权重（上限 40）

        private Anchor(String text, String lowerText, long[] trigrams, int weight) {
            this.text = text;
            this.lowerText = lowerText;
            this.trigrams = trigrams;
            this.weight = weight;
        }
    }

    @Getter
    private static class ScoredCandidate {

        private final int line; // 命中行在原文件中的 0-based 索引
        private final int hits; // 命中的漏斗特征词数量

        private ScoredCandidate(int line, int hits) {
            this.line = line;
            this.hits = hits;
        }
    }
}
