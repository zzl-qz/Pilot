package com.pilot.core.tool.command;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;

/**
 * {@code AUTO} / 完全放行模式下不可绕过的高危命令硬红线判定。
 *
 * <p>分两档：
 * <ul>
 *   <li>{@link #blockedDelete} / {@link #blockedShellInline}：绝对禁止（删根目录/家目录/系统盘/工作区根与工作区外文件）；</li>
 *   <li>{@link #confirmReason} / {@link #confirmChainReason}：即使在 {@code AUTO} 档位或通用 {@code allow} 规则下也强制二次确认
 *       （强推或远端删除受保护分支、敏感凭证文件或密钥外发）。</li>
 * </ul>
 */
final class CommandRiskGuard {
    private static final Set<String> DELETE_COMMANDS =
        Set.of("rm", "rmdir", "del", "erase", "unlink", "rd", "remove-item", "ri");
    private static final Set<String> POSIX_SHELL_WRAPPERS = Set.of("sh", "bash", "zsh", "dash", "fish");
    private static final Set<String> SHELL_WRAPPERS =
        Set.of("sh", "bash", "zsh", "dash", "fish", "cmd", "powershell", "pwsh");
    private static final Set<String> PROTECTED_BRANCHES =
        Set.of("main", "master", "dev", "develop", "prod", "production", "release");
    private static final Set<String> GIT_VALUED_GLOBAL_FLAGS =
        Set.of("-c", "-C", "--git-dir", "--work-tree", "--namespace", "--super-prefix", "--config-env");
    private static final Set<String> NETWORK_TOOLS =
        Set.of("curl", "wget", "scp", "sftp", "rsync", "ssh", "nc", "ncat", "socat", "ftp", "http", "xh",
            "invoke-webrequest", "invoke-restmethod", "iwr", "irm", "gh", "aws", "gcloud", "az");
    private static final Set<String> SCRIPT_RUNTIMES =
        Set.of("python", "python3", "node", "ruby", "perl", "php", "powershell", "pwsh", "sh", "bash", "zsh");
    private static final Set<String> UPLOAD_FLAGS = Set.of("--post-file", "--post-data", "--upload-file", "-t", "-f",
        "--form", "--data", "--data-raw", "--data-binary", "--data-urlencode", "-d", "--json", "-infile", "-body");

