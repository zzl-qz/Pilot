package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.tool.command.CommandToolSupport.LogTail;
import com.pilot.core.tool.command.CommandToolSupport.SandboxDenial;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * OS 沙箱拒绝分类与嵌套沙箱失败识别工具：
 * 区分真实沙箱拒绝（Docker socket、Keychain、构建缓存、宿主安装目录、网络、工作区外路径及嵌套 sandbox_apply）与普通业务失败
 */
@Slf4j
final class CommandToolSupportSandbox {

    private static final Pattern CONSOLE_TEST_FAILURE = Pattern.compile(
        "(?i)(?:surefire-reports|failsafe-reports|\\[ERROR\\]\\s+(?:Failures|Errors):|Failures:\\s*[1-9]|Errors:\\s*[1-9])");
    private static final Pattern SANDBOX_DENIAL_ERR =
        Pattern.compile("(?i)(?:operation not permitted|read-only file system|\\beacces\\b|\\beperm\\b|\\berofs\\b|"
            + "permission denied|access is denied|accessdeniedexception|拒绝访问|不允许的操作)");
    private static final Pattern CACHE_WRITE_ERR = Pattern.compile(
        "(?i)(?:could not create directory|failed to create directory|unable to create directory|cannot create directory|"
            + "could not lock|cannot write to|could not write file|could not transfer artifact)");
    private static final Pattern DOCKER_SOCKET_TARGET =
        Pattern.compile("(?i)(?:docker\\.sock|dockerdesktoplinuxengine|pipe/docker_engine)");
    private static final Pattern DOCKER_DAEMON_ERR = Pattern.compile(
        "(?i)(?:cannot connect to the docker daemon|got permission denied while trying to connect to the docker daemon|"
            + "failed to connect to the docker api|error during connect:.*docker|is the docker daemon running|"
            + "dial unix [^\\s]*docker\\.sock)");
    private static final Pattern DOCKER_CONNECT_ERR =
        Pattern.compile("(?i)(?:operation not permitted|permission denied|access is denied|cannot connect|failed to connect|"
            + "connect:|dial unix|no such file or directory|cannot find the file|\\beperm\\b|\\beacces\\b)");
    private static final Pattern KEYCHAIN_CONTEXT = Pattern
        .compile("(?i)(?:library/keychains|seckeychain|com\\.apple\\.securityserver|errsecauthfailed|\\bkeychain\\b)");
    private static final Pattern KEYCHAIN_DENIAL = Pattern
        .compile("(?i)(?:operation not permitted|permission denied|not allowed|authorization failed|denied|\\beperm\\b|"
            + "\\beacces\\b|errsecauthfailed)");
    private static final Pattern HOST_CACHE_CONTEXT =
        Pattern.compile("(?i)(?:[/\\\\]\\.m2(?:[/\\\\]|\\b)|\\.m2/repository|[/\\\\]\\.gradle(?:[/\\\\]|\\b)|"
            + "[/\\\\]\\.npm(?:rc)?(?:[/\\\\]|\\b)|[/\\\\]\\.pnpm(?:[/\\\\]|\\b)|[/\\\\]\\.yarn(?:[/\\\\]|\\b)|"
            + "[/\\\\]\\.cargo(?:[/\\\\]|\\b)|[/\\\\]\\.nuget(?:[/\\\\]|\\b)|library/caches|[/\\\\]\\.cache(?:[/\\\\]|\\b)|"
            + "\\.tsbuildinfo\\b|\\.eslintcache\\b|node_modules[/\\\\]\\.(?:tmp|vite|jest)(?:[/\\\\]|\\b))");
    private static final List<String> NODE_CACHE_MARKERS =
        List.of("pnpm", "npm", "yarn", ".npmrc", "node_modules", ".tsbuildinfo", ".eslintcache");
    private static final Pattern JS_EXPLICIT_TOOL = Pattern.compile(
        "(?i)(?:^|[\\s/\\\\\"'=:-])(?:tsc|vite|vitest|jest|eslint|biome|oxlint|next|nuxt|webpack|rollup)(?:$|[\\s/\\\\\"'=:-])");
    private static final Pattern JS_BUILD_OR_LINT_SCRIPT = Pattern.compile(
        "(?i)(?:^|[\\s/\\\\\"'=:-])(?:tsc|typecheck|type-check|lint|build|vite|vitest|jest|eslint|biome)(?:$|[\\s/\\\\\"'=:-])");
    private static final Pattern FRONTEND_CACHE_OUTPUT =
        Pattern.compile("(?i)(?:tsbuildinfo|node_modules[/\\\\]\\.(?:cache|tmp|vite|jest)|\\.eslintcache)");
    private static final Pattern HOST_INSTALL_CONTEXT = Pattern
        .compile("(?i)(?:/opt/homebrew|/usr/local|/usr/lib|/usr/bin|/library|\\\\appdata\\\\|program files|programdata|"
            + "site-packages|homebrew|cellar|caskroom|\\bbrew\\b|npm err!|\\bpnpm\\b|\\byarn\\b|\\bwinget\\b|"
            + "\\bchoco\\b|\\bscoop\\b|\\bpipx\\b|\\bdpkg\\b|\\bapt\\b|\\.cargo/bin|go/bin|--global|\\s-g\\b)");
    private static final Pattern EXPLICIT_NETWORK_DENIAL = Pattern.compile("(?i)deny\\(1\\)\\s+network-");
    private static final Pattern EXPLICIT_SANDBOX_EXEC_DENIAL =
        Pattern.compile("(?i)(?:sandbox-exec:\\s*execvp\\(\\)\\s+of\\s+.+?failed:\\s*operation not permitted|"
            + "deny\\(1\\)\\s+(?:file-|mach-lookup|network-)|\\bbwrap:.*(?:operation not permitted|permission denied|"
            + "read-only file system)|pilot-sandbox:.*(?:access is denied|denied|not permitted))");
    private static final Pattern ALWAYS_EXTERNAL_HOST_PATH =
        Pattern.compile("(?i)(?:[/\\\\]\\.(?:ssh|aws|gnupg|kube|docker|pilot)(?:[/\\\\]|\\b)|"
            + "(?:^|[\\s'\"(:=])(?:/etc/|/private/var/run/|/var/run/|/system/|/library/|[a-z]:\\\\windows\\\\|"
            + "[a-z]:\\\\programdata\\\\))");
    private static final Pattern ABS_HOST_PATH =
        Pattern.compile("(?:^|[\\s'\"(:=])(/(?:Users|home|opt|var|etc|Library|System|private/var)/[^\\s'\":;,)\\]]+|"
            + "[A-Za-z]:\\\\(?:Users|Windows|ProgramData|Program Files)[^\\s'\";,)\\]]+)");

