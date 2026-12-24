package com.pilot.server.ssh;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.terminal.InteractiveTerminalService;
import com.pilot.server.terminal.InteractiveTerminalService.TerminalInfo;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * SSH 远程 Linux 开发机管理服务：提供配置 CRUD、单次连通性与环境探测、远程目录浏览、有界远程命令执行以及交互式 PTY 终端桥接。
 */
@Service
@Slf4j
public class SshHostService {

    public static final int DEFAULT_EXEC_TIMEOUT_SEC = 30; // 远程命令默认执行超时（秒）
    public static final int MIN_EXEC_TIMEOUT_SEC = 1; // 远程命令最小执行超时（秒）
    public static final int MAX_EXEC_TIMEOUT_SEC = 300; // 远程命令最大执行超时（秒）
    public static final int MAX_EXEC_OUTPUT_BYTES = 128 * 1024; // 远程命令输出截断上限（128KB）

    private static final int MAX_PROBE_OUTPUT_BYTES = 16 * 1024; // 连通性探测输出上限（16KB）
    private static final int MAX_LS_OUTPUT_BYTES = 256 * 1024; // 目录列表输出上限（256KB）
    private static final Pattern LS_ENTRY_PATTERN = Pattern.compile(
        "^([dlcbps-])([rwxstST@-]{9}[.+@]?)\\s+\\d+\\s+\\S+\\s+\\S+\\s+(\\d+)\\s+(\\S+\\s+\\S+\\s+\\S+)\\s+(.+)$"); // POSIX ls -la 行解析模式

    private final SshHostStore store; // SSH 主机持久化存储
    private final SshCommandBuilder commandBuilder; // 跨平台 OpenSSH 命令构造器
    private final SshCommandRunner runner; // 子进程执行器
    private final InteractiveTerminalService terminalService; // 交互式终端桥接服务（可选）
    private final Supplier<Optional<String>> binaryResolver; // 本机 ssh/ssh.exe 路径解析器
    private final Supplier<String> userHomeSupplier; // 本机用户主目录提供器

    @FunctionalInterface
    public interface SshCommandRunner {
        CommandOutcome run(List<String> command, Duration timeout, int maxOutputBytes)
            throws IOException, InterruptedException, TimeoutException;
    }

    /** 单次本地 OpenSSH 子进程执行结果 */
    @Getter
    public static class CommandOutcome {

        private final int exitCode; // 进程退出码
        private final String output; // 合并后的 UTF-8 输出内容
        private final boolean truncated; // 输出是否因超限被截断

        public CommandOutcome(int exitCode, String output, boolean truncated) {
            this.exitCode = exitCode;
            this.output = output;
            this.truncated = truncated;
        }
    }

    public record ProbeResult(String hostId, boolean reachable, long latencyMs, String remoteOs, String remotePwd,
        String workspaceStatus, String message, String hint) {
    }

    public record RemoteFileEntry(String name, String kind, long size, String permissions, String modified) {
    }

    public record DirectoryListing(String hostId, String path, List<RemoteFileEntry> entries) {
    }

    public record ExecResult(String hostId, String command, String workdir, int exitCode, String output,
        boolean truncated, long durationMs, boolean timedOut, String hint) {
    }

    public record RemoteTerminalLaunch(String hostId, String hostName, String sessionId, String terminalId,
        String title, String ptyMode, List<String> command, String shellCommand, boolean started, String message) {
    }

    @Autowired
    public SshHostService(SshHostStore store, SshCommandBuilder commandBuilder,
        @Autowired(required = false) InteractiveTerminalService terminalService) {
        this(store, commandBuilder, SshHostService::runProcess, terminalService, commandBuilder::resolveSshBinary,
            () -> System.getProperty("user.home", ""));
    }

    SshHostService(SshHostStore store, SshCommandBuilder commandBuilder, SshCommandRunner runner,
        InteractiveTerminalService terminalService, Supplier<Optional<String>> binaryResolver,
        Supplier<String> userHomeSupplier) {
        this.store = Checks.isNotNull(store, "SshHostStore 不能为空");
        this.commandBuilder = Checks.isNotNull(commandBuilder, "SshCommandBuilder 不能为空");
        this.runner = Checks.isNotNull(runner, "SshCommandRunner 不能为空");
        this.terminalService = terminalService;
        this.binaryResolver = Checks.isNotNull(binaryResolver, "binaryResolver 不能为空");
        this.userHomeSupplier = Checks.isNotNull(userHomeSupplier, "userHomeSupplier 不能为空");
    }

