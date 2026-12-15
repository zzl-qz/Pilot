package com.pilot.core.nativebridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

/**
 * 原生执行器 {@code pilot-exec} 桥接客户端：提供三端 PTY/ConPTY、跨平台原生沙箱与进程级防休眠。
 */
public final class PilotExecClient {
    private static final Logger LOG = LoggerFactory.getLogger(PilotExecClient.class);
    private static final long PROBE_TIMEOUT_SECONDS = 5L;

    public record ProbeInfo(String version, String os, String arch, boolean ptySupported, String sandboxBackend,
        boolean sandboxAvailable) {
    }

    private static volatile Path cachedProbePath;
    private static volatile ProbeInfo cachedProbe;

    private PilotExecClient() {
    }

    /** 发现可用的 {@code pilot-exec} 二进制。 */
    public static Optional<Path> binary() {
        return PilotNativeLocator.findExecBinary();
    }

    /** 探测 {@code pilot-exec} 平台能力（结果按二进制路径缓存）。 */
    public static Optional<ProbeInfo> probe() {
        Optional<Path> bin = binary();
        if (bin.isEmpty()) {
            return Optional.empty();
        }
        Path path = bin.get();
        if (path.equals(cachedProbePath) && cachedProbe != null) {
            return Optional.of(cachedProbe);
        }
        try {
            Process p = new ProcessBuilder(path.toString(), "probe").redirectErrorStream(true).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return Optional.empty();
            }
            if (p.exitValue() != 0) {
                return Optional.empty();
            }
            JsonNode node = Jsons.readTree(new String(out, StandardCharsets.UTF_8));
            ProbeInfo info = new ProbeInfo(node.path("version").asString(""), node.path("os").asString(""),
                node.path("arch").asString(""), node.path("pty_supported").asBoolean(false),
                node.path("sandbox_backend").asString(""), node.path("sandbox_available").asBoolean(false));
            cachedProbePath = path;
            cachedProbe = info;
            return Optional.of(info);
        } catch (IOException | RuntimeException e) {
            LOG.debug("探测 pilot-exec 能力失败：{}", e.getMessage());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    public static void resetForTests() {
        cachedProbePath = null;
        cachedProbe = null;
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

    /** 构建原生沙箱执行命令（macOS Seatbelt / Linux Landlock / Windows Restricted Token）。 */
    public static Optional<List<String>> buildSandboxCommand(Path workspace, Path workdir, Path tempDir,
        List<Path> writable, List<Path> denyWrite, List<Path> denyRead, Set<Integer> denyPorts, boolean network,
        boolean readOnly, List<String> command) {
        Optional<Path> binOpt = binary();
        if (binOpt.isEmpty() || command == null || command.isEmpty()) {
            return Optional.empty();
        }
        List<String> argv = new ArrayList<>();
        argv.add(binOpt.get().toString());
        argv.add("sandbox");
        if (workspace != null) {
            argv.add("--workspace");
            argv.add(workspace.toString());
        }
        if (workdir != null) {
            argv.add("--workdir");
            argv.add(workdir.toString());
        }
        if (tempDir != null) {
            argv.add("--temp");
            argv.add(tempDir.toString());
        }
        if (readOnly) {
            argv.add("--read-only");
        } else if (writable != null) {
            for (Path w : writable) {
                argv.add("--write");
                argv.add(w.toString());
            }
        }
        if (denyWrite != null) {
            for (Path d : denyWrite) {
                argv.add("--deny-write");
                argv.add(d.toString());
            }
        }
        if (denyRead != null) {
            for (Path r : denyRead) {
                argv.add("--deny-read");
                argv.add(r.toString());
            }
        }
        if (!network) {
            argv.add("--no-network");
        } else if (denyPorts != null) {
            for (Integer port : denyPorts) {
                if (port != null && port > 0 && port <= 65_535) {
                    argv.add("--deny-port");
                    argv.add(Integer.toString(port));
                }
            }
        }
        argv.add("--");
        argv.addAll(command);
        return Optional.of(List.copyOf(argv));
    }
}
