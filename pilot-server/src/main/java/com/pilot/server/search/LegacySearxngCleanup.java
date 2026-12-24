package com.pilot.server.search;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.store.PilotDataDir;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 清理旧版 Pilot 启动并遗留的本机 SearXNG 进程：
 * 当前版本改用进程内 Rust 搜索引擎，不再启动外部 SearXNG；Pilot 启停时自动结束受管遗留进程，避免端口占用与进程驻留。
 */
@Slf4j
class LegacySearxngCleanup {

    private static final String PID_FILE = "searxng.pid";
    private static final String LAUNCH_MARKER = "searxng-run";
    private static final String MODULE_MARKER = "searx.webapp";

    private final Set<Path> managedRoots; // Pilot 托管的旧版 SearXNG 数据根目录集合
    private final Set<Path> sourceDirs; // 识别受管进程所用的源码目录集合

    LegacySearxngCleanup(WebSearchProperties properties, PilotDataDir dataDir) {
        this(discoverManagedRoots(Checks.isNotNull(dataDir, "PilotDataDir 不能为空")),
            discoverSourceDirs(Checks.isNotNull(properties, "搜索默认配置不能为空"), dataDir));
    }

    LegacySearxngCleanup(Set<Path> managedRoots, Set<Path> sourceDirs) {
        this.managedRoots = Checks.isNotNull(managedRoots, "托管根目录集合不能为空");
        this.sourceDirs = Checks.isNotNull(sourceDirs, "源码目录集合不能为空");
    }

    /** 结束旧版 Pilot 托管、由指定源码目录启动的 SearXNG 进程；用户自建或其他程序进程不会命中 */
    boolean terminateIfPresent(InetSocketAddress address) {
        if (address == null || sourceDirs.isEmpty()) {
            return false;
        }
        List<ProcessHandle> targets = findManagedProcesses();
        if (targets.isEmpty()) {
            deleteStalePidFiles();
            return false;
        }

        // 先温和终止主进程与子进程，超时未退出时再强制结束
        log.info("检测到旧版 Pilot 遗留的本机 SearXNG 进程（{} 个），正在结束", targets.size());
        List<ProcessHandle> descendants = descendants(targets);
        for (ProcessHandle target : targets) {
            target.destroy();
        }
        for (ProcessHandle child : descendants) {
            if (child.isAlive()) {
                child.destroy();
            }
        }
        // 进程退出后端口还可能被占用，确认这两项都没问题再让新服务接手。
        boolean stopped = waitUntilStopped(address, targets, Duration.ofSeconds(4));
        if (!stopped) {
            List<ProcessHandle> remaining = targets.stream().filter(ProcessHandle::isAlive).toList();
            descendants(remaining).forEach(ProcessHandle::destroyForcibly);
            remaining.forEach(ProcessHandle::destroyForcibly);
            stopped = waitUntilStopped(address, targets, Duration.ofSeconds(2));
        }

        deleteStalePidFiles();
        if (stopped) {
            log.info("旧版本机 SearXNG 已清理，后续由进程内原生搜索引擎接管");
        } else {
            log.warn("旧版本机 SearXNG 未能完全退出，请在任务管理器确认端口 {} 的占用进程", address.getPort());
        }
        return stopped;
    }

    /** 只找 Pilot 以前拉起的搜索服务，不能单凭进程名决定关掉谁。 */
    private List<ProcessHandle> findManagedProcesses() {
        List<ProcessHandle> targets = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        long currentPid = ProcessHandle.current().pid();
        // 先从 Java 能读到的启动命令中查找，排除 Pilot 当前进程。
        for (ProcessHandle handle : ProcessHandle.allProcesses().toList()) {
            if (handle.pid() == currentPid) {
                continue;
            }
            if (matchesManagedProcess(handle) && seen.add(handle.pid())) {
                targets.add(handle);
            }
        }
        if (!targets.isEmpty()) {
            return targets;
        }

        // Windows 上 ProcessHandle.Info 可能不提供命令行，回退到系统进程列表以避免漏检遗留进程
        for (ProcessRecord record : operatingSystemProcesses()) {
            if (record.getPid() == currentPid || !seen.add(record.getPid())) {
                continue;
            }
            if (matchesManaged(record.getCommandLine())) {
                ProcessHandle.of(record.getPid()).filter(ProcessHandle::isAlive).ifPresent(targets::add);
            }
        }
        return targets;
    }

