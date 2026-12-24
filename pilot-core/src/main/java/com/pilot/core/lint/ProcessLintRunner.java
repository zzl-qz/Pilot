package com.pilot.core.lint;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 基于系统 shell 的 lint 执行器：命令源自仓库自身清单，工作目录锁定在仓库根目录，
 * Windows 走 cmd.exe，其余平台走 sh，避免硬编码单平台路径或命令
 */
public class ProcessLintRunner implements LintRunner {

    public static final ProcessLintRunner INSTANCE = new ProcessLintRunner(); // 无状态全局单例执行器

    private static final int MAX_OUTPUT_CHARS = 16_000; // 解码后保留的最大字符数
    private static final int MAX_OUTPUT_BYTES = 64 * 1024; // 原始字节截断上限，避免按字符截断切断 UTF-8 多字节序列
    private static final long DRAIN_JOIN_MILLIS = 1_000L; // 等待输出排空线程收尾的超时毫秒数

    private ProcessLintRunner() {
    }

    /** 在工作区根目录执行 lint 命令，带本地 node_modules/.bin PATH 注入、有界排空和超时整树终止 */
    @Override
    public LintResult run(Path workspace, String command, int timeoutSeconds) {
        if (workspace == null || command == null || command.isBlank()) {
            return LintResult.failedToStart("没有可执行的 lint 命令");
        }

        // 1. 启动工作区子进程，并将仓库本地 node_modules/.bin 前置到 PATH
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(shell(command))
                    .directory(workspace.toFile())
                    .redirectErrorStream(true);
            prependLocalNodeBin(builder.environment(), workspace);
            process = builder.start();
        } catch (Exception e) {
            return LintResult.failedToStart(e.getMessage() == null ? "无法启动 lint" : e.getMessage());
        }

        // 2. 启动后台线程持续排空管道原始字节，并按超时时限等待退出
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> drain(process.getInputStream(), output), "lint-output");
        reader.setDaemon(true);
        reader.start();
        try {
            boolean finished = process.waitFor(Math.max(1, timeoutSeconds), TimeUnit.SECONDS);
            if (!finished) {
                ProcessSupport.terminate(process);
                reader.join(DRAIN_JOIN_MILLIS);
                return new LintResult(-1, clip(decode(output)), true, true);
            }
            reader.join(DRAIN_JOIN_MILLIS);
            return new LintResult(process.exitValue(), clip(decode(output)), false, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ProcessSupport.terminate(process);
            return LintResult.failedToStart("lint 被中断");
        }
    }

    /** 按宿主操作系统包装 shell 参数（Windows 用 cmd /d /s /c，其余平台用 sh -c） */
    static List<String> shell(String command) {
        if (HostOs.isWindows()) {
            return List.of("cmd.exe", "/d", "/s", "/c", command);
        }
        return List.of("sh", "-c", command);
    }

    /**
     * 展开 package.json 脚本正文后不再经过 npm/pnpm 包装器，因此把仓库本地 {@code node_modules/.bin}
     * 前置到 {@code PATH}，跨平台兼容 Windows（{@code Path} + {@code ;}）与 POSIX（{@code PATH} + {@code :}）
     */
    static void prependLocalNodeBin(Map<String, String> env, Path workspace) {
        if (env == null || workspace == null) {
            return;
        }
        Path localBin = workspace.resolve("node_modules").resolve(".bin").toAbsolutePath().normalize();
        if (!Files.isDirectory(localBin)) {
            return;
        }

        // 兼容 Windows 大小写不敏感的环境变量键名（如 Path vs PATH），避免写入重复键
        String pathKey = "PATH";
        for (String key : env.keySet()) {
            if ("PATH".equalsIgnoreCase(key)) {
                pathKey = key;
                break;
            }
        }

        // 已经在 PATH 里就不重复前置，否则插到最前让项目本地 eslint/biome 压过全局版本
        String binDir = localBin.toString();
        String existing = env.get(pathKey);
        if (existing == null || existing.isBlank()) {
            env.put(pathKey, binDir);
            return;
        }
        for (String entry : existing.split(Pattern.quote(File.pathSeparator))) {
            if (binDir.equals(entry)) {
                return;
            }
        }
        env.put(pathKey, binDir + File.pathSeparator + existing);
    }

    /**
     * 只累积原始字节，读完再统一解码：Windows 中文环境下子进程常输出 GBK，
     * 边读边按 UTF-8 解码会把「不是内部或外部命令」损坏成乱码导致缺命令误判
     */
    private static void drain(InputStream input, ByteArrayOutputStream output) {
        try {
            drainStream(input, output);
        } catch (Exception ignored) {
            // 进程被超时终止时读端会断开，保留已读取的部分输出
        }
    }

    /** 持续读空子进程输出流，前 64KB 写入缓冲，超出部分直接丢弃但照常排空防死锁 */
    private static void drainStream(InputStream input, ByteArrayOutputStream output) throws IOException {
        byte[] buf = new byte[4096];
        int n;
        // 输出超限时仍必须持续读空子进程管道，防止子进程写满 64KB OS 管道缓冲后永久死锁
        while ((n = input.read(buf)) >= 0) {
            int remaining = MAX_OUTPUT_BYTES - output.size();
            if (remaining <= 0) continue;
            output.write(buf, 0, Math.min(n, remaining));
        }
    }

    private static String decode(ByteArrayOutputStream output) {
        return ProcessSupport.decode(output.toByteArray());
    }

    /** 统一换行符并按最大字符数裁剪输出，防巨型报错刷爆提示词 */
    private static String clip(String text) {
        String normalized = text.replace("\r\n", "\n").strip();
        return normalized.length() <= MAX_OUTPUT_CHARS ? normalized : normalized.substring(0, MAX_OUTPUT_CHARS);
    }
}
