package com.pilot.core.tool.command;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.WireEnum;
import com.pilot.core.verify.VerifyCoordinator;

/** 进程状态来自任务记录。测试输出只能否决有冲突的通过记录，不能把失败进程改判成功。 */
final class CommandToolSupport {
    private static final Logger LOG = LoggerFactory.getLogger(CommandToolSupport.class);
    static final Pattern SECRET_KEY = Pattern.compile("(?i)(key|token|secret|password|credential|passwd)");
    private static final Pattern TASK_ID = Pattern.compile("(?m)^任务ID: ([A-Za-z0-9_-]+)$");
    private static final Pattern STATUS = Pattern.compile("(?m)^状态: ([A-Z_]+)$");
    /** 命令摘要保留上限；超长时保留首尾 token，防止把末尾 test/verify 等验证目标截掉导致收尾门误判。 */
    private static final int CHECK_COMMAND_MAX_CHARS = 240;
    private static final int CHECK_COMMAND_HEAD_CHARS = 150;
    private static final int CHECK_COMMAND_TAIL_CHARS = 70;
    private static final int SANDBOX_LOG_TAIL_CHARS = 8_000;
    private static final int FAILURE_LOG_TAIL_CHARS = 4_000;
    private static final int MAX_REPORT_FILES = 24;
    private static final int MAX_REPORT_READ_BYTES = 256 * 1024;
    private static final long REPORT_MTIME_SKEW_MILLIS = 2_000L;
    private static final Pattern TEST_REPORT_FAIL_ATTR = Pattern.compile("(?:failures|errors)=\"[1-9][0-9]*\"");
    private static final Pattern CONSOLE_TEST_FAILURE = Pattern.compile(
        "(?i)(?:surefire-reports|failsafe-reports|\\[ERROR\\]\\s+(?:Failures|Errors):|Failures:\\s*[1-9]|Errors:\\s*[1-9])");
    static final String NESTED_SANDBOX_HINT = ToolResults.NESTED_SANDBOX_HINT_PREFIX
        + " [SANDBOX_DENIED] resource=sandbox-apply" + "（当前命令已在系统沙箱内运行，macOS Seatbelt / Linux bwrap 禁止在沙箱内再次创建子沙箱），"
        + "这属于外层沙箱环境限制而非业务代码缺陷。请优先运行与本次改动直接相关的定向单测并明确区分环境限制，不要反复排查无关的沙箱隔离测试。";
    static final String SANDBOX_DENIED_TAG = "[SANDBOX_DENIED]";
    private static final Pattern SANDBOX_DENIAL_ERR =
        Pattern.compile("(?i)(?:operation not permitted|read-only file system|\\beacces\\b|\\beperm\\b|\\berofs\\b|"
            + "permission denied|access is denied|accessdeniedexception|拒绝访问|不允许的操作)");
    private static final Pattern CACHE_WRITE_ERR =
        Pattern.compile("(?i)(?:could not create directory|failed to create directory|unable to create directory|"
            + "cannot create directory|could not lock|cannot write to|could not transfer artifact)");
    private static final Pattern DOCKER_SOCKET_TARGET =
        Pattern.compile("(?i)(?:docker\\.sock|dockerdesktoplinuxengine|pipe/docker_engine)");
    private static final Pattern DOCKER_DAEMON_ERR = Pattern.compile(
        "(?i)(?:cannot connect to the docker daemon|got permission denied while trying to connect to the docker daemon|"
            + "failed to connect to the docker api|error during connect:.*docker|is the docker daemon running|"
            + "dial unix [^\\s]*docker\\.sock)");
    private static final Pattern DOCKER_CONNECT_ERR = Pattern
        .compile("(?i)(?:operation not permitted|permission denied|access is denied|cannot connect|failed to connect|"
            + "connect:|dial unix|no such file or directory|cannot find the file|\\beperm\\b|\\beacces\\b)");
    private static final Pattern KEYCHAIN_CONTEXT = Pattern
        .compile("(?i)(?:library/keychains|seckeychain|com\\.apple\\.securityserver|errsecauthfailed|\\bkeychain\\b)");
    private static final Pattern KEYCHAIN_DENIAL = Pattern
        .compile("(?i)(?:operation not permitted|permission denied|not allowed|authorization failed|denied|\\beperm\\b|"
            + "\\beacces\\b|errsecauthfailed)");
    private static final Pattern HOST_CACHE_CONTEXT =
        Pattern.compile("(?i)(?:[/\\\\]\\.m2(?:[/\\\\]|\\b)|\\.m2/repository|[/\\\\]\\.gradle(?:[/\\\\]|\\b)|"
            + "[/\\\\]\\.npm(?:rc)?(?:[/\\\\]|\\b)|[/\\\\]\\.pnpm(?:[/\\\\]|\\b)|[/\\\\]\\.yarn(?:[/\\\\]|\\b)|"
            + "[/\\\\]\\.cargo(?:[/\\\\]|\\b)|[/\\\\]\\.nuget(?:[/\\\\]|\\b)|library/caches|[/\\\\]\\.cache[/\\\\])");
    private static final Pattern HOST_INSTALL_CONTEXT = Pattern
        .compile("(?i)(?:/opt/homebrew|/usr/local|/usr/lib|/usr/bin|/library|\\\\appdata\\\\|program files|programdata|"
            + "site-packages|homebrew|cellar|caskroom|\\bbrew\\b|npm err!|\\bpnpm\\b|\\byarn\\b|\\bwinget\\b|"
            + "\\bchoco\\b|\\bscoop\\b|\\bpipx\\b|\\bdpkg\\b|\\bapt\\b|\\.cargo/bin|go/bin|--global|\\s-g\\b)");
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

