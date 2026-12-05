package com.pilot.core.exec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.pilot.kit.util.Checks;

/**
 * 本机子进程后端。
 *
 * <p>只落实「应用层能管住」的部分：环境变量过滤、工作目录、超时、输出上限、进程树清理。
 * 它<strong>不</strong>限制子进程读写其他目录、访问网络或 fork 大量进程——这些需要容器或
 * 操作系统沙箱。界面与诊断必须如实标注 {@link ExecutionIsolation#LOCAL}。
 */
public final class LocalExecutionBackend implements ExecutionBackend {
    private final EnvironmentSanitizer sanitizer;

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

    @Override
    public ExecutionResult run(ExecutionRequest request) {
        ProcessBuilder builder = new ProcessBuilder(request.argv());
        builder.directory(request.workdir().toFile());
        builder.redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        env.clear();
        env.putAll(sanitizer.merge(System.getenv(), request.env()));

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            return ExecutionResult.failure(id(), isolation(), "无法启动命令：" + e.getMessage());
        }
        String stdinPayload = request.stdin();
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
        } else {
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // stdin 关闭失败不影响执行
            }
        }

        CompletableFuture<Captured> output =
            CompletableFuture.supplyAsync(() -> read(process.getInputStream(), request.limits().maxOutputBytes()),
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
            return new ExecutionResult(-1, captured.text(), true, captured.truncated(), id(), isolation(), "");
        }
        Captured captured = await(output, process);
        return new ExecutionResult(process.exitValue(), captured.text(), false, captured.truncated(), id(), isolation(),
            "");
    }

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

    private static Captured await(CompletableFuture<Captured> future, Process process) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            try {
                process.getInputStream().close();
            } catch (IOException ignored) {
                // 超时收尾释放残留输出流
            }
            future.cancel(true);
            return new Captured("", false);
        }
    }

    private static Captured read(InputStream stream, int limit) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        boolean truncated = false;
        try (InputStream input = stream) {
            byte[] chunk = new byte[8_192];
            int read;
            while ((read = input.read(chunk)) >= 0) {
                int remaining = limit - buffer.size();
                if (remaining <= 0) {
                    truncated = true;
                    continue;
                }
                buffer.write(chunk, 0, Math.min(read, remaining));
                if (read > remaining) {
                    truncated = true;
                }
            }
        } catch (IOException ignored) {
            // 超时或流提前关闭时保留已读输出
        }
        return new Captured(ProcessSupport.decode(buffer.toByteArray()), truncated);
    }

    private record Captured(String text, boolean truncated) {
    }

    /** 便于调用方判断工作目录是否真实存在。 */
    static void requireDirectory(Path workdir) {
        Checks.isTrue(!(workdir == null || !java.nio.file.Files.isDirectory(workdir)),
            () -> new IllegalArgumentException("工作目录不存在: " + workdir));
    }
}
