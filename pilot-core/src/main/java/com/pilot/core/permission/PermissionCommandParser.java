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

    /**
     * 为 run_command 抽取匹配候选：allow 只认整条原文，deny/ask 会拆段剥壳把藏在里面的子命令全抖出来
     */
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

    /**
     * 递归收集整条命令、分段命令、剥环境变量后、剥路径后的等价形式，防止用 sh -c / 绝对路径绕过黑名单
     */
    private static void collectCommandCandidates(String command, int depth, Set<String> out) {
        if (command == null || command.isBlank() || depth > MAX_UNWRAP_DEPTH) {
            return;
        }

        // 先保留整条原文，再按 && / || / ; / | 拆段逐一展开变体
        String trimmed = command.strip();
        out.add(trimmed);
        for (String segment : splitShellSegments(trimmed)) {
            String seg = segment.strip();
            if (seg.isEmpty()) continue;
            out.add(seg);

            // 剥掉开头的 env 与 FOO=bar 赋值、再把 /usr/bin/rm 归成 rm，最后递归拆 sh -c 里面的脚本
            String withoutEnv = stripLeadingEnv(seg);
            if (withoutEnv.isEmpty()) continue;
            out.add(withoutEnv);
            String normalizedExe = normalizeLeadingExecutable(withoutEnv);
            if (!normalizedExe.isEmpty()) out.add(normalizedExe);
            String unwrapped = unwrapInlineShell(withoutEnv);
            if (unwrapped != null && !unwrapped.isBlank()) collectCommandCandidates(unwrapped, depth + 1, out);
        }
    }

    /**
     * 在尊重单双引号和反斜杠转义的前提下，按 ; / 换行 / && / || / | 切分复合命令段
     */
    private static List<String> splitShellSegments(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;

        // 逐字符扫描：引号和转义里的操作符不算分隔符，裸操作符触发分段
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

            // 引号内的内容原样累计，直到遇到配对的结束引号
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

            // 引号外的 ;、换行、&&、||、| 都视为命令分隔符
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

    /**
     * 把当前累计的非空命令段刷进结果列表并清空缓冲
     */
    private static void flushSegment(List<String> segments, StringBuilder current) {
        String text = current.toString().strip();
        if (!text.isEmpty()) {
            segments.add(text);
        }
        current.setLength(0);
    }

    /**
     * 剥掉命令开头的 env [-u ...] 和 KEY=VAL 赋值前缀，让真正的目标命令露出来
     */
    private static String stripLeadingEnv(String segment) {
        List<String> tokens = tokenizeShell(segment);
        int index = 0;

        // 连续跳过 env 包装和环境变量赋值，直到遇到第一个真实命令名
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

        // 没前缀原样返回，全都是赋值没有命令则返回空串
        if (index == 0) {
            return segment;
        }
        if (index >= tokens.size()) {
            return "";
        }
        return String.join(" ", tokens.subList(index, tokens.size()));
    }

    /**
     * 跳过 env 后紧跟的短/长选项标记
     */
    private static int skipEnvFlags(List<String> tokens, int start) {
        int index = start;
        while (index < tokens.size() && tokens.get(index).startsWith("-")) {
            index++;
        }
        return index;
    }

    /**
     * 把开头可执行文件路径归一化成纯命令名（如 /bin/rm 或 rm.exe -> rm），防路径变形绕过规则
     */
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

    /**
     * 识别 bash -c / cmd /c / pwsh -Command 这类内嵌壳，把里面真正要跑的命令字符串抠出来
     */
    private static String unwrapInlineShell(String segment) {
        List<String> tokens = tokenizeShell(segment);
        if (tokens.size() < 3) return null;
        String exe = leafExecutable(tokens.getFirst());
        if (POSIX_SHELLS.contains(exe)) return unwrapPosixShell(tokens);
        if ("cmd".equals(exe)) return unwrapCmdShell(tokens);
        if (POWERSHELLS.contains(exe)) return unwrapPowerShell(tokens);
        return null;
    }

    /**
     * 抽取 POSIX shell 的 -c（或合并短参 -lc）后面的内联脚本文本
     */
    private static String unwrapPosixShell(List<String> tokens) {
        for (int i = 1; i + 1 < tokens.size(); i++) {
            String flag = tokens.get(i);
            if (flag.equals("-c") || (flag.startsWith("-") && !flag.startsWith("--") && flag.contains("c"))) {
                return tokens.get(i + 1);
            }
        }
        return null;
    }

    /**
     * 抽取 Windows cmd /c 或 /k 后面拼接的命令文本
     */
    private static String unwrapCmdShell(List<String> tokens) {
        for (int i = 1; i + 1 < tokens.size(); i++) {
            String flag = tokens.get(i).toLowerCase(Locale.ROOT);
            if (flag.equals("/c") || flag.equals("/k")) {
                return String.join(" ", tokens.subList(i + 1, tokens.size()));
            }
        }
        return null;
    }

    /**
     * 抽取 PowerShell -c / -Command / /c 后面的命令文本
     */
    private static String unwrapPowerShell(List<String> tokens) {
        for (int i = 1; i + 1 < tokens.size(); i++) {
            String flag = tokens.get(i).toLowerCase(Locale.ROOT);
            if (flag.equals("-c") || flag.equals("-command") || flag.equals("/c")) {
                return String.join(" ", tokens.subList(i + 1, tokens.size()));
            }
        }
        return null;
    }

    /**
     * 按空白切分命令词元，同时处理单双引号包裹和反斜杠转义（并脱掉外层引号）
     */
    private static List<String> tokenizeShell(String command) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;

        // 逐字符拆词：单引号里反斜杠不做转义，引号外遇到空白就切出一个 token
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

            // 引号成对剥离，引号内空白保留在同一个词元里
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

    /**
     * 取路径最后一段并去掉 Windows 常见后缀（.exe/.cmd/.bat），统一小写返回
     */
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
