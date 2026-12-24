package com.pilot.core.exec;

import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 子进程执行公共工具：跨平台 shell 包装、有界输出捕获、UTF-8/GBK 解码与进程树清理入口。
 * Windows 子进程常输出 GBK 编码，统一采用「严格 UTF-8，截断回退 1~3 字节，最终回退 GBK」避免乱码。
 */
public final class ProcessSupport {

    private static final Charset GBK = Charset.forName("GBK"); // Windows 中文环境非 UTF-8 输出回退编码
    private static final int MAX_TRUNCATED_BYTES = 3; // UTF-8 单字符最多 4 字节，截断最多缺 3 字节
    private static final boolean WINDOWS = HostOs.isWindows(); // 缓存宿主平台标记，避免频繁判断

    private ProcessSupport() {
    }

    /** 一次受控子进程执行的退出码与有界解码输出 */
    public record CapturedOutput(int exitCode, String output) {
    }

    /**
     * 用平台 shell 包装命令行：Windows 走 cmd.exe /c，POSIX 优先原生 bash -c 并回退 /bin/sh -c
     */
    public static List<String> shell(String command) {
        return WINDOWS
                ? List.of(NativeShellResolver.resolveWindowsCmd(System.getenv("PATH"), System.getenv()), "/c", command)
                : List.of(NativeShellResolver.resolvePosixBash(), "-c", command);
    }

