package com.pilot.server.pipeline;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.pipeline.PipelineRunner.CommandOutcome;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 流水线里“跑一下测试”最后会走到这里。
 * 没有指定命令时从项目文件推断，执行中既要读日志，也要能响应取消和超时。
 */
@Slf4j
final class PipelineCommandExecutor {

    static final int COMMAND_TIMEOUT_SECONDS = 180; // 默认单条命令执行超时（秒）
    private static final long CANCEL_POLL_MILLIS = 150L; // 取消状态轮询间隔（毫秒）
    private static final Set<String> SAFE_INSPECTION_HEADS = Set.of("git", "ls", "stat"); // 允许查询元信息的只读命令头

    @Getter
    private static class HazardRule {
        private final Pattern pattern; // 高危命令匹配模式
        private final String reason; // 拦截提示原因

        private HazardRule(Pattern pattern, String reason) {
            this.pattern = pattern;
            this.reason = reason;
        }

        private static HazardRule of(String regex, String reason) {
            return new HazardRule(Pattern.compile(regex), reason);
        }
    }

    private static final List<HazardRule> COMMAND_HAZARDS = List.of(
        HazardRule.of("(?i)(?:^|[;&|`$(\\s'\"])(?:/[^\\s'\";&|]*/)?(?:sudo|doas|pkexec|runas)(?=$|[\\s;&|'\"])"
            + "|(?:^|[;&|`$(])\\s*(?:/[^\\s'\";&|]*/)?su(?=$|[\\s;&|'\"])", "禁止执行提权命令（sudo/su/doas/pkexec/runas）"),
        HazardRule.of(
            "(?i)\\b(?:rm|rmdir|del|erase|unlink|rd|remove-item|ri)\\b[^;&|]*(?:\\s|/)(?:/[^\\s'\";&|]*|"
                + "~(?:[/\\\\][^\\s'\";&|]*|\\s|$|[\"'])|\\$\\{?home\\}?|\\$env:(?:home|userprofile)|%(?:userprofile|"
                + "systemdrive|systemroot)%|[a-z]:[/\\\\][^\\s'\";&|]*|\\.\\.(?:[/\\\\][^\\s'\";&|]*|\\s|$|[\"'])|"
                + "\\.(?:[/\\\\])?(?:\\s|$|[\"']))|(?:shutil\\.rmtree|os\\.remove|os\\.unlink|pathlib\\.path\\([^)]*\\)"
                + "\\.(?:unlink|rmdir)|(?:fs|require\\s*\\([^)]*fs[^)]*\\))\\.(?:rm|rmdir|unlink)(?:sync)?|fileutils\\."
                + "rm_rf?)\\s*\\(\\s*(?:r?['\"](?:/|\\\\|~|[a-z]:[/\\\\]|\\.\\.)|os\\.path\\.expanduser|os\\.environ)",
            "禁止执行删除根目录、家目录、工作区根或越界路径的破坏性删除命令"),
        HazardRule.of(
            "(?i)(?:^|[;&|`$(])\\s*(?:/[^\\s'\";&|]*/)?(?:mkfs(?:\\.[a-z0-9]+)?|fdisk|parted|diskpart|"
                + "shutdown|reboot|halt|poweroff)(?=$|[\\s;&|'\"])|\\bdd\\b[^;&|]*\\bof=/dev/|:\\(\\)\\s*\\{",
            "禁止执行磁盘格式化、底层设备写入、关机重启或资源耗尽命令"),
        HazardRule.of(
            "(?i)\\b(?:curl|wget|iwr|irm|invoke-webrequest|invoke-restmethod)\\b[^\\n]*\\|\\s*"
                + "(?:/[^\\s]*/)?(?:sh|bash|zsh|dash|fish|pwsh|powershell|iex|invoke-expression|python3?|node)\\b",
            "禁止通过 curl/wget 管道直接执行远程脚本"),
        HazardRule.of(
            "(?i)(?:^|[;&|`$(])\\s*(?:/[^\\s'\";&|]*/)?(?:kill|pkill|killall|taskkill|stop-process)"
                + "(?=$|[\\s;&|'\"])|\\b(?:os\\.kill(?:pg)?|process\\.kill)\\b",
            "禁止从流水线命令中终止宿主进程（kill/pkill/taskkill）"),
        HazardRule.of("(?i)\\bfind\\b[^;&|]*\\s-(?:exec|execdir|ok|okdir|delete)\\b", "禁止使用 find -exec/-delete"),
        HazardRule.of("(?i)(?:^|[;&|\\s])(?:LD_PRELOAD|LD_LIBRARY_PATH|DYLD_[A-Z0-9_]+|BASH_ENV|ENV|ZDOTDIR|IFS|"
            + "SHELLOPTS|JAVA_TOOL_OPTIONS|_JAVA_OPTIONS|JDK_JAVA_OPTIONS|NODE_OPTIONS|PYTHONSTARTUP|GIT_SSH_COMMAND|"
            + "GIT_CONFIG_[A-Z0-9_]+|PILOT_[A-Z0-9_]+)=", "禁止覆盖高危运行环境变量"),
        HazardRule.of("(?i)\\bgit\\b[^;&|]*\\bpush\\b[^;&|]*(?:--force(?:-with-lease|-if-includes)?|--mirror|--delete|"
            + "\\s-[a-z]*f\\b)", "禁止在自动化流水线中执行 git 强制推送或远端删除"),
        HazardRule.of("(?i)\\b(?:npm|pnpm|yarn|bun|cargo|composer|uv|pip3?)\\b[^;&|]*\\bpublish\\b",
            "禁止自动化发布包（publish）"),
        HazardRule.of("(?i)(?:\\b(?:env|printenv)\\b|\\.env\\b|id_rsa|id_ed25519|\\.aws/credentials|\\.kube/config)"
            + "[^\\n]*\\b(?:curl|wget|nc|ncat|socat|scp|rsync|ssh)\\b", "检测到疑似外发环境变量或敏感密钥文件的网络命令"));