    record SandboxDenial(String resource, String summary, String nextStep, boolean allowUnsandboxedRetry) {
        String formatBlock() {
            return SANDBOX_DENIED_TAG + " resource=" + resource + "\n原因: " + summary + "\n建议: " + nextStep;
        }
    }

    private CommandToolSupport() {
    }

    static boolean running(CommandTaskManager.Task task) {
        return task != null && CommandTaskStatus.active(task.status());
    }

    static String render(CommandTaskManager.Task task) {
        return render(task, true);
    }

    static String render(CommandTaskManager.Task task, boolean reportFailure) {
        if (task == null) { return "ERROR: 当前会话没有该命令任务"; }
        StringBuilder result = new StringBuilder();
        if (reportFailure && !running(task) && !CommandTaskStatus.COMPLETED.is(task.status())) {
            result.append("ERROR: 命令未成功完成（").append(task.status()).append("）\n");
        }
        result.append("任务ID: ").append(task.taskId()).append('\n').append("状态: ").append(task.status()).append('\n')
            .append("命令: ").append(task.command()).append('\n').append("工作目录: ").append(task.workdir()).append('\n')
            .append("后台运行: ").append(task.background()).append('\n').append("超时秒数: ").append(task.timeoutSeconds())
            .append('\n');
        if (task.pid() != null) { result.append("PID: ").append(task.pid()).append('\n'); }
        if (!running(task) && task.exitCode() != null) { result.append("退出码: ").append(task.exitCode()).append('\n'); }
        if (task.reason() != null && !task.reason().isBlank()) { result.append("原因: ").append(task.reason()).append('\n'); }
        return result.append("日志: command_logs(taskId=\"").append(task.taskId()).append("\", offset=0)").toString();
    }

    /** 前台成功结束（exit 0）命令的紧凑头部：保留验证解析所需的任务ID/状态/退出码，省去重复元数据样板。 */
    static String renderCompletedForeground(CommandTaskManager.Task task, boolean outputCompleteInline) {
        if (task == null) { return "ERROR: 当前会话没有该命令任务"; }
        String base = "任务ID: " + task.taskId() + "\n状态: " + task.status() + "\n退出码: " + task.exitCode();
        return outputCompleteInline ? base : base + "\n日志: command_logs(taskId=\"" + task.taskId() + "\", offset=0)";
    }

