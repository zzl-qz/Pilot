package com.pilot.server.voice;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import lombok.Getter;

/**
 * 确定性项目术语纠偏器：按最长非重叠原则还原代码标识符与常见技术术语大小写，不破坏中文正文与无关子串。
 */
final class VoiceGlossaryCorrector {

    private static final int MIN_TERM_LENGTH = 3; // 参与纠偏的最小术语长度
    private static final Pattern CAMEL_SPLIT =
        Pattern.compile("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])"); // 驼峰边界切分
    private static final Pattern KNOWN_EXT = Pattern.compile(
        "\\.(?:java|ts|tsx|js|jsx|mjs|cjs|py|go|rs|kt|vue|css|scss|html|json|yaml|yml|xml|sql|md|sh)$",
        Pattern.CASE_INSENSITIVE); // 支持剥离词干的常见源码后缀
    private static final Pattern ASCII_TERM = Pattern.compile("[A-Za-z0-9._-]+"); // 允许参与纠偏的 ASCII 术语字符集
    private static final Pattern ACRONYM_TERM = Pattern.compile("[A-Z][A-Z0-9]{2,7}"); // 全大写技术缩写
    private static final Pattern DOT_SPLIT = Pattern.compile("\\."); // 点号分段
    private static final Pattern IDENTIFIER_SEPARATORS = Pattern.compile("[-_]+"); // 连字符与下划线分隔

    private static final List<String> BUILTIN_TERMS = List.of("TypeScript", "JavaScript", "Playwright", "WebSocket",
        "GraphQL", "PostgreSQL", "SQLite", "OpenAI", "GitHub", "GitLab", "FastAPI", "Node.js", "Next.js", "MySQL",
        "MongoDB", "Redis", "Tailwind", "Electron", "Kubernetes", "Webpack", "ESLint", "Vitest", "Zustand", "Immer",
        "Checkstyle", "Spotless", "Mockito", "JUnit", "Maven", "Gradle"); // 内置高频开发术语词典

    private VoiceGlossaryCorrector() {
    }

    /** 按最长优先、显式术语优先且非重叠的原则对转写文本执行大小写与分隔纠偏 */
    static String apply(String rawText, List<String> terms) {
        if (rawText == null || rawText.isBlank()) {
            return rawText;
        }
        List<GlossaryRule> rules = buildRules(terms);
        if (rules.isEmpty()) {
            return rawText;
        }

        // 1. 按规则优先级顺序扫描全文并占位，保证短词不会覆盖已命中的长标识符
        boolean[] claimed = new boolean[rawText.length()];
        List<MatchSpan> matches = new ArrayList<>();
        for (GlossaryRule rule : rules) {
            collectRuleMatches(rawText, rule, claimed, matches);
        }
        if (matches.isEmpty()) {
            return rawText;
        }

        // 2. 按原文位置升序拼接替换片段
        matches.sort(Comparator.comparingInt(MatchSpan::getStart));
        StringBuilder out = new StringBuilder(rawText.length() + 16);
        int cursor = 0;
        for (MatchSpan span : matches) {
            out.append(rawText, cursor, span.getStart());
            out.append(span.getReplacement());
            cursor = span.getEnd();
        }
        out.append(rawText, cursor, rawText.length());
        return out.toString();
    }

    /** 合并常用术语和项目里的名字，决定同一段转写文字先按哪个词纠正。 */
    private static List<GlossaryRule> buildRules(List<String> terms) {
        Map<String, GlossaryEntry> entries = new LinkedHashMap<>();
        for (String builtin : BUILTIN_TERMS) {
            entries.put(builtin.toLowerCase(Locale.ROOT), new GlossaryEntry(builtin, false));
        }
        // 同一个词在项目里有自己的大小写写法时，采用项目里的拼法。
        for (String term : expandTerms(terms)) {
            if (isEligible(term)) {
                entries.put(term.toLowerCase(Locale.ROOT), new GlossaryEntry(term, true));
            }
        }

        // 长词先匹配，长度相同再让用户或上下文给出的词排在前面。
        List<GlossaryEntry> sorted = new ArrayList<>(entries.values());
        sorted.sort(Comparator.comparingInt((GlossaryEntry e) -> e.getCanonical().length()).reversed()
            .thenComparing(e -> !e.isExplicit()));

        List<GlossaryRule> rules = new ArrayList<>(sorted.size());
        for (GlossaryEntry entry : sorted) {
            Pattern pattern = compileTermPattern(entry.getCanonical());
            if (pattern != null) {
                rules.add(new GlossaryRule(pattern, entry.getCanonical()));
            }
        }
        return rules;
    }

    /** 文件名和去掉常见扩展名后的名字都保留，口述时可能只说类名。 */
    private static List<String> expandTerms(List<String> rawTerms) {
        if (rawTerms == null || rawTerms.isEmpty()) {
            return List.of();
        }
        Set<String> expanded = new LinkedHashSet<>();
        for (String item : VoiceContextBuilder.normalizeTerms(rawTerms)) {
            expanded.add(item);
            Matcher ext = KNOWN_EXT.matcher(item);
            if (!ext.find()) continue;
            String stem = item.substring(0, ext.start());
            if (stem.length() >= MIN_TERM_LENGTH) expanded.add(stem);
        }
        return List.copyOf(expanded);
    }