    /**
     * Hook 协议包装：含 updatedInput 时 Windows 改走 PowerShell -EncodedCommand，避免 cmd 吞掉 JSON 双引号
     */
    public static List<String> hookShell(String command) {
        if (!WINDOWS || command == null || !command.contains("updatedInput")) return shell(command);
        String shellExe = NativeShellResolver.resolveWindowsPowerShell()
                .map(Path::toString)
                .orElse("powershell.exe");
        String utf8Command = NativeShellResolver.PWSH_UTF8_PREAMBLE + command;
        String encoded = Base64.getEncoder().encodeToString(utf8Command.getBytes(StandardCharsets.UTF_16LE));
        return List.of(shellExe, "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded);
    }

    /**
     * 执行命令并将合并输出追加写入日志文件；异常与超时仅记警告日志并返回 -1
     */
    public static int runLogged(ProcessBuilder builder, Path logFile, Duration timeout, Logger log) {
        try {
            return runRedirected(builder, ProcessBuilder.Redirect.appendTo(logFile.toFile()), timeout);
        } catch (TimeoutException e) {
            log.warn("命令超时：{}", String.join(" ", builder.command()));
            return -1;
        } catch (IOException e) {
            log.warn("命令无法执行：{}（{}）", String.join(" ", builder.command()), e.getMessage());
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    /**
     * 执行不需要输出的命令并直接丢弃输出流，避免创建管道
     */
    public static int runDiscarded(ProcessBuilder builder, Duration timeout)
            throws IOException, InterruptedException, TimeoutException {
        return runRedirected(builder, ProcessBuilder.Redirect.DISCARD, timeout);
    }

    /**
     * 捕获合并输出的开头（超出上限仍继续排空），进程退出与读完输出共享同一期限
     */
    public static CapturedOutput captureUtf8(ProcessBuilder builder, Duration timeout, int maxBytes)
            throws IOException, InterruptedException, TimeoutException {
        return captureUtf8Internal(builder, true, null, timeout, maxBytes);
    }

    /**
     * 仅捕获 stdout（丢弃 stderr），供 ripgrep / git ls-files 等只读查询命令使用
     */
    public static CapturedOutput captureStdoutUtf8(ProcessBuilder builder, Duration timeout, int maxBytes)
            throws IOException, InterruptedException, TimeoutException {
        return captureUtf8Internal(builder, false, null, timeout, maxBytes);
    }

    /**
     * 并发写入 stdin 并捕获合并输出的开头，写入与读取共享同一期限
     */
    public static CapturedOutput captureUtf8WithStdin(ProcessBuilder builder, byte[] stdin, Duration timeout,
            int maxBytes) throws IOException, InterruptedException, TimeoutException {
        return captureUtf8Internal(builder, true, stdin, timeout, maxBytes);
    }

    /**
     * 并发写入 stdin 并仅捕获 stdout（丢弃 stderr），供 NUL 分隔或结构化输出命令使用
     */
    public static CapturedOutput captureStdoutUtf8WithStdin(ProcessBuilder builder, byte[] stdin, Duration timeout,
            int maxBytes) throws IOException, InterruptedException, TimeoutException {
        return captureUtf8Internal(builder, false, stdin, timeout, maxBytes);
    }

    /**
     * 强制终止进程及其全部后代进程
     */
    public static void terminate(Process process) {
        ProcessTreeTerminator.terminate(process);
    }

    /**
     * 先温和请求进程树退出并等待 grace，超时后强制清零
     */
    public static void terminateGracefully(Process process, Duration grace) {
        ProcessTreeTerminator.terminateGracefully(process, grace);
    }

    /**
     * 向运行中的子进程及其后代发送中断信号（SIGINT / Ctrl+C）
     */
    public static boolean sendInterrupt(Process process) {
        return ProcessTreeTerminator.sendInterrupt(process);
    }

    /**
     * 保留至多 maxBytes 字节，超出上限继续排空流避免写端阻塞，结束时关闭流
     */
    public static byte[] readBoundedBytes(InputStream input, int maxBytes) throws IOException {
        Checks.isTrue(maxBytes >= 0, "maxBytes 不能为负数");
        try (input) {
            return drainBoundedBytes(input, maxBytes);
        }
    }

    /** 按上限持续排空输入流，只把前 maxBytes 存进内存，剩余字节照读不存防子进程管道写满 */
    private static byte[] drainBoundedBytes(InputStream input, int maxBytes) throws IOException {
        byte[] buffer = new byte[8192];
        var output = new ByteArrayOutputStream(Math.min(maxBytes, buffer.length));
        int count;
        while ((count = input.read(buffer)) != -1) {
            int remaining = maxBytes - output.size();
            if (remaining > 0) output.write(buffer, 0, Math.min(count, remaining));
        }
        return output.toByteArray();
    }

    /**
     * 优先按 UTF-8 严格解码；被字节上限截断时最多回退 3 字节重试，仍失败则回退 GBK
     */
    public static String decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        String text = utf8OrNull(bytes, bytes.length);
        for (int trim = 1; text == null && trim <= MAX_TRUNCATED_BYTES && trim < bytes.length; trim++) {
            text = utf8OrNull(bytes, bytes.length - trim);
        }
        return text == null ? new String(bytes, GBK) : text;
    }

    /**
     * 读取进程输出并解码；读取失败返回空串，不中断主流程
     */
    public static String read(InputStream stream) {
        try (stream) {
            return decode(stream.readAllBytes());
        } catch (IOException e) {
            return "";
        }
    }

    /** 以指定输出重定向方式启动子进程并限时等待，超时未退出时立刻清理整棵进程树 */
    private static int runRedirected(ProcessBuilder builder, ProcessBuilder.Redirect output, Duration timeout)
            throws IOException, InterruptedException, TimeoutException {
        Process process = builder.redirectErrorStream(true).redirectOutput(output).start();
        try {
            process.getOutputStream().close();
            boolean finished = process.waitFor(timeout);
            Checks.isTrue(finished, TimeoutException::new);
            return process.exitValue();
        } finally {
            if (process.isAlive()) {
                terminate(process);
            }
        }
    }

    /** 统一的有界输出捕获主流程：按是否合并 stderr 配置管道、并发写 stdin/读输出并共享超时预算 */
    private static CapturedOutput captureUtf8Internal(ProcessBuilder builder, boolean mergeStderr, byte[] stdin,
            Duration timeout, int maxBytes) throws IOException, InterruptedException, TimeoutException {
        Checks.isTrue(maxBytes >= 0, "maxBytes 不能为负数");
        long budget = timeout.toNanos();
        if (mergeStderr) {
            builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.PIPE);
        } else {
            builder.redirectErrorStream(false)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.PIPE);
        }

        // 启动子进程并把读输出、写 stdin 交给虚拟线程并行跑，避免任一方向管道写满死锁
        Process process = builder.start();
        long deadline = System.nanoTime() + budget;
        var output = new FutureTask<>(
                () -> new String(readBoundedBytes(process.getInputStream(), maxBytes), StandardCharsets.UTF_8));
        FutureTask<Void> writer = null;
        try {
            Thread.startVirtualThread(output);
            writer = startStdinWriter(process, stdin);
            boolean finished = process.waitFor(Duration.ofNanos(deadline - System.nanoTime()));
            Checks.isTrue(finished, TimeoutException::new);
            // 进程已退出，给读线程留出最小收尾余量完成 EOF 读取和解码，避免临近 deadline 误判超时
            long readNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(500), deadline - System.nanoTime());
            return new CapturedOutput(process.exitValue(), output.get(readNanos, TimeUnit.NANOSECONDS));
        } catch (ExecutionException e) {
            throw new IOException("无法读取命令输出", e.getCause());
        } finally {
            // 无论成功、超时还是中断，统一清进程树、关 stdin 并取消后台虚拟线程
            if (process.isAlive()) {
                terminate(process);
            }
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // 忽略已关闭的 stdin
            }
            output.cancel(true);
            if (writer != null) {
                writer.cancel(true);
            }
        }
    }

    /** 有 stdin 载荷时开虚拟线程异步灌入；无载荷时立刻关掉 stdin 防子进程一直等输入 */
    private static FutureTask<Void> startStdinWriter(Process process, byte[] stdin) throws IOException {
        if (stdin == null || stdin.length == 0) {
            process.getOutputStream().close();
            return null;
        }
        FutureTask<Void> writer = new FutureTask<>(() -> writeStdinQuietly(process, stdin));
        Thread.startVirtualThread(writer);
        return writer;
    }

    /** 把字节数组写给子进程 stdin 后立即关闭流，遇管道提前断开安静退出 */
    private static Void writeStdinQuietly(Process process, byte[] stdin) {
        try (var out = process.getOutputStream()) {
            out.write(stdin);
        } catch (IOException ignored) {
            // 子进程提前退出或超时关闭 stdin 时停止写入
        }
        return null;
    }

    /** 用严格 UTF-8 解码前 length 字节，遇到非法字节序列返回 null 交由上层退格或回退 GBK */
    private static String utf8OrNull(byte[] bytes, int length) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, length)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
