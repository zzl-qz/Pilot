package com.pilot.core.nativebridge;

import com.pilot.kit.wire.Jsons;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 原生执行器 pilot-exec 桥接客户端：提供三端 PTY/ConPTY 以及 macOS 内核 Seatbelt 沙箱命令装配
 */
@Slf4j
public final class PilotExecClient {

    private static final long PROBE_TIMEOUT_SECONDS = 10L; // 默认能力探测超时秒数
    private static final long TRANSIENT_RETRY_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(5L); // 瞬态失败默认退避时长
    private static final int MAX_PROBE_OUTPUT_BYTES = 64 * 1024; // 探测 stdout 最大读取字节数
    private static final int MAX_PROBE_STDERR_BYTES = 16 * 1024; // 探测 stderr 最大读取字节数
    private static final int MAX_STDERR_LOG_CHARS = 512; // 探测 stderr 告警日志截断上限
    private static final Object PROBE_LOCK = new Object(); // 探测结果缓存初始化锁

    private static volatile ProbeCache cachedProbe; // 按执行器路径缓存的探测结果
    private static volatile long transientBackoffNanos = TRANSIENT_RETRY_BACKOFF_NANOS; // 瞬态失败退避时间（纳秒）

    /**
     * pilot-exec 能力探测结果
     */
    public record ProbeInfo(String version, String os, String arch, boolean ptySupported, String sandboxBackend,
                            boolean sandboxAvailable) {
    }

    /**
     * 原生沙箱命令装配规格
     */
    public record SandboxSpec(Path workspace, Path workdir, Path tempDir, List<Path> writable, List<Path> denyWrite,
                              List<Path> denyRead, Set<Integer> denyPorts, boolean network, boolean readOnly,
                              List<String> command) {
    }

    @Getter
    private static class ProbeCache {
        private final Path path; // 对应 pilot-exec 路径
        private final ProbeInfo info; // 探测成功返回的能力信息（失败时为 null）
        private final boolean transientFailure; // 是否为瞬态超时类失败
        private final long expiresAtNanos; // 瞬态负缓存过期时间点（纳秒）

        private ProbeCache(Path path, ProbeInfo info, boolean transientFailure, long expiresAtNanos) {
            this.path = path;
            this.info = info;
            this.transientFailure = transientFailure;
            this.expiresAtNanos = expiresAtNanos;
        }

        boolean isActive(Path candidate, long nowNanos) {
            if (!candidate.equals(path)) {
                return false;
            }
            return !transientFailure || nowNanos < expiresAtNanos;
        }
    }

    @Getter
    static class ProbeOutcome {
        private final ProbeInfo info; // 探测结果（失败时为 null）
        private final boolean transientFailure; // 是否为可重试瞬态失败
        private final boolean interrupted; // 当前线程是否被中断

        ProbeOutcome(ProbeInfo info, boolean transientFailure, boolean interrupted) {
            this.info = info;
            this.transientFailure = transientFailure;
            this.interrupted = interrupted;
        }
    }

    private PilotExecClient() {
    }

    /**
     * 发现可用的 pilot-exec 二进制
     */
    public static Optional<Path> binary() {
        return PilotNativeLocator.findExecBinary();
    }

    /**
     * 探测 pilot-exec 平台能力（确定性结果按路径缓存；瞬态超时按退避 TTL 允许重试，不永久负缓存）
     */
    public static Optional<ProbeInfo> probe() {
        return probeWithTimeout(PROBE_TIMEOUT_SECONDS);
    }

    // 带超时与双重检查锁执行能力探测：命中有效缓存直接返回，否则单线程跑一次并回填缓存
    static Optional<ProbeInfo> probeWithTimeout(long timeoutSeconds) {
        Optional<Path> bin = binary();
        if (bin.isEmpty()) {
            return Optional.empty();
        }
        Path path = bin.get();
        long now = System.nanoTime();

        // 热路径无锁读缓存；路径变了或瞬态负缓存过期再进锁重测
        ProbeCache cached = cachedProbe;
        if (cached != null && cached.isActive(path, now)) {
            return Optional.ofNullable(cached.getInfo());
        }
        synchronized (PROBE_LOCK) {
            long lockedNow = System.nanoTime();
            ProbeCache current = cachedProbe;
            if (current != null && current.isActive(path, lockedNow)) {
                return Optional.ofNullable(current.getInfo());
            }
            ProbeOutcome outcome = runProbeDetailed(path, timeoutSeconds);
            cacheProbeOutcome(path, outcome);
            return Optional.ofNullable(outcome.getInfo());
        }
    }

    // 线程中断绝不写缓存；确定性结果永久缓存，瞬态超时只写短 TTL 负缓存以便后续自动恢复
    private static void cacheProbeOutcome(Path path, ProbeOutcome outcome) {
        if (outcome.isInterrupted()) return;
        if (!outcome.isTransientFailure()) {
            cachedProbe = new ProbeCache(path, outcome.getInfo(), false, Long.MAX_VALUE);
            return;
        }
        long backoff = Math.max(0L, transientBackoffNanos);
        if (backoff > 0L) cachedProbe = new ProbeCache(path, null, true, System.nanoTime() + backoff);
    }

