package com.pilot.core.exec;

import com.pilot.core.nativebridge.PilotNativeSystem;
import com.pilot.core.util.HostOs;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 跨平台子进程树终止与中断信号投递器：Windows 辅以 taskkill /T /F 清理整棵进程树，
 * POSIX 由深到浅投递后代及其独立进程组（优先 Rust FFM 原生调用，缺失时回退 ps/kill）。
 */
final class ProcessTreeTerminator {

    private static final boolean WINDOWS = HostOs.isWindows(); // 缓存当前是否 Windows 平台，用于区分 taskkill 与 POSIX 信号

    private ProcessTreeTerminator() {
    }

    /**
     * 强制终止进程及其全部后代进程；单条失败不阻断其余清理，并执行二次扫尾防孙进程逃逸
     */
    static void terminate(Process process) {
        if (process == null) {
            return;
        }
        long pid = safePid(process);
        List<ProcessHandle> descendants = snapshotDescendants(process);
        forceKillDescendants(descendants, pid);
        forceKillRootGroup(pid);
        try {
            process.toHandle().destroyForcibly();
        } catch (RuntimeException ignored) {
            process.destroyForcibly();
        }

        // 二次扫尾，防止信号竞态期间新派生的孙进程逃逸
        List<ProcessHandle> stragglers = snapshotDescendants(process);
        if (!stragglers.isEmpty()) {
            forceKillDescendants(stragglers, pid);
        }
    }

    /**
     * 先温和请求进程树退出并等待 grace，超时后仍有残留则强制清零
     */
    static void terminateGracefully(Process process, Duration grace) {
        if (process == null) {
            return;
        }
        long pid = safePid(process);
        List<ProcessHandle> descendants = snapshotDescendants(process);
        for (int i = descendants.size() - 1; i >= 0; i--) {
            ProcessHandle handle = descendants.get(i);
            long childPid = handle.pid();
            if (!WINDOWS && childPid > 1 && childPid != pid) {
                signalPosixProcessGroupIfLeader(childPid, "-TERM");
            }
            try {
                handle.destroy();
            } catch (RuntimeException ignored) {
                // 子进程可能已退出
            }
        }
        if (!WINDOWS && pid > 0) {
            signalPosixProcessGroupIfLeader(pid, "-TERM");
        }
        try {
            process.destroy();
        } catch (RuntimeException ignored) {
            // 忽略已退出进程
        }

        if (awaitGracefulExit(process, descendants, grace)) return;
        terminate(process);
        forceKillDescendants(descendants, pid);
    }

    /** 针对根进程做平台级强杀：Windows 调 taskkill /T /F 扫全树，POSIX 向独立进程组发 SIGKILL */
    private static void forceKillRootGroup(long pid) {
        if (pid <= 0) return;
        if (WINDOWS) {
            runBestEffort(List.of("taskkill", "/PID", Long.toString(pid), "/T", "/F"));
        } else {
            signalPosixProcessGroupIfLeader(pid, "-KILL");
        }
    }

