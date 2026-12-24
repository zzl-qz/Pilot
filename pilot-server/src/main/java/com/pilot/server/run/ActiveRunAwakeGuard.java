package com.pilot.server.run;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.nativebridge.PilotNativeSystem;
import com.pilot.core.util.HostOs;

import lombok.extern.slf4j.Slf4j;

/**
 * 多个任务共用一次防休眠请求，直到最后一个任务结束才释放。
 * 先用系统原生接口，失败再试 macOS、Linux 或 Windows 的命令，实在用不了也让任务照常执行。
 */
@Component
@Slf4j
public class ActiveRunAwakeGuard implements AutoCloseable {

    private static final long STOP_WAIT_MILLIS = 500L; // 等待防休眠子进程退出的超时毫秒数
    private static final String MAC_CAFFEINATE = "caffeinate";
    private static final String LINUX_SYSTEMD_INHIBIT = "systemd-inhibit";
    private static final String LINUX_HOLD_COMMAND = "cat";
    private static final String WINDOWS_POWERSHELL = "powershell.exe";
    private static final String INHIBIT_WHO = "Pilot";
    private static final String INHIBIT_WHY = "Pilot active agent run";
    // 使用无符号十进制常量避免 Windows PowerShell 5.1 将 0x80000001 解析为负 Int32 导致类型转换失败
    private static final String WINDOWS_KEEP_AWAKE_SCRIPT = "Add-Type -Namespace Pilot -Name Power -MemberDefinition "
        + "'[DllImport(\"kernel32.dll\")] public static extern uint SetThreadExecutionState(uint esFlags);'; "
        + "[Pilot.Power]::SetThreadExecutionState([uint32]2147483649) | Out-Null; "
        + "try { [Console]::In.ReadLine() | Out-Null } "
        + "finally { [Pilot.Power]::SetThreadExecutionState([uint32]2147483648) | Out-Null }";

    /** 便于单测注入的防休眠子进程句柄抽象。 */
    interface InhibitorHandle {
        boolean isAlive();

        void release();
    }

    /** 便于单测注入的防休眠子进程启动器抽象。 */
    @FunctionalInterface
    interface InhibitorStarter {
        InhibitorHandle start(List<String> command, boolean gracefulStdinEof) throws IOException;
    }

    private final boolean enabled; // 是否启用防休眠守卫
    private final String osName; // 目标操作系统名称
    private final long pid; // 当前 JVM 进程号（macOS caffeinate -w 使用）
    private final InhibitorStarter starter; // 防休眠子进程启动器
    private final boolean allowNativeFfm; // 是否允许优先尝试原生 FFM 防休眠接口
    private InhibitorHandle active; // 当前持有的防休眠句柄
    private boolean unavailable; // 平台不支持或命令缺失后的熔断标记
    private boolean closed; // 服务停机关闭标记

    @Autowired
    public ActiveRunAwakeGuard(@Value("${pilot.awake.enabled:true}") boolean enabled) {
        this(enabled, HostOs.name(), ProcessHandle.current().pid(), ActiveRunAwakeGuard::startSystemProcess, true);
    }

    ActiveRunAwakeGuard(boolean enabled, String osName, long pid, InhibitorStarter starter) {
        this(enabled, osName, pid, starter, false);
    }

    private ActiveRunAwakeGuard(boolean enabled, String osName, long pid, InhibitorStarter starter,
        boolean allowNativeFfm) {
        this.enabled = enabled;
        this.osName = osName == null ? "" : osName;
        this.pid = pid;
        this.starter = starter == null ? ActiveRunAwakeGuard::startSystemProcess : starter;
        this.allowNativeFfm = allowNativeFfm;
    }

    /** 单测或显式关闭场景使用的空实现：绝不拉起任何系统进程。 */
    public static ActiveRunAwakeGuard noop() {
        return new ActiveRunAwakeGuard(false, "", 0L, (command, gracefulStdinEof) -> {
            throw new IllegalStateException("空实现防休眠守卫不应启动系统进程");
        });
    }

