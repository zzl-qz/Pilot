package com.pilot.server.architecture;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * 正则安全架构守卫：扫描全仓 Java 生产源码，禁止引入非占有无界重复分组正则，
 * 从根源杜绝 {@link java.util.regex.Pattern} 递归回溯导致的 {@link StackOverflowError} 与指数级 ReDoS。
 */
class RegexSafetyArchitectureTest {
    private static final Pattern REGEX_CALL = Pattern.compile(
        "(?:Pattern\\s*\\.\\s*compile|\\.\\s*replaceAll|\\.\\s*replaceFirst|\\.\\s*matches|\\.\\s*split)\\s*\\(");
    private static final Pattern STRING_CONST_DECL =
        Pattern.compile("\\bstatic\\s+final\\s+String\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=");
    private static final Pattern BRACE_QUANT = Pattern.compile("^\\{(\\d+)(?:,(\\d*))?\\}([?+]?)");

    @Test
    void analyzerCatchesSplitConcatenationsAndStaticConstants() {
        String sample = """
            class Sample {
                private static final String BAD = "(a|b)+";
                private static final String PART_1 = "(m";
                private static final String PART_2 = "|n)+";
                void run(String s) {
                    s.split("(foo|bar)+");
                    Pattern.compile(Pattern.quote("x") + "(c|d)*");
                    Pattern.compile(BAD);
                    Pattern.compile((PART_1 + PART_2));
                }
            }
            """;
        List<String> found = new ArrayList<>();
        inspectSource("Sample.java", sample, found);
        assertFalse(found.isEmpty());
        assertTrue(found.stream().anyMatch(v -> v.contains("(foo|bar)+")), () -> "未拦截 .split: " + found);
        assertTrue(found.stream().anyMatch(v -> v.contains("(c|d)*")), () -> "未拦截带括号拼接: " + found);
        assertTrue(found.stream().anyMatch(v -> v.contains("(a|b)+")), () -> "未拦截常量引用: " + found);
        assertTrue(found.stream().anyMatch(v -> v.contains("(m|n)+")), () -> "未拦截外层括号拼接: " + found);
    }