    private static final Pattern WINDOWS_DRIVE_ROOT = Pattern.compile("^[a-zA-Z]:([/\\\\]\\*?)?$");
    private static final Pattern HOME_OR_SYSTEM_ENV = Pattern
        .compile("(?i)^(?:~(?:[/\\\\].*)?|\\$(?:\\{?home\\}?|env:(?:home|userprofile|systemdrive|systemroot|windir))"
            + "(?:[/\\\\].*)?|%(?:userprofile|homepath|homedrive|systemdrive|systemroot|windir)%(?:[/\\\\].*)?)$");
    private static final Pattern INLINE_DESTRUCTIVE_DELETE =
        Pattern.compile("(?i)\\b(?:rm|rmdir|del|erase|rd|remove-item|ri)\\b[^;&|\\n]*(?:\\s|/)(?:/[^\\s'\";&|]*|"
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
    private static final Pattern INLINE_SCRIPT_SHELL_DELETE =
        Pattern.compile("(?i)\\b(?:rm|rmdir|erase|remove-item)\\b[^;&|\\n]*(?:\\s|/)(?:/[^\\s'\";&|]*|"
            + "~(?:[/\\\\][^\\s'\";&|]*|\\s|$|[\"'])|\\$\\{?home\\}?|\\$env:(?:home|userprofile)|%(?:userprofile|systemdrive)%|"
            + "[a-z]:[/\\\\][^\\s'\";&|]*|\\.\\.(?:[/\\\\][^\\s'\";&|]*|\\s|$|[\"']))");
    private static final Pattern INLINE_SCRIPT_CMD_DEL_RD =
        Pattern.compile("(?i)\\b(?:del|rd)\\s+(?:/[a-z]+\\s+)*(?:/[^\\s'\";&|]*|~|%(?:userprofile|systemdrive)%|"
            + "[a-z]:[/\\\\][^\\s'\";&|]*|\\.\\.[/\\\\][^\\s'\";&|]*)");
    private static final Pattern INLINE_URL = Pattern.compile("(?i)https?://[^\\s'\"`)\\]>,;]+");
    private static final Pattern INLINE_NON_HTTP_REMOTE_TOOL =
        Pattern.compile("(?i)\\b(?:curl|wget|nc|ncat|socat|scp|rsync|ssh|sftp)\\b");
    private static final Pattern INLINE_SCRIPT_SENSITIVE_FILE = Pattern.compile(
        "(?i)['\"](?:[^'\"\\r\\n]*/)?(?:\\.env(?:\\.(?!example\\b|sample\\b|template\\b|dist\\b)[a-z0-9._-]+)?|"
            + "id_(?:rsa|ed25519|ecdsa|dsa)|credentials(?:\\.json)?|secrets\\.(?:json|ya?ml)|"
            + "\\.ssh/[^'\"]+|\\.aws/credentials|\\.kube/config|\\.netrc|\\.npmrc|\\.pypirc|\\.git-credentials|pilot\\.db)['\"]");
    private static final Pattern INLINE_SCRIPT_DESTRUCTIVE_FS =
        Pattern.compile("(?i)(?:shutil\\.rmtree|os\\.remove|os\\.unlink|pathlib\\.path\\([^)]*\\)\\.(?:unlink|rmdir)|"
            + "(?:fs|require\\s*\\(\\s*['\"](?:node:)?fs(?:/promises)?['\"]\\s*\\))\\.(?:rm|rmdir|unlink)(?:sync)?|"
            + "fileutils\\.rm_rf?|remove_tree|rmtree)\\s*\\(\\s*(?:r?['\"]"
            + "(?:/(?:etc|usr|var|bin|sbin|system|users|home|root)?/?|\\\\|~(?:[/\\\\][^'\"]*)?|[a-z]:[/\\\\]{1,2}|\\.\\.[/\\\\])"
            + "|os\\.path\\.expanduser|os\\.environ)");
    private static final Pattern INLINE_FORCE_PUSH =
        Pattern.compile("(?i)\\bgit\\b[^;&|\\n]*\\bpush\\b[^;&|\\n]*(?:--force(?:-with-lease|-if-includes)?|\\s-f\\b)");
    private static final Pattern INLINE_NETWORK_CALL =
        Pattern.compile("(?i)\\b(?:https?://|fetch\\(|urllib|requests\\.|http\\.request|curl|wget|nc|scp|rsync|"
            + "invoke-webrequest|invoke-restmethod|iwr|irm)\\b");
    private static final Pattern REMOTE_RSYNC_OR_SCP = Pattern
        .compile("^[A-Za-z0-9._-]+@[A-Za-z0-9._-]+:|" + "^(?!localhost:|127\\.0\\.0\\.1:)[A-Za-z0-9._-]{2,}:\\S+");

    private CommandRiskGuard() {
    }

    /** 拦截删根目录/家目录/系统盘/工作区根目录及工作区外路径（支持通配符与静态循环变量绑定）；允许时返回 null。 */
    static String blockedDelete(List<String> tokens, Path workdir, PathValidator paths) {
        return blockedDelete(tokens, workdir, paths, Map.of());
    }

    static String blockedDelete(List<String> tokens, Path workdir, PathValidator paths,
        Map<String, List<String>> staticVarBindings) {
        if (!DELETE_COMMANDS.contains(CommandPolicy.leaf(tokens.getFirst()))) {
            return null;
        }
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

    private static String validateDeleteTarget(String raw, Path workdir, PathValidator paths, Path home,
        Map<String, List<String>> staticVarBindings) {
        String rootProblem = rootOrHomeProblem(raw);
        if (rootProblem != null) {
            return rootProblem;
        }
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

    /** 拦截通过 sh -c / bash -c / cmd /c / powershell -Command 或 heredoc 绕过的提权与越界删除。 */
    static String blockedShellInline(List<String> tokens) {
        return blockedShellInline(tokens, null);
    }

    static String blockedShellInline(List<String> tokens, String stdinText) {
        if (!SHELL_WRAPPERS.contains(CommandPolicy.leaf(tokens.getFirst()))) {
            return null;
        }
        InlineShellExtract extracted = extractInlineShellScript(tokens);
        if (extracted.invalidEncoded()) {
            return "禁止执行无法解码的 PowerShell EncodedCommand";
        }
        String problem = checkShellScript(extracted.script());
        return problem != null ? problem : checkShellScript(stdinText);
    }

    private static String checkShellScript(String script) {
        if (script == null || script.isBlank()) {
            return null;
        }
        if (INLINE_PRIVILEGE_ESCALATION.matcher(script).find()) {
            return "禁止通过嵌套 shell 执行提权命令（sudo/su/doas/pkexec/runas）";
        }
        return INLINE_DESTRUCTIVE_DELETE.matcher(script).find() ? "禁止通过嵌套 shell 删除根目录、家目录或工作区外的文件" : null;
    }

    /** 拦截通过 python -c / node -e / ruby -e / perl -e / php -r 或 heredoc 绕过的提权、删盘或越界删除。 */
    static String blockedScriptInline(List<String> tokens) {
        return blockedScriptInline(tokens, null);
    }

    static String blockedScriptInline(List<String> tokens, String stdinText) {
        if (!Set.of("python", "python3", "node", "ruby", "perl", "php")
            .contains(CommandPolicy.leaf(tokens.getFirst()))) {
            return null;
        }
        String problem = checkRuntimeScript(inlineRuntimeScript(tokens));
        return problem != null ? problem : checkRuntimeScript(stdinText);
    }

    private static String checkRuntimeScript(String script) {
        if (script == null || script.isBlank()) {
            return null;
        }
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

    /** 单条命令段的不可绕过二次确认原因；无需强制确认时返回 null。 */
    static String confirmReason(List<String> tokens) {
        return confirmReason(tokens, null);
    }

    static String confirmReason(List<String> tokens, String stdinText) {
        String gitPushReason = protectedGitPushReason(tokens);
        if (gitPushReason != null) {
            return gitPushReason;
        }
        String exfilReason = credentialExfiltrationReason(tokens);
        if (exfilReason != null) {
            return exfilReason;
        }
        String sensitiveFileReason = sensitiveFileAccessReason(tokens);
        if (sensitiveFileReason != null) {
            return sensitiveFileReason;
        }
        String executable = CommandPolicy.leaf(tokens.getFirst());
        String script = inlineShellScript(tokens);
        if ((script != null && INLINE_FORCE_PUSH.matcher(script).find()) || (SHELL_WRAPPERS.contains(executable)
            && stdinText != null && INLINE_FORCE_PUSH.matcher(stdinText).find())) {
            return "高危命令需二次确认：嵌套 shell 试图执行强制推送";
        }
        String runtimeScript = inlineRuntimeScript(tokens);
        if ((runtimeScript != null && INLINE_FORCE_PUSH.matcher(runtimeScript).find())
            || (SCRIPT_RUNTIMES.contains(executable) && stdinText != null
                && INLINE_FORCE_PUSH.matcher(stdinText).find())) {
            return "高危命令需二次确认：内联脚本试图执行强制推送";
        }
        return null;
    }

    /** 管道或串联命令的跨段凭证外发检测（例如 cat .env | nc ... / env | curl ...）。 */
    static String confirmChainReason(List<List<String>> segmentTokens) {
        if (segmentTokens == null || segmentTokens.size() < 2) {
            return null;
        }
        boolean touchesSecret = false;
        boolean touchesHighConfidenceSecret = false;
        boolean sendsNetwork = false;
        boolean sendsNonLoopbackNetwork = false;
        for (List<String> tokens : segmentTokens) {
            if (tokens.isEmpty()) {
                continue;
            }
            if (readsOrExposesSecret(tokens)) {
                touchesSecret = true;
            }
            if (readsOrExposesHighConfidenceSecret(tokens)) {
                touchesHighConfidenceSecret = true;
            }
            if (canExfiltrateOverNetwork(tokens)) {
                sendsNetwork = true;
                if (!isStrictLoopbackCurl(tokens) && !isStrictLoopbackScript(tokens)) {
                    sendsNonLoopbackNetwork = true;
                }
            }
        }
        if (sendsNetwork && (sendsNonLoopbackNetwork ? touchesSecret : touchesHighConfidenceSecret)) {
            return "高危命令需二次确认：检测到管道或串联命令可能外发敏感凭证或密钥文件";
        }
        return null;
    }

    /** 检测单条 shell 命令直接读/写/删/复制敏感凭据或私钥文件（如 cat .env / rm .env / cp id_rsa）。 */
    private static String sensitiveFileAccessReason(List<String> tokens) {
        return CommandSensitiveArgumentGuard.reason(tokens, inlineRuntimeScriptIndex(tokens));
    }

    private static String deleteTargetValue(List<String> tokens, int index) {
        String token = tokens.get(index);
        String lower = token.toLowerCase(Locale.ROOT);
        String executable = CommandPolicy.leaf(tokens.getFirst());
        if (Set.of("del", "erase", "rd", "rmdir").contains(executable)
            && lower.matches("/(?:[fsqp]|a(?::[^/\\\\]+)?)")) {
            return null;
        }
        if (lower.startsWith("-path=") || lower.startsWith("-literalpath=")) {
            return token.substring(token.indexOf('=') + 1);
        }
        if (token.startsWith("-")) {
            return null;
        }
        return token;
    }

    private static String rootOrHomeProblem(String token) {
        String cleaned = stripQuotes(token);
        if (cleaned.isEmpty()) {
            return null;
        }
        if (cleaned.equals("/") || cleaned.equals("/*") || cleaned.startsWith("//") || cleaned.startsWith("\\\\")
            || WINDOWS_DRIVE_ROOT.matcher(cleaned).matches() || HOME_OR_SYSTEM_ENV.matcher(cleaned).matches()) {
            return "禁止删除根目录、家目录或工作区外的文件：" + token;
        }
        if (Set.of(".", "./", ".\\", "*", "./*", ".\\*", "**", "**/*", ".*", "?").contains(cleaned)) {
            return "禁止删除工作区根目录：" + token;
        }
        return null;
    }

    private static String resolvedDeleteProblem(String token, Path workdir, PathValidator paths, Path home) {
        String cleaned = stripQuotes(token);
        if (!HostOs.isWindows() && cleaned.matches("(?i)^[a-z]:[/\\\\].*")) {
            return "禁止删除工作区外的文件：" + token;
        }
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

    private static String protectedGitPushReason(List<String> tokens) {
        if (!"git".equals(CommandPolicy.leaf(tokens.getFirst()))) {
            return null;
        }
        int subIndex = gitSubcommandIndex(tokens);
        if (subIndex < 0 || !"push".equals(tokens.get(subIndex))) {
            return null;
        }
        List<String> args = tokens.subList(subIndex + 1, tokens.size());
        boolean force = hasForcePushFlag(args);
        boolean delete = hasDeletePushFlag(args);
        boolean mirror = args.stream().anyMatch("--mirror"::equals);
        boolean all = args.stream().anyMatch("--all"::equals);
        List<String> positionals = gitPushPositionals(args);
        boolean explicitRepo = args.stream().anyMatch(arg -> arg.equals("--repo") || arg.startsWith("--repo="));
        List<String> refspecs = explicitRepo ? positionals
            : positionals.size() <= 1 ? List.of() : positionals.subList(1, positionals.size());
        if (mirror || force && (all || refspecs.isEmpty())) {
            return "高危命令需二次确认：未指定非受保护目标分支的 git 强制推送可能覆盖受保护分支";
        }
        for (String refspec : refspecs) {
            if (isForcedOrDeletedProtectedRefspec(refspec, force, delete)) {
                return "高危命令需二次确认：禁止在自动模式下直接强推或删除受保护分支（" + refspec + "）";
            }
        }
        return null;
    }

    static int gitSubcommandIndex(List<String> tokens) {
        int i = 1;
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

    private static boolean hasForcePushFlag(List<String> args) {
        for (String arg : args) {
            if (arg.equals("-f") || arg.equals("--force") || arg.equals("--force-with-lease")
                || arg.startsWith("--force-with-lease=") || arg.equals("--force-if-includes")) {
                return true;
            }
            if (arg.startsWith("-") && !arg.startsWith("--") && arg.length() > 1 && arg.indexOf('f') > 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDeletePushFlag(List<String> args) {
        for (String arg : args) {
            if (arg.equals("-d") || arg.equals("--delete")) {
                return true;
            }
        }
        return false;
    }

    private static List<String> gitPushPositionals(List<String> args) {
        ArrayList<String> result = new ArrayList<>();
        boolean skipNext = false;
        for (String arg : args) {
            if (skipNext) {
                skipNext = false;
                continue;
            }
            if (arg.equals("--repo") || arg.equals("-o") || arg.equals("--push-option") || arg.equals("--receive-pack")
                || arg.equals("--exec")) {
                skipNext = true;
                continue;
            }
            if (arg.startsWith("-")) {
                continue;
            }
            result.add(arg);
        }
        return result;
    }

    private static boolean isForcedOrDeletedProtectedRefspec(String refspec, boolean forceFlag, boolean deleteFlag) {
        boolean forcedRef = forceFlag || refspec.startsWith("+");
        boolean deletedRef = deleteFlag || refspec.startsWith(":");
        if (!forcedRef && !deletedRef) {
            return false;
        }
        String target = refspec.startsWith("+") ? refspec.substring(1) : refspec;
        int colon = target.indexOf(':');
        String branch = colon >= 0 ? target.substring(colon + 1) : target;
        if (branch.startsWith("refs/heads/")) {
            branch = branch.substring("refs/heads/".length());
        }
        if (branch.isEmpty() || branch.equalsIgnoreCase("HEAD")) {
            return forcedRef;
        }
        return isProtectedBranch(branch);
    }

    private static boolean isProtectedBranch(String branch) {
        String lower = branch.toLowerCase(Locale.ROOT);
        return PROTECTED_BRANCHES.contains(lower) || lower.startsWith("release/") || lower.startsWith("hotfix/");
    }

    private static String credentialExfiltrationReason(List<String> tokens) {
        String executable = CommandPolicy.leaf(tokens.getFirst());
        boolean networkTool = NETWORK_TOOLS.contains(executable);
        boolean scriptWithNetwork = SCRIPT_RUNTIMES.contains(executable)
            && tokens.stream().anyMatch(t -> INLINE_NETWORK_CALL.matcher(t).find());
        if (!networkTool && !scriptWithNetwork) {
            return null;
        }
        // 严格验证为纯本机回环 curl 或纯本机回环脚本联调（目标 URL 全部为 127.0.0.1/localhost/[::1] 且无外网地址）时，
        // 放行本地登录表单 password / CSRF X-XSRF-TOKEN / local JWT 调试载荷，仅在引用敏感文件、密钥环境变量或三方云密钥前缀时触发确认。
        boolean strictLoopback = isStrictLoopbackCurl(tokens) || isStrictLoopbackScript(tokens);
        boolean matchedSecret = strictLoopback
            ? tokens.stream().anyMatch(CommandRiskGuard::referencesHighConfidenceSecretOrSensitiveFile)
            : tokens.stream().anyMatch(CommandRiskGuard::referencesSecretOrSensitiveFile);
        if (!matchedSecret && scriptWithNetwork) {
            matchedSecret = tokens.stream().skip(1).anyMatch(t -> INLINE_SCRIPT_SENSITIVE_FILE.matcher(t).find());
        }
        if (matchedSecret) {
            return "高危命令需二次确认：检测到网络命令可能外发敏感凭证或密钥文件";
        }
        if (isNonLoopbackUpload(executable, tokens)) {
            return "高危命令需二次确认：检测到向外部主机上传或传输本地数据";
        }
        return null;
    }

    private static boolean isStrictLoopbackCurl(List<String> tokens) {
        return tokens != null && !tokens.isEmpty() && "curl".equals(CommandPolicy.leaf(tokens.getFirst()))
            && CurlCommandPolicy.validate(tokens) == null;
    }

    private static boolean isStrictLoopbackScript(List<String> tokens) {
        if (tokens == null || tokens.isEmpty() || !SCRIPT_RUNTIMES.contains(CommandPolicy.leaf(tokens.getFirst()))) {
            return false;
        }
        boolean foundUrl = false;
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (INLINE_NON_HTTP_REMOTE_TOOL.matcher(tok).find()) {
                return false;
            }
            var matcher = INLINE_URL.matcher(tok);
            while (matcher.find()) {
                foundUrl = true;
                if (!isLoopbackToken(matcher.group())) {
                    return false;
                }
            }
        }
        return foundUrl;
    }

    private static boolean isNonLoopbackUpload(String executable, List<String> tokens) {
        if (Set.of("scp", "sftp", "ftp").contains(executable)) {
            return true;
        }
        if ("rsync".equals(executable)) {
            return tokens.stream().skip(1).anyMatch(t -> REMOTE_RSYNC_OR_SCP.matcher(t).find());
        }
        if (Set.of("nc", "ncat", "socat").contains(executable)) {
            return tokens.stream().skip(1)
                .anyMatch(t -> !t.startsWith("-") && !t.matches("\\d{1,5}") && !isLoopbackToken(t));
        }
        if (Set.of("wget", "invoke-webrequest", "invoke-restmethod", "iwr", "irm").contains(executable)) {
            boolean hasUploadFlag = tokens.stream().skip(1).anyMatch(CommandRiskGuard::isUploadFlag);
            boolean hasRemoteHost = tokens.stream().skip(1).anyMatch(t -> t.contains("://") && !isLoopbackToken(t));
            return hasUploadFlag && hasRemoteHost;
        }
        return false;
    }

    private static boolean isUploadFlag(String token) {
        String lower = token.toLowerCase(Locale.ROOT);
        int eq = lower.indexOf('=');
        String key = eq > 0 ? lower.substring(0, eq) : lower;
        return UPLOAD_FLAGS.contains(key);
    }

    private static boolean isLoopbackToken(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String cleaned = stripQuotes(token).toLowerCase(Locale.ROOT);
        if (isLoopbackHost(cleaned)) {
            return true;
        }
        try {
            URI uri = cleaned.contains("://") ? URI.create(cleaned) : URI.create("http://" + cleaned);
            String host = uri.getHost();
            return host != null && isLoopbackHost(host.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isLoopbackHost(String host) {
        return host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1") || host.equals("[::1]");
    }

    private static boolean readsOrExposesSecret(List<String> tokens) {
        String executable = CommandPolicy.leaf(tokens.getFirst());
        if (Set.of("env", "printenv", "set", "export").contains(executable)) {
            return true;
        }
        return tokens.stream().anyMatch(CommandRiskGuard::referencesSecretOrSensitiveFile);
    }

    private static boolean readsOrExposesHighConfidenceSecret(List<String> tokens) {
        String executable = CommandPolicy.leaf(tokens.getFirst());
        if (Set.of("env", "printenv", "set", "export").contains(executable)) {
            return true;
        }
        return tokens.stream().anyMatch(CommandRiskGuard::referencesHighConfidenceSecretOrSensitiveFile);
    }

    private static boolean canExfiltrateOverNetwork(List<String> tokens) {
        String executable = CommandPolicy.leaf(tokens.getFirst());
        if (NETWORK_TOOLS.contains(executable)) {
            return true;
        }
        return SCRIPT_RUNTIMES.contains(executable)
            && tokens.stream().anyMatch(t -> INLINE_NETWORK_CALL.matcher(t).find());
    }

    static boolean referencesSecretOrSensitiveFile(String token) {
        return CommandSensitiveArgumentGuard.referencesSecretOrSensitiveFile(token);
    }

    private static boolean referencesHighConfidenceSecretOrSensitiveFile(String token) {
        return CommandSensitiveArgumentGuard.referencesHighConfidenceSecretOrSensitiveFile(token);
    }

    private record InlineRuntimeMatch(int tokenIndex, String script) {
    }

    private record InlineShellExtract(String script, boolean invalidEncoded) {
        static final InlineShellExtract EMPTY = new InlineShellExtract(null, false);
    }

    private static String inlineRuntimeScript(List<String> tokens) {
        InlineRuntimeMatch match = extractInlineRuntimeScript(tokens);
        return match == null ? null : match.script();
    }

    private static int inlineRuntimeScriptIndex(List<String> tokens) {
        InlineRuntimeMatch match = extractInlineRuntimeScript(tokens);
        return match == null ? -1 : match.tokenIndex();
    }

    private static InlineRuntimeMatch extractInlineRuntimeScript(List<String> tokens) {
        if (tokens == null || tokens.size() < 2) {
            return null;
        }
        String executable = CommandPolicy.leaf(tokens.getFirst());
        Set<String> flags = switch (executable) {
            case "python", "python3" -> Set.of("-c");
            case "node" -> Set.of("-e", "--eval", "-p", "--print");
            case "ruby", "perl" -> Set.of("-e", "-E");
            case "php" -> Set.of("-r");
            default -> Set.of();
        };
        if (flags.isEmpty()) {
            return null;
        }
        for (int i = 1; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("--".equals(tok)) {
                break;
            }
            if (flags.contains(tok)) {
                return i + 1 < tokens.size() ? new InlineRuntimeMatch(i + 1, tokens.get(i + 1)) : null;
            }
            for (String flag : flags) {
                if (flag.startsWith("--")) {
                    String prefix = flag + "=";
                    if (tok.startsWith(prefix)) {
                        return new InlineRuntimeMatch(i, tok.substring(prefix.length()));
                    }
                } else if (tok.startsWith(flag) && tok.length() > flag.length()) {
                    String rest = tok.substring(flag.length());
                    if ("node".equals(executable) && rest.startsWith("=")) {
                        rest = rest.substring(1);
                    }
                    return new InlineRuntimeMatch(i, rest);
                }
            }
        }
        return null;
    }

    private static String inlineShellScript(List<String> tokens) {
        return extractInlineShellScript(tokens).script();
    }

    private static InlineShellExtract extractInlineShellScript(List<String> tokens) {
        if (tokens == null || tokens.size() < 2) {
            return InlineShellExtract.EMPTY;
        }
        String executable = CommandPolicy.leaf(tokens.getFirst());
        if (!SHELL_WRAPPERS.contains(executable)) {
            return InlineShellExtract.EMPTY;
        }
        if (POSIX_SHELL_WRAPPERS.contains(executable)) {
            int i = 1;
            boolean sawCommandFlag = false;
            while (i < tokens.size()) {
                String tok = tokens.get(i);
                String lower = tok.toLowerCase(Locale.ROOT);
                if ("--".equals(tok)) {
                    i++;
                    break;
                }
                if ("-o".equals(lower) || "+o".equals(lower)) {
                    i += 2;
                    continue;
                }
                if ("-c".equals(lower) || isPosixMergedCommandFlag(lower)) {
                    sawCommandFlag = true;
                    i++;
                    continue;
                }
                if (tok.startsWith("-") || tok.startsWith("+")) {
                    i++;
                    continue;
                }
                break;
            }
            if (sawCommandFlag && i < tokens.size()) {
                return new InlineShellExtract(tokens.get(i), false);
            }
            return InlineShellExtract.EMPTY;
        }
        if ("powershell".equals(executable) || "pwsh".equals(executable)) {
            for (int i = 1; i < tokens.size(); i++) {
                String flag = tokens.get(i).toLowerCase(Locale.ROOT);
                if (isPowerShellCommandFlag(flag)) {
                    return i + 1 < tokens.size() ? new InlineShellExtract(tokens.get(i + 1), false)
                        : InlineShellExtract.EMPTY;
                }
                if (isPowerShellEncodedCommandFlag(flag)) {
                    if (i + 1 >= tokens.size()) {
                        return new InlineShellExtract(null, true);
                    }
                    String decoded = decodePowerShellEncodedCommand(tokens.get(i + 1));
                    return decoded == null ? new InlineShellExtract(null, true)
                        : new InlineShellExtract(decoded, false);
                }
            }
            return InlineShellExtract.EMPTY;
        }
        for (int i = 1; i < tokens.size() - 1; i++) {
            String flag = tokens.get(i).toLowerCase(Locale.ROOT);
            if ("/c".equals(flag) || "/k".equals(flag)) {
                return new InlineShellExtract(tokens.get(i + 1), false);
            }
        }
        return InlineShellExtract.EMPTY;
    }

    private static boolean isPowerShellCommandFlag(String lower) {
        return lower.length() >= 2 && "-command".startsWith(lower);
    }

    private static boolean isPowerShellEncodedCommandFlag(String lower) {
        return "-ec".equals(lower) || (lower.length() >= 2 && "-encodedcommand".startsWith(lower));
    }

    static String decodePowerShellEncodedCommand(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return null;
        }
        String cleaned = stripQuotes(encoded).replaceAll("\\s+", "");
        if (cleaned.isEmpty() || cleaned.length() % 4 != 0) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(cleaned);
            if (raw.length == 0 || raw.length % 2 != 0) {
                return null;
            }
            String decoded = new String(raw, StandardCharsets.UTF_16LE);
            return decoded.indexOf('\0') >= 0 ? null : decoded;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isPosixMergedCommandFlag(String flag) {
        if (flag.length() < 3 || flag.charAt(0) != '-' || flag.charAt(1) == '-' || flag.indexOf('c', 1) < 0) {
            return false;
        }
        for (int i = 1; i < flag.length(); i++) {
            char ch = flag.charAt(i);
            if (ch < 'a' || ch > 'z') {
                return false;
            }
        }
        return true;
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

    static String stripQuotes(String value) {
        String s = value == null ? "" : value.strip();
        boolean quoted =
            s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")));
        return quoted ? s.substring(1, s.length() - 1).strip() : s;
    }
}
