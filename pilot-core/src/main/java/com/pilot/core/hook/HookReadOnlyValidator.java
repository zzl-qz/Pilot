package com.pilot.core.hook;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * READ_ONLY 模式下只读钩子命令的严格安全校验器（fail-closed）：
 * 仅允许不带任何 shell 控制/重定向/命令替换元字符且命中纯只读白名单的单条命令通过
 */
public final class HookReadOnlyValidator {

    private static final Set<String> PURE_READ_ONLY_EXECUTABLES = Set.of("echo", "printf", "pwd", "whoami", "uname",
            "date", "id", "ls", "cat", "head", "tail", "wc", "stat", "file", "basename", "dirname", "realpath", "grep",
            "test", "[", "true", "false"); // 允许直接放行的纯只读可执行名白名单

    private static final Set<String> SAFE_GIT_GLOBAL_FLAGS = Set.of("--no-pager", "--no-optional-locks",
            "--literal-pathspecs", "--glob-pathspecs", "--noglob-pathspecs", "--icase-pathspecs"); // 只读 git 全局标志白名单

    private static final Set<String> GIT_READ_ONLY_SUBCOMMANDS = Set.of("status", "diff", "log", "show", "rev-parse",
            "describe", "ls-files", "rev-list", "symbolic-ref", "branch", "tag", "remote"); // 允许的 git 只读子命令

    private static final Set<String> GIT_BRANCH_READ_FLAGS = Set.of("-a", "--all", "-r", "--remotes", "-v", "-vv",
            "--verbose", "--show-current", "-l", "--list", "--merged", "--no-merged", "--contains", "--no-contains",
            "--points-at");

    private static final Set<String> GIT_TAG_READ_FLAGS = Set.of("-l", "--list", "-n", "--contains", "--no-contains",
            "--merged", "--no-merged", "--points-at");

    private HookReadOnlyValidator() {
    }

    /**
     * 检查命令是否为不含写副作用且不含 shell 逃逸元字符的纯只读命令
     */
    public static boolean isSafeReadOnlyCommand(String rawCommand) {
        if (rawCommand == null || rawCommand.isBlank()) {
            return false;
        }
        String command = rawCommand.strip();
        if (containsUnsafeShellSyntax(command)) {
            return false;
        }
        List<String> tokens = tokenize(command);
        if (tokens == null || tokens.isEmpty()) {
            return false;
        }
        String rawExecutable = tokens.getFirst();
        // 拒绝带路径分隔符或环境变量赋值的可执行名，防止调用工作区内本地脚本
        if (rawExecutable.isEmpty() || rawExecutable.contains("/") || rawExecutable.contains("\\")
                || rawExecutable.contains("=")) {
            return false;
        }
        String executable = rawExecutable.toLowerCase(Locale.ROOT);
        if (PURE_READ_ONLY_EXECUTABLES.contains(executable)) {
            return true;
        }
        if ("rg".equals(executable)) {
            return isReadOnlyRipgrep(tokens);
        }
        if ("git".equals(executable)) {
            return isReadOnlyGit(tokens);
        }
        return false;
    }

    private static boolean isReadOnlyRipgrep(List<String> tokens) {
        // 拦截 ripgrep 可触发外部程序调用的 --pre / --pre-glob / --hostname-bin 选项
        for (int i = 1; i < tokens.size(); i++) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            if ("--".equals(lower)) {
                return true;
            }
            if (lower.equals("--pre") || lower.startsWith("--pre=") || lower.equals("--pre-glob")
                    || lower.startsWith("--pre-glob=") || lower.equals("--hostname-bin")
                    || lower.startsWith("--hostname-bin=")) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsUnsafeShellSyntax(String command) {
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (isDisallowedControlChar(ch)) {
                return true;
            }
            if (escaped) {
                escaped = false;
                continue;
            }
            if (ch == '\\' && quote != '\'') {
                escaped = true;
                continue;
            }
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else if (quote == '"' && (ch == '`' || ch == '$')) {
                    return true;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (isShellMetacharacter(ch)) {
                return true;
            }
        }
        return escaped || quote != 0;
    }

    private static boolean isDisallowedControlChar(char ch) {
        return ch == '\0' || ch == '\n' || ch == '\r';
    }

    private static boolean isShellMetacharacter(char ch) {
        return "><|&;`$(){}".indexOf(ch) >= 0;
    }

    private static List<String> tokenize(String command) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        boolean hasToken = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (escaped) {
                current.append(ch);
                escaped = false;
                hasToken = true;
                continue;
            }
            if (ch == '\\' && quote != '\'') {
                escaped = true;
                continue;
            }
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
                hasToken = true;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                hasToken = true;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                if (hasToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
                continue;
            }
            current.append(ch);
            hasToken = true;
        }
        if (escaped || quote != 0) {
            return null;
        }
        if (hasToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static boolean isReadOnlyGit(List<String> tokens) {
        int subIndex = findGitSubcommandIndex(tokens);
        if (subIndex <= 0) {
            return false;
        }
        String sub = tokens.get(subIndex);
        if (!GIT_READ_ONLY_SUBCOMMANDS.contains(sub)) {
            return false;
        }
        List<String> args = tokens.subList(subIndex + 1, tokens.size());
        for (String arg : args) {
            if (arg.equals("--no-index") || arg.equals("--output") || arg.startsWith("--output=") || arg.equals("-O")
                    || arg.startsWith("--open-files-in-pager") || arg.equals("--ext-diff")
                    || arg.equals("--textconv")) {
                return false;
            }
        }
        return switch (sub) {
            case "branch" -> isReadOnlyGitListing(args, GIT_BRANCH_READ_FLAGS);
            case "tag" -> isReadOnlyGitListing(args, GIT_TAG_READ_FLAGS);
            case "remote" -> args.isEmpty() || args.equals(List.of("-v"))
                    || (args.size() == 2 && ("show".equals(args.getFirst()) || "get-url".equals(args.getFirst())));
            default -> true;
        };
    }

    private static int findGitSubcommandIndex(List<String> tokens) {
        // 严格白名单校验 git 全局选项，严防 -ccore.fsmonitor=... / -ccore.pager=... 等紧凑参数绕过
        int i = 1;
        while (i < tokens.size()) {
            String token = tokens.get(i);
            if (!token.startsWith("-")) {
                return i;
            }
            if (SAFE_GIT_GLOBAL_FLAGS.contains(token)) {
                i++;
                continue;
            }
            if ("-C".equals(token)) {
                if (i + 1 >= tokens.size()) {
                    return -1;
                }
                String dir = tokens.get(i + 1);
                if (dir.isBlank() || dir.startsWith("-")) {
                    return -1;
                }
                i += 2;
                continue;
            }
            return -1;
        }
        return -1;
    }

    private static boolean isReadOnlyGitListing(List<String> args, Set<String> allowedReadFlags) {
        if (args.isEmpty()) {
            return true;
        }
        boolean explicitList = false;
        for (String arg : args) {
            if (arg.equals("-l") || arg.equals("--list") || arg.equals("--contains") || arg.equals("--no-contains")
                    || arg.equals("--merged") || arg.equals("--no-merged") || arg.equals("--points-at")) {
                explicitList = true;
                continue;
            }
            if (arg.startsWith("-")) {
                if (!allowedReadFlags.contains(arg) && !arg.startsWith("--sort=") && !arg.startsWith("--format=")) {
                    return false;
                }
            } else if (!explicitList) {
                return false;
            }
        }
        return true;
    }
}
