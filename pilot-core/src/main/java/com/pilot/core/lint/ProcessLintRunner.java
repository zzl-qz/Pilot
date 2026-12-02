package com.pilot.core.lint;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;

/**
 * 用系统 shell 跑 lint。命令来自仓库自己的清单，工作目录锁在该仓库根。
 * Windows 用 cmd.exe，其他系统用 sh，避免把路径写死成某一个平台。
 */
public final class ProcessLintRunner implements LintRunner {
    public static final ProcessLintRunner INSTANCE = new ProcessLintRunner();
    private static final int MAX_OUTPUT_CHARS = 16_000;
    /** 按字节截断后再解码：中文在 UTF-8 下占 3 字节，按字符数截断会把多字节序列切断。 */
    private static final int MAX_OUTPUT_BYTES = 64 * 1024;

    private ProcessLintRunner() {
    }

    @Override
    public LintResult run(Path workspace, String command, int timeoutSeconds) {
        if (workspace == null || command == null || command.isBlank()) {
            return LintResult.failedToStart("没有可执行的 lint 命令");
        }
        Process process;
        try {
            ProcessBuilder builder =
                new ProcessBuilder(shell(command)).directory(workspace.toFile()).redirectErrorStream(true);
            prependLocalNodeBin(builder.environment(), workspace);
            process = builder.start();
        } catch (Exception e) {
            return LintResult.failedToStart(e.getMessage() == null ? "无法启动 lint" : e.getMessage());
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> drain(process.getInputStream(), output), "lint-output");
        reader.setDaemon(true);
        reader.start();
        try {
            boolean finished = process.waitFor(Math.max(1, timeoutSeconds), TimeUnit.SECONDS);
            if (!finished) {
                ProcessSupport.terminate(process);
                reader.join(1_000);
                return new LintResult(-1, clip(decode(output)), true, true);
            }
            reader.join(1_000);
            return new LintResult(process.exitValue(), clip(decode(output)), false, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ProcessSupport.terminate(process);
            return LintResult.failedToStart("lint 被中断");
        }
    }

    static List<String> shell(String command) {
        if (HostOs.isWindows()) {
            return List.of("cmd.exe", "/d", "/s", "/c", command);
        }
        return List.of("sh", "-c", command);
    }

    /**
     * {@link ProjectLint#freeze} 展开 {@code package.json} 的 lint 脚本正文以防中途篡改；
     * 展开后不再经过 npm/pnpm 包装器，因此需把仓库本地 {@code node_modules/.bin} 前置到 {@code PATH}，
     * 跨平台兼容 Windows（{@code Path} + {@code ;}）与 POSIX（{@code PATH} + {@code :}）。
     */
    static void prependLocalNodeBin(Map<String, String> env, Path workspace) {
        if (env == null || workspace == null) {
            return;
        }
        Path localBin = workspace.resolve("node_modules").resolve(".bin").toAbsolutePath().normalize();
        if (!Files.isDirectory(localBin)) {
            return;
        }
        String pathKey = "PATH";
        for (String key : env.keySet()) {
            if ("PATH".equalsIgnoreCase(key)) {
                pathKey = key;
                break;
            }
        }
        String binDir = localBin.toString();
        String existing = env.get(pathKey);
        if (existing == null || existing.isBlank()) {
            env.put(pathKey, binDir);
            return;
        }
        for (String entry : existing.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (binDir.equals(entry)) {
                return;
            }
        }
        env.put(pathKey, binDir + File.pathSeparator + existing);
    }

    /**
     * 只累积原始字节，读完再整体解码。Windows 中文系统的子进程按 GBK 输出，
     * 边读边按 UTF-8 解码会把「不是内部或外部命令」变成乱码，缺命令就被误判成通过。
     */
    private static void drain(InputStream input, ByteArrayOutputStream output) {
        try {
            byte[] buf = new byte[4096];
            int n;
            // 输出超限时仍必须持续读空子进程管道，防止子进程在写满 64KB OS 管道缓冲区后永久死锁。
            while ((n = input.read(buf)) >= 0) {
                int remaining = MAX_OUTPUT_BYTES - output.size();
                if (remaining > 0) {
                    output.write(buf, 0, Math.min(n, remaining));
                }
            }
        } catch (Exception ignored) {
            // 进程被超时杀掉时读端会断，输出保留已经拿到的部分
        }
    }

    private static String decode(ByteArrayOutputStream output) {
        return ProcessSupport.decode(output.toByteArray());
    }

    private static String clip(String text) {
        String normalized = text.replace("\r\n", "\n").strip();
        return normalized.length() <= MAX_OUTPUT_CHARS ? normalized : normalized.substring(0, MAX_OUTPUT_CHARS);
    }
}
