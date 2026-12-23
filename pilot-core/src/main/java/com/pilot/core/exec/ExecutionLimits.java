package com.pilot.core.exec;

import com.pilot.kit.util.Checks;

/**
 * 单次命令的资源上限：LOCAL 后端落实超时与输出上限，容器/OS 沙箱补充强制内存、CPU 与进程数配额。
 */
public record ExecutionLimits(long timeoutSeconds, int maxOutputBytes, int memoryMb, double cpus, int pidsLimit) {

    public static final int DEFAULT_TIMEOUT_SECONDS = 600;
    public static final int DEFAULT_MEMORY_MB = 2_048;
    public static final double DEFAULT_CPUS = 2.0;
    public static final int DEFAULT_PIDS = 512;
    public static final int MIN_MEMORY_MB = 64;
    public static final int MIN_PIDS = 8;

    public ExecutionLimits {
        Checks.isTrue(maxOutputBytes >= 1_024, "maxOutputBytes 不能小于 1024");
        Checks.isTrue(memoryMb >= MIN_MEMORY_MB, "memoryMb 不能小于 " + MIN_MEMORY_MB);
        Checks.isTrue(cpus > 0, "cpus 必须大于 0");
        Checks.isTrue(pidsLimit >= MIN_PIDS, "pidsLimit 不能小于 " + MIN_PIDS);
    }

    public static ExecutionLimits defaults() {
        return new ExecutionLimits(DEFAULT_TIMEOUT_SECONDS, 200_000, DEFAULT_MEMORY_MB, DEFAULT_CPUS, DEFAULT_PIDS);
    }

    public ExecutionLimits withTimeoutSeconds(long seconds) {
        return new ExecutionLimits(seconds, maxOutputBytes, memoryMb, cpus, pidsLimit);
    }
}
