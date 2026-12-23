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
 * 服务端活跃运行防休眠守卫（跨平台支持 macOS / Linux / Windows）。
 *
 * <p>活跃运行数从 0 变为正数时优先通过 JDK 25 FFM 原生调用或平台命令（macOS {@code caffeinate}、
 * Linux {@code systemd-inhibit}、Windows {@code SetThreadExecutionState}）阻止系统空闲休眠；
 * 最后一个运行结束或服务关闭时立即释放，缺少工具或权限时静默降级不阻塞任务。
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

    /** 按目标操作系统生成防休眠命令；不支持的系统返回 empty 以优雅降级。 */
    static Optional<List<String>> resolveCommand(String osName, long pid) {
        if (HostOs.isMac(osName)) {
            if (pid <= 0) {
                return Optional.of(List.of(MAC_CAFFEINATE, "-i"));
            }
            return Optional.of(List.of(MAC_CAFFEINATE, "-i", "-w", Long.toString(pid)));
        }
        if (HostOs.isLinux(osName)) {
            return Optional.of(List.of(LINUX_SYSTEMD_INHIBIT, "--what=idle", "--mode=block", "--who=" + INHIBIT_WHO,
                "--why=" + INHIBIT_WHY, LINUX_HOLD_COMMAND));
        }
        if (HostOs.isWindows(osName)) {
            return Optional.of(List.of(WINDOWS_POWERSHELL, "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                "-Command", WINDOWS_KEEP_AWAKE_SCRIPT));
        }
        return Optional.empty();
    }

    /** 活跃运行数变化时同步防休眠状态：0 -> >0 获取，>0 -> 0 释放。 */
    public synchronized void onActiveRunsChanged(int activeRuns) {
        if (closed || !enabled) {
            return;
        }
        if (activeRuns <= 0) {
            releaseActive("活跃运行已清空");
            return;
        }
        if (active != null) {
            if (active.isAlive()) {
                return;
            }
            releaseActive("防休眠子进程已意外退出，准备重新获取");
        }
        if (unavailable) {
            return;
        }

        // 优先走原生 FFM 断言，避免额外拉起子进程
        if (allowNativeFfm) {
            Optional<PilotNativeSystem.AwakeResult> nativeAwake = PilotNativeSystem.acquireAwake();
            if (nativeAwake.isPresent() && nativeAwake.get().active()) {
                active = new NativeFfmAwakeHandle();
                log.debug("已通过 JDK 25 FFM 启用原生防休眠断言（backend={}）", nativeAwake.get().backend());
                return;
            }
        }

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

    @PreDestroy
    @Override
    public synchronized void close() {
        closed = true;
        releaseActive("服务端关闭");
    }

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

        @Override
        public void release() {
            try {
                process.getOutputStream().close();
            } catch (IOException e) {
                log.debug("关闭防休眠子进程标准输入时管道已断开：{}", e.getMessage());
            }
            if (gracefulStdinEof && waitForExit()) {
                return;
            }
            if (process.isAlive()) {
                process.destroy();
                if (!waitForExit() && process.isAlive()) {
                    process.destroyForcibly();
                }
            }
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