    @Test
    void noJavaMainSourceContainsNonPossessiveUnboundedRepeatedGroups() throws IOException {
        Path repoRoot = locateRepoRoot();
        List<String> violations = new ArrayList<>();
        for (String module : List.of("pilot-core", "pilot-kit", "pilot-server")) {
            Path srcMain = repoRoot.resolve(module).resolve("src/main/java");
            if (!Files.isDirectory(srcMain)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(srcMain)) {
                List<Path> files =
                    walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).sorted().toList();
                for (Path file : files) {
                    String rel = repoRoot.relativize(file).toString().replace('\\', '/');
                    inspectSource(rel, Files.readString(file), violations);
                }
            }
        }
        assertTrue(violations.isEmpty(),
            "发现非占有无界重复分组正则（请改用占有量词 ++/*+ 或线性词法扫描，防止 StackOverflowError / ReDoS）：\n" + String.join("\n", violations));
    }

    private static void inspectSource(String relPath, String src, List<String> violations) {
        Map<String, String> constants = extractStaticStringConstants(src);
        Matcher call = REGEX_CALL.matcher(src);
        while (call.find()) {
            ParsedLiteral literal = parseFirstStringArg(src, call.end(), constants);
            if (!literal.found()) {
                continue;
            }
            List<String> issues = findNonPossessiveRepeatedGroups(literal.value());
            if (!issues.isEmpty()) {
                int line = countLine(src, call.start());
                violations.add(relPath + ":" + line + " -> " + String.join(" | ", issues));
            }
        }
    }

    private static Map<String, String> extractStaticStringConstants(String src) {
        Map<String, String> constants = new HashMap<>();
        Matcher decl = STRING_CONST_DECL.matcher(src);
        while (decl.find()) {
            ParsedLiteral parsed = parseStringExprUntil(src, decl.end(), ';', constants);
            if (parsed.found()) {
                constants.put(decl.group(1), parsed.value());
            }
        }
        return constants;
    }

    private static List<String> findNonPossessiveRepeatedGroups(String pattern) {
        List<String> issues = new ArrayList<>();
        Deque<GroupFrame> stack = new ArrayDeque<>();
        int i = 0;
        while (i < pattern.length()) {
            char ch = pattern.charAt(i);
            if (ch == '\\') {
                i += 2;
            } else if (ch == '[') {
                i = skipCharacterClass(pattern, i + 1);
            } else if (ch == '(') {
                i = openGroup(pattern, i, stack);
            } else if (ch == '|') {
                markAlternation(stack);
                i++;
            } else if (ch == ')') {
                i = closeGroup(pattern, i, stack, issues);
            } else if (ch == '*' || ch == '+') {
                i = consumeInlineQuantifier(pattern, i, stack);
            } else {
                i++;
            }
        }
        return issues;
    }

    private static int skipCharacterClass(String pattern, int start) {
        int i = start;
        if (i < pattern.length() && pattern.charAt(i) == '^') {
            i++;
        }
        if (i < pattern.length() && pattern.charAt(i) == ']') {
            i++;
        }
        while (i < pattern.length()) {
            char ch = pattern.charAt(i);
            if (ch == '\\') {
                i += 2;
            } else if (ch == ']') {
                return i + 1;
            } else {
                i++;
            }
        }
        return i;
    }

    private static int openGroup(String pattern, int openIndex, Deque<GroupFrame> stack) {
        int bodyStart = advanceGroupHeader(pattern, openIndex);
        if (bodyStart < 0) {
            int close = pattern.indexOf(')', openIndex + 2);
            return close >= 0 ? close + 1 : pattern.length();
        }
        stack.push(new GroupFrame(bodyStart));
        return bodyStart;
    }

    private static void markAlternation(Deque<GroupFrame> stack) {
        if (!stack.isEmpty()) {
            stack.peek().hasAlt = true;
        }
    }

    private static int closeGroup(String pattern, int closeIndex, Deque<GroupFrame> stack, List<String> issues) {
        GroupFrame frame = stack.isEmpty() ? null : stack.pop();
        Quantifier quant = readQuantifier(pattern, closeIndex + 1);
        if (frame == null) {
            return quant.nextIndex();
        }
        String body = pattern.substring(frame.start, closeIndex);
        if (quant.unbounded() && !quant.possessive() && (frame.hasAlt || frame.hasInnerQuant || body.length() > 1)) {
            issues.add("(" + body + ")" + quant.raw());
        }
        if (!stack.isEmpty()) {
            if (!quant.raw().isEmpty()) {
                stack.peek().hasInnerQuant = true;
            }
            if (frame.hasAlt) {
                stack.peek().hasAlt = true;
            }
        }
        return quant.nextIndex();
    }

    private static int consumeInlineQuantifier(String pattern, int index, Deque<GroupFrame> stack) {
        if (!stack.isEmpty()) {
            stack.peek().hasInnerQuant = true;
        }
        int next = index + 1;
        if (next < pattern.length() && (pattern.charAt(next) == '?' || pattern.charAt(next) == '+')) {
            return next + 1;
        }
        return next;
    }

    private static int advanceGroupHeader(String pattern, int openIndex) {
        if (pattern.startsWith("(?>", openIndex) || pattern.startsWith("(?:", openIndex)
            || pattern.startsWith("(?=", openIndex) || pattern.startsWith("(?!", openIndex)) {
            return openIndex + 3;
        }
        if (pattern.startsWith("(?<=", openIndex) || pattern.startsWith("(?<!", openIndex)) {
            return openIndex + 4;
        }
        if (openIndex + 1 < pattern.length() && pattern.charAt(openIndex + 1) == '?') {
            int colon = pattern.indexOf(':', openIndex + 2);
            int close = pattern.indexOf(')', openIndex + 2);
            if (close >= 0 && (colon < 0 || close < colon)) {
                return -1;
            }
            return colon >= 0 ? colon + 1 : openIndex + 2;
        }
        return openIndex + 1;
    }

    private static Quantifier readQuantifier(String pattern, int index) {
        if (index >= pattern.length()) {
            return new Quantifier("", false, false, index);
        }
        char ch = pattern.charAt(index);
        if (ch == '*' || ch == '+') {
            int next = index + 1;
            boolean possessive = false;
            if (next < pattern.length() && (pattern.charAt(next) == '+' || pattern.charAt(next) == '?')) {
                possessive = pattern.charAt(next) == '+';
                next++;
            }
            return new Quantifier(pattern.substring(index, next), true, possessive, next);
        }
        if (ch == '{') {
            Matcher m = BRACE_QUANT.matcher(pattern.substring(index));
            if (m.find()) {
                String max = m.group(2);
                boolean unbounded = max != null && (max.isEmpty() || Integer.parseInt(max) > 50);
                boolean possessive = "+".equals(m.group(3));
                return new Quantifier(m.group(0), unbounded, possessive, index + m.end());
            }
        }
        return new Quantifier("", false, false, index);
    }

    private static ParsedLiteral parseFirstStringArg(String src, int start, Map<String, String> constants) {
        return parseStringExprUntil(src, start, ')', constants);
    }

    private static ParsedLiteral parseStringExprUntil(String src, int start, char stopChar,
        Map<String, String> constants) {
        StringBuilder out = new StringBuilder();
        boolean found = false;
        int i = start;
        while (i < src.length()) {
            i = skipWhitespaceAndComments(src, i);
            if (i >= src.length()) {
                break;
            }
            char ch = src.charAt(i);
            if (ch == stopChar || (stopChar == ')' && ch == ',')) {
                break;
            }
            if (ch == '+') {
                i++;
                continue;
            }
            if (src.startsWith("\"\"\"", i)) {
                found = true;
                int end = src.indexOf("\"\"\"", i + 3);
                if (end < 0) {
                    break;
                }
                out.append(src, i + 3, end);
                i = end + 3;
                continue;
            }
            if (ch == '"') {
                found = true;
                i = readJavaStringLiteral(src, i + 1, out);
                continue;
            }
            if (ch == '(') {
                int close = findMatchingParen(src, i);
                ParsedLiteral nested = parseStringExprUntil(src.substring(i + 1, close), 0, '\0', constants);
                if (nested.found()) {
                    found = true;
                    out.append(nested.value());
                }
                i = close < src.length() ? close + 1 : close;
                continue;
            }
            int next = scanNonLiteralToken(src, i, stopChar);
            String token = src.substring(i, next).strip();
            String resolved = constants.get(token);
            if (resolved != null) {
                found = true;
                out.append(resolved);
            }
            i = next;
        }
        return new ParsedLiteral(found, out.toString());
    }

    private static int findMatchingParen(String src, int openIndex) {
        int i = openIndex + 1;
        int depth = 1;
        while (i < src.length()) {
            char cur = src.charAt(i);
            if (cur == '"') {
                i = skipJavaStringLiteral(src, i + 1);
                continue;
            }
            if (cur == '(') {
                depth++;
            } else if (cur == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
            i++;
        }
        return i;
    }

    private static int scanNonLiteralToken(String src, int start, char stopChar) {
        int i = start;
        int parenDepth = 0;
        while (i < src.length()) {
            char cur = src.charAt(i);
            if (cur == '"') {
                i = skipJavaStringLiteral(src, i + 1);
                continue;
            }
            if (cur == '(') {
                parenDepth++;
            } else if (cur == ')') {
                if (parenDepth == 0) {
                    break;
                }
                parenDepth--;
            } else if (parenDepth == 0 && isExprBoundary(cur, stopChar)) {
                break;
            }
            i++;
        }
        return i;
    }

    private static boolean isExprBoundary(char cur, char stopChar) {
        return cur == '+' || cur == stopChar || (stopChar == ')' && cur == ',');
    }

    private static int skipJavaStringLiteral(String src, int start) {
        int i = start;
        while (i < src.length() && src.charAt(i) != '"') {
            i += src.charAt(i) == '\\' && i + 1 < src.length() ? 2 : 1;
        }
        return i < src.length() ? i + 1 : i;
    }

    private static int readJavaStringLiteral(String src, int start, StringBuilder out) {
        int i = start;
        while (i < src.length() && src.charAt(i) != '"') {
            char ch = src.charAt(i);
            if (ch == '\\' && i + 1 < src.length()) {
                char next = src.charAt(i + 1);
                if (next == '\\') {
                    out.append('\\');
                } else if (next == '"') {
                    out.append('"');
                } else if (next == 'n') {
                    out.append('\n');
                } else if (next == 'r') {
                    out.append('\r');
                } else if (next == 't') {
                    out.append('\t');
                } else if (next == 'u' && i + 5 < src.length()) {
                    out.append((char)Integer.parseInt(src.substring(i + 2, i + 6), 16));
                    i += 4;
                } else {
                    out.append('\\').append(next);
                }
                i += 2;
            } else {
                out.append(ch);
                i++;
            }
        }
        return i < src.length() ? i + 1 : i;
    }

    private static int skipWhitespaceAndComments(String src, int index) {
        int i = index;
        while (i < src.length()) {
            if (Character.isWhitespace(src.charAt(i))) {
                i++;
            } else if (src.startsWith("//", i)) {
                int nl = src.indexOf('\n', i);
                i = nl < 0 ? src.length() : nl + 1;
            } else if (src.startsWith("/*", i)) {
                int end = src.indexOf("*/", i + 2);
                i = end < 0 ? src.length() : end + 2;
            } else {
                break;
            }
        }
        return i;
    }

    private static int countLine(String src, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < src.length(); i++) {
            if (src.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    private static Path locateRepoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isDirectory(current.resolve("pilot-core"))
                && Files.isDirectory(current.resolve("pilot-server"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("无法定位 Pilot 仓库根目录");
    }

    private static final class GroupFrame {
        final int start;
        boolean hasAlt;
        boolean hasInnerQuant;

        GroupFrame(int start) {
            this.start = start;
        }
    }

    private record Quantifier(String raw, boolean unbounded, boolean possessive, int nextIndex) {
    }

    private record ParsedLiteral(boolean found, String value) {
    }
}
