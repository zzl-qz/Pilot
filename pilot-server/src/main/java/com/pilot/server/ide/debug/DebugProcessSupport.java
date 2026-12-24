package com.pilot.server.ide.debug;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.server.ide.debug.DebugAdapter.ProcessContext;
import com.pilot.server.ide.debug.DebugAdapterSupport.ConsoleRingBuffer;
import com.pilot.server.ide.debug.DebugAdapterSupport.EventDispatcher;
import com.pilot.server.ide.debug.DebugModels.ConsoleEntry;

import lombok.extern.slf4j.Slf4j;

/**
 * 调试子进程启动、回环端口分配、输出流泵送、连接重试与进程树销毁工具。
 */
@Slf4j
final class DebugProcessSupport {

    private static final int STDERR_TAIL_LIMIT = 2_000; // 启动错误尾部保留字符上限
    private static final long INITIAL_RETRY_DELAY_MS = 80L; // 连接探测初始退避间隔
    private static final long RETRY_DELAY_STEP_MS = 60L; // 连接探测退避步长
    private static final long MAX_RETRY_DELAY_MS = 300L; // 连接探测最大退避间隔

    private DebugProcessSupport() {
    }

    @FunctionalInterface
    interface RetryProbe<T> {
        T attempt() throws Exception;
    }

    /** 启动调试子进程并把 stdout/stderr 实时接入控制台缓冲、SSE 事件与启动错误尾部 */
    static ProcessContext launchProcessContext(String debugId, List<String> cmd, Path workdir, Map<String, String> env,
        StringBuilder stderrTail) {
        ConsoleRingBuffer console = new ConsoleRingBuffer(DebugAdapter.DEFAULT_CONSOLE_CAPACITY);
        EventDispatcher events = new EventDispatcher(debugId);
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(cmd);
            builder.directory(workdir.toFile());
            if (env != null && !env.isEmpty()) {
                builder.environment().putAll(env);
            }
            process = builder.start();
        } catch (IOException e) {
            throw new IllegalStateException("启动调试子进程失败: " + e.getMessage(), e);
        }

        // 分别读两个输出通道，控制台能区分来源，连接失败时也能带上错误输出。
        startOutputPump("pilot-dbg-" + debugId + "-out", process.getInputStream(),
            line -> emitConsole(console, events, "stdout", line));
        startOutputPump("pilot-dbg-" + debugId + "-err", process.getErrorStream(), line -> {
            emitConsole(console, events, "stderr", line);
            appendStderrTail(stderrTail, line);
        });
        return new ProcessContext(process, console, events);
    }

    /** 只留有限的启动错误供连接失败时查看，不能让后台进程一直往这里追加。 */
    private static void appendStderrTail(StringBuilder stderrTail, String line) {
        if (stderrTail == null) return;
        synchronized (stderrTail) {
            if (stderrTail.length() >= STDERR_TAIL_LIMIT) return;
            stderrTail.append(line).append('\n');
        }
    }

    static void emitConsole(ConsoleRingBuffer console, EventDispatcher events, String stream, String text) {
        ConsoleEntry entry = console.append(stream, text);
        events.emit("output", stream, null, null, Map.of("seq", entry.seq(), "stream", stream, "text", entry.text()));
    }

    /** 在本机回环地址分配一个临时空闲 TCP 端口 */
    static int allocateFreePort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("无法分配本地调试端口: " + e.getMessage(), e);
        }
    }

    /** 彻底销毁调试目标子进程及其全部后代进程，避免跨平台孤儿进程残留 */
    static void destroyProcessTree(Process process) {
        ProcessSupport.terminate(process);
    }

    /** 启动守护线程持续读取子进程输出流并转发给行处理器 */
    static Thread startOutputPump(String threadName, InputStream input, Consumer<String> onLine) {
        return Thread.ofPlatform().daemon(true).name(threadName).start(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    onLine.accept(line);
                }
            } catch (IOException e) {
                log.debug("调试输出流读取结束 ({}): {}", threadName, e.getMessage());
            }
        });
    }

    static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 带短退避重试的连接探测：子进程提前退出时立即失败，超时后附带最近错误详情 */
    static <T> T waitWithRetry(String label, int timeoutMs, Process proc, StringBuilder stderr, RetryProbe<T> probe) {
        long deadline = System.currentTimeMillis() + Math.max(500, timeoutMs);
        long delayMs = INITIAL_RETRY_DELAY_MS;
        Exception[] lastError = new Exception[1];
        while (System.currentTimeMillis() < deadline) {
            // 进程已经退出就不必再等端口，直接报告退出码和启动错误。
            ensureProcessAlive(label, proc, stderr);
            T result = attemptProbe(probe, lastError);
            if (result != null) return result;
            sleepQuietly(Math.min(delayMs, Math.max(20L, deadline - System.currentTimeMillis())));
            delayMs = Math.min(delayMs + RETRY_DELAY_STEP_MS, MAX_RETRY_DELAY_MS);
        }
        // 超时时把最近一次连接失败的原因也带上，方便分清是拒绝连接还是别的问题。
        Exception last = lastError[0];
        String detail = "timeout";
        if (last != null) {
            detail = last.getMessage() == null ? last.getClass().getSimpleName() : last.getMessage();
        }
        throw new IllegalStateException(label + " 连接超时（" + timeoutMs + "ms）: " + detail, last);
    }

    /** 只有自己启动的进程才能检查退出状态，连接外部进程时没有进程对象。 */
    private static void ensureProcessAlive(String label, Process proc, StringBuilder stderr) {
        if (proc == null || proc.isAlive()) return;
        String tail = stderr == null ? "" : stderr.toString().strip();
        throw new IllegalStateException(
            label + " 调试进程提前退出（exit=" + proc.exitValue() + "）" + (tail.isEmpty() ? "" : ": " + tail));
    }

    /** 调试端口可能还没就绪，暂存这次错误，下一轮仍可重试。 */
    private static <T> T attemptProbe(RetryProbe<T> probe, Exception[] lastError) {
        try {
            return probe.attempt();
        } catch (Exception e) {
            lastError[0] = e;
            return null;
        }
    }
}