    /** 列出全部已配置的 SSH 主机 */
    public List<SshHostConfig> listHosts() {
        return store.list();
    }

    /** 查询指定 SSH 主机配置，不存在时抛出 NoSuchElementException */
    public SshHostConfig getHost(String id) {
        String cleanId = Checks.isNotBlank(id, "缺少 SSH 主机 ID");
        return store.findById(cleanId).orElseThrow(() -> new NoSuchElementException("SSH 远程主机不存在：" + cleanId));
    }

    /** 新增或保存 SSH 主机配置 */
    public SshHostConfig saveHost(SshHostConfig config) {
        return store.save(config);
    }

    /** 删除指定 SSH 主机配置 */
    public boolean deleteHost(String id) {
        String cleanId = Checks.isNotBlank(id, "缺少 SSH 主机 ID");
        return store.delete(cleanId);
    }

    /** 探测远程 Linux 主机连通性、往返时延、内核信息与工作目录状态 */
    public ProbeResult testConnection(String id) {
        SshHostConfig config = getHost(id);
        Optional<String> sshBin = binaryResolver.get();
        // 先检查本机是否有客户端，别把没安装 SSH 误报成远端连不上。
        if (sshBin.isEmpty()) {
            String hint = SshCommandBuilder.missingSshHint(HostOs.isWindows(), HostOs.isMac());
            return new ProbeResult(config.id(), false, 0L, "", "", "UNKNOWN", "本机缺少 OpenSSH 客户端", hint);
        }
        List<String> argv = commandBuilder.buildProbeCommand(config, sshBin.get(), userHomeSupplier.get());
        // 等待本地进程的时间要比 SSH 连网的时间稍长，给它留出返回诊断的时间。
        Duration timeout = Duration.ofSeconds(Math.max(5, config.connectTimeoutSec() + 5));
        long startNanos = System.nanoTime();
        try {
            CommandOutcome outcome = runner.run(argv, timeout, MAX_PROBE_OUTPUT_BYTES);
            long latencyMs = elapsedMillis(startNanos);
            if (outcome.getExitCode() != 0) {
                // 保留原始错误的第一行，再附上用户可以检查的地方。
                String hint = classifySshFailure(outcome.getOutput(), config);
                return new ProbeResult(config.id(), false, latencyMs, "", "", "UNKNOWN",
                    firstMeaningfulLine(outcome.getOutput(), "SSH 探测失败（退出码 " + outcome.getExitCode() + "）"), hint);
            }
            return parseProbeSuccess(config, latencyMs, outcome.getOutput());
        } catch (TimeoutException error) {
            return new ProbeResult(config.id(), false, elapsedMillis(startNanos), "", "", "UNKNOWN",
                "连接探测超时（超过 " + timeout.toSeconds() + " 秒）", "请检查目标主机网络可达性、防火墙放行端口 " + config.port() + " 以及代理/VPN 状态。");
        } catch (IOException error) {
            return new ProbeResult(config.id(), false, elapsedMillis(startNanos), "", "", "UNKNOWN",
                "启动 SSH 客户端失败：" + error.getMessage(),
                SshCommandBuilder.missingSshHint(HostOs.isWindows(), HostOs.isMac()));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new ProbeResult(config.id(), false, elapsedMillis(startNanos), "", "", "UNKNOWN", "连通性探测被中断",
                "请重试连接测试。");
        }
    }

    /** 列出远程主机指定目录内容（相对于工作目录，或直接传入绝对路径） */
    public DirectoryListing listRemoteDirectory(String id, String relPath) {
        SshHostConfig config = getHost(id);
        String sshBin = requireSshBinary();
        // 工作目录属于远端，不能交给本机文件系统拼接。
        String targetDir = SshCommandBuilder.resolveRemoteDirectory(config.remoteWorkspace(), relPath);
        List<String> argv = commandBuilder.buildListDirectoryCommand(config, targetDir, sshBin, userHomeSupplier.get());
        Duration timeout = Duration.ofSeconds(Math.max(10, config.connectTimeoutSec() + 10));
        CommandOutcome outcome = executeOrThrow(argv, timeout, MAX_LS_OUTPUT_BYTES, config, "列举远程目录");
        // 先看远端脚本返回的标记，目录不存在和 SSH 连接失败要分开提示。
        if (outcome.getOutput().contains(SshCommandBuilder.LS_ERR_MARKER + "NOT_DIR")) {
            throw new IllegalArgumentException("远程目录不存在或不是目录：" + targetDir);
        }
        if (outcome.getExitCode() != 0) {
            String detail = firstMeaningfulLine(outcome.getOutput(), "退出码 " + outcome.getExitCode());
            throw new IllegalStateException("读取远程目录失败：" + detail + "。" + classifySshFailure(outcome.getOutput(), config));
        }
        return parseDirectoryListing(config.id(), targetDir, outcome.getOutput());
    }

