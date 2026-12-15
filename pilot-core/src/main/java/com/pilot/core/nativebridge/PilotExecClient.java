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
    private static final long PROBE_TIMEOUT_SECONDS = 5L;
    private static final int MAX_PROBE_OUTPUT_BYTES = 64 * 1024;
    private static final Object PROBE_LOCK = new Object();

    public record ProbeInfo(String version, String os, String arch, boolean ptySupported, String sandboxBackend,
        boolean sandboxAvailable) {
    }

    public record SandboxSpec(Path workspace, Path workdir, Path tempDir, List<Path> writable, List<Path> denyWrite,
        List<Path> denyRead, Set<Integer> denyPorts, boolean network, boolean readOnly, List<String> command) {
    }

    private record ProbeCache(Path path, ProbeInfo info) {
    }

    private static volatile ProbeCache cachedProbe;

    private PilotExecClient() {
    }

    /** 发现可用的 {@code pilot-exec} 二进制。 */
    public static Optional<Path> binary() {
        return PilotNativeLocator.findExecBinary();
    }

    /** 探测 {@code pilot-exec} 平台能力（对成功与确定性失败按路径缓存，瞬时中断不写负缓存）。 */
    public static Optional<ProbeInfo> probe() {
        Optional<Path> bin = binary();
        if (bin.isEmpty()) {
            return Optional.empty();
        }
        Path path = bin.get();
        ProbeCache cached = cachedProbe;
        if (cached != null && path.equals(cached.path())) {
            return Optional.ofNullable(cached.info());
        }
        synchronized (PROBE_LOCK) {
            ProbeCache current = cachedProbe;
            if (current != null && path.equals(current.path())) {
                return Optional.ofNullable(current.info());
            }
            boolean[] interrupted = {false};
            ProbeInfo info = runProbe(path, PROBE_TIMEOUT_SECONDS, interrupted);
            if (!interrupted[0]) {
                cachedProbe = new ProbeCache(path, info);
            }
            return Optional.ofNullable(info);
        }
    }

    static ProbeInfo runProbe(Path path, long timeoutSeconds, boolean[] interruptedOut) {
        Process p = null;
        FutureTask<byte[]> reader = null;
        try {
            p = new ProcessBuilder(path.toString(), "probe").redirectErrorStream(true).start();
            p.getOutputStream().close();
            InputStream in = p.getInputStream();
            reader = new FutureTask<>(() -> readBounded(in, MAX_PROBE_OUTPUT_BYTES));
            Thread.startVirtualThread(reader);
            if (!p.waitFor(Math.max(1L, timeoutSeconds), TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            byte[] out = reader.get(1L, TimeUnit.SECONDS);
            if (p.exitValue() != 0) {
                return null;
            }
            JsonNode node = Jsons.readTree(new String(out, StandardCharsets.UTF_8));
            return new ProbeInfo(node.path("version").asString(""), node.path("os").asString(""),
                node.path("arch").asString(""), node.path("pty_supported").asBoolean(false),
                node.path("sandbox_backend").asString(""), node.path("sandbox_available").asBoolean(false));
        } catch (IOException | ExecutionException | TimeoutException | RuntimeException e) {
            LOG.debug("探测 pilot-exec 能力失败：{}", e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (interruptedOut != null && interruptedOut.length > 0) {
                interruptedOut[0] = true;
            }
            return null;
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
            if (reader != null) {
                reader.cancel(true);
            }
        }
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
        }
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