    /** 不同平台能提供的进程信息不同，把能读到的命令和参数拼起来再认。 */
    private boolean matchesManagedProcess(ProcessHandle handle) {
        if (handle == null) {
            return false;
        }
        StringBuilder command = new StringBuilder();
        handle.info().command().ifPresent(value -> command.append(value).append(' '));
        handle.info().commandLine().ifPresent(value -> command.append(value).append(' '));
        handle.info().arguments().ifPresent(args -> {
            for (String arg : args) {
                command.append(arg).append(' ');
            }
        });
        return matchesManaged(command.toString());
    }

    private boolean matchesManaged(String commandLine) {
        return !commandLine.isBlank() && sourceDirs.stream().anyMatch(source -> matchesCommand(commandLine, source));
    }

    /** Java 读不到完整命令行时，从系统进程列表补查进程号和启动参数。 */
    private static String captureOperatingSystemProcesses() {
        try {
            ProcessBuilder builder;
            if (HostOs.isWindows()) {
                String script = "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; "
                    + "Get-CimInstance Win32_Process | ForEach-Object { "
                    + "if ($_.CommandLine) { \"$($_.ProcessId)`t$($_.CommandLine)\" } }";
                // PowerShell 的编码命令需要 UTF-16LE，输出则统一交给 Java 按 UTF-8 读取。
                String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
                builder =
                    new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded);
            } else {
                // 让 ps 打印完整命令，路径被截短就没法确认是不是我们的进程。
                builder = new ProcessBuilder("ps", "-axww", "-o", "pid=,command=");
            }
            ProcessSupport.CapturedOutput captured =
                ProcessSupport.captureStdoutUtf8(builder, Duration.ofSeconds(8), 4_000_000);
            return captured.exitCode() == 0 ? captured.output() : "";
        } catch (IOException e) {
            log.debug("读取系统进程列表失败：{}", e.getMessage());
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (TimeoutException e) {
            log.debug("读取系统进程列表超时");
            return "";
        }
    }

    private static List<ProcessRecord> operatingSystemProcesses() {
        List<ProcessRecord> processes = new ArrayList<>();
        for (String line : captureOperatingSystemProcesses().split("\\R")) {
            ProcessRecord record = parseProcessRecord(line);
            if (record != null) processes.add(record);
        }
        return processes;
    }

    /** 一行里只有开头的数字是进程号，后面的命令可能包含空格。 */
    private static ProcessRecord parseProcessRecord(String line) {
        String trimmed = line.replace("\uFEFF", "").stripLeading();
        int end = 0;
        while (end < trimmed.length() && Character.isDigit(trimmed.charAt(end))) {
            end++;
        }
        if (end == 0 || end == trimmed.length()) return null;
        String command = trimmed.substring(end).strip();
        if (command.isEmpty()) return null;
        try {
            return new ProcessRecord(Long.parseLong(trimmed.substring(0, end)), command);
        } catch (NumberFormatException ignored) {
            // 非进程行（标题、空行或系统报错）直接跳过
            return null;
        }
    }

    /** 判断命令行是否来自指定 Pilot 托管源码目录下的 SearXNG，避免误杀其他 Python 进程 */
    static boolean matchesCommand(String commandLine, Path source) {
        if (commandLine == null || commandLine.isBlank() || source == null) {
            return false;
        }
        String normalizedSource = normalize(source.toAbsolutePath().normalize().toString());
        String command = normalize(commandLine);
        return !normalizedSource.isEmpty() && containsPath(command, normalizedSource)
            && (command.contains(LAUNCH_MARKER) || command.contains(MODULE_MARKER));
    }