    /** 在远程 Linux 主机上执行有界非交互命令，返回退出码、输出、耗时与失败排查建议 */
    public ExecResult execRemoteCommand(String id, String command, String workdir, Integer timeoutSec) {
        SshHostConfig config = getHost(id);
        String cleanCommand = Checks.isNotBlank(command, "远程命令不能为空");
        String cleanWorkdir = SshHostConfig.validateRemotePath(workdir, "执行目录");
        int resolvedTimeout = timeoutSec == null ? DEFAULT_EXEC_TIMEOUT_SEC
            : Math.clamp(timeoutSec, MIN_EXEC_TIMEOUT_SEC, MAX_EXEC_TIMEOUT_SEC);
        String sshBin = requireSshBinary();
        // 本次命令没指定目录时才用主机配置里的工作区。
        String effectiveWorkdir = cleanWorkdir.isEmpty() ? config.remoteWorkspace() : cleanWorkdir;
        List<String> argv =
            commandBuilder.buildExecCommand(config, cleanCommand, effectiveWorkdir, sshBin, userHomeSupplier.get());
        long startNanos = System.nanoTime();
        try {
            CommandOutcome outcome = runner.run(argv, Duration.ofSeconds(resolvedTimeout), MAX_EXEC_OUTPUT_BYTES);
            long durationMs = elapsedMillis(startNanos);
            // 即使命令失败也要保留输出，再根据错误信息给出排查建议。
            String hint = outcome.getExitCode() == 0 ? "" : classifySshFailure(outcome.getOutput(), config);
            return new ExecResult(config.id(), cleanCommand, effectiveWorkdir, outcome.getExitCode(),
                outcome.getOutput(), outcome.isTruncated(), durationMs, false, hint);
        } catch (TimeoutException error) {
            // 超时只代表本地 SSH 会话已中止，不能保证远端任务已经结束。
            return new ExecResult(config.id(), cleanCommand, effectiveWorkdir, -1, "", false, elapsedMillis(startNanos),
                true, "远程命令执行超时（上限 " + resolvedTimeout + " 秒），已中止本地 SSH 会话；长时间任务请改用交互式终端。");
        } catch (IOException error) {
            throw new IllegalStateException("执行远程 SSH 命令失败：" + error.getMessage(), error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("远程 SSH 命令执行被中断", error);
        }
    }

    /** 为指定 SSH 主机创建交互式 PTY 终端桥接会话；若终端服务未装配，仍返回跨平台安全启动 argv 与命令行 */
    public RemoteTerminalLaunch openRemoteTerminal(String sessionId, String hostId) throws IOException {
        SshHostConfig config = getHost(hostId);
        String sshBin = requireSshBinary();
        String effectiveSession =
            sessionId == null || sessionId.isBlank() ? InteractiveTerminalService.GLOBAL_SESSION_ID : sessionId.strip();
        List<String> argv = commandBuilder.buildInteractiveCommand(config, sshBin, userHomeSupplier.get());
        String title = "SSH · " + config.displayName();
        boolean windows = HostOs.isWindows();
        // 没有交互终端时给用户一条可手动执行的命令，不能说已经连上。
        if (terminalService == null) {
            String preview = commandBuilder.formatShellLaunchLine(argv, "", windows).strip();
            return new RemoteTerminalLaunch(config.id(), config.displayName(), effectiveSession, "", title, "spec",
                argv, preview, false, "交互式终端服务未启用，已生成跨平台 SSH 启动命令");
        }
        TerminalInfo info = terminalService.create(effectiveSession, null, null, null, title);
        // 按实际启动的终端拼命令，PowerShell 和其他 shell 的引号用法不同。
        String launchLine = commandBuilder.formatShellLaunchLine(argv, info.shell(), windows);
        try {
            terminalService.writeInput(info.id(), launchLine);
        } catch (IOException | RuntimeException error) {
            // 命令没送进去就收回新建的终端，避免留下一个空窗口。
            terminalService.close(info.id());
            throw new IOException("向交互式终端发送 SSH 启动命令失败：" + error.getMessage(), error);
        }
        log.info("已启动 SSH 交互式终端 termId={}, hostId={}, target={}", info.id(), config.id(), config.target());
        return new RemoteTerminalLaunch(config.id(), config.displayName(), info.sessionId(), info.id(), info.title(),
            info.ptyMode(), argv, launchLine.strip(), true, "已在交互式终端发起 SSH 会话：" + config.target());
    }

    /** 按 OpenSSH 常见错误输出生成跨平台可操作排查建议 */
    static String classifySshFailure(String rawOutput, SshHostConfig config) {
        String lower = rawOutput == null ? "" : rawOutput.toLowerCase(Locale.ROOT);
        if (lower.contains("permission denied")) {
            return "认证被拒绝：请检查用户名「" + config.username()
                + "」、公钥是否已写入远端 ~/.ssh/authorized_keys，以及私钥权限（Unix 需 chmod 600，BatchMode 不支持交互输入密码）。";
        }
        // 本机不认可目标主机的身份，和主机拒绝当前账号是两种不同问题。
        if (lower.contains("host key verification failed")
            || lower.contains("remote host identification has changed")) {
            return "主机指纹校验未通过：首次连接可将策略设为 accept-new，或检查本机 ~/.ssh/known_hosts 是否存在过期指纹。";
        }
        if (lower.contains("connection refused")) {
            return "远端拒绝连接：请确认目标主机 " + config.host() + " 的 sshd 服务正在运行且监听端口 " + config.port() + "。";
        }
        if (lower.contains("could not resolve hostname") || lower.contains("name or service not known")) {
            return "无法解析主机名「" + config.host() + "」：请检查拼写、DNS 或 VPN 配置。";
        }
        if (lower.contains("operation timed out") || lower.contains("connection timed out")
            || lower.contains("no route to host") || lower.contains("network is unreachable")) {
            return "网络不可达或连接超时：请检查防火墙、安全组与跳板网络连通性。";
        }
        // 系统可能在连到远端之前就拒绝使用权限过宽的私钥文件。
        if (lower.contains("unprotected private key") || lower.contains("bad permissions")) {
            return "私钥文件权限过宽被 OpenSSH 拒绝：请在 Unix 执行 chmod 600，或在 Windows 仅保留当前用户读权限。";
        }
        if (lower.contains("no such file or directory") && !config.identityFile().isEmpty()) {
            return "私钥文件或远程目录不存在：请确认私钥路径「" + config.identityFile() + "」与工作目录有效。";
        }
        if (lower.contains("connection closed") || lower.contains("broken pipe")
            || lower.contains("connection reset")) {
            return "SSH 连接意外断开：请检查远端负载、sshd KeepAlive 配置或网络稳定性后重试。";
        }
        return "请核对主机地址、端口 " + config.port() + "、私钥认证状态及远端工作目录后重试。";
    }

    /** 把远端输出还原成文件列表，当前目录以远端实际返回的位置为准。 */
    static DirectoryListing parseDirectoryListing(String hostId, String fallbackPath, String rawOutput) {
        String resolvedPath = fallbackPath;
        List<RemoteFileEntry> entries = new ArrayList<>();
        String[] lines = rawOutput == null ? new String[0] : rawOutput.split("\\r?\\n");
        for (String line : lines) {
            // 目录标记单独带回实际路径，不当成普通文件列出来。
            if (line.startsWith(SshCommandBuilder.LS_DIR_MARKER)) {
                resolvedPath = parseDirMarker(line, resolvedPath);
                continue;
            }
            if (line.isBlank() || line.startsWith("total ")) {
                continue;
            }
            RemoteFileEntry entry = parseLsLine(line);
            if (entry != null && !".".equals(entry.name()) && !"..".equals(entry.name())) {
                entries.add(entry);
            }
        }
        // 先列目录，同一类型再按名字排序，和本地文件浏览习惯一致。
        entries.sort(Comparator.comparingInt((RemoteFileEntry e) -> "dir".equals(e.kind()) ? 0 : 1)
            .thenComparing(RemoteFileEntry::name, String.CASE_INSENSITIVE_ORDER));
        return new DirectoryListing(hostId, resolvedPath, List.copyOf(entries));
    }

    private static String parseDirMarker(String line, String fallback) {
        String parsed = line.substring(SshCommandBuilder.LS_DIR_MARKER.length()).strip();
        return parsed.isEmpty() ? fallback : parsed;
    }

    /** 从长格式列表里提取权限、大小、时间和文件名。 */
    private static RemoteFileEntry parseLsLine(String line) {
        Matcher matcher = LS_ENTRY_PATTERN.matcher(line);
        if (!matcher.matches()) {
            return null;
        }
        char typeChar = matcher.group(1).charAt(0);
        String permissions = matcher.group(1) + matcher.group(2);
        long size = parseLongSafe(matcher.group(3));
        String modified = matcher.group(4).replaceAll("\\s+", " ").strip();
        // 文件名可能含空格，按整段取出，不能再逐词拆分。
        String name = matcher.group(5);
        String kind = switch (typeChar) {
            case 'd' -> "dir";
            case '-' -> "file";
            case 'l' -> "symlink";
            default -> "other";
        };
        return new RemoteFileEntry(name, kind, size, permissions, modified);
    }

    /** 能登录和配置的工作目录存在是两个独立结果。 */
    private static ProbeResult parseProbeSuccess(SshHostConfig config, long latencyMs, String output) {
        String remoteOs = "";
        String remotePwd = "";
        String workspaceStatus = "UNKNOWN";
        // 只认探测命令输出的标记，忽略远端登录提示里的其他文字。
        for (String line : output.split("\\r?\\n")) {
            if (line.startsWith(SshCommandBuilder.PROBE_UNAME_MARKER)) {
                remoteOs = line.substring(SshCommandBuilder.PROBE_UNAME_MARKER.length()).strip();
            } else if (line.startsWith(SshCommandBuilder.PROBE_PWD_MARKER)) {
                remotePwd = line.substring(SshCommandBuilder.PROBE_PWD_MARKER.length()).strip();
            } else if (line.startsWith(SshCommandBuilder.PROBE_WS_MARKER)) {
                workspaceStatus = line.substring(SshCommandBuilder.PROBE_WS_MARKER.length()).strip();
            }
        }
        // 工作目录缺失时提醒用户改路径，连接本身仍然算成功。
        String hint = "MISSING".equals(workspaceStatus) ? "SSH 连通正常，但配置的远程工作目录不存在：" + config.remoteWorkspace() : "";
        String message = "MISSING".equals(workspaceStatus) ? "连接成功，但远程工作目录不存在" : "连接成功（" + latencyMs + " ms）";
        return new ProbeResult(config.id(), true, latencyMs, remoteOs, remotePwd, workspaceStatus, message, hint);
    }

    /** 把连接超时、命令启动失败和等待被中断分开告诉调用方。 */
    private CommandOutcome executeOrThrow(List<String> argv, Duration timeout, int maxBytes, SshHostConfig config,
        String actionLabel) {
        try {
            return runner.run(argv, timeout, maxBytes);
        } catch (TimeoutException error) {
            throw new IllegalStateException(actionLabel + "超时（" + timeout.toSeconds() + " 秒）：" + config.target(),
                error);
        } catch (IOException error) {
            throw new IllegalStateException(actionLabel + "失败：" + error.getMessage(), error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(actionLabel + "被中断", error);
        }
    }

    private String requireSshBinary() {
        return binaryResolver.get().orElseThrow(
            () -> new IllegalStateException(SshCommandBuilder.missingSshHint(HostOs.isWindows(), HostOs.isMac())));
    }

    /** 多取一个字节判断输出有没有被截断，只把允许的长度交给页面。 */
    private static CommandOutcome runProcess(List<String> command, Duration timeout, int maxOutputBytes)
        throws IOException, InterruptedException, TimeoutException {
        ProcessBuilder builder = new ProcessBuilder(command);
        int probeLimit = maxOutputBytes + 1;
        ProcessSupport.CapturedOutput captured = ProcessSupport.captureUtf8(builder, timeout, probeLimit);
        String output = captured.output();
        byte[] utf8 = output.getBytes(StandardCharsets.UTF_8);
        boolean truncated = utf8.length > maxOutputBytes;
        if (truncated) {
            output = ProcessSupport.decode(Arrays.copyOf(utf8, maxOutputBytes));
        }
        return new CommandOutcome(captured.exitCode(), output, truncated);
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static long parseLongSafe(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException error) {
            log.debug("解析远程文件大小失败（{}）：{}", raw, error.getMessage());
            return 0L;
        }
    }

    /** 终端输出可能很长，错误提示只取第一条有内容的短消息。 */
    private static String firstMeaningfulLine(String text, String fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty() && !trimmed.startsWith("__PILOT_")) {
                return trimmed.length() > 240 ? trimmed.substring(0, 240) : trimmed;
            }
        }
        return fallback;
    }
}