    /** 只挑出像代码名或缩写的词，避免把正文里的普通单词也改了。 */
    private static boolean isEligible(String term) {
        if (term.length() < MIN_TERM_LENGTH || term.length() > VoiceContextBuilder.MAX_TERM_LENGTH
            || !ASCII_TERM.matcher(term).matches()) {
            return false;
        }
        boolean hasUpper = false;
        boolean hasLower = false;
        boolean hasSeparator = false;
        // 记录大小写和分隔符，稍后据此区分项目标识符和普通英文。
        for (int i = 0; i < term.length(); i++) {
            char ch = term.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                hasUpper = true;
            } else if (ch >= 'a' && ch <= 'z') {
                hasLower = true;
            } else if (ch == '.' || ch == '-' || ch == '_') {
                hasSeparator = true;
            }
        }
        // 只有数字或标点的片段不做纠正，即便中间带有分隔符。
        if (!hasUpper && !hasLower) {
            return false;
        }
        return (hasUpper && hasLower) || hasSeparator || ACRONYM_TERM.matcher(term).matches();
    }

    /** 允许识别结果的大小写有出入，但要求整个名字匹配，不能只改较长单词中的一段。 */
    private static Pattern compileTermPattern(String canonical) {
        String[] dotSegments = DOT_SPLIT.split(canonical, -1);
        boolean hasDot = dotSegments.length > 1;
        StringBuilder regex = new StringBuilder("(?i)(?<![A-Za-z0-9_])");
        for (int i = 0; i < dotSegments.length; i++) {
            String segment = dotSegments[i];
            // 开头、结尾或相邻的点会留下空段，这样的名字跳过。
            if (segment.isEmpty()) {
                return null;
            }
            if (i > 0) {
                // 文件扩展名前的点必须原样出现，不能让它匹配任意一个字符。
                regex.append("\\.");
            }
            appendSegmentPattern(regex, segment, hasDot);
        }
        regex.append("(?![A-Za-z0-9_])");
        return Pattern.compile(regex.toString());
    }

    /** 允许驼峰名被念成几个词，仅靠分隔符区分单词的名字仍需保留词间分隔。 */
    private static void appendSegmentPattern(StringBuilder regex, String segment, boolean hasDot) {
        List<String> parts = splitIdentifierParts(segment);
        if (parts.size() <= 1) {
            regex.append(Pattern.quote(segment));
            return;
        }
        String joiner = hasMixedCase(segment) || hasDot ? "[\\s_-]*" : "[\\s_-]+";
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                regex.append(joiner);
            }
            regex.append(Pattern.quote(parts.get(i)));
        }
    }

    /** 先沿连字符和下划线拆分，再按每一段里的大小写变化拆词。 */
    private static List<String> splitIdentifierParts(String segment) {
        List<String> parts = new ArrayList<>();
        for (String chunk : IDENTIFIER_SEPARATORS.split(segment)) {
            if (chunk.isEmpty()) continue;
            appendCamelParts(chunk, parts);
        }
        return parts;
    }

    private static void appendCamelParts(String chunk, List<String> parts) {
        for (String hump : CAMEL_SPLIT.split(chunk)) {
            if (!hump.isEmpty()) parts.add(hump);
        }
    }

    /** 混用大小写的名字可以从字母变化处拆词，匹配时允许词间没有空格。 */
    private static boolean hasMixedCase(String text) {
        boolean upper = false;
        boolean lower = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                upper = true;
            } else if (ch >= 'a' && ch <= 'z') {
                lower = true;
            }
        }
        return upper && lower;
    }

    /** 在原文上圈出这条规则能纠正的位置，等所有规则查完再一起替换。 */
    private static void collectRuleMatches(String rawText, GlossaryRule rule, boolean[] claimed,
        List<MatchSpan> matches) {
        Matcher matcher = rule.getPattern().matcher(rawText);
        while (matcher.find()) {
            int start = matcher.start();
            int end = matcher.end();
            // 只要有一部分已被优先匹配的词占用，就不能再替换这段文字。
            if (isRangeClaimed(claimed, start, end)) {
                continue;
            }
            // 原来的拼写已经正确也要占住位置，免得后面的短词规则再动它。
            for (int i = start; i < end; i++) {
                claimed[i] = true;
            }
            if (!rawText.substring(start, end).equals(rule.getCanonical())) {
                matches.add(new MatchSpan(start, end, rule.getCanonical()));
            }
        }
    }

    private static boolean isRangeClaimed(boolean[] claimed, int start, int end) {
        for (int i = start; i < end; i++) {
            if (claimed[i]) {
                return true;
            }
        }
        return false;
    }

    @Getter
    private static class GlossaryEntry {
        private final String canonical; // 规范写法
        private final boolean explicit; // 是否来自当前会话/显式术语

        GlossaryEntry(String canonical, boolean explicit) {
            this.canonical = canonical;
            this.explicit = explicit;
        }
    }

    @Getter
    private static class GlossaryRule {
        private final Pattern pattern; // 编译后的大小写与分隔容错匹配模式
        private final String canonical; // 命中后替换成的规范写法

        GlossaryRule(Pattern pattern, String canonical) {
            this.pattern = pattern;
            this.canonical = canonical;
        }
    }

    @Getter
    private static class MatchSpan {
        private final int start; // 原文起始偏移（含）
        private final int end; // 原文结束偏移（不含）
        private final String replacement; // 替换文本

        MatchSpan(int start, int end, String replacement) {
            this.start = start;
            this.end = end;
            this.replacement = replacement;
        }
    }
}
