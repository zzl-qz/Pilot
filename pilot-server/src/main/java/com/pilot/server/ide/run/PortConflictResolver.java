package com.pilot.server.ide.run;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.nativebridge.PilotNativeSystem;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台本机端口占用探测与安全释放服务（macOS / Linux 优先 lsof、Linux 缺 lsof 时降级 ss，Windows 使用 netstat + taskkill），
 * 并提供多框架启动日志端口冲突提取，支持在控制台一键释放冲突端口并重启。
 */
@Service
@Slf4j
public class PortConflictResolver {

    private static final int MIN_USER_PORT = 1_024; // 允许操作的最小用户端口
    private static final int MAX_PORT = 65_535; // 允许操作的最大端口号
    private static final Duration CMD_TIMEOUT = Duration.ofSeconds(4); // 端口查询/终止命令超时上限

    private static final Pattern SPRING_PORT_CONFLICT =
        Pattern.compile("(?:Web server failed to start\\.\\s*)?Port\\s+(\\d{2,5})\\s+(?:was\\s+)?already\\s+in\\s+use",
            Pattern.CASE_INSENSITIVE); // Spring Boot 端口冲突日志模式
    private static final Pattern EADDRINUSE_PORT = Pattern.compile(
        "(?:EADDRINUSE|Address already in use)[^\\r\\n]{0,80}?[: ](\\d{2,5})\\b", Pattern.CASE_INSENSITIVE); // Node/Python/Go 冲突模式
    private static final Pattern VITE_PORT_IN_USE =
        Pattern.compile("Port\\s+(\\d{2,5})\\s+is\\s+(?:already\\s+)?in\\s+use", Pattern.CASE_INSENSITIVE); // Vite 冲突模式
    private static final List<Pattern> CONFLICT_PATTERNS =
        List.of(SPRING_PORT_CONFLICT, VITE_PORT_IN_USE, EADDRINUSE_PORT); // 端口冲突日志按优先级匹配的正则集合
    private static final Pattern LINUX_SS_USER = Pattern.compile("\"([^\"]+)\",pid=(\\d+)"); // Linux ss 进程名与 PID 匹配模式
    private static final Pattern WIN_NETSTAT_LINE =
        Pattern.compile("^\\s*TCP\\s+\\S+:(\\d{1,5})\\s+\\S+\\s+LISTENING\\s+(\\d+)\\s*$", Pattern.CASE_INSENSITIVE); // Windows netstat 监听行
    private static final Pattern LINE_BREAK = Pattern.compile("\\R"); // 跨平台换行拆分

    @FunctionalInterface
    interface CommandRunner {
        CommandOutput run(List<String> command) throws IOException;
    }

    @Getter
    static class CommandOutput {
        private final int exitCode; // 命令退出码
        private final String stdout; // 捕获的标准输出