    static String checkSummary(CommandTaskManager manager, String sessionId, String result, Path root) {
        if (result == null) {
            return null;
        }
        Matcher id = TASK_ID.matcher(result);
        Matcher status = STATUS.matcher(result);
        if (!id.find() || !status.find()) {
            return null;
        }
        // 查询与渲染之间即使进程刚好结束，返回的 RUNNING 也不算验证已完成。
        if (CommandTaskStatus.active(status.group(1))) {
            return null;
        }
        CommandTaskManager.Task task = manager.get(sessionId, id.group(1));
        if (task == null || running(task) || task.exitCode() == null || !task.status().equals(status.group(1))) {
            return null;
        }
        String command =
            VerificationCheck.scopedCommand(root, Path.of(task.workdir()), summarizeCommand(task.command()));
        if (ToolResults.isChangeTrackingIncomplete(result)) {
            return command + " → CHANGE_TRACKING_INCOMPLETE";
        }
        if (WireEnum.in(task.status(), CommandTaskStatus.COMPLETED, CommandTaskStatus.FAILED)) {
            if (task.exitCode() == 0
                && VerificationCheck.classifyCommand(task.command()) == VerificationCheck.Kind.TEST) {
                LogTail tail = readLogTail(manager, task, null, SANDBOX_LOG_TAIL_CHARS);
                return VerifyCoordinator.testCheck(command, 0, tail == null ? result : tail.text(),
                    manager.testReport(sessionId, task.taskId()), Path.of(task.workdir()), task.command());
            }
            return command + " → exit " + task.exitCode();
        }
        // 超时或取消不是成功验证，即使恰好捕获到退出码 0，也不能满足收尾门。
        return command + " → " + task.status() + "（进程退出码 " + task.exitCode() + "）";
    }

    /** 保留完整可执行名与尾部目标（如 `mvnw -pl ... -Dtest=... test`），避免 90 字符硬截断裁掉末尾验证目标。 */
    static String summarizeCommand(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String single = raw.replaceAll("\\s+", " ").strip();
        if (single.length() <= CHECK_COMMAND_MAX_CHARS) {
            return single;
        }
        String head = single.substring(0, CHECK_COMMAND_HEAD_CHARS).stripTrailing();
        int tailStart = Math.max(CHECK_COMMAND_HEAD_CHARS, single.length() - CHECK_COMMAND_TAIL_CHARS);
        int boundary = single.indexOf(' ', tailStart);
        String tail = (boundary > 0 && boundary + 1 < single.length() ? single.substring(boundary + 1)
            : single.substring(tailStart)).stripLeading();
        String view = head + " … [" + Sha256.hex(VerificationCheck.commandKey(single)).substring(0, 16) + "] " + tail;
        // 截断可能吞掉跳过参数或操作符。宁可放弃复用，也不能把未运行的测试变成通过证据。
        if (VerificationCheck.classifyCommand(raw) != VerificationCheck.classifyCommand(view)) {
            return "命令摘要 [" + Sha256.hex(single).substring(0, 16) + "]";
        }
        return view;
    }

    /** 确定性识别 macOS Seatbelt / Linux bwrap / Chromium 子进程嵌套沙箱失败，避免模型误将外层沙箱限制当成业务代码缺陷反复排错。 */
    static String nestedSandboxHint(String output, Integer exitCode) {
        if (output == null || output.isBlank()) {
            return "";
        }
        String lower = output.toLowerCase(Locale.ROOT);
        // sandbox-exec: execvp() of '<cmd>' failed: ... 属于命令不存在或 setuid 二进制（如 /bin/ps）无法 exec，并非嵌套沙箱失败。
        boolean execvpFailure = lower.contains("execvp() of") && lower.contains("failed:");
        boolean macSeatbelt = !execvpFailure && (lower.contains("sandbox_apply: operation not permitted")
            || lower.contains("sandbox_init: operation not permitted")
            || (lower.contains("sandbox-exec") && (lower.contains("sandbox_apply") || lower.contains("sandbox_init"))));
        boolean linuxBwrap = lower.contains("bwrap:") && (lower.contains("no permissions to creating new namespace")
            || lower.contains("operation not permitted") || lower.contains("setting up uid map"));
        boolean chromiumSandbox = lower.contains("sandbox initialization failed: operation not permitted")
            || (lower.contains("failed to initialize sandbox") && lower.contains("operation not permitted"))
            || (lower.contains("failed to move to new namespace") && lower.contains("operation not permitted"));
        return macSeatbelt || linuxBwrap || chromiumSandbox ? NESTED_SANDBOX_HINT : "";
    }