    @Getter
    private static class HostCacheRule {

        private final List<String> markers; // 命中该工具生态的关键词列表
        private final String summary; // 沙箱拒绝原因摘要
        private final String primary; // 优先建议的离线或工作区替代方案
        private final String reason; // 申请出沙箱时的 escalation_reason 建议值

        private HostCacheRule(List<String> markers, String summary, String primary, String reason) {
            this.markers = markers;
            this.summary = summary;
            this.primary = primary;
            this.reason = reason;
        }
    }

    private static final List<HostCacheRule> HOST_CACHE_RULES = List.of(
        new HostCacheRule(List.of("pytest", "python", "pip", "uv ", "poetry"),
            "OS 沙箱阻止写入宿主机 Python 缓存目录（如 ~/.cache/pip、~/.cache/uv）",
            "优先直接使用工作区虚拟环境（.venv/bin/pytest、.venv/bin/python 或 Windows 的 .venv\\Scripts\\pytest.exe）",
            "写入宿主机 Python 缓存"),
        new HostCacheRule(List.of("cargo", "/.cargo", "\\.cargo"),
            "OS 沙箱阻止写入宿主机 Cargo 缓存（~/.cargo）",
            "可优先使用离线模式（cargo --offline）或将 CARGO_HOME 指到工作区内",
            "写入宿主机 Cargo 缓存"),
        new HostCacheRule(List.of("gradle", "/.gradle", "\\.gradle"),
            "OS 沙箱阻止写入宿主机 Gradle 缓存（~/.gradle）",
            "可优先使用离线模式（gradlew --offline）或指定工作区缓存目录（-g .gradle-cache）",
            "写入宿主机 Gradle 缓存"),
        new HostCacheRule(List.of("mvn", "/.m2", "\\.m2"),
            "OS 沙箱阻止写入宿主机 Maven 本地仓库缓存（~/.m2/repository）",
            "可优先使用离线模式（mvn -o）或将仓库指到工作区内（-Dmaven.repo.local=.m2）",
            "写入宿主机 Maven 本地缓存"));