        CommandOutput(int exitCode, String stdout) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
        }
    }

    public record PortOccupant(int port, long pid, String processName, boolean selfProcess) {
    }

    public record PortReleaseResult(int port, boolean released, long pid, String processName, String message) {
    }

    private final CommandRunner runner; // 系统命令执行器（单测可替换）
    private final boolean windows; // 当前是否按 Windows 协议执行
    private final boolean linux; // 当前是否为 Linux 平台（无 lsof 时降级 ss）
    private final long selfPid; // Pilot 自身进程 PID（受保护禁止自杀）
    private final boolean allowNativeFfm; // 是否优先走本机 FFM 探测通道

    public PortConflictResolver() {
        this(PortConflictResolver::execSystemCommand, HostOs.isWindows(), HostOs.isLinux(),
            ProcessHandle.current().pid(), true);
    }

    PortConflictResolver(CommandRunner runner, boolean windows, long selfPid) {
        this(runner, windows, !windows && HostOs.isLinux(), selfPid, false);
    }

    PortConflictResolver(CommandRunner runner, boolean windows, boolean linux, long selfPid) {
        this(runner, windows, linux, selfPid, false);
    }

    private PortConflictResolver(CommandRunner runner, boolean windows, boolean linux, long selfPid,
        boolean allowNativeFfm) {
        this.runner = Checks.isNotNull(runner, "runner 不能为空");
        this.windows = windows;
        this.linux = linux;
        this.selfPid = selfPid;
        this.allowNativeFfm = allowNativeFfm;
    }

    /** 从 Spring Boot / Node / Vite / Python / Go 等启动日志中提取被占用的端口号。 */
    public static Optional<Integer> detectConflictingPort(String logText) {
        if (logText == null || logText.isBlank()) {
            return Optional.empty();
        }
        for (Pattern pattern : CONFLICT_PATTERNS) {
            Matcher matcher = pattern.matcher(logText);
            if (!matcher.find()) continue;
            int port = parseValidPort(matcher.group(1));
            if (port > 0) return Optional.of(port);
        }
        return Optional.empty();
    }

    /** 探测监听指定本地 TCP 端口的进程信息。 */
    public Optional<PortOccupant> inspectPort(int port) {
        validateUserPort(port);
        var nativeInfo = allowNativeFfm ? PilotNativeSystem.inspectPort(port)
            : Optional.<PilotNativeSystem.PortOccupant>empty();
        if (nativeInfo.isPresent()) return toNativeOccupant(port, nativeInfo.get());
        try {
            return windows ? inspectWindowsPort(port) : inspectPosixPort(port);
        } catch (IOException error) {
            log.warn("探测本机端口 {} 占用进程失败：{}", port, error.getMessage());
            return Optional.empty();
        }
    }

    /** 查到监听信息还得有有效进程号，后面也要靠它判断是不是 Pilot 自己。 */
    private Optional<PortOccupant> toNativeOccupant(int port, PilotNativeSystem.PortOccupant info) {
        if (!info.found() || info.pid() <= 0L) return Optional.empty();
        String name = info.processName() == null || info.processName().isBlank() ? "unknown" : info.processName();
        return Optional.of(new PortOccupant(port, info.pid(), name, info.pid() == selfPid));
    }

    /** 安全释放占用指定本地 TCP 端口的外部进程（严禁终止系统 PID<=1 或 Pilot 自身服务端进程）。 */
    public PortReleaseResult releasePort(int port) {
        validateUserPort(port);
        Optional<PortOccupant> found = inspectPort(port);
        if (found.isEmpty()) {
            return new PortReleaseResult(port, true, -1L, "", "端口 " + port + " 当前未被占用，可直接启动");
        }
        PortOccupant occupant = found.get();
        // 即使用户要求释放端口，也不能停掉当前服务或系统的 1 号进程。
        if (occupant.selfProcess() || occupant.pid() <= 1L) {
            return new PortReleaseResult(port, false, occupant.pid(), occupant.processName(),
                "端口 " + port + " 由受保护进程（" + occupant.processName() + ", PID=" + occupant.pid() + "）占用，拒绝终止");
        }
        // 先试系统原生接口，平台不支持时才改用外部命令。
        Optional<PortReleaseResult> nativeRelease =
            allowNativeFfm && !windows ? tryNativePosixRelease(port, occupant) : Optional.empty();
        if (nativeRelease.isPresent()) return nativeRelease.get();
        try {
            List<String> killCmd = windows ? List.of("taskkill", "/PID", String.valueOf(occupant.pid()), "/T", "/F")
                : List.of("kill", "-TERM", String.valueOf(occupant.pid()));
            CommandOutput killOut = runner.run(killCmd);
            // 这里看的是发送信号的命令有没有成功，不是在等目标进程退出。
            if (killOut.getExitCode() != 0 && !windows) {
                killOut = runner.run(List.of("kill", "-KILL", String.valueOf(occupant.pid())));
            }
            if (killOut.getExitCode() == 0) {
                return new PortReleaseResult(port, true, occupant.pid(), occupant.processName(),
                    "已释放端口 " + port + "（已终止 " + occupant.processName() + " PID=" + occupant.pid() + "）");
            }
            return new PortReleaseResult(port, false, occupant.pid(), occupant.processName(),
                "终止进程 PID=" + occupant.pid() + " 失败（exit=" + killOut.getExitCode() + "），请手动关闭后重试");
        } catch (IOException error) {
            return new PortReleaseResult(port, false, occupant.pid(), occupant.processName(),
                "释放端口 " + port + " 失败：" + error.getMessage());
        }
    }

    /** 原生接口不支持时返回空，实际尝试过却失败时则把失败原因交回去。 */
    private Optional<PortReleaseResult> tryNativePosixRelease(int port, PortOccupant occupant) {
        var term = PilotNativeSystem.signalProcess(occupant.pid(), "TERM", false, false);
        if (term.isEmpty() || !term.get().supported()) {
            return Optional.empty();
        }
        boolean delivered = term.get().delivered();
        // 只有 TERM 没送达才补发强制信号。
        if (!delivered) {
            delivered = PilotNativeSystem.signalProcess(occupant.pid(), "KILL", false, false)
                .map(PilotNativeSystem.SignalResult::delivered).orElse(false);
        }
        if (delivered) {
            return Optional.of(new PortReleaseResult(port, true, occupant.pid(), occupant.processName(),
                "已释放端口 " + port + "（已终止 " + occupant.processName() + " PID=" + occupant.pid() + "）"));
        }
        return Optional.of(new PortReleaseResult(port, false, occupant.pid(), occupant.processName(),
            "终止进程 PID=" + occupant.pid() + " 失败，请手动关闭后重试"));
    }

    /** 只看正在监听的 TCP 端口，已经建立的连接不算占用者；Linux 缺 lsof 或未查到时降级用 ss。 */
    private Optional<PortOccupant> inspectPosixPort(int port) throws IOException {
        IOException lsofError = null;
        try {
            Optional<PortOccupant> occupant = inspectPosixLsof(port);
            if (occupant.isPresent()) return occupant;
        } catch (IOException error) {
            if (!linux) throw error;
            lsofError = error;
            log.debug("Linux 执行 lsof 探测端口 {} 失败，降级使用 ss：{}", port, error.getMessage());
        }
        return linux ? inspectLinuxSsPort(port, lsofError) : Optional.empty();
    }

    private Optional<PortOccupant> inspectPosixLsof(int port) throws IOException {
        CommandOutput out = runner.run(List.of("lsof", "-nP", "-iTCP:" + port, "-sTCP:LISTEN", "-F", "pc"));
        if (out.getExitCode() != 0 || out.getStdout().isBlank()) return Optional.empty();
        return parsePosixLsof(port, out.getStdout(), selfPid);
    }

    /** 精简 Linux 容器可能未安装 lsof，降级用 ss -ltnp 查询监听进程。 */
    private Optional<PortOccupant> inspectLinuxSsPort(int port, IOException lsofError) throws IOException {
        try {
            CommandOutput out = runner.run(List.of("ss", "-ltnp", "sport", "=", ":" + port));
            if (out.getExitCode() != 0 || out.getStdout().isBlank()) return Optional.empty();
            return parseLinuxSs(port, out.getStdout(), selfPid);
        } catch (IOException ssError) {
            if (lsofError != null) {
                ssError.addSuppressed(lsofError);
                throw ssError;
            }
            log.debug("Linux 降级执行 ss 探测端口 {} 失败：{}", port, ssError.getMessage());
            return Optional.empty();
        }
    }

    /** 解析 Linux ss -ltnp 输出中的 users:(("proc",pid=123,...)) 片段，取首个有效监听进程。 */
    static Optional<PortOccupant> parseLinuxSs(int port, String output, long selfPid) {
        if (output == null || output.isBlank()) return Optional.empty();
        Matcher matcher = LINUX_SS_USER.matcher(output);
        while (matcher.find()) {
            long pid = parsePidOrNegative(matcher.group(2));
            if (pid <= 0) continue;
            String name = matcher.group(1).strip();
            return Optional.of(new PortOccupant(port, pid, name.isEmpty() ? "unknown" : name, pid == selfPid));
        }
        return Optional.empty();
    }

    /** lsof 用 p 行给出进程号、c 行给出名称，取第一组能识别的结果。 */
    static Optional<PortOccupant> parsePosixLsof(int port, String output, long selfPid) {
        long pid = -1L;
        String name = "";
        for (String line : LINE_BREAK.split(output)) {
            if (line.startsWith("p") && pid < 0) {
                pid = parsePidOrNegative(line.substring(1));
            } else if (line.startsWith("c") && pid > 0 && name.isEmpty()) {
                name = line.substring(1).strip();
                break;
            }
        }
        if (pid <= 0) return Optional.empty();
        return Optional.of(new PortOccupant(port, pid, name.isEmpty() ? "unknown" : name, pid == selfPid));
    }

    private static long parsePidOrNegative(String raw) {
        try {
            return Long.parseLong(raw.strip());
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    /** Windows 先从连接表里查 PID，再单独查这个进程叫什么。 */
    private Optional<PortOccupant> inspectWindowsPort(int port) throws IOException {
        CommandOutput netstat = runner.run(List.of("netstat", "-ano", "-p", "TCP"));
        if (netstat.getExitCode() != 0 || netstat.getStdout().isBlank()) {
            return Optional.empty();
        }
        Optional<Long> pidOpt = parseWindowsNetstatPid(port, netstat.getStdout());
        if (pidOpt.isEmpty()) {
            return Optional.empty();
        }
        long pid = pidOpt.get();
        String procName = queryWindowsProcessName(pid);
        return Optional.of(new PortOccupant(port, pid, procName, pid == selfPid));
    }

    /** 核对完整端口号，查 80 时不能把 8080 也选中。 */
    static Optional<Long> parseWindowsNetstatPid(int port, String output) {
        for (String line : LINE_BREAK.split(output)) {
            Matcher matcher = WIN_NETSTAT_LINE.matcher(line);
            if (!matcher.matches() || parseValidPort(matcher.group(1)) != port) continue;
            long pid = parseWindowsPid(matcher.group(2), line);
            if (pid > 0) return Optional.of(pid);
        }
        return Optional.empty();
    }

    private static long parseWindowsPid(String raw, String line) {
        try {
            return Long.parseLong(raw.strip());
        } catch (NumberFormatException error) {
            log.debug("解析 Windows netstat PID 失败（行={}）：{}", line, error.getMessage());
            return -1L;
        }
    }

    /** 进程可能已经退出，查不到名称时仍保留刚才的 PID 供用户核对。 */
    private String queryWindowsProcessName(long pid) {
        try {
            CommandOutput out = runner.run(List.of("tasklist", "/FI", "PID eq " + pid, "/FO", "CSV", "/NH"));
            if (out.getExitCode() != 0 || out.getStdout().isBlank()) return "PID " + pid;
            String parsed = parseCsvFirstCell(out.getStdout());
            return parsed.isEmpty() ? "PID " + pid : parsed;
        } catch (IOException error) {
            log.debug("查询 Windows 进程名失败（pid={}）：{}", pid, error.getMessage());
            return "PID " + pid;
        }
    }

    private static String parseCsvFirstCell(String stdout) {
        String firstLine = LINE_BREAK.split(stdout.strip())[0];
        if (!firstLine.startsWith("\"")) return "";
        int endQuote = firstLine.indexOf('"', 1);
        return endQuote > 1 ? firstLine.substring(1, endQuote) : "";
    }

    private static void validateUserPort(int port) {
        Checks.isTrue(port >= MIN_USER_PORT && port <= MAX_PORT,
            "仅允许操作用户端口范围 " + MIN_USER_PORT + "–" + MAX_PORT);
    }

    private static int parseValidPort(String raw) {
        try {
            int p = Integer.parseInt(raw.strip());
            return p >= MIN_USER_PORT && p <= MAX_PORT ? p : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /** 外部命令超时按探测失败处理，线程被中断则把取消信号传回上层。 */
    private static CommandOutput execSystemCommand(List<String> command) throws IOException {
        try {
            ProcessSupport.CapturedOutput captured =
                ProcessSupport.captureUtf8(new ProcessBuilder(command), CMD_TIMEOUT, 2 * 1024 * 1024);
            return new CommandOutput(captured.exitCode(), captured.output());
        } catch (TimeoutException timeout) {
            return new CommandOutput(-1, "");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("执行端口探测命令被中断", error);
        }
    }
}
