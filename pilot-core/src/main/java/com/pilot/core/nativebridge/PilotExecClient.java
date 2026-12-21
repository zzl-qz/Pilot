package com.pilot.core.nativebridge;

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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

/**
 * 原生执行器 {@code pilot-exec} 桥接客户端：提供三端 PTY/ConPTY 以及 macOS 内核 Seatbelt 沙箱命令装配。
 */
public final class PilotExecClient {
    private static final Logger LOG = LoggerFactory.getLogger(PilotExecClient.class);
    private static final long PROBE_TIMEOUT_SECONDS = 10L;
    private static final long TRANSIENT_RETRY_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final int MAX_PROBE_OUTPUT_BYTES = 64 * 1024;
    private static final int MAX_PROBE_STDERR_BYTES = 16 * 1024;
    private static final int MAX_STDERR_LOG_CHARS = 512;
    private static final Object PROBE_LOCK = new Object();

    public record ProbeInfo(String version, String os, String arch, boolean ptySupported, String sandboxBackend,
        boolean sandboxAvailable) {
    }

    public record SandboxSpec(Path workspace, Path workdir, Path tempDir, List<Path> writable, List<Path> denyWrite,
        List<Path> denyRead, Set<Integer> denyPorts, boolean network, boolean readOnly, List<String> command) {
    }

    private record ProbeCache(Path path, ProbeInfo info, boolean transientFailure, long expiresAtNanos) {
        boolean isActive(Path candidate, long nowNanos) {
            if (!candidate.equals(path)) {
                return false;
            }
            return !transientFailure || nowNanos < expiresAtNanos;
        }
    }

    static record ProbeOutcome(ProbeInfo info, boolean transientFailure, boolean interrupted) {
    }

    private static volatile ProbeCache cachedProbe;
    private static volatile long transientBackoffNanos = TRANSIENT_RETRY_BACKOFF_NANOS;

    private PilotExecClient() {
    }

    /** 发现可用的 {@code pilot-exec} 二进制。 */
    public static Optional<Path> binary() {
        return PilotNativeLocator.findExecBinary();
    }

    /** 探测 {@code pilot-exec} 平台能力（确定性结果按路径缓存；瞬态超时按退避 TTL 允许重试，不永久负缓存）。 */
    public static Optional<ProbeInfo> probe() {
        return probeWithTimeout(PROBE_TIMEOUT_SECONDS);
    }

    static Optional<ProbeInfo> probeWithTimeout(long timeoutSeconds) {
        Optional<Path> bin = binary();
        if (bin.isEmpty()) {
            return Optional.empty();
        }
        Path path = bin.get();
        long now = System.nanoTime();
        ProbeCache cached = cachedProbe;
        if (cached != null && cached.isActive(path, now)) {
            return Optional.ofNullable(cached.info());
        }
        synchronized (PROBE_LOCK) {
            long lockedNow = System.nanoTime();
            ProbeCache current = cachedProbe;
            if (current != null && current.isActive(path, lockedNow)) {
                return Optional.ofNullable(current.info());
            }
            ProbeOutcome outcome = runProbeDetailed(path, timeoutSeconds);
            if (!outcome.interrupted()) {
                if (outcome.transientFailure()) {
                    long backoff = Math.max(0L, transientBackoffNanos);
                    if (backoff > 0L) {
                        cachedProbe = new ProbeCache(path, null, true, System.nanoTime() + backoff);
                    }
                } else {
                    cachedProbe = new ProbeCache(path, outcome.info(), false, Long.MAX_VALUE);
                }
            }
            return Optional.ofNullable(outcome.info());
        }
    }

    static ProbeInfo runProbe(Path path, long timeoutSeconds, boolean[] interruptedOut) {
        ProbeOutcome outcome = runProbeDetailed(path, timeoutSeconds);
        if (outcome.interrupted() && interruptedOut != null && interruptedOut.length > 0) {
            interruptedOut[0] = true;
        }
        return outcome.info();
    }

