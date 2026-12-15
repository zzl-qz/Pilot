package com.pilot.core.nativebridge;

import java.util.Map;
import java.util.Optional;

/**
 * 原生系统能力桥接（进程内防休眠断言与本机 TCP 端口占用进程探测）。
 */
public final class PilotNativeSystem {
    public record AwakeResult(boolean active, String backend) {
    }

    public record PortOccupant(boolean found, int port, long pid, String processName) {
    }

    private PilotNativeSystem() {
    }

    /** 申请系统防休眠断言（macOS IOKit / Windows kernel32 / Linux systemd-inhibit）。 */
    public static Optional<AwakeResult> acquireAwake() {
        return PilotNativeLibrary.call("sys.awake_acquire", Map.of())
            .map(d -> new AwakeResult(d.path("active").asBoolean(false), d.path("backend").asString("")));
    }

    /** 释放当前进程持有的原生防休眠断言。 */
    public static Optional<AwakeResult> releaseAwake() {
        return PilotNativeLibrary.call("sys.awake_release", Map.of())
            .map(d -> new AwakeResult(d.path("active").asBoolean(false), d.path("backend").asString("")));
    }

    /** 原生探测本机指定 TCP 端口的监听进程（零 {@code lsof}/{@code netstat} 文本解析）。 */
    public static Optional<PortOccupant> inspectPort(int port) {
        if (port < 1 || port > 65_535) {
            return Optional.empty();
        }
        return PilotNativeLibrary.call("sys.port_inspect", Map.of("port", port))
            .map(d -> new PortOccupant(d.path("found").asBoolean(false), d.path("port").asInt(port),
                d.path("pid").asLong(0L), d.path("process_name").asString("")));
    }
}