    private CommandToolSupportSandbox() {
    }

    /**
     * 确定性识别 macOS Seatbelt / Linux bwrap / Chromium 子进程嵌套沙箱失败
     */
    static String nestedSandboxHint(String output, Integer exitCode) {
        if (output == null || output.isBlank()) {
            return "";
        }
        String lower = output.toLowerCase(Locale.ROOT);
        // execvp() 失败属于命令不存在或 setuid 二进制不可执行，并非嵌套沙箱失败
        boolean execvpFailure = lower.contains("execvp() of") && lower.contains("failed:");
        boolean macSeatbelt = !execvpFailure && (lower.contains("sandbox_apply: operation not permitted")
            || lower.contains("sandbox_init: operation not permitted")
            || (lower.contains("sandbox-exec") && (lower.contains("sandbox_apply") || lower.contains("sandbox_init"))));
        boolean linuxBwrap = lower.contains("bwrap:") && (lower.contains("no permissions to creating new namespace")
            || lower.contains("operation not permitted") || lower.contains("setting up uid map"));
        boolean chromiumSandbox = lower.contains("sandbox initialization failed: operation not permitted")
            || (lower.contains("failed to initialize sandbox") && lower.contains("operation not permitted"))
            || (lower.contains("failed to move to new namespace") && lower.contains("operation not permitted"));
        return macSeatbelt || linuxBwrap || chromiumSandbox ? CommandToolSupport.NESTED_SANDBOX_HINT : "";
    }

    /**
     * 仍在运行的命令若日志已命中嵌套沙箱失败，立即提前提示以便主动终止，避免死等超时
     */
    static String liveNestedSandboxHint(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId) {
        if (tasks == null || task == null || !CommandToolSupport.running(task)) {
            return "";
        }
        LogTail tail = CommandToolSupport.readLogTail(tasks, task, ownerSessionId, CommandToolSupport.SANDBOX_LOG_TAIL_CHARS);
        if (tail == null) {
            return "";
        }
        String hint = nestedSandboxHint(tail.getText(), null);
        return hint.isEmpty() ? "" : hint + "（命令仍在挂起中，可直接用 stop_command 终止，无需继续等待或重试同类命令。）";
    }

    /**
     * ownerSessionId 非空时按任务所属会话读取日志；对测试失败优先交叉核对新生成的 XML 测试报告
     */
    static String nestedSandboxHint(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId) {
        LogTail tail = CommandToolSupport.failedTaskTail(tasks, task, ownerSessionId, CommandToolSupport.SANDBOX_LOG_TAIL_CHARS);
        if (tail == null) {
            return "";
        }
        Boolean allReportsSandboxBlocked = inspectTestReportSandboxBlock(task, tail.getText());
        if (allReportsSandboxBlocked != null) {
            return allReportsSandboxBlocked ? CommandToolSupport.NESTED_SANDBOX_HINT : "";
        }
        return nestedSandboxHint(tail.getText(), task.exitCode());
    }

    // 只在失败输出命中控制台单测错误时，交叉检查本次新生成的 XML 报告是不是全部被嵌套沙箱拦住
    private static Boolean inspectTestReportSandboxBlock(CommandTaskManager.Task task, String tailText) {
        if (task.workdir() == null || task.workdir().isBlank() || !CONSOLE_TEST_FAILURE.matcher(tailText).find()) {
            return null;
        }
        return CommandToolSupportTestReports.inspectFailingTestReports(Path.of(task.workdir()), task.startedAt());
    }

    /**
     * 仅当本次运行新生成的全部失败测试 XML 报告均命中嵌套沙箱特征时才提示环境限制，绝不掩盖真实业务失败
     */
    static String nestedSandboxHintFromTestReports(Path workdir, Instant startedAt) {
        return CommandToolSupportTestReports.nestedSandboxHintFromTestReports(workdir, startedAt);
    }

