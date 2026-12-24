package com.pilot.core.tool.command;

import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 完全放行（AUTO）模式下不可绕过的高危命令硬红线判定：
 * 拦截删根目录/家目录/系统盘/工作区根与工作区外删除、嵌套 Shell/脚本越权操作，
 * 并调度受保护分支强推与敏感凭证外发的强制二次确认
 */
final class CommandRiskGuard {

    static final Set<String> SCRIPT_RUNTIMES = Set.of(
            "python", "python3", "node", "ruby", "perl", "php", "powershell", "pwsh", "sh", "bash", "zsh");

    private static final Set<String> DELETE_COMMANDS = Set.of(
            "rm", "rmdir", "del", "erase", "unlink", "rd", "remove-item", "ri");
    private static final Set<String> WINDOWS_DELETE_COMMANDS = Set.of("del", "erase", "rd", "rmdir");
    private static final Set<String> WORKSPACE_ROOT_TOKENS = Set.of(
            ".", "./", ".\\", "*", "./*", ".\\*", "**", "**/*", ".*", "?");
    private static final Set<String> SHELL_WRAPPERS = Set.of(
            "sh", "bash", "zsh", "dash", "fish", "cmd", "powershell", "pwsh");
    private static final Set<String> INLINE_SCRIPT_RUNTIMES = Set.of(
            "python", "python3", "node", "ruby", "perl", "php");
    private static final Set<String> GIT_VALUED_GLOBAL_FLAGS = Set.of(
            "-c", "-C", "--git-dir", "--work-tree", "--namespace", "--super-prefix", "--config-env");

    private static final Pattern WINDOWS_DRIVE_ROOT = Pattern.compile("^[a-zA-Z]:([/\\\\]\\*?)?$");
    private static final Pattern HOME_OR_SYSTEM_ENV = Pattern.compile(
            "(?i)^(?:~(?:[/\\\\].*)?|\\$(?:\\{?home\\}?|env:(?:home|userprofile|systemdrive|systemroot|windir))"
                    + "(?:[/\\\\].*)?|%(?:userprofile|homepath|homedrive|systemdrive|systemroot|windir)%(?:[/\\\\].*)?)$");
    private static final Pattern INLINE_DESTRUCTIVE_DELETE = Pattern.compile(
            "(?i)\\b(?:rm|rmdir|del|erase|rd|remove-item|ri)\\b[^;&|\\n]*(?:\\s|/)(?:/[^\\s'\";&|]*|"
                    + "~(?:[/\\\\][^\\s'\";&|]*|\\s|$|[\"'])|\\$\\{?home\\}?|\\$env:(?:home|userprofile)|%(?:userprofile|systemdrive)%|"
                    + "[a-z]:[/\\\\][^\\s'\";&|]*|\\.\\.(?:[/\\\\][^\\s'\";&|]*|\\s|$|[\"']))");
    private static final Pattern INLINE_PRIVILEGE_ESCALATION = Pattern.compile(
            "(?i)(?:^|[;&|\\n`$(\\s'\"])(?:/[^\\s'\";&|]*/)?(?:sudo|doas|pkexec|runas|gsudo|su(?=[\\s;&|'\"]|$))(?=[\\s;&|'\"]|$)");
    private static final Pattern INLINE_SCRIPT_SHELL_EXEC_CONTEXT = Pattern.compile(
            "(?i)\\b(?:subprocess|os\\.system|os\\.popen|os\\.exec|execsync|execfilesync|spawnsync|child_process|"
                    + "shell_exec|passthru|proc_open|system\\s*\\(|popen\\s*\\(|exec\\s*\\(|spawn\\s*\\(|cmd\\s+/c)\\b|`[^`]+`");
    private static final Pattern INLINE_SCRIPT_EXPLICIT_ELEVATION = Pattern.compile(
            "(?i)(?:^|[;&|\\n`$(\\s'\"])(?:/[^\\s'\";&|]*/)?(?:sudo|doas|pkexec|runas|gsudo)(?=[\\s;&|'\"]|$)");
    private static final Pattern INLINE_SCRIPT_SU_COMMAND = Pattern.compile(
            "(?i)(?:^|[;&|\\n`$(\\s'\"])(?:/[^\\s'\";&|]*/)?su(?:\\s+(?:-[a-z-]*|root\\b)|['\"]\\s*,\\s*['\"](?:-|-[a-z]|root))");
    private static final Pattern INLINE_SCRIPT_SHELL_DELETE = Pattern.compile(
            "(?i)\\b(?:rm|rmdir|erase|remove-item)\\b[^;&|\\n]*(?:\\s|/)(?:/[^\\s'\";&|]*|"
                    + "~(?:[/\\\\][^\\s'\";&|]*|\\s|$|[\"'])|\\$\\{?home\\}?|\\$env:(?:home|userprofile)|%(?:userprofile|systemdrive)%|"
                    + "[a-z]:[/\\\\][^\\s'\";&|]*|\\.\\.(?:[/\\\\][^\\s'\";&|]*|\\s|$|[\"']))");
    private static final Pattern INLINE_SCRIPT_CMD_DEL_RD = Pattern.compile(
            "(?i)\\b(?:del|rd)\\s+(?:/[a-z]++\\s++)*+(?:/[^\\s'\";&|]*|~|%(?:userprofile|systemdrive)%|"
                    + "[a-z]:[/\\\\][^\\s'\";&|]*|\\.\\.[/\\\\][^\\s'\";&|]*)");
    private static final Pattern INLINE_SCRIPT_DESTRUCTIVE_FS = Pattern.compile(
            "(?i)(?:shutil\\.rmtree|os\\.remove|os\\.unlink|pathlib\\.path\\([^)]*\\)\\.(?:unlink|rmdir)|"
                    + "(?:fs|require\\s*\\(\\s*['\"](?:node:)?fs(?:/promises)?['\"]\\s*\\))\\.(?:rm|rmdir|unlink)(?:sync)?|"
                    + "fileutils\\.rm_rf?|remove_tree|rmtree)\\s*\\(\\s*(?:r?['\"]"
                    + "(?:/(?:etc|usr|var|bin|sbin|system|users|home|root)?/?|\\\\|~(?:[/\\\\][^'\"]*)?|[a-z]:[/\\\\]{1,2}|\\.\\.[/\\\\])"
                    + "|os\\.path\\.expanduser|os\\.environ)");
    private static final Pattern INLINE_FORCE_PUSH = Pattern.compile(
            "(?i)\\bgit\\b[^;&|\\n]*\\bpush\\b[^;&|\\n]*(?:--force(?:-with-lease|-if-includes)?|\\s-f\\b)");

