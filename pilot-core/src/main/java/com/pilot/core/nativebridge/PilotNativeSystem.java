package com.pilot.core.nativebridge;

import java.util.Map;
import java.util.Optional;

/**
 * 原生系统能力桥接：进程内防休眠断言、本机 TCP 端口占用进程探测与 POSIX 信号投递
 */
public final class PilotNativeSystem {

    public record AwakeResult(boolean active, String backend) {
    }

    public record PortOccupant(boolean found, int port, long pid, String processName) {
    }

    public record SignalResult(boolean supported, boolean delivered, boolean signaledGroup) {
    }

    private PilotNativeSystem() {
    }

    /**
     * 申请系统防休眠断言（macOS IOKit / Windows 专用保活线程 kernel32 / Linux systemd-inhibit，带引用计数）
     */
    public static Optional<AwakeResult> acquireAwake() {
        return PilotNativeLibrary.call("sys.awake_acquire", Map.of())
                .map(d -> new AwakeResult(d.path("active").asBoolean(false), d.path("backend").asString("")));
    }

    /**
     * 查询当前防休眠断言是否仍存活（Linux 会实际探测子进程是否意外退出）
     */
    public static Optional<AwakeResult> awakeStatus() {
        return PilotNativeLibrary.call("sys.awake_status", Map.of())
                .map(d -> new AwakeResult(d.path("active").asBoolean(false), d.path("backend").asString("")));
    }

    /**
     * 释放一次原生防休眠引用计数（归零时释放系统断言）
     */
    public static Optional<AwakeResult> releaseAwake() {
        return PilotNativeLibrary.call("sys.awake_release", Map.of())
                .map(d -> new AwakeResult(d.path("active").asBoolean(false), d.path("backend").asString("")));
    }

    /**
     * 原生探测本机指定 TCP 端口的监听进程（零 lsof / netstat 文本解析）
     */
    public static Optional<PortOccupant> inspectPort(int port) {
        if (port < 1 || port > 65_535) {
            return Optional.empty();
        }
        return PilotNativeLibrary.call("sys.port_inspect", Map.of("port", port)).map(d -> new PortOccupant(
                d.path("found").asBoolean(false),
                d.path("port").asInt(port),
                d.path("pid").asLong(0L),
                d.path("process_name").asString("")));
    }

    /**
     * 进程内直接通过 POSIX 系统调用发送信号与判定 PGID（零 ps / kill 子进程开销）
     */
    public static Optional<SignalResult> signalProcess(long pid, String signal, boolean groupIfLeader,
                                                       boolean onlyIfGroupLeader) {
        if (pid <= 1 || signal == null || signal.isBlank() || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> req = Map.of(
                "pid", pid,
                "signal", signal,
                "group_if_leader", groupIfLeader,
                "only_if_group_leader", onlyIfGroupLeader);
        return PilotNativeLibrary.call("sys.signal_process", req).map(d -> new SignalResult(
                d.path("supported").asBoolean(false),
                d.path("delivered").asBoolean(false),
                d.path("signaled_group").asBoolean(false)));
    }
}