    private PipelineCommandExecutor() {
    }

    /** 跨平台检测默认测试/构建命令（Maven / Node / Python / Go）。 */
    static String detectDefaultVerifyCommand(Path workspace) {
        if (workspace == null) {
            return "";
        }
        boolean win = HostOs.isWindows();
        // 多种工程共用一个根目录时按下面的顺序选一种，Maven 优先用项目自带的脚本。
        if (Files.isRegularFile(workspace.resolve("pom.xml"))) {
            return Files.isRegularFile(workspace.resolve(win ? "mvnw.cmd" : "mvnw"))
                ? (win ? "mvnw.cmd test" : "./mvnw test") : "mvn test";
        }
        if (Files.isRegularFile(workspace.resolve("package.json"))) {
            return win ? "npm.cmd test" : "npm test";
        }
        if (Files.isRegularFile(workspace.resolve("go.mod"))) {
            return "go test ./...";
        }
        // 没找到支持的项目标记就交给用户指定命令，避免盲猜。
        return Files.isRegularFile(workspace.resolve("pyproject.toml"))
            || Files.isRegularFile(workspace.resolve("pytest.ini")) ? "pytest -q" : "";
    }

    /** 按安全策略静态校验流水线命令，拒绝提权、破坏性删除、远程脚本管道、强推发布、敏感凭据访问与需人工确认的高危动作。 */
    static String validateCommand(Path workspace, String command) {
        if (command == null || command.isBlank()) {
            return "命令不能为空";
        }
        if (command.indexOf('\0') >= 0 || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0) {
            return "命令不能包含换行或空字符";
        }
        String trimmed = command.strip();
        // 先查命令本身的风险，这一步即使没有工作区也能做。
        String staticReason = checkStaticCommandHazard(trimmed);
        if (staticReason != null) {
            return staticReason;
        }
        // 有项目目录时，再按普通命令工具的规则检查一次。
        if (workspace == null || !Files.isDirectory(workspace)) return null;
        try {
            String confirm =
                new RunCommandTool(new PathValidator(workspace)).approvalDescription(Map.of("command", trimmed));
            return confirm != null && !confirm.isBlank() ? confirm : null;
        } catch (RuntimeException e) {
            log.warn("流水线命令策略校验失败（fail-closed）: {}", e.getMessage());
            return "工作区安全策略校验失败：" + e.getMessage();
        }
    }

    /** 本地执行单条命令，把拒绝、取消和超时也当作执行结果返回。 */
    static CommandOutcome runLocalCommand(Path workspace, String command, BooleanSupplier cancelled,
        long timeoutSeconds, boolean skipPolicyCheck) {
        String rejection = skipPolicyCheck ? null : validateCommand(workspace, command);
        if (rejection != null) return new CommandOutcome(126, "命令被安全策略拒绝：" + rejection);
        BooleanSupplier isCancelled = cancelled == null ? () -> Thread.currentThread().isInterrupted() : cancelled;
        if (isCancelled.getAsBoolean()) return new CommandOutcome(130, "命令执行已取消");
        List<String> argv = ProcessSupport.shell(command);
        boolean validDir = workspace != null && Files.isDirectory(workspace);
        // 已获人工批准的命令仍然要遵守系统沙箱的限制。
        OsSandbox.Launch launch =
            validDir ? OsSandbox.wrap(argv, workspace, List.of(), OsSandbox.currentMode()) : null;
        if (launch != null && launch.command().isEmpty()) {
            launch.cleanup();
            return new CommandOutcome(126, "命令被沙箱策略拒绝：" + launch.label());
        }
        if (launch != null) argv = launch.command();
        try {
            ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
            if (validDir) {
                pb.directory(workspace.toFile());
            }
            // 只继承筛过的环境变量，让构建工具按非交互方式输出。
            Map<String, String> sanitized = EnvironmentSanitizer.defaults().inherit(System.getenv());
            sanitized.putAll(Map.of("CI", "true", "TERM", "dumb", "FORCE_COLOR", "0"));
            // 工具对临时目录的变量名约定不同，统一指到本次的隔离目录。
            if (launch != null && launch.tempDir() != null) {
                String isolatedTemp = launch.tempDir().toString();
                sanitized.put("TMPDIR", isolatedTemp);
                sanitized.put("TEMP", isolatedTemp);
                sanitized.put("TMP", isolatedTemp);
            }
            pb.environment().clear();
            pb.environment().putAll(sanitized);
            return executeBoundedProcess(pb, command, isCancelled,
                timeoutSeconds > 0 ? timeoutSeconds : COMMAND_TIMEOUT_SECONDS);
        } finally {
            // 启动失败和运行中断也要清掉沙箱创建的临时资源。
            if (launch != null) {
                launch.cleanup();
            }
        }
    }