    /** 在宽限期内等待主进程及全部后代自然退出，任一超时或被中断返回 false 转入强杀 */
    private static boolean awaitGracefulExit(Process process, List<ProcessHandle> descendants, Duration grace) {
        if (grace == null || grace.isNegative() || grace.isZero()) return false;
        long deadline = System.nanoTime() + grace.toNanos();
        try {
            return process.waitFor(grace) && waitDescendantsExit(descendants, process, deadline);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 向运行中的子进程及其后代投递 SIGINT（Ctrl+C）；Windows 返回 false，由调用方回退写入 \u0003
     */
    static boolean sendInterrupt(Process process) {
        if (process == null || !process.isAlive() || WINDOWS) {
            return false;
        }
        // 严禁给 PID<=1 或 Pilot 自身发信号，避免误杀当前服务进程
        long selfPid = ProcessHandle.current().pid();
        long pid = safePid(process);
        if (pid <= 1 || pid == selfPid) {
            return false;
        }

        // 由深到浅先向子/孙进程发 SIGINT，再发给主进程（若为独立进程组首进程则顺带发给整组）
        boolean delivered = false;
        List<ProcessHandle> descendants = snapshotDescendants(process);
        for (int i = descendants.size() - 1; i >= 0; i--) {
            long childPid = descendants.get(i).pid();
            if (childPid > 1 && childPid != selfPid && childPid != pid) {
                delivered |= sendPosixSignal(childPid, "INT", false, false);
            }
        }
        delivered |= sendPosixSignal(pid, "INT", true, false);
        return delivered;
    }

    /** 容错抓取当前可见的后代进程列表，受限环境不支持枚举时返回空列表 */
    private static List<ProcessHandle> snapshotDescendants(Process process) {
        try {
            return process.descendants().toList();
        } catch (RuntimeException ignored) {
            // 受限环境、测试桩或并发退出时可能不支持枚举后代
            return List.of();
        }
    }

    /** 倒序由叶子节点向根节点逐个强杀后代，防止父进程先死后子进程被托管成孤儿 */
    private static void forceKillDescendants(List<ProcessHandle> descendants, long rootPid) {
        for (int i = descendants.size() - 1; i >= 0; i--) {
            ProcessHandle handle = descendants.get(i);
            long childPid = handle.pid();
            if (!WINDOWS && childPid > 1 && childPid != rootPid) {
                signalPosixProcessGroupIfLeader(childPid, "-KILL");
            }
            try {
                handle.destroyForcibly();
            } catch (RuntimeException ignored) {
                // 子进程可能已退出
            }
            if (WINDOWS && childPid > 0 && childPid != rootPid && handle.isAlive()) {
                runBestEffort(List.of("taskkill", "/PID", Long.toString(childPid), "/T", "/F"));
            }
        }
    }

    /** 每 25ms 轮询一次直到初始快照和动态新查到的后代全部退出，或耗尽宽限期 */
    private static boolean waitDescendantsExit(List<ProcessHandle> initial, Process process, long deadlineNanos)
            throws InterruptedException {
        while (true) {
            boolean anyAlive = initial.stream().anyMatch(ProcessHandle::isAlive)
                    || snapshotDescendants(process).stream().anyMatch(ProcessHandle::isAlive);
            if (!anyAlive) {
                return true;
            }
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0) {
                return false;
            }
            Thread.sleep(Math.min(25L, remainingMs));
        }
    }

    /** 容错获取子进程 PID，部分测试桩或不支持的句柄返回 -1 */
    private static long safePid(Process process) {
        try {
            return process.pid();
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    /**
     * 仅当目标进程自己是独立 PGID 首进程（且不等于 Pilot 自身 PGID）时才发进程组信号，防止误伤自身
     */
    private static void signalPosixProcessGroupIfLeader(long pid, String signal) {
        if (pid <= 1 || pid == ProcessHandle.current().pid()) {
            return;
        }
        sendPosixSignal(pid, signal, true, true);
    }

    /**
     * 优先通过 Rust FFM 直接调用 POSIX getpgid/kill，缺失原生库时回退外部 ps/kill
     */
    private static boolean sendPosixSignal(long pid, String rawSignal, boolean groupIfLeader,
            boolean onlyIfGroupLeader) {
        String normalized = rawSignal.startsWith("-") ? rawSignal.substring(1) : rawSignal;
        var nativeRes = PilotNativeSystem.signalProcess(pid, normalized, groupIfLeader, onlyIfGroupLeader);
        if (nativeRes.isPresent() && nativeRes.get().supported()) return nativeRes.get().delivered();
        String flag = "-" + normalized;
        if (!groupIfLeader) return runBestEffort(List.of("kill", flag, Long.toString(pid)));
        if (isIndependentPosixGroupLeader(pid)) return runBestEffort(List.of("kill", flag, "-" + pid));
        if (onlyIfGroupLeader) return false;
        return runBestEffort(List.of("kill", flag, Long.toString(pid)));
    }

    /** 通过 ps 核对目标 PID 是否等于自身 PGID 且与 Pilot 不在同一进程组 */
    private static boolean isIndependentPosixGroupLeader(long pid) {
        long selfPid = ProcessHandle.current().pid();
        if (pid <= 1 || pid == selfPid) {
            return false;
        }
        String pgid = readSingleLineCommand(List.of("ps", "-o", "pgid=", "-p", Long.toString(pid)));
        if (!Long.toString(pid).equals(pgid)) {
            return false;
        }
        String selfPgid = readSingleLineCommand(List.of("ps", "-o", "pgid=", "-p", Long.toString(selfPid)));
        return !pgid.equals(selfPgid);
    }

    /** 限时 1 秒跑一条短查询命令（如 ps）并读取首段文本，超时或失败一律返回空串 */
    private static String readSingleLineCommand(List<String> command) {
        Process p = null;
        try {
            // 立刻关闭 stdin 并设 1 秒硬超时，避免辅助查询反过来卡死清理线程
            p = new ProcessBuilder(command).redirectErrorStream(true).start();
            p.getOutputStream().close();
            if (!p.waitFor(1, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "";
            }
            return ProcessSupport.decode(ProcessSupport.readBoundedBytes(p.getInputStream(), 256)).strip();
        } catch (IOException | RuntimeException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) {
                p.destroyForcibly();
            }
            return "";
        }
    }

    /** 限时 2 秒尽力执行一条清理命令（kill / taskkill），丢弃输出并静默吞掉启动异常 */
    private static boolean runBestEffort(List<String> command) {
        Process p = null;
        try {
            // 丢弃 stdout/stderr 避免为短命清理命令开多余管道，超时 2 秒直接强杀
            p = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            p.getOutputStream().close();
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException | RuntimeException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) {
                p.destroyForcibly();
            }
            return false;
        }
    }
}
