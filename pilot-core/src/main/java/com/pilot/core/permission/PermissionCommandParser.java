package com.pilot.core.permission;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shell 命令权限候选解析器：拆解复合命令段、剥离前缀环境变量、归一化可执行路径并递归解包内嵌 Shell
 * <p>
 * 用于防御通过 {@code &&}、{@code ;}、绝对路径或 {@code sh -c} / {@code cmd /c} / {@code pwsh -Command}
 * 绕过 {@code deny}/{@code ask} 命令规则的行为。
 */
final class PermissionCommandParser {

    private static final Set<String> POSIX_SHELLS = Set.of("sh", "bash", "zsh", "dash", "ksh", "fish"); // POSIX 内嵌解释器集合
    private static final Set<String> POWERSHELLS = Set.of("powershell", "pwsh"); // PowerShell 解释器集合
    private static final List<String> WINDOWS_EXECUTABLE_SUFFIXES = List.of(".exe", ".cmd", ".bat"); // Windows 常见可执行后缀
    private static final Pattern ENV_VAR_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*"); // 合法环境变量名格式
    private static final int MAX_UNWRAP_DEPTH = 4; // 递归解包内嵌 Shell 的最大深度

    private PermissionCommandParser() {
    }

    static List<List<String>> commandTargetGroups(Map<String, Object> args, boolean allowRule) {
        String command = PermissionTargetExtractor.stringValue(args.get("command"));
        if (command.isEmpty()) {
            return List.of();
        }
        // allow 规则仅检查原始整条命令，避免复合命令中某一安全段误放行整条指令
        if (allowRule) {
            return List.of(List.of(command));
        }
        Set<String> candidates = new LinkedHashSet<>();
        collectCommandCandidates(command, 0, candidates);
        return List.of(List.copyOf(candidates));
    }

    private static void collectCommandCandidates(String command, int depth, Set<String> out) {
        if (command == null || command.isBlank() || depth > MAX_UNWRAP_DEPTH) {
            return;
        }
        String trimmed = command.strip();
        out.add(trimmed);
        for (String segment : splitShellSegments(trimmed)) {
            String seg = segment.strip();
            if (seg.isEmpty()) continue;
            out.add(seg);
            String withoutEnv = stripLeadingEnv(seg);
            if (withoutEnv.isEmpty()) continue;
            out.add(withoutEnv);
            String normalizedExe = normalizeLeadingExecutable(withoutEnv);
            if (!normalizedExe.isEmpty()) out.add(normalizedExe);
            String unwrapped = unwrapInlineShell(withoutEnv);
            if (unwrapped != null && !unwrapped.isBlank()) collectCommandCandidates(unwrapped, depth + 1, out);
        }
    }