    /** 按操作系统选防休眠命令，没有合适命令就跳过。 */
    static Optional<List<String>> resolveCommand(String osName, long pid) {
        if (HostOs.isMac(osName)) {
            // 拿得到服务进程号就让 caffeinate 跟着它退出，服务意外停止也不会一直阻止休眠。
            if (pid <= 0) {
                return Optional.of(List.of(MAC_CAFFEINATE, "-i"));
            }
            return Optional.of(List.of(MAC_CAFFEINATE, "-i", "-w", Long.toString(pid)));
        }
        if (HostOs.isLinux(osName)) {
            // 用等待读取输入的 cat 撑住这段时间，服务关闭管道后它就会退出。
            return Optional.of(List.of(LINUX_SYSTEMD_INHIBIT, "--what=idle", "--mode=block", "--who=" + INHIBIT_WHO,
                "--why=" + INHIBIT_WHY, LINUX_HOLD_COMMAND));
        }
        if (HostOs.isWindows(osName)) {
            // 脚本要等到输入结束才能撤掉防休眠请求，运行期间不需要弹出窗口。
            return Optional.of(List.of(WINDOWS_POWERSHELL, "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                "-Command", WINDOWS_KEEP_AWAKE_SCRIPT));
        }
        return Optional.empty();
    }

    /** 有任务在跑就保留现有请求，发现进程提前退出则尝试补上。 */
    public synchronized void onActiveRunsChanged(int activeRuns) {
        if (closed || !enabled) {
            return;
        }
        if (activeRuns <= 0) {
            releaseActive("活跃运行已清空");
            return;
        }
        if (active != null && active.isAlive()) return;
        if (active != null) releaseActive("防休眠子进程已意外退出，准备重新获取");
        if (unavailable) return;

        // 系统原生接口能用就不用再启动一个进程。
        if (tryAcquireNativeFfm()) return;

        Optional<List<String>> command = resolveCommand(osName, pid);
        if (command.isEmpty()) {
            unavailable = true;
            log.debug("当前系统（{}）无内置防休眠命令，已跳过服务端防休眠守卫", osName);
            return;
        }
        boolean gracefulStdinEof = !HostOs.isMac(osName);
        try {
            active = starter.start(command.get(), gracefulStdinEof);
            log.debug("已启用活跃运行防休眠守卫（command={}）", command.get().getFirst());
        } catch (IOException | RuntimeException e) {
            unavailable = true;
            log.warn("无法启用系统防休眠守卫（已优雅降级，不影响任务执行）：{}", e.getMessage());
        }
    }

    synchronized boolean isHolding() {
        return active != null && active.isAlive();
    }

    /** 先标记服务已关闭，后续即便收到运行数变化也不要重新阻止休眠。 */
    @PreDestroy
    @Override
    public synchronized void close() {
        closed = true;
        releaseActive("服务端关闭");
    }

    /** 系统原生接口确实生效了才算成功，否则还可以试平台命令。 */
    private boolean tryAcquireNativeFfm() {
        if (!allowNativeFfm) return false;
        Optional<PilotNativeSystem.AwakeResult> nativeAwake = PilotNativeSystem.acquireAwake();
        if (nativeAwake.isEmpty() || !nativeAwake.get().active()) return false;
        active = new NativeFfmAwakeHandle();
        log.debug("已通过 JDK 25 FFM 启用原生防休眠断言（backend={}）", nativeAwake.get().backend());
        return true;
    }

    /** 先摘掉当前记录，再尝试释放，避免下一次又去释放同一个。 */
    private void releaseActive(String reason) {
        if (active == null) {
            return;
        }
        InhibitorHandle handle = active;
        active = null;
        try {
            handle.release();
            log.debug("已释放活跃运行防休眠守卫（{}）", reason);
        } catch (RuntimeException e) {
            log.debug("释放防休眠守卫时忽略异常：{}", e.getMessage());
        }
    }

    /** 防休眠进程可能一直跟着任务运行，丢弃输出避免管道塞满。 */
    private static InhibitorHandle startSystemProcess(List<String> command, boolean gracefulStdinEof)
        throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        return new SystemProcessHandle(process, gracefulStdinEof);
    }

    private static class SystemProcessHandle implements InhibitorHandle {
        private final Process process; // 防休眠子进程句柄
        private final boolean gracefulStdinEof; // 是否优先通过关闭 stdin EOF 优雅退出

        private SystemProcessHandle(Process process, boolean gracefulStdinEof) {
            this.process = process;
            this.gracefulStdinEof = gracefulStdinEof;
        }

        @Override
        public boolean isAlive() {
            return process.isAlive();
        }

        /** 先关输入，让等输入的程序自行清理，超时才终止进程。 */
        @Override
        public void release() {
            try {
                process.getOutputStream().close();
            } catch (IOException e) {
                log.debug("关闭防休眠子进程标准输入时管道已断开：{}", e.getMessage());
            }
            if (gracefulStdinEof && waitForExit()) return;
            if (!process.isAlive()) return;
            process.destroy();
            if (!waitForExit() && process.isAlive()) process.destroyForcibly();
        }

        private boolean waitForExit() {
            try {
                return process.waitFor(STOP_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return !process.isAlive();
            }
        }
    }

    private static class NativeFfmAwakeHandle implements InhibitorHandle {
        private volatile boolean held = true; // 本句柄是否仍逻辑持有原生断言

        /** 本地还留着记录时，也得向系统确认防休眠请求仍然有效。 */
        @Override
        public boolean isAlive() {
            if (!held) {
                return false;
            }
            return PilotNativeSystem.awakeStatus().map(PilotNativeSystem.AwakeResult::active).orElse(false);
        }

        @Override
        public void release() {
            if (held) {
                held = false;
                PilotNativeSystem.releaseAwake();
            }
        }
    }
}
