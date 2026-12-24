package com.pilot.core.exec;

import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 本机子进程执行后端：落实环境变量过滤、工作目录、超时、输出字节上限与进程树清理。
 * 本后端不限制文件系统读写或网络边界，诊断与界面统一标注为 ExecutionIsolation.LOCAL。
 */
public class LocalExecutionBackend implements ExecutionBackend {

    private final EnvironmentSanitizer sanitizer; // 子进程环境变量过滤器

    public LocalExecutionBackend(EnvironmentSanitizer sanitizer) {
        this.sanitizer = sanitizer == null ? EnvironmentSanitizer.defaults() : sanitizer;
    }

    @Override
    public String id() {
        return "local";
    }

    @Override
    public ExecutionIsolation isolation() {
        return ExecutionIsolation.LOCAL;
    }

    @Override
    public boolean available() {
        return true;
    }

    @Override
    public String unavailableReason() {
        return "";
    }

    /** 直接在本机启动受控子进程，完成过滤后的环境注入、输出捕获和超时整树终止 */
    @Override
    public ExecutionResult run(ExecutionRequest request) {
        ProcessBuilder builder = new ProcessBuilder(request.argv());
        builder.directory(request.workdir().toFile());
        builder.redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        env.clear();
        env.putAll(sanitizer.merge(System.getenv(), request.env()));

        // 1. 启动子进程并处理可选 stdin 载荷
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            return ExecutionResult.failure(id(), isolation(), "无法启动命令：" + e.getMessage());
        }
        writeOrCloseStdin(process, request.stdin());

        // 2. 并发排空并有界捕获合并输出，等待执行结束或超时终止进程树
        CompletableFuture<Captured> output = CompletableFuture.supplyAsync(
                () -> read(process.getInputStream(), request.limits().maxOutputBytes()),
                task -> Thread.ofVirtual().start(task));
        boolean finished;
        try {
            long timeout = request.limits().timeoutSeconds();
            finished = timeout <= 0 || process.waitFor(timeout, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ProcessSupport.terminate(process);
            return ExecutionResult.failure(id(), isolation(), "命令执行被中断");
        }
        if (!finished) {
            ProcessSupport.terminate(process);
            Captured captured = await(output, process);
            return new ExecutionResult(-1, captured.getText(), true, captured.isTruncated(), id(), isolation(), "");
        }
        Captured captured = await(output, process);
        return new ExecutionResult(process.exitValue(), captured.getText(), false, captured.isTruncated(), id(),
                isolation(), "");
    }

    /** 输出本机执行后端的脱敏配置摘要 */
    @Override
    public List<String> describe(ExecutionRequest request) {
        List<String> lines = new ArrayList<>();
        lines.add("后端：" + id() + "（无系统级隔离）");
        lines.add("工作目录：" + request.workdir());
        lines.add("超时：" + request.limits().timeoutSeconds() + " 秒");
        lines.add("输出上限：" + request.limits().maxOutputBytes() + " 字节");
        lines.add("网络：" + (request.network() ? "允许（继承宿主）" : "不限制（本机进程无法强制）"));
        return lines;
    }

    /**
     * 校验工作目录真实存在，供包内调用方使用
     */
    static void requireDirectory(Path workdir) {
        Checks.isTrue(workdir != null && Files.isDirectory(workdir), "工作目录不存在：" + workdir);
    }

    /** 有 stdin 载荷就开虚拟线程异步写入避免管道写满死锁，没载荷则立刻关掉输入流防子进程干等 */
    private static void writeOrCloseStdin(Process process, String stdinPayload) {
        if (stdinPayload != null && !stdinPayload.isEmpty()) {
            byte[] bytes = stdinPayload.getBytes(StandardCharsets.UTF_8);
            Thread.ofVirtual().name("pilot-exec-stdin").start(() -> {
                try (OutputStream out = process.getOutputStream()) {
                    out.write(bytes);
                    out.flush();
                } catch (IOException ignored) {
                    // 子进程提前退出或关闭 stdin 时静默结束写入
                }
            });
            return;
        }
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // stdin 关闭失败不影响执行
        }
    }

    /** 最多等 5 秒回收输出读取线程，超时或中断还没关流（如孙进程继承了管道）就直接关流兜底 */
    static Captured await(CompletableFuture<Captured> future, Process process) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            try {
                process.getInputStream().close();
            } catch (IOException ignored) {
                // 超时或中断收尾释放残留输出流
            }
            future.cancel(true);
            return new Captured("", false);
        }
    }

    /** 持续排空子进程输出流防管道阻塞，但内存中只保留上限以内的字节 */
    private static Captured read(InputStream stream, int limit) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        boolean truncated = false;
        try (InputStream input = stream) {
            byte[] chunk = new byte[8_192];
            int read;
            while ((read = input.read(chunk)) >= 0) {
                truncated |= appendBounded(buffer, chunk, read, limit);
            }
        } catch (IOException ignored) {
            // 超时或流提前关闭时保留已读输出
        }
        return new Captured(ProcessSupport.decode(buffer.toByteArray()), truncated);
    }

    /** 按剩余额度把数据块写入缓冲，超出上限时丢弃多余字节并返回截断标记 */
    private static boolean appendBounded(ByteArrayOutputStream buffer, byte[] chunk, int read, int limit) {
        int remaining = limit - buffer.size();
        if (remaining <= 0) return true;
        buffer.write(chunk, 0, Math.min(read, remaining));
        return read > remaining;
    }

    /** 单个子进程的有界输出捕获结果 */
    @Getter
    static class Captured {
        private final String text; // 解码后的输出文本
        private final boolean truncated; // 是否因超出字节上限发生截断

        private Captured(String text, boolean truncated) {
            this.text = text;
            this.truncated = truncated;
        }
    }
}