    private static List<String> splitShellSegments(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (escaped) {
                current.append(ch);
                escaped = false;
                continue;
            }
            if (ch == '\\' && quote != '\'') {
                current.append(ch);
                escaped = true;
                continue;
            }
            if (quote != 0 && ch == quote) {
                quote = 0;
                current.append(ch);
                continue;
            }
            if (quote != 0) {
                current.append(ch);
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                current.append(ch);
                continue;
            }
            if (ch == ';' || ch == '\n' || ch == '\r') {
                flushSegment(segments, current);
                continue;
            }
            if ((ch == '&' || ch == '|') && i + 1 < command.length() && command.charAt(i + 1) == ch) {
                flushSegment(segments, current);
                i++;
                continue;
            }
            if (ch == '|') {
                flushSegment(segments, current);
                continue;
            }
            current.append(ch);
        }
        flushSegment(segments, current);
        return segments;
    }

    private static void flushSegment(List<String> segments, StringBuilder current) {
        String text = current.toString().strip();
        if (!text.isEmpty()) {
            segments.add(text);
        }
        current.setLength(0);
    }

    private static String stripLeadingEnv(String segment) {
        List<String> tokens = tokenizeShell(segment);
        int index = 0;
        while (index < tokens.size()) {
            String token = tokens.get(index);
            if ("env".equals(leafExecutable(token))) {
                index = skipEnvFlags(tokens, index + 1);
                continue;
            }
            int eq = token.indexOf('=');
            if (eq > 0 && ENV_VAR_NAME.matcher(token.substring(0, eq)).matches()) {
                index++;
                continue;
            }
            break;
        }
        if (index == 0) {
            return segment;
        }
        if (index >= tokens.size()) {
            return "";
        }
        return String.join(" ", tokens.subList(index, tokens.size()));
    }

    private static int skipEnvFlags(List<String> tokens, int start) {
        int index = start;
        while (index < tokens.size() && tokens.get(index).startsWith("-")) {
            index++;
        }
        return index;
    }

    private static String normalizeLeadingExecutable(String segment) {
        List<String> tokens = tokenizeShell(segment);
        if (tokens.isEmpty()) {
            return segment;
        }
        String leaf = leafExecutable(tokens.getFirst());
        if (leaf.equals(tokens.getFirst())) {
            return segment;
        }
        List<String> rebuilt = new ArrayList<>(tokens.size());
        rebuilt.add(leaf);
        rebuilt.addAll(tokens.subList(1, tokens.size()));
        return String.join(" ", rebuilt);
    }

    private static String unwrapInlineShell(String segment) {
        List<String> tokens = tokenizeShell(segment);
        if (tokens.size() < 3) return null;
        String exe = leafExecutable(tokens.getFirst());
        if (POSIX_SHELLS.contains(exe)) return unwrapPosixShell(tokens);
        if ("cmd".equals(exe)) return unwrapCmdShell(tokens);
        if (POWERSHELLS.contains(exe)) return unwrapPowerShell(tokens);
        return null;
    }

    private static String unwrapPosixShell(List<String> tokens) {
        for (int i = 1; i + 1 < tokens.size(); i++) {
            String flag = tokens.get(i);
            if (flag.equals("-c") || (flag.startsWith("-") && !flag.startsWith("--") && flag.contains("c"))) {
                return tokens.get(i + 1);
            }
        }
        return null;
    }

    private static String unwrapCmdShell(List<String> tokens) {
        for (int i = 1; i + 1 < tokens.size(); i++) {
            String flag = tokens.get(i).toLowerCase(Locale.ROOT);
            if (flag.equals("/c") || flag.equals("/k")) {
                return String.join(" ", tokens.subList(i + 1, tokens.size()));
            }
        }
        return null;
    }

    private static String unwrapPowerShell(List<String> tokens) {
        for (int i = 1; i + 1 < tokens.size(); i++) {
            String flag = tokens.get(i).toLowerCase(Locale.ROOT);
            if (flag.equals("-c") || flag.equals("-command") || flag.equals("/c")) {
                return String.join(" ", tokens.subList(i + 1, tokens.size()));
            }
        }
        return null;
    }

    private static List<String> tokenizeShell(String command) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (escaped) {
                current.append(ch);
                escaped = false;
                continue;
            }
            if (ch == '\\' && quote != '\'') {
                escaped = true;
                continue;
            }
            if (quote != 0 && ch == quote) {
                quote = 0;
                continue;
            }
            if (quote != 0) {
                current.append(ch);
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                flushToken(tokens, current);
                continue;
            }
            current.append(ch);
        }
        flushToken(tokens, current);
        return tokens;
    }

    private static void flushToken(List<String> tokens, StringBuilder current) {
        if (current.isEmpty()) return;
        tokens.add(current.toString());
        current.setLength(0);
    }

    private static String leafExecutable(String raw) {
        String normalized = raw.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String base = slash >= 0 && slash + 1 < normalized.length() ? normalized.substring(slash + 1) : normalized;
        String lower = base.toLowerCase(Locale.ROOT);
        for (String suffix : WINDOWS_EXECUTABLE_SUFFIXES) {
            if (lower.endsWith(suffix) && lower.length() > suffix.length()) {
                return lower.substring(0, lower.length() - suffix.length());
            }
        }
        return lower;
    }
}