    // 兼容旧测试入口：只返回 ProbeInfo 并把中断标记通过单元素数组带出
    static ProbeInfo runProbe(Path path, long timeoutSeconds, boolean[] interruptedOut) {
        ProbeOutcome outcome = runProbeDetailed(path, timeoutSeconds);
        if (outcome.isInterrupted() && interruptedOut != null && interruptedOut.length > 0) {
            interruptedOut[0] = true;
        }
        return outcome.getInfo();
    }

    // 拉起 pilot-exec probe 子进程，用两个虚拟线程并发排空 stdout/stderr 防管道写满死锁，并按超时区分瞬态与永久失败
    static ProbeOutcome runProbeDetailed(Path path, long timeoutSeconds) {
        Process process = null;
        FutureTask<byte[]> stdoutReader = null;
        FutureTask<byte[]> stderrReader = null;
        try {
            // 先关 stdin 再用虚拟线程并行读 stdout/stderr，避免任一管道塞满导致子进程卡死
            process = new ProcessBuilder(path.toString(), "probe").start();
            process.getOutputStream().close();
            InputStream stdoutStream = process.getInputStream();
            InputStream stderrStream = process.getErrorStream();
            stdoutReader = new FutureTask<>(() -> readBounded(stdoutStream, MAX_PROBE_OUTPUT_BYTES));
            stderrReader = new FutureTask<>(() -> readBounded(stderrStream, MAX_PROBE_STDERR_BYTES));
            Thread.startVirtualThread(stdoutReader);
            Thread.startVirtualThread(stderrReader);

            // 等待子进程退出；超时强杀并标成瞬态失败（例如杀毒软件首启扫描卡顿）
            long clampedTimeout = Math.max(1L, timeoutSeconds);
            if (!process.waitFor(clampedTimeout, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                log.warn("探测 pilot-exec（{}）超时（>{}s），将按瞬态失败处理并在后续允许重试", path, clampedTimeout);
                return new ProbeOutcome(null, true, false);
            }

            // 解析探测 JSON；非 0 退出码视为当前平台确定性不支持
            byte[] out = stdoutReader.get(1L, TimeUnit.SECONDS);
            byte[] err = readStderrBestEffort(stderrReader);
            logStderrIfPresent(path, err);
            if (process.exitValue() != 0) {
                return new ProbeOutcome(null, false, false);
            }
            JsonNode node = Jsons.readTree(new String(out, StandardCharsets.UTF_8));
            ProbeInfo info = new ProbeInfo(
                    node.path("version").asString(""),
                    node.path("os").asString(""),
                    node.path("arch").asString(""),
                    node.path("pty_supported").asBoolean(false),
                    node.path("sandbox_backend").asString(""),
                    node.path("sandbox_available").asBoolean(false));
            return new ProbeOutcome(info, false, false);
        } catch (TimeoutException e) {
            log.warn("读取 pilot-exec（{}）探测输出超时，将按瞬态失败处理：{}", path, e.getMessage());
            return new ProbeOutcome(null, true, false);
        } catch (IOException | ExecutionException | RuntimeException e) {
            log.debug("探测 pilot-exec 能力失败：{}", e.getMessage());
            return new ProbeOutcome(null, false, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ProbeOutcome(null, true, true);
        } finally {
            // 无论正常返回还是异常退出，彻底强杀残留进程并取消读线程
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            if (stdoutReader != null) {
                stdoutReader.cancel(true);
            }
            if (stderrReader != null) {
                stderrReader.cancel(true);
            }
        }
    }

    // 最多等 500ms 拿 stderr 诊断信息，拿不到也不阻塞主探测流程
    private static byte[] readStderrBestEffort(FutureTask<byte[]> stderrReader) {
        try {
            return stderrReader.get(500L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new byte[0];
        } catch (ExecutionException | TimeoutException | RuntimeException ignored) {
            return new byte[0];
        }
    }

    // 探测有 stderr 输出时截断到 512 字符打 warn，方便排查缺动态库或权限问题
    private static void logStderrIfPresent(Path path, byte[] errBytes) {
        if (errBytes == null || errBytes.length == 0) {
            return;
        }
        String text = new String(errBytes, StandardCharsets.UTF_8).strip();
        if (text.isEmpty()) {
            return;
        }
        if (text.length() > MAX_STDERR_LOG_CHARS) {
            text = text.substring(0, MAX_STDERR_LOG_CHARS) + "...";
        }
        log.warn("pilot-exec（{}）探测产生 stderr 告警：{}", path, text);
    }

    static void setTransientBackoffNanosForTests(long nanos) {
        transientBackoffNanos = nanos;
    }

    private static byte[] readBounded(InputStream input, int maxBytes) throws IOException {
        try (input) {
            return drainBounded(input, maxBytes);
        }
    }

    // 读完整个流但只在内存里保留前 maxBytes 字节，既防 OOM 又保证子进程不会写阻塞
    private static byte[] drainBounded(InputStream input, int maxBytes) throws IOException {
        byte[] buf = new byte[4096];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int read;
        while ((read = input.read(buf)) != -1) {
            int remaining = maxBytes - out.size();
            if (remaining > 0) out.write(buf, 0, Math.min(read, remaining));
        }
        return out.toByteArray();
    }

    public static void resetForTests() {
        synchronized (PROBE_LOCK) {
            cachedProbe = null;
            transientBackoffNanos = TRANSIENT_RETRY_BACKOFF_NANOS;
        }
        PilotNativeLocator.resetForTests();
    }

    /**
     * 将单条命令包装为原生 PTY/ConPTY 原始透传执行命令（供 CommandPty 使用）
     */
    public static Optional<List<String>> wrapRawPty(List<String> command) {
        if (command == null || command.isEmpty()) {
            return Optional.empty();
        }
        return binary().map(bin -> {
            List<String> wrapped = new ArrayList<>(command.size() + 4);
            wrapped.add(bin.toString());
            wrapped.add("pty");
            wrapped.add("--raw");
            wrapped.add("--");
            wrapped.addAll(command);
            return List.copyOf(wrapped);
        });
    }

    /**
     * 启动带即时 resize 二进制控制帧的跨平台原生交互式 PTY（供 TerminalPtyLauncher 使用）
     */
    public static Optional<FramedPtyProcess> launchFramedPty(List<String> command, Path workdir,
                                                             Map<String, String> cleanEnv, int cols, int rows)
            throws IOException {
        Optional<Path> binOpt = binary();
        if (binOpt.isEmpty() || command == null || command.isEmpty()) {
            return Optional.empty();
        }

        // 拼装 pilot-exec pty --framed 启动参数，行列数夹紧到合法区间并按需透传 --cwd
        List<String> argv = new ArrayList<>(command.size() + 10);
        argv.add(binOpt.get().toString());
        argv.add("pty");
        argv.add("--framed");
        argv.add("--cols");
        argv.add(Integer.toString(Math.clamp(cols, 20, 400)));
        argv.add("--rows");
        argv.add(Integer.toString(Math.clamp(rows, 5, 200)));
        if (workdir != null && Files.isDirectory(workdir)) {
            argv.add("--cwd");
            argv.add(workdir.toAbsolutePath().normalize().toString());
        }
        argv.add("--");
        argv.addAll(command);

        // 合并 stderr 到 stdout、替换为清洗后的环境变量，再包成支持二进制控制帧的 FramedPtyProcess
        ProcessBuilder builder = new ProcessBuilder(argv).redirectErrorStream(true);
        if (workdir != null && Files.isDirectory(workdir)) {
            builder.directory(workdir.toFile());
        }
        if (cleanEnv != null) {
            Map<String, String> env = builder.environment();
            env.clear();
            env.putAll(cleanEnv);
        }
        return Optional.of(new FramedPtyProcess(builder.start()));
    }

    /**
     * 构建原生沙箱执行命令（接收结构化 SandboxSpec，避免超长参数表）
     */
    public static Optional<List<String>> buildSandboxCommand(SandboxSpec spec) {
        Optional<Path> binOpt = binary();
        if (binOpt.isEmpty() || spec == null || spec.command() == null || spec.command().isEmpty()) {
            return Optional.empty();
        }

        // 依次映射工作目录、可写/禁写/禁读路径以及网络与端口封锁参数，最后用 -- 隔开业务命令
        List<String> argv = new ArrayList<>();
        argv.add(binOpt.get().toString());
        argv.add("sandbox");
        appendOptionalPath(argv, "--workspace", spec.workspace());
        appendOptionalPath(argv, "--workdir", spec.workdir());
        appendOptionalPath(argv, "--temp", spec.tempDir());
        if (spec.readOnly()) {
            argv.add("--read-only");
        } else {
            appendPathFlags(argv, "--write", spec.writable());
        }
        appendPathFlags(argv, "--deny-write", spec.denyWrite());
        appendPathFlags(argv, "--deny-read", spec.denyRead());
        if (!spec.network()) {
            argv.add("--no-network");
        } else {
            appendDenyPorts(argv, spec.denyPorts());
        }
        argv.add("--");
        argv.addAll(spec.command());
        return Optional.of(List.copyOf(argv));
    }

    // 过滤出合法 TCP/UDP 端口（1~65535）并逐个拼成 --deny-port 参数
    private static void appendDenyPorts(List<String> argv, Set<Integer> denyPorts) {
        if (denyPorts == null) return;
        for (Integer port : denyPorts) {
            if (port == null || port <= 0 || port > 65_535) continue;
            argv.add("--deny-port");
            argv.add(Integer.toString(port));
        }
    }

    // 路径非空时追加一对 <flag, path> 参数
    private static void appendOptionalPath(List<String> argv, String flag, Path path) {
        if (path != null) {
            argv.add(flag);
            argv.add(path.toString());
        }
    }

    // 批量追加多个路径对应的重复命令行标志
    private static void appendPathFlags(List<String> argv, String flag, List<Path> paths) {
        if (paths == null) {
            return;
        }
        for (Path path : paths) {
            if (path != null) {
                argv.add(flag);
                argv.add(path.toString());
            }
        }
    }
}
