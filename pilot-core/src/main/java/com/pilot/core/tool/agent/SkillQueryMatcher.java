package com.pilot.core.tool.agent;

import com.pilot.core.skill.SkillManifest;
import com.pilot.core.skill.SkillSource;
import lombok.Getter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 技能关键词切分与相关度打分工具（支持英文词与中文 2-gram 匹配排序）
 */
final class SkillQueryMatcher {

    private SkillQueryMatcher() {
    }

    /**
     * 按查询词过滤并排序技能清单；{@code listAll} 为 true 时按来源优先级与名称列出全部
     */
    static List<SkillManifest> rank(List<SkillManifest> manifests, String rawQuery, boolean listAll) {
        String lowerQuery = rawQuery.toLowerCase(Locale.ROOT);
        List<QueryToken> tokens = listAll ? List.of() : tokenizeQuery(lowerQuery);
        List<Scored> matched = new ArrayList<>();
        for (SkillManifest manifest : manifests) {
            int score = listAll ? 1 : scoreOf(manifest, lowerQuery, tokens);
            if (score > 0) {
                matched.add(new Scored(manifest, score));
            }
        }
        matched.sort(Comparator.comparingInt(Scored::getScore).reversed()
                .thenComparingInt(item -> sourceOrder(item.getManifest().source()))
                .thenComparing(item -> item.getManifest().name()));
        return matched.stream().map(Scored::getManifest).toList();
    }

    static List<QueryToken> tokenizeQuery(String lowerQuery) {
        if (lowerQuery == null || lowerQuery.isBlank()) {
            return List.of();
        }
        List<QueryToken> result = new ArrayList<>();
        Set<String> seenPrimary = new LinkedHashSet<>();
        Set<String> seenBigrams = new LinkedHashSet<>();
        String[] segments = lowerQuery.split("[\\s,，、。;；/|:：()（）\\[\\]]+");
        for (String segment : segments) {
            if (segment.isEmpty()) {
                continue;
            }
            if (seenPrimary.add(segment)) {
                result.add(new QueryToken(segment, false));
            }
            extractSubTokens(segment, seenPrimary, seenBigrams, result);
        }
        return result;
    }

    private static void extractSubTokens(String segment, Set<String> seenPrimary, Set<String> seenBigrams,
                                         List<QueryToken> out) {
        int i = 0;
        int len = segment.length();
        while (i < len) {
            int cp = segment.codePointAt(i);
            if (isHan(cp)) {
                i = consumeHanRun(segment, i, seenPrimary, seenBigrams, out);
            } else if (isAsciiWord(cp)) {
                i = consumeAsciiWord(segment, i, seenPrimary, out);
            } else {
                i += Character.charCount(cp);
            }
        }
    }

    private static int consumeHanRun(String segment, int start, Set<String> seenPrimary, Set<String> seenBigrams,
                                     List<QueryToken> out) {
        int i = start;
        int len = segment.length();
        List<Integer> offsets = new ArrayList<>();
        while (i < len && isHan(segment.codePointAt(i))) {
            offsets.add(i);
            i += Character.charCount(segment.codePointAt(i));
        }
        offsets.add(i);
        String hanRun = segment.substring(start, i);
        int hanCount = offsets.size() - 1;
        if (hanCount >= 2 && seenPrimary.add(hanRun)) out.add(new QueryToken(hanRun, false));
        appendHanBigrams(segment, offsets, hanCount, seenPrimary, seenBigrams, out);
        return i;
    }

    private static void appendHanBigrams(String segment, List<Integer> offsets, int hanCount, Set<String> seenPrimary,
                                         Set<String> seenBigrams, List<QueryToken> out) {
        if (hanCount < 3) return;
        for (int k = 0; k + 2 <= hanCount; k++) {
            String bigram = segment.substring(offsets.get(k), offsets.get(k + 2));
            if (!seenPrimary.contains(bigram) && seenBigrams.add(bigram)) out.add(new QueryToken(bigram, true));
        }
    }

    private static int consumeAsciiWord(String segment, int start, Set<String> seenPrimary, List<QueryToken> out) {
        int i = start;
        int len = segment.length();
        while (i < len && isAsciiWord(segment.codePointAt(i))) {
            i += Character.charCount(segment.codePointAt(i));
        }
        String word = segment.substring(start, i);
        if (word.length() >= 2 && seenPrimary.add(word)) out.add(new QueryToken(word, false));
        return i;
    }

    private static boolean isHan(int codePoint) {
        return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN;
    }

    private static boolean isAsciiWord(int codePoint) {
        return (codePoint >= 'a' && codePoint <= 'z') || (codePoint >= '0' && codePoint <= '9')
                || codePoint == '-' || codePoint == '_';
    }

    private static int scoreOf(SkillManifest manifest, String lowerQuery, List<QueryToken> tokens) {
        String lowerName = manifest.name().toLowerCase(Locale.ROOT);
        String lowerCommand = manifest.command() == null ? "" : manifest.command().toLowerCase(Locale.ROOT);
        String bareCommand = lowerCommand.startsWith("/") ? lowerCommand.substring(1) : lowerCommand;
        String lowerDesc = manifest.description().toLowerCase(Locale.ROOT);

        int score = 0;
        int primaryCount = 0;
        int matchedPrimary = 0;
        int matchedBigrams = 0;
        for (QueryToken token : tokens) {
            if (token.getText().isEmpty()) continue;
            if (!token.isBigram()) primaryCount++;
            int tokenScore = tokenScore(token.getText(), lowerName, lowerCommand, bareCommand, lowerDesc);
            if (tokenScore <= 0) continue;
            if (token.isBigram()) {
                matchedBigrams++;
                score += Math.max(8, tokenScore / 2);
            } else {
                matchedPrimary++;
                score += tokenScore;
            }
        }
        if (matchedPrimary == 0 && matchedBigrams == 0) {
            return 0;
        }
        if (primaryCount > 0 && matchedPrimary == primaryCount) {
            score += 50 * primaryCount;
        }
        if (lowerName.equals(lowerQuery) || lowerCommand.equals(lowerQuery) || bareCommand.equals(lowerQuery)) {
            score += 80;
        } else if (lowerName.startsWith(lowerQuery) || lowerCommand.startsWith(lowerQuery)
                || bareCommand.startsWith(lowerQuery)) {
            score += 40;
        }
        return score;
    }

    private static int tokenScore(String token, String lowerName, String lowerCommand, String bareCommand,
                                  String lowerDesc) {
        if (lowerName.equals(token) || lowerCommand.equals(token) || bareCommand.equals(token)) {
            return 100;
        }
        if (lowerName.startsWith(token) || lowerCommand.startsWith(token) || bareCommand.startsWith(token)) {
            return 60;
        }
        if (lowerName.contains(token) || lowerCommand.contains(token)) {
            return 40;
        }
        if (lowerDesc.contains(token)) {
            return 20;
        }
        return 0;
    }

    private static int sourceOrder(SkillSource source) {
        return switch (source) {
            case PROJECT -> 0;
            case USER -> 1;
            case BUILTIN -> 2;
        };
    }

    @Getter
    private static class Scored {
        private final SkillManifest manifest; // 命中的技能清单
        private final int score; // 综合相关度分值

        Scored(SkillManifest manifest, int score) {
            this.manifest = manifest;
            this.score = score;
        }
    }

    @Getter
    static class QueryToken {
        private final String text; // 切分出的检索词元
        private final boolean bigram; // 是否由中文 2-gram 派生

        QueryToken(String text, boolean bigram) {
            this.text = text;
            this.bigram = bigram;
        }
    }
}
