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

        // 逐个计算相关度，最后按「得分降序 -> 项目/用户/内置来源优先 -> 名称升序」稳定排序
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

    // 把查询词按中英文标点切段，并进一步抽出连续汉字串、中文 2-gram 与英文单词
    static List<QueryToken> tokenizeQuery(String lowerQuery) {
        if (lowerQuery == null || lowerQuery.isBlank()) {
            return List.of();
        }

        // 先收完整分段作主词元，再把中英混排段拆细，兼顾精确词和自然语言短语搜索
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

    // 按码点遍历分段，分别收割连续汉字段与连续 ASCII 词段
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

    // 扫描一段连续汉字：整段记为主词元，3 字及以上顺带切出滑动 2-gram 提升中文召回率
    private static int consumeHanRun(String segment, int start, Set<String> seenPrimary, Set<String> seenBigrams,
                                     List<QueryToken> out) {
        // 按码点偏移收集每个汉字起点，兼容辅助平面汉字不切碎代理对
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

    // 从 >=3 字的连续汉字串切出两字窗口词（bigram），跳过已存在的主词元防重复加分
    private static void appendHanBigrams(String segment, List<Integer> offsets, int hanCount, Set<String> seenPrimary,
                                         Set<String> seenBigrams, List<QueryToken> out) {
        if (hanCount < 3) return;
        for (int k = 0; k + 2 <= hanCount; k++) {
            String bigram = segment.substring(offsets.get(k), offsets.get(k + 2));
            if (!seenPrimary.contains(bigram) && seenBigrams.add(bigram)) out.add(new QueryToken(bigram, true));
        }
    }

    // 扫描一段连续 ASCII 字母/数字/连字符词，长度 >=2 时收入主词元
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

    // 综合计算单个技能与查询词的相关度：主词全命中、名称/命令完全匹配与前缀匹配逐层加权
    private static int scoreOf(SkillManifest manifest, String lowerQuery, List<QueryToken> tokens) {
        String lowerName = manifest.name().toLowerCase(Locale.ROOT);
        String lowerCommand = manifest.command() == null ? "" : manifest.command().toLowerCase(Locale.ROOT);
        String bareCommand = lowerCommand.startsWith("/") ? lowerCommand.substring(1) : lowerCommand;
        String lowerDesc = manifest.description().toLowerCase(Locale.ROOT);

        // 逐词累加得分：中文 2-gram 权重折半，主词元拿全额分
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

        // 所有主词元全命中、或整串精确/前缀命中技能名与命令时给高额奖励，把最贴切的技能顶到最前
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

    // 单个词元打分梯队：完全等于名称/命令 100 > 前缀 60 > 名称包含 40 > 描述包含 20
    private static int tokenScore(String token, String lowerName, String lowerCommand, String bareCommand,
                                  String lowerDesc) {
        // 名称和斜杠命令信号最强，描述正文匹配仅作弱信号兜底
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

    // 来源优先级排序：项目技能 > 用户全局技能 > 内置技能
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