    /** 判断命令里出现的路径是不是要找的目录，不能把相似前缀也认进来。 */
    private static boolean containsPath(String command, String normalizedSource) {
        int from = 0;
        while (from <= command.length() - normalizedSource.length()) {
            int index = command.indexOf(normalizedSource, from);
            if (index < 0) {
                return false;
            }
            int end = index + normalizedSource.length();
            if (end == command.length()) {
                return true;
            }
            // 目录名后面应该是路径分隔符、引号或空白，不能接着其他名字。
            char next = command.charAt(end);
            if (next == '/' || next == '"' || next == '\'' || Character.isWhitespace(next)) {
                return true;
            }
            from = index + 1;
        }
        return false;
    }

    private static String normalize(String value) {
        return value.replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    /** 从源码启动和安装后启动使用的数据目录可能不同，两处都要找。 */
    private static Set<Path> discoverManagedRoots(PilotDataDir dataDir) {
        Set<Path> roots = new LinkedHashSet<>();
        Path repo = SourceLayout.serverRoot(SourceLayout.workingDirectory());
        if (repo != null) {
            roots.add(SourceLayout.localData(repo).resolve("searxng").toAbsolutePath().normalize());
        }
        roots.add(dataDir.file("searxng").toAbsolutePath().normalize());
        return roots;
    }

    /** 旧服务既可能来自内置安装，也可能从配置指定的源码位置运行。 */
    private static Set<Path> discoverSourceDirs(WebSearchProperties properties, PilotDataDir dataDir) {
        Set<Path> sources = new LinkedHashSet<>();
        for (Path root : discoverManagedRoots(dataDir)) {
            sources.add(root.resolve("src"));
        }
        if (!properties.home().isBlank()) {
            sources.add(Path.of(properties.home()).toAbsolutePath().normalize());
        }
        Path bundled = Path.of(System.getProperty("user.dir", "."), "runtime", "searxng").toAbsolutePath().normalize();
        if (Files.isRegularFile(bundled.resolve("searx").resolve("webapp.py"))) {
            sources.add(bundled);
        }
        return sources;
    }

    /** 父进程退出后子进程可能还在监听端口，提前找出它们。 */
    private static List<ProcessHandle> descendants(List<ProcessHandle> targets) {
        List<ProcessHandle> children = new ArrayList<>();
        for (ProcessHandle target : targets) {
            try {
                target.descendants().forEach(children::add);
            } catch (RuntimeException e) {
                log.debug("读取旧版 SearXNG 子进程失败：{}", e.getMessage());
            }
        }
        return children;
    }

    /** 进程退出和端口释放都确认过了，才能认定旧服务已经停好。 */
    private static boolean waitUntilStopped(InetSocketAddress address, List<ProcessHandle> targets, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!LocalSearchRuntime.portOpen(address) && targets.stream().noneMatch(ProcessHandle::isAlive)) {
                return true;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        // 进程有可能在最后一次休眠期间退出，超时前再看一眼。
        return !LocalSearchRuntime.portOpen(address) && targets.stream().noneMatch(ProcessHandle::isAlive);
    }

    private void deleteStalePidFiles() {
        for (Path root : managedRoots) {
            try {
                Files.deleteIfExists(root.resolve(PID_FILE));
            } catch (IOException e) {
                log.debug("清理旧版 SearXNG PID 文件失败：{}", e.getMessage());
            }
        }
    }

    @Getter
    private static class ProcessRecord {
        private final long pid; // 操作系统进程号
        private final String commandLine; // 进程完整启动命令行

        ProcessRecord(long pid, String commandLine) {
            this.pid = pid;
            this.commandLine = commandLine;
        }
    }
}