    /** 将真实 OS 沙箱拒绝分类为结构化 SandboxDenial；提权失败、命令不存在等普通报错返回 null */
    static SandboxDenial classifySandboxDenial(String command, String output, Integer exitCode, Path workspace) {
        if (output == null || output.isBlank() || exitCode == null || exitCode == 0) {
            return null;
        }
        // 先排除 sudo 提权报错和命令找不到，避免把普通错误误诊成沙箱拦截
        String lower = output.toLowerCase(Locale.ROOT);
        if (isPrivilegeEscalationFailure(lower) || isMissingExecutableFailure(lower)) {
            return null;
        }

        // 优先识别最具体的几类硬特征：嵌套沙箱、Docker socket、macOS 钥匙串
        if (!nestedSandboxHint(output, exitCode).isEmpty()) {
            return new SandboxDenial("sandbox-apply", "当前进程已在 OS 沙箱内，系统禁止嵌套创建子沙箱（sandbox_apply / bwrap namespace）",
                "不要反复重试嵌套沙箱命令；改跑与改动直接相关的定向单测或本地非嵌套流程。", false);
        }
        if (isDockerSocketDenial(output)) {
            return new SandboxDenial("docker-socket", "OS 沙箱拦截或当前环境无法连接 Docker 守护进程套接字（docker.sock）",
                "不要反复重试 docker 命令；立即回退到本地源码构建并通过 manage_service 按依赖顺序启动服务。"
                    + "如用户明确要求运行 Docker 容器，仅可尝试一次 run_command(unsandboxed=true, escalation_reason=\"访问宿主机 Docker socket\")（需用户审批）。",
                true);
        }
        if (KEYCHAIN_CONTEXT.matcher(output).find() && KEYCHAIN_DENIAL.matcher(output).find()) {
            return new SandboxDenial("keychain", "OS 沙箱阻止访问宿主机钥匙串/系统凭据库（Library/Keychains）",
                "不要在沙箱内反复重试；请改用本地环境变量或免钥匙串配置，确需宿主机钥匙串认证时再仅重试一次 "
                    + "run_command(unsandboxed=true, escalation_reason=\"访问宿主机 Keychain 凭据\")（需用户审批）。",
                true);
        }

        // 再结合权限拒绝报错区分：宿主机缓存目录、全局安装目录、外网拦截、以及通用越界路径拦截
        boolean hasDenialErr = SANDBOX_DENIAL_ERR.matcher(output).find();
        if (HOST_CACHE_CONTEXT.matcher(output).find() && (hasDenialErr || CACHE_WRITE_ERR.matcher(output).find())) {
            return hostCacheDenial(command, lower);
        }
        if (hasDenialErr && HOST_INSTALL_CONTEXT.matcher(maskWorkspacePaths(output, workspace)).find()) {
            return new SandboxDenial("host-install", "OS 沙箱阻止写入宿主机系统目录或全局工具路径", "不要在沙箱内重复安装；如为用户需要的系统工具或全局包，请仅重试一次 "
                + "run_command(unsandboxed=true, escalation_reason=\"安装宿主机全局工具或依赖\")（需用户审批），否则改用工作区本地依赖。", true);
        }
        if (EXPLICIT_NETWORK_DENIAL.matcher(output).find()) {
            return new SandboxDenial("network", "OS 沙箱拦截了网络访问", "不要在沙箱内反复重试同一网络访问；请改用离线模式或本地依赖，确需联网时再仅重试一次 "
                + "run_command(unsandboxed=true, escalation_reason=\"访问受限网络资源\")（需用户审批）。", true);
        }
        if (EXPLICIT_SANDBOX_EXEC_DENIAL.matcher(output).find()
            || (hasDenialErr && hasExternalHostPath(output, workspace))) {
            return new SandboxDenial("seatbelt-path", "OS 沙箱拦截了对工作区外宿主路径或受限系统能力的访问",
                "不要在沙箱内反复重试同一访问；优先改用工作区内路径或本地替代方案，确需访问宿主机路径时再仅重试一次 "
                    + "run_command(unsandboxed=true, escalation_reason=\"访问工作区外宿主路径\")（需用户审批）。",
                true);
        }
        return null;
    }

    // 针对非嵌套沙箱拦截生成可读提示块，引导模型改离线/本地目录或申请单次出沙箱审批
    static String sandboxEscalationHint(String command, String output, Integer exitCode, Path workspace) {
        if (output == null || output.isBlank() || exitCode == null || exitCode == 0
            || !nestedSandboxHint(output, exitCode).isEmpty()) {
            return "";
        }
        SandboxDenial denial = classifySandboxDenial(command, output, exitCode, workspace);
        return denial == null ? "" : denial.formatBlock();
    }

    static String sandboxEscalationHint(CommandTaskManager tasks, CommandTaskManager.Task task, Path workspace) {
        LogTail tail = CommandToolSupport.failedTaskTail(tasks, task, null, CommandToolSupport.SANDBOX_LOG_TAIL_CHARS);
        return tail == null ? "" : sandboxEscalationHint(task.command(), tail.getText(), task.exitCode(), workspace);
    }