    static ProbeOutcome runProbeDetailed(Path path, long timeoutSeconds) {
        Process p = null;
        FutureTask<byte[]> stdoutReader = null;
        FutureTask<byte[]> stderrReader = null;
        try {
            p = new ProcessBuilder(path.toString(), "probe").start();
            p.getOutputStream().close();
            InputStream stdoutStream = p.getInputStream();
            InputStream stderrStream = p.getErrorStream();
            stdoutReader = new FutureTask<>(() -> readBounded(stdoutStream, MAX_PROBE_OUTPUT_BYTES));
            stderrReader = new FutureTask<>(() -> readBounded(stderrStream, MAX_PROBE_STDERR_BYTES));
            Thread.startVirtualThread(stdoutReader);
            Thread.startVirtualThread(stderrReader);
            if (!p.waitFor(Math.max(1L, timeoutSeconds), TimeUnit.SECONDS)) {
                p.destroyForcibly();
                LOG.warn("探测 pilot-exec（{}）超时（>{}s），将按瞬态失败处理并在后续允许重试", path, Math.max(1L, timeoutSeconds));
                return new ProbeOutcome(null, true, false);
            }
            byte[] out = stdoutReader.get(1L, TimeUnit.SECONDS);
            byte[] err = readStderrBestEffort(stderrReader);
            logStderrIfPresent(path, err);
            if (p.exitValue() != 0) {
                return new ProbeOutcome(null, false, false);
            }
            JsonNode node = Jsons.readTree(new String(out, StandardCharsets.UTF_8));
            ProbeInfo info = new ProbeInfo(node.path("version").asString(""), node.path("os").asString(""),
                node.path("arch").asString(""), node.path("pty_supported").asBoolean(false),
                node.path("sandbox_backend").asString(""), node.path("sandbox_available").asBoolean(false));
            return new ProbeOutcome(info, false, false);
        } catch (TimeoutException e) {
            LOG.warn("读取 pilot-exec（{}）探测输出超时，将按瞬态失败处理：{}", path, e.getMessage());
            return new ProbeOutcome(null, true, false);
        } catch (IOException | ExecutionException | RuntimeException e) {
            LOG.debug("探测 pilot-exec 能力失败：{}", e.getMessage());
            return new ProbeOutcome(null, false, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ProbeOutcome(null, true, true);
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
            if (stdoutReader != null) {
                stdoutReader.cancel(true);
            }
            if (stderrReader != null) {
                stderrReader.cancel(true);
            }
        }
    }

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
        LOG.warn("pilot-exec（{}）探测产生 stderr 告警：{}", path, text);
    }

    static void setTransientBackoffNanosForTests(long nanos) {
        transientBackoffNanos = nanos;
    }

    private static byte[] readBounded(InputStream input, int maxBytes) throws IOException {
        try (input) {
            byte[] buf = new byte[4096];
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int read;
            while ((read = input.read(buf)) != -1) {
                int remaining = maxBytes - out.size();
                if (remaining > 0) {
                    out.write(buf, 0, Math.min(read, remaining));
                }
            }
            return out.toByteArray();
        }
    }

    public static void resetForTests() {
        synchronized (PROBE_LOCK) {
            cachedProbe = null;
            transientBackoffNanos = TRANSIENT_RETRY_BACKOFF_NANOS;
        }
        PilotNativeLocator.resetForTests();
    }

    /** 将单条命令包装为原生 PTY/ConPTY 原始透传执行命令（供 {@code CommandPty} 使用）。 */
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

    /** 启动带即时 resize 二进制控制帧的跨平台原生交互式 PTY（供 {@code TerminalPtyLauncher} 使用）。 */
    public static Optional<FramedPtyProcess> launchFramedPty(List<String> command, Path workdir,
        Map<String, String> cleanEnv, int cols, int rows) throws IOException {
        Optional<Path> binOpt = binary();
        if (binOpt.isEmpty() || command == null || command.isEmpty()) {
            return Optional.empty();
        }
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

    /** 构建原生沙箱执行命令（接收结构化 {@link SandboxSpec}，避免超长参数表）。 */
    public static Optional<List<String>> buildSandboxCommand(SandboxSpec spec) {
        Optional<Path> binOpt = binary();
        if (binOpt.isEmpty() || spec == null || spec.command() == null || spec.command().isEmpty()) {
            return Optional.empty();
        }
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
        } else if (spec.denyPorts() != null) {
            for (Integer port : spec.denyPorts()) {
                if (port != null && port > 0 && port <= 65_535) {
                    argv.add("--deny-port");
                    argv.add(Integer.toString(port));
                }
            }
        }
        argv.add("--");
        argv.addAll(spec.command());
        return Optional.of(List.copyOf(argv));
    }

    private static void appendOptionalPath(List<String> argv, String flag, Path path) {
        if (path != null) {
            argv.add(flag);
            argv.add(path.toString());
        }
    }

    private static void appendPathFlags(List<String> argv, String flag, List<Path> paths) {
        if (paths == null) {
            return;
        }
        for (Path p : paths) {
            if (p != null) {
                argv.add(flag);
                argv.add(p.toString());
            }
        }
    }
}
