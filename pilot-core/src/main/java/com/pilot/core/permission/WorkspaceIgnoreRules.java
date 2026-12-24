package com.pilot.core.permission;

import com.pilot.core.permission.SensitiveFileGuard.Decision;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 工作区忽略规则加载与匹配器：解析 {@code .aiexclude}/{@code .cursorignore}/{@code .pilotignore}
 * 并按 gitignore 语义执行祖先目录与通配规则判定
 */
@Slf4j
final class WorkspaceIgnoreRules {

    private static final long MAX_IGNORE_FILE_BYTES = 256L * 1024L; // 单个忽略规则文件体积上限

    private WorkspaceIgnoreRules() {
    }

    /**
     * 已编译的单条工作区忽略规则
     */
    @Getter
    static class Rule {

        private final boolean negated; // 是否为 ! 取反放行规则
        private final boolean dirOnly; // 是否仅匹配目录
        private final boolean anchored; // 是否锚定于工作区相对路径
        private final Pattern pattern; // 编译后的路径通配正则
        private final String source; // 规则来源文件名（如 .pilotignore）

        Rule(boolean negated, boolean dirOnly, boolean anchored, Pattern pattern, String source) {
            this.negated = negated;
            this.dirOnly = dirOnly;
            this.anchored = anchored;
            this.pattern = pattern;
            this.source = source;
        }

        boolean matches(String relativePath, String basename, boolean directory) {
            if (dirOnly && !directory) {
                return false;
            }
            if (anchored) {
                return pattern.matcher(relativePath).matches();
            }
            return pattern.matcher(basename).matches() || pattern.matcher(relativePath).matches();
        }
    }

    /**
     * 从工作区根目录按优先级加载全部忽略规则文件（拒绝跟随符号链接与超大文件）
     */
    static List<Rule> load(Path root) {
        List<Rule> rules = new ArrayList<>();
        for (String fileName : SensitiveFileGuard.IGNORE_FILE_NAMES) {
            loadRulesFromFile(root.resolve(fileName), fileName, rules);
        }
        return List.copyOf(rules);
    }

    private static void loadRulesFromFile(Path ignoreFile, String fileName, List<Rule> rules) {
        if (!Files.isRegularFile(ignoreFile, LinkOption.NOFOLLOW_LINKS)) return;
        String content = readIgnoreContent(ignoreFile);
        if (content == null) return;
        for (String rawLine : content.lines().toList()) {
            Rule parsed = parseRule(rawLine, fileName);
            if (parsed != null) rules.add(parsed);
        }
    }

    private static String readIgnoreContent(Path ignoreFile) {
        try {
            if (Files.size(ignoreFile) > MAX_IGNORE_FILE_BYTES) {
                log.warn("忽略规则文件过大，已跳过：{}", ignoreFile);
                return null;
            }
            return Files.readString(ignoreFile, StandardCharsets.UTF_8);
        } catch (IOException ioError) {
            log.warn("读取工作区忽略规则文件失败：{}", ignoreFile, ioError);
            return null;
        }
    }

