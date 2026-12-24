package com.pilot.core.runtime.bootstrap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 启动引导子进程执行器：提供有界输出捕获、超时中止与进程树回收
 * <p>
 * 供 JEP 458 源码直启编译，须保持零外部依赖，仅使用 JDK 内置 API。
 */
final class BootstrapProcess {

    private static final int MAX_OUTPUT_BYTES = 4 * 1024 * 1024; // 单次捕获子进程输出上限（4 MiB）
    private static final int READER_BUFFER_BYTES = 8192; // 输出流读取缓冲区大小
    private static final long READER_JOIN_MS = 1000L; // 等待输出读取线程收尾上限（毫秒）

    private BootstrapProcess() {
    }

    /**
     * 子进程执行结果：退出码与有界 UTF-8 输出
     */
    record Execution(int code, String output) {
    }

    /**
     * 继承当前控制台 IO 执行命令，非零退出码时直接抛出 IOException
     */
    static void run(List<String> command, Path directory, Map<String, String> env, Duration timeout) throws Exception {
        Execution result = execute(command, directory, env, timeout, true);
        if (result.code() != 0) {
            throw new IOException("环境准备命令失败，请查看上方构建输出；未继续启动应用");
        }
    }

    /**
     * 执行外部命令并在退出、超时或 JVM 关闭时回收整个子进程树
     */
    static Execution execute(List<String> command, Path directory, Map<String, String> env, Duration timeout,
                             boolean inherit) throws Exception {
        // 1. 构造并启动子进程，非继承模式下立即关闭子进程标准输入避免阻塞
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(directory.toFile())
                .redirectErrorStream(true);
        builder.environment().putAll(env);
        if (inherit) {
            builder.inheritIO();
        }
        Process child = builder.start();
        if (!inherit) {
            child.getOutputStream().close();
        }

        // 2. 注册 JVM 退出清理钩子，并启动虚拟线程排空子进程输出（最多保留 4 MiB）
        Thread cleanup = new Thread(() -> {
            child.descendants().forEach(ProcessHandle::destroy);
            child.destroy();
        });
        Runtime.getRuntime().addShutdownHook(cleanup);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = inherit ? null : Thread.startVirtualThread(() -> drainBoundedOutput(child, output));

        // 3. 等待进程完成或超时，结束前确保回收所有残留子进程与钩子
        try {
            boolean finished = child.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                throw new IOException("环境准备命令超时");
            }
            if (reader != null) {
                reader.join(READER_JOIN_MS);
            }
            synchronized (output) {
                return new Execution(child.exitValue(), output.toString(StandardCharsets.UTF_8));
            }
        } finally {
            child.descendants().forEach(ProcessHandle::destroy);
            child.destroyForcibly();
            if (reader != null) {
                reader.interrupt();
            }
            try {
                Runtime.getRuntime().removeShutdownHook(cleanup);
            } catch (IllegalStateException e) {
                // JVM 正在退出，由已注册的钩子完成本进程的子进程清理
            }
        }
    }

    // 持续排空子进程标准输出，避免管道写满把子进程憋死锁，但超过 4 MiB 的部分静默丢弃
    private static void drainBoundedOutput(Process child, ByteArrayOutputStream output) {
        try (InputStream input = child.getInputStream()) {
            byte[] bytes = new byte[READER_BUFFER_BYTES];
            int count;
            while ((count = input.read(bytes)) != -1) {
                appendBounded(output, bytes, count);
            }
        } catch (IOException e) {
            // 进程取消或超时会关闭管道，直接结束读取
        }
    }

    private static void appendBounded(ByteArrayOutputStream output, byte[] bytes, int count) {
        synchronized (output) {
            if (output.size() + count > MAX_OUTPUT_BYTES) return;
            output.write(bytes, 0, count);
        }
    }
}