    /**
     * 即使已脱离沙箱，宿主机 Docker 仍不可用时也直接引导回退到本地源码构建，防止循环重试 docker
     */
    static String unsandboxedDockerUnavailableHint(String output, Integer exitCode) {
        if (output == null || output.isBlank() || exitCode == null || exitCode == 0 || !isDockerSocketDenial(output)) {
            return "";
        }
        return new SandboxDenial("docker-socket", "宿主机 Docker 守护进程未运行或 docker.sock 不可达",
            "不要再重试 docker 命令；请立即回退到本地源码构建并用 manage_service 按依赖顺序启动服务。", false).formatBlock();
    }

    static String unsandboxedDockerUnavailableHint(CommandTaskManager tasks, CommandTaskManager.Task task) {
        LogTail tail = CommandToolSupport.failedTaskTail(tasks, task, null, CommandToolSupport.SANDBOX_LOG_TAIL_CHARS);
        return tail == null ? "" : unsandboxedDockerUnavailableHint(tail.getText(), task.exitCode());
    }

    // 根据命令和日志关键字细化是 Node/Python/Cargo/Gradle/Maven 哪类宿主机缓存被拦，给出对应的离线绕行建议
    private static SandboxDenial hostCacheDenial(String command, String lowerOutput) {
        String cmd = command == null ? "" : command.toLowerCase(Locale.ROOT);
        String ctx = cmd + "\n" + lowerOutput;

        // Node/前端生态单独识别：区分前端编译缓存（tsc/vite/eslint）与通用 npm/pnpm 缓存
        if (NODE_CACHE_MARKERS.stream().anyMatch(ctx::contains) || JS_EXPLICIT_TOOL.matcher(cmd).find()) {
            boolean frontendCache =
                FRONTEND_CACHE_OUTPUT.matcher(lowerOutput).find() || JS_BUILD_OR_LINT_SCRIPT.matcher(cmd).find();
            return hostCache("OS 沙箱阻止访问或写入宿主机 Node/包管理器缓存或用户配置（如 ~/.npmrc、~/.npm、pnpm store）",
                "优先改用 pnpm --config.verify-deps-before-run=false、npm run <script> 或直接调用 ./node_modules/.bin/<tool>",
                "访问宿主机 Node 本地缓存",
                frontendCache ? CommandToolSupport.FRONTEND_CACHE_REROUTE_HINT : CommandToolSupport.GENERIC_REROUTE_HINT);
        }

        // 依次匹配 Python / Cargo / Gradle / Maven 缓存规则，都没命中走通用缓存拦截文案
        for (HostCacheRule rule : HOST_CACHE_RULES) {
            if (rule.getMarkers().stream().anyMatch(ctx::contains)) {
                return hostCache(rule.getSummary(), rule.getPrimary(), rule.getReason(),
                    CommandToolSupport.GENERIC_REROUTE_HINT);
            }
        }
        return hostCache("OS 沙箱阻止写入宿主机本地构建缓存（可能处于只读沙箱或缓存指向工作区外）", "可优先使用离线模式或将缓存目录指到工作区内",
            "写入宿主机本地构建缓存", CommandToolSupport.GENERIC_REROUTE_HINT);
    }

    private static SandboxDenial hostCache(String summary, String primary, String escalationReason, String rerouteHint) {
        return new SandboxDenial("host-cache", summary, "不要原样重试；" + primary
            + "，或仅重试一次 run_command(unsandboxed=true, escalation_reason=\"" + escalationReason + "\")（需用户审批）。", true,
            rerouteHint);
    }

    private static boolean isPrivilegeEscalationFailure(String lower) {
        return lower.contains("/sudo:") || lower.contains(": sudo:") || lower.startsWith("sudo:")
            || lower.contains("\nsudo:") || lower.contains("/doas:") || lower.contains("/pkexec:")
            || lower.contains("/su:");
    }

    private static boolean isMissingExecutableFailure(String lower) {
        boolean execvpMissing = lower.contains("execvp() of") && lower.contains("no such file or directory");
        return execvpMissing || lower.contains("command not found")
            || lower.contains("is not recognized as an internal or external command");
    }

