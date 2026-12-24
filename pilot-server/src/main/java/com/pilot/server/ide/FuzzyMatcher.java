package com.pilot.server.ide;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JetBrains 风格模糊匹配与打分工具：支持驼峰缩写（如 {@code CTM}/{@code CMT}）、单词边界、连续子串、
 * 路径段匹配，以及 {@code Foo.java:42} / {@code Foo.java:42:8} / {@code Foo.java#L42} 行列号查询解析。
 */
final class FuzzyMatcher {

    private static final int MAX_QUERY_LEN = 128; // 单次打分参与匹配的最大查询长度
    private static final int MAX_CANDIDATE_LEN = 256; // 单次打分参与匹配的最大候选文本长度
    private static final int NEG_INF = -1_000_000; // 动态规划不可达哨兵分值
    private static final Pattern LINE_SUFFIX =
        Pattern.compile("^(.*?)(?::(\\d{1,9})(?::(\\d{1,9}))?|#L(\\d{1,9}))$"); // 末尾行号/列号跳转后缀
    private static final Set<String> TYPE_KINDS =
        Set.of("class", "interface", "record", "enum", "struct", "trait", "type"); // 给予轻微排序加权的类型符号集合

    private FuzzyMatcher() {
    }

    record ParsedQuery(String query, Integer line, Integer column) {
    }

    /** 解析查询串中的目标文本与可选行号/列号（支持 path:42、path:42:8、path#L42） */
    static ParsedQuery parseQuery(String raw) {
        if (raw == null || raw.isBlank()) return new ParsedQuery("", null, null);
        String trimmed = raw.strip().replace('\\', '/');
        Matcher matcher = LINE_SUFFIX.matcher(trimmed);
        if (!matcher.matches()) return new ParsedQuery(trimmed, null, null);
        String base = matcher.group(1).strip();
        String lineDigits = matcher.group(2) != null ? matcher.group(2) : matcher.group(4);
        Integer line = parsePositiveInt(lineDigits);
        if (line == null) return new ParsedQuery(trimmed, null, null);
        return new ParsedQuery(base, line, parsePositiveInt(matcher.group(3)));
    }

    /** 对工作区文件候选打分；空查询按路径浅度返回稳定基础分 */
    static int scoreFile(String query, String fileName, String relativePath) {
        String safeFile = fileName == null ? "" : fileName;
        String safePath = relativePath == null ? "" : relativePath.replace('\\', '/');
        // 还没输入关键词时优先展示浅层文件，方便从项目入口开始找。
        if (query == null || query.isEmpty()) {
            int depth = countChar(safePath, '/');
            return Math.max(10, 100 - depth * 12);
        }
        // 用户带了目录就按整条路径查，否则优先试文件名和去掉扩展名后的名字。
        if (query.indexOf('/') >= 0) {
            return scoreText(query, safePath);
        }
        int fileScore = scoreText(query, safeFile);
        String stem = stripExtension(safeFile);
        int stemScore = stem.equals(safeFile) ? 0 : scoreText(query, stem);
        if (stemScore >= 950) {
            stemScore -= 15;
        }
        int bestName = Math.max(fileScore, stemScore);
        if (bestName > 0) {
            return bestName;
        }
        // 只有目录命中时压低一点分数，避免盖过文件名本身就匹配的结果。
        int pathScore = scoreText(query, safePath);
        return pathScore > 0 ? Math.max(1, (pathScore * 3) / 4) : 0;
    }

    /** 对代码符号候选打分；支持 Container.member 限定查询并对类型符号给予轻微加权 */
    static int scoreSymbol(String query, String symbolName, String containerName, String kind) {
        String safeName = symbolName == null ? "" : symbolName;
        if (safeName.isEmpty()) {
            return 0;
        }
        int typeBonus = kind != null && TYPE_KINDS.contains(kind.toLowerCase(Locale.ROOT)) ? 15 : 0;
        if (query == null || query.isEmpty()) {
            return 60 + typeBonus;
        }
        // 把 Class#method 和 Class::method 当成 Class.method 来找。
        if (hasQualifierSeparator(query)) {
            String normalizedQuery = query.replace("::", ".").replace('#', '.');
            String qualified =
                containerName == null || containerName.isEmpty() ? safeName : containerName + "." + safeName;
            int qualifiedScore = scoreText(normalizedQuery, qualified);
            return qualifiedScore > 0 ? qualifiedScore + typeBonus : 0;
        }
        int nameScore = scoreText(query, safeName);
        if (nameScore > 0) {
            return nameScore + typeBonus;
        }
        // 用户也可能用空格把类名和方法名分开输入。
        if (query.indexOf(' ') >= 0 && containerName != null && !containerName.isEmpty()) {
            int combined = scoreText(query, containerName + "." + safeName);
            return combined > 0 ? Math.max(1, (combined * 3) / 4) : 0;
        }
        return 0;
    }

    /** 计算查询串与目标文本的相关性分数（0 表示不匹配，最高 1000） */
    static int scoreText(String rawQuery, String rawCandidate) {
        if (rawQuery == null || rawQuery.isEmpty() || rawCandidate == null || rawCandidate.isEmpty()) {
            return 0;
        }
        if (rawQuery.indexOf(' ') >= 0) {
            return scoreMultiToken(rawQuery, rawCandidate);
        }
        return scoreSingleToken(rawQuery, rawCandidate);
    }

    /** 空格分开的词可以出现在不同位置，但每个词都得找得到。 */
    private static int scoreMultiToken(String rawQuery, String rawCandidate) {
        String[] tokens = rawQuery.strip().split("\\s+");
        if (tokens.length == 0) {
            return 0;
        }
        int total = 0;
        for (String token : tokens) {
            if (token.isEmpty()) {
                continue;
            }
            int part = scoreSingleToken(token, rawCandidate);
            if (part <= 0) {
                return 0;
            }
            total += part;
        }
        // 取平均，不能靠多打几个词就超过完全匹配的候选项。
        return Math.min(940, total / tokens.length);
    }

    /** 先看能否直接命中整个名字或开头，再试连续片段和首字母缩写。 */
    private static int scoreSingleToken(String rawQuery, String rawCandidate) {
        String query = rawQuery.length() > MAX_QUERY_LEN ? rawQuery.substring(0, MAX_QUERY_LEN) : rawQuery;
        String candidate =
            rawCandidate.length() > MAX_CANDIDATE_LEN ? rawCandidate.substring(0, MAX_CANDIDATE_LEN) : rawCandidate;
        if (query.length() > candidate.length()) {
            return 0;
        }
        if (candidate.equals(query)) {
            return 1000;
        }
        if (candidate.equalsIgnoreCase(query)) {
            return 950;
        }
        // 都能匹配开头时，剩下的字符越少越靠前。
        int lengthPenalty = Math.min(80, candidate.length() - query.length());
        if (candidate.startsWith(query)) {
            return 880 - lengthPenalty;
        }
        if (candidate.regionMatches(true, 0, query, 0, query.length())) {
            return 840 - lengthPenalty;
        }
        // 连字符顺序都对不上，后面两种匹配都不可能成功。
        if (!isSubsequenceIgnoreCase(query, candidate)) {
            return 0;
        }
        int substringScore = scoreContiguousSubstring(query, candidate);
        int dpScore = scoreCamelSubsequence(query, candidate);
        return Math.min(820, Math.max(substringScore, dpScore));
    }

    /** 名字中间出现同样的一段字时，单词开头和大小写一致的更贴近输入。 */
    private static int scoreContiguousSubstring(String query, String candidate) {
        String lowerCand = candidate.toLowerCase(Locale.ROOT);
        String lowerQuery = query.toLowerCase(Locale.ROOT);
        int pos = lowerCand.indexOf(lowerQuery);
        if (pos < 0) {
            return 0;
        }
        boolean boundary = isWordStart(candidate, pos);
        boolean exactCase = candidate.regionMatches(pos, query, 0, query.length());
        int score = boundary ? 740 : 620;
        if (exactCase) {
            score += 35;
        }
        // 同样命中的片段，位置靠前、候选名更短的排在前面。
        score -= Math.min(60, pos * 2);
        score -= Math.min(60, candidate.length() - query.length());
        return Math.max(100, score);
    }

    /** 比如输入 FB 搜 FooBar，算出每个字母分别落在哪个位置得分最高。 */
    private static int scoreCamelSubsequence(String query, String candidate) {
        int qLen = query.length();
        int cLen = candidate.length();
        boolean[] wordStart = computeWordStarts(candidate);
        int[] prev = new int[cLen];
        int[] curr = new int[cLen];
        Arrays.fill(prev, NEG_INF);

        // 一行代表已经匹配到的一个查询字符，各列是它在候选名里可能的落点。
        for (int i = 0; i < qLen; i++) {
            scoreCamelRow(candidate, wordStart, i, query.charAt(i), prev, curr);
            int[] swap = prev;
            prev = curr;
            curr = swap;
        }

        // 最后一个字符不一定落在名字末尾，所有落点里取最高分。
        int best = NEG_INF;
        for (int value : prev) {
            best = Math.max(best, value);
        }
        if (best <= NEG_INF / 2) return 0;
        int normalized = 220 + (best * 4) / Math.max(1, qLen);
        normalized -= Math.min(50, (cLen - qLen) / 2);
        return Math.clamp(normalized, 20, 810);
    }

    /** 固定查询里的一个字符，从左到右试它能接在哪些位置。 */
    private static void scoreCamelRow(String candidate, boolean[] wordStart, int queryIdx, char qc, int[] prev,
        int[] curr) {
        Arrays.fill(curr, NEG_INF);
        char qcLower = Character.toLowerCase(qc);
        int runningGapBest = NEG_INF;
        for (int j = 0; j < candidate.length(); j++) {
            runningGapBest = advanceGapBest(queryIdx, j, prev, runningGapBest);
            char cc = candidate.charAt(j);
            if (Character.toLowerCase(cc) != qcLower) continue;
            int charBonus = computeCharBonus(qc, cc, wordStart[j], queryIdx == 0 && j == 0);
            curr[j] = scoreCamelCell(queryIdx, j, charBonus, prev, runningGapBest);
        }
    }

    /** 刚跳开时多扣一点分，以后每跨过一个字符再扣一点。 */
    private static int advanceGapBest(int queryIdx, int candIdx, int[] prev, int runningGapBest) {
        if (queryIdx == 0 || candIdx == 0) return runningGapBest;
        int candidateGap = prev[candIdx - 1] > NEG_INF ? prev[candIdx - 1] - 4 : NEG_INF;
        int decayed = runningGapBest > NEG_INF ? runningGapBest - 1 : NEG_INF;
        return Math.max(decayed, candidateGap);
    }

    /** 同时比较紧挨着上个字符和中间跳过一段的两种匹配。 */
    private static int scoreCamelCell(int queryIdx, int candIdx, int charBonus, int[] prev, int runningGapBest) {
        if (queryIdx == 0) return charBonus - Math.min(30, candIdx * 2);
        int fromConsecutive = candIdx > 0 && prev[candIdx - 1] > NEG_INF ? prev[candIdx - 1] + charBonus + 38 : NEG_INF;
        int fromGap = runningGapBest > NEG_INF ? runningGapBest + charBonus : NEG_INF;
        return Math.max(fromConsecutive, fromGap);
    }

    /** 大小写、单词开头、整个名字的开头分别加分，三项可以叠加。 */
    private static int computeCharBonus(char qc, char cc, boolean boundary, boolean atStart) {
        int bonus = 12;
        if (qc == cc) {
            bonus += 14;
        }
        if (boundary) {
            bonus += 48;
        }
        if (atStart) {
            bonus += 32;
        }
        return bonus;
    }

    /** 先标出候选名里所有单词的起点，后面每轮匹配都能复用。 */
    private static boolean[] computeWordStarts(String text) {
        int len = text.length();
        boolean[] starts = new boolean[len];
        for (int i = 0; i < len; i++) {
            starts[i] = isWordStart(text, i);
        }
        return starts;
    }

    /** 识别分隔符、驼峰和连续大写缩写之后的新单词。 */
    private static boolean isWordStart(String text, int index) {
        if (index <= 0) {
            return true;
        }
        char prev = text.charAt(index - 1);
        if (isSeparator(prev)) {
            return true;
        }
        char curr = text.charAt(index);
        if (!Character.isUpperCase(curr)) {
            return false;
        }
        if (Character.isLowerCase(prev) || Character.isDigit(prev)) {
            return true;
        }
        // 比如 HTTPServer 中的 S，前面也是大写，得看后面的小写 e 才认得出来。
        return index + 1 < text.length() && Character.isLowerCase(text.charAt(index + 1));
    }

    private static boolean isSeparator(char ch) {
        return ch == '_' || ch == '-' || ch == '.' || ch == '/' || ch == '$' || ch == ' ' || ch == ':';
    }

    /** 从左往右顺次找齐输入的字符即可，允许中间隔着别的字母。 */
    private static boolean isSubsequenceIgnoreCase(String query, String candidate) {
        int qi = 0;
        int qLen = query.length();
        int cLen = candidate.length();
        for (int ci = 0; ci < cLen && qi < qLen; ci++) {
            if (Character.toLowerCase(query.charAt(qi)) == Character.toLowerCase(candidate.charAt(ci))) {
                qi++;
            }
        }
        return qi == qLen;
    }

    private static boolean hasQualifierSeparator(String query) {
        return query.indexOf('.') >= 0 || query.indexOf('#') >= 0 || query.contains("::");
    }

    /** 点号在第一位时是隐藏文件名的一部分，不能把整个名字都去掉。 */
    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static int countChar(String text, char target) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == target) {
                count++;
            }
        }
        return count;
    }

    private static Integer parsePositiveInt(String digits) {
        if (digits == null || digits.isEmpty()) {
            return null;
        }
        int value = Integer.parseInt(digits);
        return value >= 1 ? value : null;
    }
}
