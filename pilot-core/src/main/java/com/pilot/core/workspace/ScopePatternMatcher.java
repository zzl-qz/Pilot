package com.pilot.core.workspace;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * 代理权限范围的路径通配符、目录重叠与命令参数前缀匹配工具
 */
final class ScopePatternMatcher {

    private ScopePatternMatcher() {
    }

    /**
     * 规范化成工作区相对路径：统一使用 / 分隔，去掉 ./ 前缀与首尾斜杠
     */
    static String normalizePath(String raw) {
        if (raw == null) {
            return "";
        }

        String path = raw.replace('\\', '/').strip();
        while (path.startsWith("./")) {
            path = path.substring(2);
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        while (path.endsWith("/") && path.length() > 1) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    /**
     * 判断目标值是否命中任一条通配符规则
     */
    static boolean matchesAny(Collection<String> globs, String target) {
        return globs.stream().anyMatch(glob -> matches(glob, target));
    }

    /**
     * 按类 gitignore 语义匹配单条路径或工具通配符
     */
    static boolean matches(String rawGlob, String rawPath) {
        String glob = normalizePath(rawGlob);
        String path = normalizePath(rawPath);
        if (glob.isEmpty()) {
            return false;
        }
        if (!glob.contains("*") && !glob.contains("?")) {
            return path.equals(glob) || path.startsWith(glob + "/");
        }
        return compile(glob).matcher(path).matches();
    }

    /**
     * 提取通配符之前的字面前缀；includeCharClasses 为 true 时同时在 {} / [] 处截断
     */
    static String literalPrefix(String glob, boolean includeCharClasses) {
        String text = glob == null ? "" : glob.replace('\\', '/').strip();
        int wildcard = text.length();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '*' || ch == '?' || (includeCharClasses && (ch == '{' || ch == '['))) {
                wildcard = i;
                break;
            }
        }

        String prefix = text.substring(0, wildcard);
        while (prefix.endsWith("/")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        return prefix;
    }

    /**
     * 保守判定两组路径通配符范围是否可能重叠（任一组为空视为覆盖全仓，必然重叠）
     */
    static boolean pathsMayOverlap(Collection<String> left, Collection<String> right) {
        List<String> first = clean(left, ScopePatternMatcher::normalizePath);
        List<String> second = clean(right, ScopePatternMatcher::normalizePath);
        if (first.isEmpty() || second.isEmpty()) {
            return true;
        }

        for (String a : first) {
            if (overlapsAny(a, second)) return true;
        }
        return false;
    }

    private static boolean overlapsAny(String candidate, List<String> patterns) {
        for (String pattern : patterns) {
            if (patternsMayOverlap(candidate, pattern)) return true;
        }
        return false;
    }

    /**
     * 按空白拆分命令字符串并统一转为小写参数列表
     */
    static List<String> commandTokens(String command) {
        if (command == null || command.isBlank()) {
            return List.of();
        }
        return List.of(command.strip().toLowerCase(Locale.ROOT).split("\\s+"));
    }

    /**
     * 按命令参数前缀匹配：* 占单个参数，** 吞掉剩余所有参数
     */
    static boolean commandMatches(String pattern, List<String> tokens) {
        List<String> expected = commandTokens(pattern);
        if (expected.isEmpty()) {
            return false;
        }

        for (int i = 0; i < expected.size(); i++) {
            String part = expected.get(i);
            if ("**".equals(part)) {
                return true;
            }
            if (i >= tokens.size()) {
                return false;
            }
            if (!"*".equals(part) && !part.equals(tokens.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 过滤空条目、归一化并按首次出现顺序去重
     */
    static List<String> clean(Collection<String> values, UnaryOperator<String> normalizer) {
        if (values == null) {
            return List.of();
        }

        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank()) {
                continue;
            }
            String normalized = normalizer.apply(value);
            if (!normalized.isEmpty()) {
                seen.add(normalized);
            }
        }
        return List.copyOf(seen);
    }

    private static boolean patternsMayOverlap(String a, String b) {
        String prefixA = literalPrefix(a, true);
        String prefixB = literalPrefix(b, true);
        if (prefixA.isEmpty() || prefixB.isEmpty()) {
            return true;
        }

        String lowA = prefixA.toLowerCase(Locale.ROOT);
        String lowB = prefixB.toLowerCase(Locale.ROOT);
        if (lowA.equals(lowB) || lowA.startsWith(lowB + "/") || lowB.startsWith(lowA + "/")) {
            return true;
        }
        return matches(a, prefixB) || matches(b, prefixA);
    }

    private static Pattern compile(String glob) {
        StringBuilder regex = new StringBuilder("^");
        int index = 0;
        while (index < glob.length()) {
            index = appendGlobToken(glob, index, regex);
        }
        return Pattern.compile(regex.append('$').toString());
    }

    private static int appendGlobToken(String glob, int index, StringBuilder regex) {
        char current = glob.charAt(index);
        if (current == '*') return appendWildcard(glob, index, regex);
        if (current == '?') {
            regex.append("[^/]");
            return index + 1;
        }
        if ("\\.[]{}()+-^$|".indexOf(current) >= 0) regex.append('\\');
        regex.append(current);
        return index + 1;
    }

    private static int appendWildcard(String glob, int index, StringBuilder regex) {
        if (index + 1 >= glob.length() || glob.charAt(index + 1) != '*') {
            regex.append("[^/]*");
            return index + 1;
        }
        int next = index + 2;
        if (next < glob.length() && glob.charAt(next) == '/') {
            // "**/" 允许匹配零层目录：a/**/b 可同时匹配 a/b
            regex.append("(?:.*/)?");
            return next + 1;
        }
        regex.append(".*");
        return next;
    }
}
