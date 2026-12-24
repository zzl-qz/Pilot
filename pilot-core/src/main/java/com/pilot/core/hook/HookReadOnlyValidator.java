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

    /**
     * 检查 ripgrep 命令参数，封死能拉起外部预处理器或主机名命令的选项
     */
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

    /**
     * 扫描命令行是否存在管道、重定向、命令替换、换行或未闭合引号等高危 shell 语法
     */
    private static boolean containsUnsafeShellSyntax(String command) {
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            // 换行和 NUL 字节可能切出第二条命令，不管在不在引号里都直接拒掉
            if (isDisallowedControlChar(ch)) {
                return true;
            }

            // 处理反斜杠转义（单引号内反斜杠按字面算，不触发转义）
            if (escaped) {
                escaped = false;
                continue;
            }
            if (ch == '\\' && quote != '\'') {
                escaped = true;
                continue;
            }

            // 引号内部：闭合引号退出，双引号里还要防 `...` 和 $(...) 展开
            if (quote != 0 && ch == quote) {
                quote = 0;
                continue;
            }
            if (quote == '"' && (ch == '`' || ch == '$')) return true;
            if (quote != 0) continue;

            // 引号外遇到单双引号进入引号态，遇到任何 shell 控制元字符直接判不安全
            if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (isShellMetacharacter(ch)) {
                return true;
            }
        }
        // 末尾悬空转义或未闭合引号按不安全处理（fail-closed）
        return escaped || quote != 0;
    }

    private static boolean isDisallowedControlChar(char ch) {
        return ch == '\0' || ch == '\n' || ch == '\r';
    }

    private static boolean isShellMetacharacter(char ch) {
        return "><|&;`$(){}".indexOf(ch) >= 0;
    }

    /**
     * 按类 POSIX 引号与转义规则把单条命令行拆成参数数组；引号或转义未闭合时返回 null
     */
    private static List<String> tokenize(String command) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        boolean hasToken = false;

        // 逐字符切分，保留空引号参数（如 ""），遇到悬空转义或未闭合引号统一拒收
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

            // 引号状态机：成对闭合、内部原样收集
            if (quote != 0 && ch == quote) {
                quote = 0;
                hasToken = true;
                continue;
            }
            if (quote != 0) {
                current.append(ch);
                hasToken = true;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                hasToken = true;
                continue;
            }

            // 引号外按空白符切词
            if (Character.isWhitespace(ch)) {
                hasToken = flushToken(tokens, current, hasToken);
                continue;
            }
            current.append(ch);
            hasToken = true;
        }

        // 收尾校验：未闭合转义/引号返回 null，其余把最后一个词刷进列表
        if (escaped || quote != 0) {
            return null;
        }
        flushToken(tokens, current, hasToken);
        return tokens;
    }

    /**
     * 把当前累积的词条写入结果列表并清空缓冲
     */
    private static boolean flushToken(List<String> tokens, StringBuilder current, boolean hasToken) {
        if (!hasToken) return false;
        tokens.add(current.toString());
        current.setLength(0);
        return false;
    }

    /**
     * 校验 git 命令是否纯只读：先过全局参数白名单，再拦掉能写文件或拉起外部程序的子命令参数
     */
    private static boolean isReadOnlyGit(List<String> tokens) {
        // 先越过安全的全局标志，定位真正的 git 子命令
        int subIndex = findGitSubcommandIndex(tokens);
        if (subIndex <= 0) {
            return false;
        }
        String sub = tokens.get(subIndex);
        if (!GIT_READ_ONLY_SUBCOMMANDS.contains(sub)) {
            return false;
        }

        // 拦掉写盘（--output）或触发外部 diff/pager/textconv 程序的危险开关
        List<String> args = tokens.subList(subIndex + 1, tokens.size());
        for (String arg : args) {
            if (arg.equals("--no-index") || arg.equals("--output") || arg.startsWith("--output=") || arg.equals("-O")
                    || arg.startsWith("--open-files-in-pager") || arg.equals("--ext-diff")
                    || arg.equals("--textconv")) {
                return false;
            }
        }

        // branch / tag / remote 既能查又能改，必须单独确认只是查询用法
        return switch (sub) {
            case "branch" -> isReadOnlyGitListing(args, GIT_BRANCH_READ_FLAGS);
            case "tag" -> isReadOnlyGitListing(args, GIT_TAG_READ_FLAGS);
            case "remote" -> args.isEmpty() || args.equals(List.of("-v"))
                    || (args.size() == 2 && ("show".equals(args.getFirst()) || "get-url".equals(args.getFirst())));
            default -> true;
        };
    }

    /**
     * 跳过安全的 git 全局参数找到子命令下标；一旦碰到 -c 等可注入外部命令的全局选项立即返回 -1
     */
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
            if (!"-C".equals(token)) return -1;
            if (i + 1 >= tokens.size()) return -1;
            String dir = tokens.get(i + 1);
            if (dir.isBlank() || dir.startsWith("-")) return -1;
            i += 2;
        }
        return -1;
    }

    /**
     * 确认 git branch / git tag 只是列举查询，拦住不带列表标志就传位置参数（那会创建新分支或新标签）
     */
    private static boolean isReadOnlyGitListing(List<String> args, Set<String> allowedReadFlags) {
        if (args.isEmpty()) {
            return true;
        }

        // 逐个检查标志：只有显式带了 --list / --contains 等列表标志后，后面的非选项词才是过滤模式而非新建名
        boolean explicitList = false;
        for (String arg : args) {
            if (arg.equals("-l") || arg.equals("--list") || arg.equals("--contains") || arg.equals("--no-contains")
                    || arg.equals("--merged") || arg.equals("--no-merged") || arg.equals("--points-at")) {
                explicitList = true;
                continue;
            }
            if (!arg.startsWith("-") && !explicitList) return false;
            if (!arg.startsWith("-")) continue;
            if (!allowedReadFlags.contains(arg) && !arg.startsWith("--sort=") && !arg.startsWith("--format=")) {
                return false;
            }
        }
        return true;
    }
}