    private static boolean isDockerSocketDenial(String output) {
        return DOCKER_DAEMON_ERR.matcher(output).find()
            || (DOCKER_SOCKET_TARGET.matcher(output).find() && DOCKER_CONNECT_ERR.matcher(output).find());
    }

    // 检查报错里是否出现了工作区之外的绝对路径（如 /etc、~/.ssh 或其他宿主机目录）
    private static boolean hasExternalHostPath(String output, Path workspace) {
        if (ALWAYS_EXTERNAL_HOST_PATH.matcher(output).find()) {
            return true;
        }
        List<String> wsPrefixes = workspacePrefixes(workspace);
        Matcher matcher = ABS_HOST_PATH.matcher(output);
        while (matcher.find()) {
            String candidateNorm = matcher.group(1).replace('\\', '/');
            if (!isInsideAnyPrefix(candidateNorm, wsPrefixes)) {
                return true;
            }
        }
        return false;
    }

    // 收集工作区的规范路径和软链真实路径，作为判断「是否属于工作区内」的白名单前缀
    private static List<String> workspacePrefixes(Path workspace) {
        if (workspace == null) {
            return List.of();
        }
        List<String> prefixes = new ArrayList<>(2);
        Path normalized = workspace.toAbsolutePath().normalize();
        prefixes.add(stripTrailingSlash(normalized.toString().replace('\\', '/')));
        appendRealWorkspacePrefix(prefixes, normalized);
        return prefixes;
    }

    private static void appendRealWorkspacePrefix(List<String> prefixes, Path normalized) {
        if (!Files.exists(normalized)) return;
        try {
            String real = stripTrailingSlash(normalized.toRealPath().toString().replace('\\', '/'));
            if (!prefixes.contains(real)) prefixes.add(real);
        } catch (IOException e) {
            log.debug("规范化工作区路径失败 ({}): {}", normalized, e.getMessage());
        }
    }

    private static String stripTrailingSlash(String text) {
        return text.endsWith("/") && text.length() > 1 ? text.substring(0, text.length() - 1) : text;
    }

    private static boolean isInsideAnyPrefix(String path, List<String> prefixes) {
        return prefixes.stream().anyMatch(prefix -> path.equals(prefix) || path.startsWith(prefix + "/"));
    }

    /**
     * 遮蔽输出中属于当前工作区内的路径前缀，避免 Windows 临时目录（AppData\Local\Temp）误命中宿主全局安装路径规则
     */
    private static String maskWorkspacePaths(String output, Path workspace) {
        if (workspace == null) {
            return output;
        }
        // 同时把正斜杠和反斜杠形态的工作区前缀都替换成 <workspace>，Windows 盘符路径忽略大小写
        String masked = output;
        for (String prefix : workspacePrefixes(workspace)) {
            boolean windowsDrive = prefix.length() >= 2 && prefix.charAt(1) == ':';
            masked = replacePathPrefix(masked, prefix, windowsDrive);
            String winPrefix = prefix.replace('/', '\\');
            if (!winPrefix.equals(prefix)) {
                masked = replacePathPrefix(masked, winPrefix, windowsDrive);
            }
        }
        return masked;
    }

    // 按路径边界把文本里出现的前缀替换成 <workspace>（延迟分配 StringBuilder，未命中时零拷贝返回原串）
    private static String replacePathPrefix(String text, String prefix, boolean ignoreCase) {
        if (prefix.isEmpty() || text.length() < prefix.length()) {
            return text;
        }
        StringBuilder out = null;
        int i = 0;
        int len = prefix.length();

        // 线性扫描匹配前缀并校验结尾必须是路径分隔符/引号/空白，防止把 /tmp/foo 误伤成 /tmp/foobar
        while (i <= text.length() - len) {
            int end = i + len;
            boolean matched = (end == text.length() || isPathPrefixBoundary(text.charAt(end)))
                && text.regionMatches(ignoreCase, i, prefix, 0, len);
            if (!matched && out != null) out.append(text.charAt(i));
            if (!matched) {
                i++;
                continue;
            }
            if (out == null) {
                out = new StringBuilder(text.length());
                out.append(text, 0, i);
            }
            out.append("<workspace>");
            i = end;
        }
        if (out == null) {
            return text;
        }
        out.append(text, i, text.length());
        return out.toString();
    }

    private static boolean isPathPrefixBoundary(char ch) {
        return ch == '/' || ch == '\\' || ch == ':' || ch == '\'' || ch == '"' || Character.isWhitespace(ch);
    }
}
