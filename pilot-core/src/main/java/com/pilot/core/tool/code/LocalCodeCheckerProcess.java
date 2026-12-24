package com.pilot.core.tool.code;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.HostOs;

import lombok.Getter;

/**
 * 本地代码检查器子进程与命令构造工具：负责跨平台可执行文件解析、超时有界捕获与中断安全清理
 */
final class LocalCodeCheckerProcess {

    static final long FAST_TIMEOUT_SECONDS = 25; // 快速单文件/单包检查器默认超时秒数
    static final long BUILD_TIMEOUT_SECONDS = 60; // 重型构建检查器默认超时秒数
    static final String TIMEOUT_SENTINEL = "__PILOT_CHECKER_TIMEOUT__"; // 自定义 runner 约定的超时哨兵文本

    private static final boolean WINDOWS = HostOs.isWindows(); // 当前宿主是否为 Windows
    private static final int MAX_CAPTURE_BYTES = 512 * 1024; // 子进程输出最大捕获字节数
    private static final long TIMEOUT_DRAIN_JOIN_MILLIS = 50; // 超时终止后等待输出线程收尾的毫秒数

    /**
     * 子进程执行结果快照
     */
    @Getter
    static class ProcessOutcome {

        private final int exitCode; // 进程退出码
        private final String output; // 合并后的标准输出与错误输出
        private final boolean timedOut; // 是否因超出预算被中止

        ProcessOutcome(int exitCode, String output, boolean timedOut) {
            this.exitCode = exitCode;
            this.output = output;
            this.timedOut = timedOut;
        }
    }

    private LocalCodeCheckerProcess() {
    }

    static boolean onPath(String name) {
        return resolveOnPath(name) != null;
    }

    static Path resolveOnPath(String name) {
        String path = ExecutablePath.inherited(System.getenv());
        if (path == null || path.isBlank()) {
            return null;
        }
        return ExecutablePath.executableCandidates(ExecutablePath.directories(path), name, WINDOWS)
                .filter(Files::isRegularFile).findFirst().orElse(null);
    }

    /** 构造 mvnw/gradlew 包装脚本命令：Windows 走 cmd /c，类 Unix 缺可执行位时自动用 sh 兜底 */
    static List<String> buildWrapperCommand(Path wrapper, List<String> args) {
        List<String> cmd = new ArrayList<>();

        // Windows 必须套 cmd /c 才能可靠执行 .cmd/.bat 包装脚本
        if (WINDOWS) {
            cmd.add("cmd");
            cmd.add("/c");
            cmd.add(wrapper.toAbsolutePath().toString());
            cmd.addAll(args);
            return List.copyOf(cmd);
        }

        // macOS/Linux 上如果仓库检出丢了 +x 权限，自动加 sh 启动避免 Permission denied
        if (Files.isExecutable(wrapper)) {
            cmd.add(wrapper.toAbsolutePath().toString());
        } else {
            cmd.add("sh");
            cmd.add(wrapper.toAbsolutePath().toString());
        }
        cmd.addAll(args);
        return List.copyOf(cmd);
    }

    /** 构造绝对路径可执行命令，Windows 下对 .cmd/.bat 自动补 cmd /c */
    static List<String> buildExecutableCommand(Path executable, List<String> args) {
        String name = executable.getFileName().toString().toLowerCase(Locale.ROOT);
        List<String> cmd = new ArrayList<>();
        if (WINDOWS && (name.endsWith(".cmd") || name.endsWith(".bat"))) {
            cmd.add("cmd");
            cmd.add("/c");
        }
        cmd.add(executable.toAbsolutePath().toString());
        cmd.addAll(args);
        return List.copyOf(cmd);
    }

    static List<String> buildPathCommand(String binary, List<String> args, boolean customRunner) {
        Path resolved = WINDOWS && !customRunner ? resolveOnPath(binary) : null;
        if (resolved != null) return buildExecutableCommand(resolved, args);
        List<String> cmd = new ArrayList<>();
        cmd.add(binary);
        cmd.addAll(args);
        return List.copyOf(cmd);
    }

    static String runProcess(Path directory, List<String> command, long timeoutSeconds) {
        ProcessOutcome outcome = runProcessOutcomeMillis(directory, command, TimeUnit.SECONDS.toMillis(timeoutSeconds));
        return outcome.isTimedOut() ? TIMEOUT_SENTINEL : outcome.getOutput();
    }

    /** 在指定毫秒超时内启动并等待检查子进程，捕获有界合并输出，超时或中断时安全清理整棵进程树 */
    static ProcessOutcome runProcessOutcomeMillis(Path directory, List<String> command, long timeoutMillis) {
        Process process = null;
        try {
            // 1. 构造子进程并按项目 JDK/Lombok 规则调整环境变量与命令行
            ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile())
                    .redirectErrorStream(true);
            List<String> effective = LocalCodeCheckerJvmSupport.prepareProcessEnvironmentAndCommand(
                    directory, command, builder.environment());
            if (!effective.equals(command)) {
                builder.command(effective);
            }
            process = builder.start();
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // 进程可能已立即退出
            }

            // 2. 启动虚拟线程有界读取输出并在指定毫秒预算内等待结束
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            InputStream stream = process.getInputStream();
            Thread drainer = Thread.ofVirtual().start(() -> drainBounded(stream, buffer));
            boolean finished = process.waitFor(Math.max(1L, timeoutMillis), TimeUnit.MILLISECONDS);
            if (!finished) {
                terminateProcessSafely(process);
                drainer.join(TIMEOUT_DRAIN_JOIN_MILLIS);
                return new ProcessOutcome(-1, "", true);
            }
            drainer.join(5000);
            return new ProcessOutcome(process.exitValue(), ProcessSupport.decode(buffer.toByteArray()), false);
        } catch (IOException e) {
            return new ProcessOutcome(-1, "ERROR: 无法启动检查器进程: " + e.getMessage(), false);
        } catch (InterruptedException e) {
            if (process != null) {
                terminateProcessSafely(process);
            }
            Thread.currentThread().interrupt();
            return new ProcessOutcome(-1, "", false);
        }
    }

    /**
     * 清理子进程树前临时清除中断位，避免 Windows taskkill 或 POSIX ps 清理命令被自身中断导致孤儿进程残留
     */
    private static void terminateProcessSafely(Process process) {
        // 先暂存并清掉当前线程的中断状态，防止清理进程树本身抛 InterruptedException 提前夭折
        boolean interrupted = Thread.interrupted();
        try {
            ProcessSupport.terminate(process);
            try {
                process.waitFor(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        } finally {
            // 清理完务必恢复中断位，不破坏上层取消语义
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void drainBounded(InputStream stream, ByteArrayOutputStream buffer) {
        try {
            byte[] bytes = ProcessSupport.readBoundedBytes(stream, MAX_CAPTURE_BYTES);
            buffer.write(bytes);
        } catch (IOException ignored) {
            // 进程被终止时流会关闭，忽略即可
        }
    }
}