    private CommandRiskGuard() {
    }

    /**
     * 拦截删根目录/家目录/系统盘/工作区根目录及工作区外路径（支持通配符与静态循环变量绑定）；允许时返回 null
     */
    static String blockedDelete(List<String> tokens, Path workdir, PathValidator paths) {
        return blockedDelete(tokens, workdir, paths, Map.of());
    }

    // 遍历删文件命令的所有目标路径（尊重 -- 分隔符），逐个过根/家目录和工作区边界红线
    static String blockedDelete(List<String> tokens, Path workdir, PathValidator paths,
                                Map<String, List<String>> staticVarBindings) {
        if (!DELETE_COMMANDS.contains(CommandPolicy.leaf(tokens.getFirst()))) {
            return null;
        }
        // 跳过 rm/del 的开关选项，遇到 -- 之后的所有词元都当目标路径严格校验
        Path home = userHomePath();
        boolean afterDoubleDash = false;
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (!afterDoubleDash && "--".equals(token)) {
                afterDoubleDash = true;
                continue;
            }
            String raw = afterDoubleDash ? token : deleteTargetValue(tokens, i);
            if (raw == null) {
                continue;
            }
            String problem = validateDeleteTarget(raw, workdir, paths, home, staticVarBindings);
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    // 校验单个删除目标：含变量时必须能完全静态展开，每个展开值都要过根/家目录和工作区内校验
    private static String validateDeleteTarget(String raw, Path workdir, PathValidator paths, Path home,
                                               Map<String, List<String>> staticVarBindings) {
        String rootProblem = rootOrHomeProblem(raw);
        if (rootProblem != null) {
            return rootProblem;
        }
        // 纯字面路径直接解析校验；含 $ 或反引号时展开所有静态候选逐一核对
        String cleaned = stripQuotes(raw);
        if (cleaned.indexOf('$') < 0 && cleaned.indexOf('`') < 0) {
            return resolvedDeleteProblem(raw, workdir, paths, home);
        }
        List<String> expanded = ShellAstPolicyEvaluator.expandStaticVars(cleaned, staticVarBindings);
        if (expanded == null) {
            return "禁止删除未静态绑定的动态路径变量：" + raw;
        }
        for (String candidate : expanded) {
            String err = rootOrHomeProblem(candidate);
            err = err != null ? err : resolvedDeleteProblem(candidate, workdir, paths, home);
            if (err != null) {
                return err;
            }
        }
        return null;
    }

    /**
     * 拦截通过 sh -c / bash -c / cmd /c / powershell -Command 或 heredoc 绕过的提权与越界删除
     */
    static String blockedShellInline(List<String> tokens) {
        return blockedShellInline(tokens, null);
    }

    static String blockedShellInline(List<String> tokens, String stdinText) {
        if (!SHELL_WRAPPERS.contains(CommandPolicy.leaf(tokens.getFirst()))) {
            return null;
        }
        CommandPolicyShellAnalyzer.InlineShellExtract extracted = CommandPolicy.extractInlineShellScript(tokens);
        if (extracted.isInvalidEncoded()) {
            return "禁止执行无法解码的 PowerShell EncodedCommand";
        }
        String problem = checkShellScript(extracted.getScript());
        return problem != null ? problem : checkShellScript(stdinText);
    }

    private static String checkShellScript(String script) {
        if (script == null || script.isBlank()) {
            return null;
        }
        if (INLINE_PRIVILEGE_ESCALATION.matcher(script).find()) {
            return "禁止通过嵌套 shell 执行提权命令（sudo/su/doas/pkexec/runas）";
        }
        return INLINE_DESTRUCTIVE_DELETE.matcher(script).find()
                ? "禁止通过嵌套 shell 删除根目录、家目录或工作区外的文件"
                : null;
    }

    /**
     * 拦截通过 python -c / node -e / ruby -e / perl -e / php -r 或 heredoc 绕过的提权、删盘或越界删除
     */
    static String blockedScriptInline(List<String> tokens) {
        return blockedScriptInline(tokens, null);
    }

    static String blockedScriptInline(List<String> tokens, String stdinText) {
        if (!INLINE_SCRIPT_RUNTIMES.contains(CommandPolicy.leaf(tokens.getFirst()))) {
            return null;
        }
        CommandPolicyShellAnalyzer.InlineRuntimeMatch match = CommandPolicy.extractInlineRuntimeScript(tokens);
        String problem = checkRuntimeScript(match == null ? null : match.getScript());
        return problem != null ? problem : checkRuntimeScript(stdinText);
    }

    // 扫描 python/node/ruby/perl/php 脚本文本：拦截提权命令以及调用文件系统 API 越界删盘/家目录
    private static String checkRuntimeScript(String script) {
        if (script == null || script.isBlank()) {
            return null;
        }
        // 区分显式提权和在 subprocess/os.system 上下文里跑 su 或 cmd del/rd，减少对普通脚本的误杀
        boolean hasShellExec = INLINE_SCRIPT_SHELL_EXEC_CONTEXT.matcher(script).find();
        if (INLINE_SCRIPT_EXPLICIT_ELEVATION.matcher(script).find()
                || (hasShellExec && INLINE_SCRIPT_SU_COMMAND.matcher(script).find())) {
            return "禁止通过内联脚本（python/node/ruby/perl/php）执行提权命令";
        }
        if (INLINE_SCRIPT_DESTRUCTIVE_FS.matcher(script).find() || INLINE_SCRIPT_SHELL_DELETE.matcher(script).find()
                || (hasShellExec && INLINE_SCRIPT_CMD_DEL_RD.matcher(script).find())) {
            return "禁止通过内联脚本（python/node/ruby/perl/php）删除根目录、家目录或工作区外的文件";
        }
        return null;
    }

    /**
     * 单条命令段的不可绕过二次确认原因；无需强制确认时返回 null
     */
    static String confirmReason(List<String> tokens) {
        return confirmReason(tokens, null);
    }

    // 汇总单段不可绕过二次确认：受保护分支强推、凭据外发、敏感文件读写，以及藏在内联 shell/脚本里的 git force push
    static String confirmReason(List<String> tokens, String stdinText) {
        // 1. 直接命令风险：强推主分支、凭据外发、读取或覆盖敏感凭据文件
        String gitPushReason = CommandRiskNetworkGuard.protectedGitPushReason(tokens);
        if (gitPushReason != null) {
            return gitPushReason;
        }
        String exfilReason = CommandRiskNetworkGuard.credentialExfiltrationReason(tokens);
        if (exfilReason != null) {
            return exfilReason;
        }
        String sensitiveFileReason = sensitiveFileAccessReason(tokens);
        if (sensitiveFileReason != null) {
            return sensitiveFileReason;
        }

        // 2. 兜底查藏在 sh -c / python -c 或 heredoc 里的强制推送
        String executable = CommandPolicy.leaf(tokens.getFirst());
        String script = CommandPolicy.extractInlineShellScript(tokens).getScript();
        if ((script != null && INLINE_FORCE_PUSH.matcher(script).find())
                || (SHELL_WRAPPERS.contains(executable) && stdinText != null
                        && INLINE_FORCE_PUSH.matcher(stdinText).find())) {
            return "高危命令需二次确认：嵌套 shell 试图执行强制推送";
        }
        CommandPolicyShellAnalyzer.InlineRuntimeMatch runtimeMatch = CommandPolicy.extractInlineRuntimeScript(tokens);
        if ((runtimeMatch != null && INLINE_FORCE_PUSH.matcher(runtimeMatch.getScript()).find())
                || (SCRIPT_RUNTIMES.contains(executable) && stdinText != null
                        && INLINE_FORCE_PUSH.matcher(stdinText).find())) {
            return "高危命令需二次确认：内联脚本试图执行强制推送";
        }
        return null;
    }

    /**
     * 管道或串联命令的跨段凭证外发检测（例如 cat .env | nc ... / env | curl ...）
     */
    static String confirmChainReason(List<List<String>> segmentTokens) {
        return CommandRiskNetworkGuard.confirmChainReason(segmentTokens);
    }

    // 跳过 git 全局选项（如 -C dir、-c k=v、--no-pager），返回真正子命令（push/status 等）的下标
    static int gitSubcommandIndex(List<String> tokens) {
        int i = 1;
        // 有些 Git 全局选项会带一个值，例如 -C 后面的目录，不能把它当成子命令。
        while (i < tokens.size()) {
            String token = tokens.get(i);
            if (GIT_VALUED_GLOBAL_FLAGS.contains(token)) {
                i += 2;
                continue;
            }
            if (token.startsWith("-")) {
                i++;
                continue;
            }
            return i;
        }
        return -1;
    }

    static boolean referencesSecretOrSensitiveFile(String token) {
        return CommandSensitiveArgumentGuard.referencesSecretOrSensitiveFile(token);
    }

    static String stripQuotes(String value) {
        String s = value == null ? "" : value.strip();
        boolean quoted = s.length() >= 2
                && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")));
        return quoted ? s.substring(1, s.length() - 1).strip() : s;
    }

    private static String sensitiveFileAccessReason(List<String> tokens) {
        CommandPolicyShellAnalyzer.InlineRuntimeMatch match = CommandPolicy.extractInlineRuntimeScript(tokens);
        return CommandSensitiveArgumentGuard.reason(tokens, match == null ? -1 : match.getTokenIndex());
    }

    private static String deleteTargetValue(List<String> tokens, int index) {
        String token = tokens.get(index);
        String lower = token.toLowerCase(Locale.ROOT);
        String executable = CommandPolicy.leaf(tokens.getFirst());
        if (WINDOWS_DELETE_COMMANDS.contains(executable) && lower.matches("/(?:[fsqp]|a(?::[^/\\\\]+)?)")) {
            return null;
        }
        if (lower.startsWith("-path=") || lower.startsWith("-literalpath=")) {
            return token.substring(token.indexOf('=') + 1);
        }
        return token.startsWith("-") ? null : token;
    }

    private static String rootOrHomeProblem(String token) {
        String cleaned = stripQuotes(token);
        if (cleaned.isEmpty()) {
            return null;
        }
        if ("/".equals(cleaned) || "/*".equals(cleaned) || cleaned.startsWith("//") || cleaned.startsWith("\\\\")
                || WINDOWS_DRIVE_ROOT.matcher(cleaned).matches() || HOME_OR_SYSTEM_ENV.matcher(cleaned).matches()) {
            return "禁止删除根目录、家目录或工作区外的文件：" + token;
        }
        if (WORKSPACE_ROOT_TOKENS.contains(cleaned)) {
            return "禁止删除工作区根目录：" + token;
        }
        return null;
    }

    // 把字面删除路径或通配符前缀解析到真实目录，拦截根目录、用户家目录、工作区根目录以及工作区外路径
    private static String resolvedDeleteProblem(String token, Path workdir, PathValidator paths, Path home) {
        String cleaned = stripQuotes(token);
        if (!HostOs.isWindows() && cleaned.matches("(?i)^[a-z]:[/\\\\].*")) {
            return "禁止删除工作区外的文件：" + token;
        }
        // 通配符目标先拦截 ~ 和 .. 穿越，再取通配符前的字面目录前缀校验可写边界
        boolean glob = CommandPolicy.containsGlob(cleaned);
        if (glob && (cleaned.startsWith("~") || CommandPolicy.hasParentTraversalSegment(cleaned))) {
            return "禁止删除根目录、家目录或工作区外的文件：" + token;
        }
        try {
            String target = glob ? CommandPolicy.globLiteralDirectoryPrefix(cleaned) : cleaned;
            Path candidate = target.isEmpty() ? workdir : workdir.resolve(target);
            Path resolved = glob ? paths.resolveWritable(candidate.toString()) : paths.resolve(candidate.toString());
            if (resolved.getParent() == null || (home != null && resolved.equals(home))) {
                return "禁止删除根目录、家目录或工作区外的文件：" + token;
            }
            if (resolved.equals(paths.root())) {
                return "禁止删除工作区根目录：" + token;
            }
            return null;
        } catch (RuntimeException e) {
            return "禁止删除工作区外的文件：" + token;
        }
    }

    private static Path userHomePath() {
        String home = System.getProperty("user.home");
        if (home == null || home.isBlank()) {
            return null;
        }
        try {
            return Path.of(home).toAbsolutePath().normalize();
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