    /**
     * 将调用方传入的路径文本归一化为工作区内的正斜杠相对路径
     */
    static String normalizeRelativeCandidate(Path root, String rawPath) {
        String text = stripRootPrefix(root, rawPath.strip().replace('\\', '/'));
        while (text.startsWith("./")) {
            text = text.substring(2);
        }
        while (text.startsWith("/")) {
            text = text.substring(1);
        }
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.isEmpty() || ".".equals(text)) return "";
        Deque<String> segments = new ArrayDeque<>();
        for (String segment : text.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) continue;
            if ("..".equals(segment)) {
                segments.pollLast();
                continue;
            }
            segments.addLast(segment);
        }
        return String.join("/", segments);
    }

    private static String stripRootPrefix(Path root, String text) {
        if (root == null) return text;
        String rootStr = root.toString().replace('\\', '/');
        if (text.length() > rootStr.length() && text.regionMatches(true, 0, rootStr, 0, rootStr.length())
                && text.charAt(rootStr.length()) == '/') {
            return text.substring(rootStr.length() + 1);
        }
        return text;
    }

    /**
     * 按 gitignore 语义匹配相对路径：任一祖先目录被忽略时，其下文件与子目录同样禁止访问
     */
    static Decision matchRelative(List<Rule> rules, String relativePath, boolean directory) {
        if (relativePath == null || relativePath.isEmpty()) return Decision.ALLOW;
        String[] segments = relativePath.split("/");
        Decision ancestorDecision = matchAncestorDirectories(rules, segments);
        if (ancestorDecision.blocked()) return ancestorDecision;
        String basename = segments[segments.length - 1];
        return evaluateSingle(rules, relativePath, basename, directory);
    }

    private static Decision matchAncestorDirectories(List<Rule> rules, String[] segments) {
        if (segments.length <= 1) return Decision.ALLOW;
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < segments.length - 1; i++) {
            if (i > 0) prefix.append('/');
            prefix.append(segments[i]);
            Decision decision = evaluateSingle(rules, prefix.toString(), segments[i], true);
            if (decision.blocked()) return decision;
        }
        return Decision.ALLOW;
    }

    private static Decision evaluateSingle(List<Rule> rules, String relativePath, String basename, boolean directory) {
        boolean ignored = false;
        String matchedSource = "";
        for (Rule rule : rules) {
            if (!rule.matches(relativePath, basename, directory)) continue;
            ignored = !rule.isNegated();
            matchedSource = ignored ? rule.getSource() : "";
        }
        return ignored ? Decision.ignored(matchedSource) : Decision.ALLOW;
    }

    private static Rule parseRule(String rawLine, String source) {
        if (rawLine == null) {
            return null;
        }
        String line = stripTrailingUnescapedSpaces(rawLine.stripLeading());
        if (line.isEmpty() || line.startsWith("#")) {
            return null;
        }
        boolean negated = false;
        if (line.startsWith("!")) {
            negated = true;
            line = line.substring(1).strip();
        } else if (line.startsWith("\\#") || line.startsWith("\\!")) {
            line = line.substring(1);
        }
        if (line.isEmpty()) {
            return null;
        }
        line = line.replace('\\', '/');
        while (line.startsWith("./")) {
            line = line.substring(2);
        }
        boolean dirOnly = line.endsWith("/");
        while (line.endsWith("/")) {
            line = line.substring(0, line.length() - 1);
        }
        if (line.isEmpty()) {
            return null;
        }
        boolean anchored = line.startsWith("/") || line.contains("/");
        while (line.startsWith("/")) {
            line = line.substring(1);
        }
        if (line.isEmpty()) {
            return null;
        }
        return new Rule(negated, dirOnly, anchored, compileGlob(line), source);
    }

    private static String stripTrailingUnescapedSpaces(String text) {
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            if (end >= 2 && text.charAt(end - 2) == '\\') {
                return text.substring(0, end - 2) + text.charAt(end - 1);
            }
            end--;
        }
        return text.substring(0, end);
    }

    private static Pattern compileGlob(String pattern) {
        StringBuilder regex = new StringBuilder("^");
        int len = pattern.length();
        for (int i = 0; i < len; i++) {
            char ch = pattern.charAt(i);
            if (ch == '*') {
                i = appendWildcard(pattern, i, regex);
            } else if (ch == '?') {
                regex.append("[^/]");
            } else if (ch == '[') {
                i = appendCharacterClass(pattern, i, regex);
            } else if ("\\.[]{}()+-^$|".indexOf(ch) >= 0) {
                regex.append('\\').append(ch);
            } else {
                regex.append(ch);
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static int appendWildcard(String pattern, int index, StringBuilder regex) {
        int next = index + 1;
        if (next >= pattern.length() || pattern.charAt(next) != '*') {
            regex.append("[^/]*");
            return index;
        }
        int afterDoubleStar = next + 1;
        if (afterDoubleStar < pattern.length() && pattern.charAt(afterDoubleStar) == '/') {
            regex.append("(?:.*/)?");
            return afterDoubleStar;
        }
        regex.append(".*");
        return next;
    }

    private static int appendCharacterClass(String pattern, int openIndex, StringBuilder regex) {
        int close = pattern.indexOf(']', openIndex + 1);
        if (close < 0) {
            regex.append("\\[");
            return openIndex;
        }
        String content = pattern.substring(openIndex + 1, close);
        regex.append('[');
        if (content.startsWith("!") || content.startsWith("^")) {
            regex.append('^');
            content = content.substring(1);
        }
        regex.append(content.replace("\\", "\\\\")).append(']');
        return close;
    }
}