    /** 找出需要进一步确认的命令，返回第一条命中的理由。 */
    private static String checkStaticCommandHazard(String command) {
        for (HazardRule rule : COMMAND_HAZARDS) {
            if (rule.getPattern().matcher(command).find()) {
                return rule.getReason();
            }
        }
        // 即使命令本身没有命中规则，参数也可能指向密钥文件。
        String[] parts = command.split("\\s+");
        if (parts.length < 2 || SAFE_INSPECTION_HEADS
            .contains(shortName(parts[0]).toLowerCase(Locale.ROOT).replaceFirst("\\.(exe|cmd|bat)$", ""))) {
            return null;
        }
        for (int i = 1; i < parts.length; i++) {
            String token = parts[i].strip().replaceAll("^['\"]|['\"]$", "").strip();
            if (!token.isEmpty() && !token.startsWith("-") && SensitiveFileGuard.isSensitivePath(token)) {
                return "禁止流水线命令访问敏感凭据或私钥文件（" + token + "）";
            }
        }
        return null;
    }

    /** 启动后同时读输出和等退出，命令写大量日志时才不会堵住管道。 */
    private static CommandOutcome executeBoundedProcess(ProcessBuilder pb, String command, BooleanSupplier isCancelled,
        long timeoutSeconds) {
        Process proc = null;
        PipelineOutputCapture output = new PipelineOutputCapture();
        Thread drainer = null;
        try {
            proc = pb.start();
            // 流水线不会回答交互提示，先关闭输入，让等待读取的程序收到结束信号。
            closeQuietly(proc.getOutputStream(), "stdin");
            InputStream stream = proc.getInputStream();
            drainer = Thread.ofVirtual().name("pilot-pipeline-cmd-drain").start(() -> drainStream(stream, output));
            return awaitBoundedProcess(proc, drainer, output, command, isCancelled, timeoutSeconds);
        } catch (IOException e) {
            return new CommandOutcome(1, "启动命令失败：" + e.getMessage());
        } catch (InterruptedException e) {
            // 趁当前还能等待，先停掉进程并收好日志，再恢复中断标记。
            CommandOutcome aborted = abortProcess(proc, drainer, output, 130, "命令执行被中断");
            Thread.currentThread().interrupt();
            return aborted;
        }
    }

    /** 只等到下次查取消状态或命令超时，以更早的为准。 */
    private static CommandOutcome awaitBoundedProcess(Process proc, Thread drainer, PipelineOutputCapture output,
        String command, BooleanSupplier isCancelled, long timeoutSeconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (proc.isAlive()) {
            if (isCancelled.getAsBoolean()) return abortProcess(proc, drainer, output, 130, "命令执行已取消");
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0) {
                return abortProcess(proc, drainer, output, 124, "命令执行超过 " + timeoutSeconds + " 秒已中止：" + command);
            }
            proc.waitFor(Math.min(CANCEL_POLL_MILLIS, remainingMs), TimeUnit.MILLISECONDS);
        }
        awaitDrainer(drainer, proc, 2_000);
        return new CommandOutcome(proc.exitValue(), output.render());
    }

    private static void drainStream(InputStream stream, PipelineOutputCapture output) {
        byte[] chunk = new byte[8_192];
        try (InputStream in = stream) {
            int n;
            while ((n = in.read(chunk)) != -1) {
                output.write(chunk, n);
            }
        } catch (IOException e) {
            log.debug("读取流水线命令输出流结束: {}", e.getMessage());
        }
    }

    /** 先终止命令，再把中止原因附在已收到的输出后面。 */
    private static CommandOutcome abortProcess(Process proc, Thread drainer, PipelineOutputCapture output, int code,
        String note) {
        ProcessSupport.terminate(proc);
        awaitDrainer(drainer, proc, 500);
        String captured = output.render();
        return new CommandOutcome(code, captured.isBlank() ? note : captured.stripTrailing() + "\n" + note);
    }

    /** 子进程可能还持有输出管道，等一段时间仍未读完就主动关闭。 */
    private static void awaitDrainer(Thread drainer, Process proc, long millis) {
        if (drainer == null) {
            return;
        }
        try {
            drainer.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!drainer.isAlive()) return;
        if (proc != null) closeQuietly(proc.getInputStream(), "输出流");
        drainer.interrupt();
    }

    private static void closeQuietly(Closeable closeable, String label) {
        try {
            closeable.close();
        } catch (IOException e) {
            log.debug("关闭流水线命令 {} 失败: {}", label, e.getMessage());
        }
    }

    static String shortName(String path) {
        String normalized = path.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }
}
