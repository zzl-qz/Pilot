package com.pilot.core.hook;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@code READ_ONLY} 模式下只读钩子命令的严格安全校验器（fail-closed）。
 *
 * <p>仅允许不带任何 shell 控制/重定向/命令替换元字符、且命中纯只读白名单的单条命令通过；
 * 任何写入、重定向、管道、子 shell、脚本解释器或路径可执行文件一律拒绝。
 */
public final class HookReadOnlyValidator {
    private static final Set<String> PURE_READ_ONLY_EXECUTABLES =
        Set.of("echo", "printf", "pwd", "whoami", "uname", "date", "id", "ls", "cat", "head", "tail", "wc", "stat",
            "file", "basename", "dirname", "realpath", "grep", "rg", "test", "[", "true", "false");

    private static final Set<String> GIT_READ_ONLY_SUBCOMMANDS = Set.of("status", "diff", "log", "show", "rev-parse",
        "describe", "ls-files", "rev-list", "symbolic-ref", "branch", "tag", "remote");

    private static final Set<String> GIT_BRANCH_READ_FLAGS =
        Set.of("-a", "--all", "-r", "--remotes", "-v", "-vv", "--verbose", "--show-current", "-l", "--list", "--merged",
            "--no-merged", "--contains", "--no-contains", "--points-at");

    private static final Set<String> GIT_TAG_READ_FLAGS =
        Set.of("-l", "--list", "-n", "--contains", "--no-contains", "--merged", "--no-merged", "--points-at");

    private HookReadOnlyValidator() {
    }

    /** 检查命令是否为不含写副作用且不含 shell 逃逸元字符的纯只读命令。 */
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
        // 拒绝任何带路径分隔符的可执行文件（防止调用工作区内伪装成只读的本地脚本）
        if (rawExecutable.isEmpty() || rawExecutable.contains("/") || rawExecutable.contains("\\")
            || rawExecutable.contains("=")) {
            return false;
        }
        String executable = rawExecutable.toLowerCase(Locale.ROOT);
        if (PURE_READ_ONLY_EXECUTABLES.contains(executable)) {
            return true;
        }
        if ("git".equals(executable)) {
            return isReadOnlyGit(tokens);
        }
        return false;
    }

    /** 拒绝重定向、管道、逻辑串联、命令替换、变量展开与换行等任意 shell 组合语法。 */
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
                || arg.startsWith("--open-files-in-pager") || arg.equals("--ext-diff") || arg.equals("--textconv")) {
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
        int i = 1;
        while (i < tokens.size()) {
            String token = tokens.get(i);
            if (!token.startsWith("-")) {
                return i;
            }
            if (token.equals("-c") || token.equals("--config-env") || token.startsWith("--config-env=")
                || token.equals("--exec-path") || token.startsWith("--exec-path=") || token.equals("-p")
                || token.equals("--paginate") || token.equals("--git-dir") || token.startsWith("--git-dir=")
                || token.equals("--work-tree") || token.startsWith("--work-tree=")) {
                return -1;
            }
            if (token.equals("-C")) {
                i += 2;
                continue;
            }
            i++;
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
