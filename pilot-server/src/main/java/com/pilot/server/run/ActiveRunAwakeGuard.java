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
 * 服务端活跃运行防休眠守卫（跨平台：macOS / Linux / Windows）。
 *
 * <p>当进程内存在至少 1 个活跃 Agent 运行时阻止系统空闲休眠，最后一个运行结束或服务停机时立刻释放：
 * <ul>
 *   <li>macOS：使用 {@code caffeinate -i -w <pid>} 阻止系统空闲休眠（允许息屏，且随 JVM 退出自动释放）；</li>
 *   <li>Linux：使用 {@code systemd-inhibit --what=idle --mode=block ... cat} 通过 stdin 管道保活，
 *       释放或 JVM 异常终止时管道 EOF 自动退出释放锁；</li>
 *   <li>Windows：使用 {@code powershell.exe} 调用 {@code kernel32!SetThreadExecutionState} 设置
 *       {@code ES_CONTINUOUS | ES_SYSTEM_REQUIRED} 并阻塞等待 stdin EOF，在 {@code finally} 中恢复状态；</li>
 *   <li>极简容器/无权限/缺少系统工具时记录一次提示并优雅降级，绝不阻塞或中断正常任务。</li>
 * </ul>
 */
@Component
@Slf4j
public class ActiveRunAwakeGuard implements AutoCloseable {
    private static final long STOP_WAIT_MILLIS = 500L;
    private static final String MAC_CAFFEINATE = "caffeinate";
    private static final String LINUX_SYSTEMD_INHIBIT = "systemd-inhibit";
    private static final String LINUX_HOLD_COMMAND = "cat";
    private static final String WINDOWS_POWERSHELL = "powershell.exe";
    private static final String INHIBIT_WHO = "Pilot";
    private static final String INHIBIT_WHY = "Pilot active agent run";
    // 使用无符号十进制常量避免 Windows PowerShell 5.1 将 0x80000001 解析为负 Int32 导致类型转换失败。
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

    private final boolean enabled;
    private final String osName;
    private final long pid;
    private final InhibitorStarter starter;
    private final boolean allowNativeFfm;
    private InhibitorHandle active;
    private boolean unavailable;
    private boolean closed;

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
            throw new IllegalStateException("noop guard must not start inhibitor processes");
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
        if (allowNativeFfm) {
            var nativeAwake = PilotNativeSystem.acquireAwake();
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

    private static final class SystemProcessHandle implements InhibitorHandle {
        private final Process process;
        private final boolean gracefulStdinEof;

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

    private static final class NativeFfmAwakeHandle implements InhibitorHandle {
        private volatile boolean held = true;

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
