package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;

/**
 * 受管命令进程树工具：负责后代进程发现、Linux 僵尸态判定、分阶段温和/强制终止与输出线程汇合
 */
final class CommandTaskProcessTree {

    private static final Pattern ZOMBIE_STATE_PATTERN = Pattern.compile("State:\\s+Z(?:\\s.*)?"); // /proc/<pid>/status 僵尸状态行
    private static final long CHILD_FORCE_KILL_MILLIS = 500L; // 子进程温和退出宽限（毫秒）
    private static final long PARENT_DESTROY_MILLIS = 100L; // 父进程延迟终止起点（毫秒）
    private static final long PARENT_FORCE_KILL_MILLIS = 600L; // 父进程强制终止阈值（毫秒）
    private static final long FORCE_WAIT_SECONDS = 2L; // 强杀后等待退出秒数
    private static final long READER_WAIT_SECONDS = 2L; // 进程退出后等待读线程收尾秒数
    private static final long READER_RETRY_MILLIS = 500L; // 强关流后再等读线程退出的毫秒数

    private CommandTaskProcessTree() {
    }

    /**
     * 获取进程 PID；进程不存在或平台不支持时返回 null
     */
    static Long pid(Process process) {
        if (process == null) {
            return null;
        }
        try {
            return process.pid();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 发现并刷新当前任务的存活后代进程，同时回收已退出的短生命周期子进程
     */
    static void discoverDescendants(CommandTaskEntry entry) {
        Process process = entry.getProcess();
        if (process == null) {
            return;
        }
        // 先收录主进程的直接/间接后代，再顺着已登记后代向下续扫，防止父壳退出后漏追孤儿子进程
        process.descendants().forEach(handle -> remember(entry, handle));
        Iterator<Map.Entry<Long, CommandTaskEntry.TrackedProcess>> iterator =
            entry.getDescendants().entrySet().iterator();
        while (iterator.hasNext()) {
            CommandTaskEntry.TrackedProcess child = iterator.next().getValue();
            if (!child.isAlive()) {
                iterator.remove();
                continue;
            }
            child.getHandle().descendants().forEach(handle -> remember(entry, handle));
        }
    }

    static boolean hasLiveDescendants(CommandTaskEntry entry) {
        return entry.getDescendants().values().stream().anyMatch(CommandTaskEntry.TrackedProcess::isAlive);
    }

    /**
     * 按时间推进终止进程树：先停后代再停父进程，超过宽限期升级为强制终止
     */
    static void terminateStep(CommandTaskEntry entry) {
        // 先让子进程退，延迟 100ms 再停父进程，避免父 shell 先死导致子进程脱离进程树
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - entry.getStoppingAt());
        for (CommandTaskEntry.TrackedProcess child : entry.getDescendants().values()) {
            if (!child.isAlive()) {
                continue;
            }
            if (elapsed >= CHILD_FORCE_KILL_MILLIS) {
                child.getHandle().destroyForcibly();
            } else {
                child.getHandle().destroy();
            }
        }

        // 父进程宽限期满后升级强杀，保证不会卡在 STOPPING
        Process process = entry.getProcess();
        if (elapsed < PARENT_DESTROY_MILLIS || !process.isAlive()) return;
        if (elapsed >= PARENT_FORCE_KILL_MILLIS) {
            ProcessSupport.terminate(process);
        } else {
            process.destroy();
        }
    }

    /**
     * 立即强制终止整棵进程树并短时等待主进程退出
     */
    static void forceTerminateTree(CommandTaskEntry entry) {
        // 先刷新一遍后代再全部强杀，最后终止主进程并最多等 2 秒确认退出
        discoverDescendants(entry);
        entry.getDescendants().values().stream().filter(CommandTaskEntry.TrackedProcess::isAlive)
            .forEach(child -> child.getHandle().destroyForcibly());
        Process process = entry.getProcess();
        if (process == null) {
            return;
        }
        ProcessSupport.terminate(process);
        try {
            process.waitFor(FORCE_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 等待输出读取线程排空尾日志；超时时主动关闭输入流打破阻塞
     */
    static void awaitReader(CommandTaskEntry entry) {
        if (entry.getReader() == null) {
            return;
        }
        try {
            entry.getReader().get(READER_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            // 有后代进程仍占着 stdout 写端时读线程会一直卡在 read()，主动关流打破阻塞再给 500ms 收尾
            try {
                entry.getProcess().getInputStream().close();
            } catch (IOException ignored) {
                // 流可能已随进程退出关闭
            }
            try {
                entry.getReader().get(READER_RETRY_MILLIS, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // 超过宽限不再阻塞监控收尾
            }
        }
    }

    /**
     * 判定进程是否仍真实运行；Linux 容器下 PID 1 未回收的僵尸进程视为已退出，避免任务长期卡在 STOPPING
     */
    static boolean isProcessRunning(ProcessHandle handle) {
        if (!handle.isAlive()) return false;
        if (!HostOs.isLinux()) return handle.isAlive();
        try {
            String status = Files.readString(Path.of("/proc", Long.toString(handle.pid()), "status"));
            return !isZombieStatus(status);
        } catch (IOException | SecurityException ignored) {
            // 无 procfs 或无权读取时回退标准 ProcessHandle 判定，不把未知进程当成已退出
            return handle.isAlive();
        }
    }

    static boolean isZombieStatus(String status) {
        return status.lines().anyMatch(line -> ZOMBIE_STATE_PATTERN.matcher(line).matches());
    }

    // 登记存活的后代进程并记下其启动时间戳，供后续比对防 PID 复用误杀
    private static void remember(CommandTaskEntry entry, ProcessHandle handle) {
        Process process = entry.getProcess();
        Map<Long, CommandTaskEntry.TrackedProcess> descendants = entry.getDescendants();
        if (process == null || handle.pid() == process.pid() || descendants.containsKey(handle.pid())
            || !isProcessRunning(handle)) {
            return;
        }
        descendants.putIfAbsent(handle.pid(),
            new CommandTaskEntry.TrackedProcess(handle, handle.info().startInstant().orElse(null)));
    }
}
