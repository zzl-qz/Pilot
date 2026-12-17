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
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.store.PilotDataDir;

import lombok.extern.slf4j.Slf4j;

/**
 * 清理旧版 Pilot 启动并遗留的本机 SearXNG 进程。
 *
 * <p>当前版本改用进程内 Rust 搜索引擎，不再启动外部 SearXNG；但升级前遗留的受管进程仍可能占用本机搜索端口。
 * 它不归用户自建服务管理，Pilot 启动和退出时都应结束它，避免脱离 Pilot 生命周期继续驻留。
 */
@Slf4j
final class LegacySearxngCleanup {
    private static final String PID_FILE = "searxng.pid";
    private static final String LAUNCH_MARKER = "searxng-run";
    private static final String MODULE_MARKER = "searx.webapp";

    private final Set<Path> managedRoots;
    private final Set<Path> sourceDirs;

    LegacySearxngCleanup(WebSearchProperties properties, PilotDataDir dataDir) {
        this(discoverManagedRoots(dataDir), discoverSourceDirs(properties, dataDir));
    }

    LegacySearxngCleanup(Set<Path> managedRoots, Set<Path> sourceDirs) {
        this.managedRoots = managedRoots;
        this.sourceDirs = sourceDirs;
    }

    /**
     * 结束旧版 Pilot 托管、由指定 source 启动的 SearXNG 进程；用户自建或其他程序的进程不会命中。
     *
     * @return 是否找到并结束了受管遗留进程
     */
    boolean terminateIfPresent(InetSocketAddress address) {
        if (address == null || sourceDirs.isEmpty()) {
            return false;
        }
        List<ProcessHandle> targets = findManagedProcesses();
        if (targets.isEmpty()) {
            deleteStalePidFiles();
            return false;
        }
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

    private List<ProcessHandle> findManagedProcesses() {
        List<ProcessHandle> targets = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        long currentPid = ProcessHandle.current().pid();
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

        // Windows 上 ProcessHandle.Info 可能不提供命令行；回退到系统进程列表，否则旧版遗留进程识别不到。
        for (ProcessRecord record : operatingSystemProcesses()) {
            if (record.pid() == currentPid || !seen.add(record.pid())) {
                continue;
            }
            if (matchesManaged(record.commandLine())) {
                ProcessHandle.of(record.pid()).filter(ProcessHandle::isAlive).ifPresent(targets::add);
            }
        }
        return targets;
    }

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

    private static String captureOperatingSystemProcesses() {
        try {
            ProcessBuilder builder;
            if (HostOs.isWindows()) {
                String script = "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; "
                    + "Get-CimInstance Win32_Process | ForEach-Object { "
                    + "if ($_.CommandLine) { \"$($_.ProcessId)`t$($_.CommandLine)\" } }";
                String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
                builder =
                    new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded);
            } else {
                builder = new ProcessBuilder("ps", "-axww", "-o", "pid=,command=");
            }
            var captured = ProcessSupport.captureStdoutUtf8(builder, Duration.ofSeconds(8), 4_000_000);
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
            String trimmed = line.replace("\uFEFF", "").stripLeading();
            int end = 0;
            while (end < trimmed.length() && Character.isDigit(trimmed.charAt(end))) {
                end++;
            }
            if (end == 0 || end == trimmed.length()) {
                continue;
            }
            try {
                long pid = Long.parseLong(trimmed.substring(0, end));
                String command = trimmed.substring(end).strip();
                if (!command.isEmpty()) {
                    processes.add(new ProcessRecord(pid, command));
                }
            } catch (NumberFormatException ignored) {
                // 非进程行（标题、空行或系统报错）直接跳过
            }
        }
        return processes;
    }

    private record ProcessRecord(long pid, String commandLine) {
    }

    /** 判断命令行是否来自指定 Pilot 托管源码目录下的 SearXNG，避免误杀其他 Python 进程。 */
    static boolean matchesCommand(String commandLine, Path source) {
        if (commandLine == null || commandLine.isBlank() || source == null) {
            return false;
        }
        String normalizedSource = normalize(source.toAbsolutePath().normalize().toString());
        String command = normalize(commandLine);
        return !normalizedSource.isEmpty() && containsPath(command, normalizedSource)
            && (command.contains(LAUNCH_MARKER) || command.contains(MODULE_MARKER));
    }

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

    private static Set<Path> discoverManagedRoots(PilotDataDir dataDir) {
        Set<Path> roots = new LinkedHashSet<>();
        Path repo = SourceLayout.serverRoot(SourceLayout.workingDirectory());
        if (repo != null) {
            roots.add(SourceLayout.localData(repo).resolve("searxng").toAbsolutePath().normalize());
        }
        roots.add(dataDir.file("searxng").toAbsolutePath().normalize());
        return roots;
    }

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
}