    static String nestedSandboxHint(CommandTaskManager tasks, CommandTaskManager.Task task) {
        return nestedSandboxHint(tasks, task, null);
    }

    /** 区分真实 OS 沙箱拒绝（Docker socket、Keychain、构建缓存、系统安装目录、工作区外路径或嵌套 sandbox_apply）与普通命令失败。 */
    static SandboxDenial classifySandboxDenial(String output, Integer exitCode) {
        return classifySandboxDenial(null, output, exitCode, null);
    }

    static SandboxDenial classifySandboxDenial(String output, Integer exitCode, Path workspace) {
        return classifySandboxDenial(null, output, exitCode, workspace);
    }

    static SandboxDenial classifySandboxDenial(String command, String output, Integer exitCode, Path workspace) {
        if (output == null || output.isBlank() || exitCode == null || exitCode == 0) {
            return null;
        }
        String lower = output.toLowerCase(Locale.ROOT);
        if (isPrivilegeEscalationFailure(lower) || isMissingExecutableFailure(lower)) {
            return null;
        }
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
        boolean hasDenialErr = SANDBOX_DENIAL_ERR.matcher(output).find();
        if (HOST_CACHE_CONTEXT.matcher(output).find() && (hasDenialErr || CACHE_WRITE_ERR.matcher(output).find())) {
            return hostCacheDenial(command, lower);
        }
        if (hasDenialErr && HOST_INSTALL_CONTEXT.matcher(output).find()) {
            return new SandboxDenial("host-install", "OS 沙箱阻止写入宿主机系统目录或全局工具路径", "不要在沙箱内重复安装；如为用户需要的系统工具或全局包，请仅重试一次 "
                + "run_command(unsandboxed=true, escalation_reason=\"安装宿主机全局工具或依赖\")（需用户审批），否则改用工作区本地依赖。", true);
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

    private static SandboxDenial hostCacheDenial(String command, String lowerOutput) {
        String ctx = (command == null ? "" : command.toLowerCase(Locale.ROOT)) + "\n" + lowerOutput;
        if (containsAnyToken(ctx, List.of("pnpm", "npm", "yarn", ".npmrc", "node_modules"))) {
            return new SandboxDenial("host-cache", "OS 沙箱阻止访问或写入宿主机 Node/包管理器缓存或用户配置（如 ~/.npmrc、~/.npm、pnpm store）",
                "不要原样重试；优先改用 pnpm --config.verify-deps-before-run=false、npm run <script> 或直接调用 ./node_modules/.bin/<tool>，"
                    + "或仅重试一次 run_command(unsandboxed=true, escalation_reason=\"访问宿主机 Node 本地缓存\")（需用户审批）。",
                true);
        }
        if (containsAnyToken(ctx, List.of("pytest", "python", "pip", "uv ", "poetry"))) {
            return new SandboxDenial("host-cache", "OS 沙箱阻止写入宿主机 Python 缓存目录（如 ~/.cache/pip、~/.cache/uv）",
                "不要原样重试；优先直接使用工作区虚拟环境（.venv/bin/pytest、.venv/bin/python 或 Windows 的 .venv\\Scripts\\pytest.exe），"
                    + "或仅重试一次 run_command(unsandboxed=true, escalation_reason=\"写入宿主机 Python 缓存\")（需用户审批）。",
                true);
        }
        if (containsAnyToken(ctx, List.of("cargo", "/.cargo", "\\.cargo"))) {
            return new SandboxDenial("host-cache", "OS 沙箱阻止写入宿主机 Cargo 缓存（~/.cargo）",
                "不要原样重试；可优先使用离线模式（cargo --offline）或将 CARGO_HOME 指到工作区内，"
                    + "或仅重试一次 run_command(unsandboxed=true, escalation_reason=\"写入宿主机 Cargo 缓存\")（需用户审批）。",
                true);
        }
        if (containsAnyToken(ctx, List.of("gradle", "/.gradle", "\\.gradle"))) {
            return new SandboxDenial("host-cache", "OS 沙箱阻止写入宿主机 Gradle 缓存（~/.gradle）",
                "不要原样重试；可优先使用离线模式（gradlew --offline）或指定工作区缓存目录（-g .gradle-cache），"
                    + "或仅重试一次 run_command(unsandboxed=true, escalation_reason=\"写入宿主机 Gradle 缓存\")（需用户审批）。",
                true);
        }
        if (containsAnyToken(ctx, List.of("mvn", "/.m2", "\\.m2"))) {
            return new SandboxDenial("host-cache", "OS 沙箱阻止写入宿主机 Maven 本地仓库缓存（~/.m2/repository）",
                "不要原样重试；可优先使用离线模式（mvn -o）或将仓库指到工作区内（-Dmaven.repo.local=.m2），"
                    + "或仅重试一次 run_command(unsandboxed=true, escalation_reason=\"写入宿主机 Maven 本地缓存\")（需用户审批）。",
                true);
        }
        return new SandboxDenial("host-cache", "OS 沙箱阻止写入宿主机本地构建缓存（可能处于只读沙箱或缓存指向工作区外）",
            "不要原样重试；可优先使用离线模式或将缓存目录指到工作区内，或仅重试一次 run_command(unsandboxed=true, escalation_reason=\"写入宿主机本地构建缓存\")（需用户审批）。",
            true);
    }

    private static boolean containsAnyToken(String text, List<String> markers) {
        for (String marker : markers) {
            if (text.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** 沙箱内命令被 OS 沙箱明确拒绝时，返回结构化 [SANDBOX_DENIED] 诊断块与可执行下一步，避免盲目循环重试。 */
    static String sandboxEscalationHint(String output, Integer exitCode) {
        return sandboxEscalationHint(null, output, exitCode, null);
    }

    static String sandboxEscalationHint(String output, Integer exitCode, Path workspace) {
        return sandboxEscalationHint(null, output, exitCode, workspace);
    }

    static String sandboxEscalationHint(String command, String output, Integer exitCode, Path workspace) {
        if (output == null || output.isBlank() || exitCode == null || exitCode == 0) {
            return "";
        }
        if (!nestedSandboxHint(output, exitCode).isEmpty()) {
            return "";
        }
        SandboxDenial denial = classifySandboxDenial(command, output, exitCode, workspace);
        return denial == null ? "" : denial.formatBlock();
    }

    static String sandboxEscalationHint(CommandTaskManager tasks, CommandTaskManager.Task task) {
        return sandboxEscalationHint(tasks, task, null);
    }

    static String sandboxEscalationHint(CommandTaskManager tasks, CommandTaskManager.Task task, Path workspace) {
        if (tasks == null || task == null || running(task) || CommandTaskStatus.COMPLETED.is(task.status())) {
            return "";
        }
        LogTail tail = readLogTail(tasks, task, null, SANDBOX_LOG_TAIL_CHARS);
        return tail == null ? "" : sandboxEscalationHint(task.command(), tail.text(), task.exitCode(), workspace);
    }

    /** 即使命令已脱离沙箱，宿主机 Docker 守护进程仍不可用时也直接引导回退到本地源码构建，防止死循环重试 docker。 */
    static String unsandboxedDockerUnavailableHint(String output, Integer exitCode) {
        if (output == null || output.isBlank() || exitCode == null || exitCode == 0) {
            return "";
        }
        if (!isDockerSocketDenial(output)) {
            return "";
        }
        return SANDBOX_DENIED_TAG + " resource=docker-socket\n" + "原因: 宿主机 Docker 守护进程未运行或 docker.sock 不可达\n"
            + "建议: 不要再重试 docker 命令；请立即回退到本地源码构建并用 manage_service 按依赖顺序启动服务。";
    }

    static String unsandboxedDockerUnavailableHint(CommandTaskManager tasks, CommandTaskManager.Task task) {
        if (tasks == null || task == null || running(task) || CommandTaskStatus.COMPLETED.is(task.status())) {
            return "";
        }
        LogTail tail = readLogTail(tasks, task, null, SANDBOX_LOG_TAIL_CHARS);
        return tail == null ? "" : unsandboxedDockerUnavailableHint(tail.text(), task.exitCode());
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
        if (DOCKER_DAEMON_ERR.matcher(output).find()) {
            return true;
        }
        return DOCKER_SOCKET_TARGET.matcher(output).find() && DOCKER_CONNECT_ERR.matcher(output).find();
    }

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

    private static List<String> workspacePrefixes(Path workspace) {
        if (workspace == null) {
            return List.of();
        }
        List<String> prefixes = new ArrayList<>(2);
        Path normalized = workspace.toAbsolutePath().normalize();
        prefixes.add(stripTrailingSlash(normalized.toString().replace('\\', '/')));
        try {
            if (Files.exists(normalized)) {
                String real = stripTrailingSlash(normalized.toRealPath().toString().replace('\\', '/'));
                if (!prefixes.contains(real)) {
                    prefixes.add(real);
                }
            }
        } catch (IOException e) {
            LOG.debug("规范化工作区路径失败 ({}): {}", normalized, e.getMessage());
        }
        return prefixes;
    }

    private static String stripTrailingSlash(String text) {
        return text.endsWith("/") && text.length() > 1 ? text.substring(0, text.length() - 1) : text;
    }

    private static boolean isInsideAnyPrefix(String path, List<String> prefixes) {
        for (String prefix : prefixes) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    /** 收集敏感环境变量值（按长度降序去重），供流式与同步输出脱敏共享。 */
    static List<String> secretEnvValues(Map<String, String> env, int minLength) {
        if (env == null || env.isEmpty()) {
            return List.of();
        }
        return env.entrySet().stream().filter(entry -> SECRET_KEY.matcher(entry.getKey()).find())
            .map(Map.Entry::getValue).filter(value -> value != null && value.length() >= minLength).distinct()
            .sorted(Comparator.comparingInt(String::length).reversed()).toList();
    }

    /** 仍在运行的后台/前台命令若日志已明确命中嵌套 OS 沙箱失败，立即提前提示，避免死等 Playwright/Electron 180s 超时。 */
    static String liveNestedSandboxHint(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId) {
        if (tasks == null || task == null || !running(task)) {
            return "";
        }
        LogTail tail = readLogTail(tasks, task, ownerSessionId, SANDBOX_LOG_TAIL_CHARS);
        if (tail == null) {
            return "";
        }
        String hint = nestedSandboxHint(tail.text(), null);
        return hint.isEmpty() ? "" : hint + "（命令仍在挂起中，可直接用 stop_command 终止，无需继续等待或重试同类命令。）";
    }

    /** ownerSessionId 非空时表示任务属于另一个会话，日志也要按那个会话去读。 */
    static String nestedSandboxHint(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId) {
        if (tasks == null || task == null || running(task) || CommandTaskStatus.COMPLETED.is(task.status())) {
            return "";
        }
        LogTail tail = readLogTail(tasks, task, ownerSessionId, SANDBOX_LOG_TAIL_CHARS);
        if (tail == null) {
            return "";
        }
        if (task.workdir() != null && !task.workdir().isBlank() && CONSOLE_TEST_FAILURE.matcher(tail.text()).find()) {
            Boolean allReportsSandboxBlocked = inspectFailingTestReports(Path.of(task.workdir()), task.startedAt());
            if (allReportsSandboxBlocked != null) {
                return allReportsSandboxBlocked ? NESTED_SANDBOX_HINT : "";
            }
        }
        return nestedSandboxHint(tail.text(), task.exitCode());
    }

    /** 后台命令非正常结束时附带尾部输出，让模型在 command_status 中直接看到失败原因，不必再额外翻一次 command_logs。 */
    static String failureLogTail(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId) {
        if (tasks == null || task == null || running(task) || CommandTaskStatus.COMPLETED.is(task.status())) {
            return "";
        }
        LogTail tail = readLogTail(tasks, task, ownerSessionId, FAILURE_LOG_TAIL_CHARS);
        if (tail == null) {
            return "";
        }
        String text = tail.text().replace("\r\n", "\n").replace('\r', '\n').strip();
        if (text.isEmpty()) {
            return "";
        }
        String prefix = tail.offset() > 0L ? "…（已省略前 " + tail.offset() + " 字符，完整日志见上方 command_logs）\n" : "";
        return "\n输出:\n" + prefix + text;
    }

    private record LogTail(long offset, String text) {
    }

    private static LogTail readLogTail(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId,
        int tailChars) {
        String session = ownerSessionId == null ? task.sessionId() : ownerSessionId;
        long total = tasks.logLength(session, task.taskId());
        if (total <= 0L) {
            return null;
        }
        long offset = Math.max(0L, total - tailChars);
        CommandTaskManager.LogChunk chunk = tasks.logs(session, task.taskId(), offset, tailChars + 200);
        return chunk == null ? null : new LogTail(offset, chunk.text());
    }

    /**
     * Maven/Gradle 测试 runner 常把子进程 stderr 收进 XML 报告而不在主控制台输出。
     * 仅当本次命令期间生成的全部失败测试报告都命中嵌套沙箱特征时才提示环境限制；
     * 只要有任意一份失败报告属于普通业务失败，立即返回空串，绝不掩盖真实缺陷。
     */
    static String nestedSandboxHintFromTestReports(Path workdir, Instant startedAt) {
        return Boolean.TRUE.equals(inspectFailingTestReports(workdir, startedAt)) ? NESTED_SANDBOX_HINT : "";
    }

    /**
     * @return {@code Boolean.TRUE} 表示所有新失败报告都因嵌套沙箱失败；{@code Boolean.FALSE} 表示存在非沙箱真实失败；
     *         {@code null} 表示未发现新失败 XML 报告，由调用方回退到控制台输出检测。
     */
    private static Boolean inspectFailingTestReports(Path workdir, Instant startedAt) {
        if (workdir == null || !Files.isDirectory(workdir)) {
            return null;
        }
        long minMtime = startedAt == null ? 0L : Math.max(0L, startedAt.toEpochMilli() - REPORT_MTIME_SKEW_MILLIS);
        List<Path> reportDirs = findTestReportDirs(workdir);
        int failingReports = 0;
        for (Path dir : reportDirs) {
            List<Path> xmls = recentXmlReports(dir, minMtime);
            for (Path xml : xmls) {
                String text = readBounded(xml);
                if (!TEST_REPORT_FAIL_ATTR.matcher(text).find()) {
                    continue;
                }
                failingReports++;
                if (nestedSandboxHint(text, null).isEmpty()) {
                    return Boolean.FALSE;
                }
            }
        }
        return failingReports > 0 ? Boolean.TRUE : null;
    }

    private static List<Path> findTestReportDirs(Path workdir) {
        List<Path> found = new ArrayList<>();
        collectTestReportDirs(workdir, found);
        try (Stream<Path> children = Files.list(workdir)) {
            children.filter(Files::isDirectory).filter(p -> !isIgnoredSubdir(p.getFileName()))
                .forEach(child -> collectTestReportDirs(child, found));
        } catch (IOException | RuntimeException ignored) {
            return found;
        }
        return found;
    }

    private static void collectTestReportDirs(Path moduleRoot, List<Path> found) {
        for (Path candidate : List.of(moduleRoot.resolve("target").resolve("surefire-reports"),
            moduleRoot.resolve("target").resolve("failsafe-reports"),
            moduleRoot.resolve("build").resolve("test-results"))) {
            if (Files.isDirectory(candidate)) {
                found.add(candidate);
            }
        }
    }

    private static boolean isIgnoredSubdir(Path name) {
        if (name == null) {
            return true;
        }
        String n = name.toString();
        return n.startsWith(".") || "node_modules".equals(n) || "target".equals(n) || "build".equals(n);
    }

    private static List<Path> recentXmlReports(Path dir, long minMtime) {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir, 2)) {
            walk.filter(Files::isRegularFile).filter(p -> {
                Path fn = p.getFileName();
                return fn != null && fn.toString().startsWith("TEST-") && fn.toString().endsWith(".xml");
            }).filter(p -> modifiedAtLeast(p, minMtime)).limit(MAX_REPORT_FILES).forEach(files::add);
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
        return files;
    }

    private static boolean modifiedAtLeast(Path file, long minMtime) {
        if (minMtime <= 0L) {
            return true;
        }
        try {
            return Files.getLastModifiedTime(file).toMillis() >= minMtime;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String readBounded(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            return new String(in.readNBytes(MAX_REPORT_READ_BYTES), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }
}
