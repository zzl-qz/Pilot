package com.pilot.server.workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Shadow Git 底层支撑：动态排除扫描、受控子进程执行与 NUL 分隔路径编解码。
 */
@Slf4j
final class ShadowGitSupport {

    static final long MAX_SNAPSHOT_BYTES = 8L * 1024 * 1024;
    static final int MAX_SCAN_FILES = 100_000;
    static final long SCAN_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(6);
    static final int NESTED_GIT_PROBE_MAX_DEPTH = 4;
    static final Duration GIT_COMMAND_TIMEOUT = Duration.ofSeconds(15);
    static final Duration GIT_PROBE_TIMEOUT = Duration.ofSeconds(3);
    static final int MAX_STDOUT_BYTES = 16 * 1024 * 1024;

    static final Set<String> EXCLUDED_DIRS = Set.of(".git", ".pilot", ".gradle", ".idea", ".vscode", ".next", ".nuxt",
        ".turbo", ".cache", "coverage", "node_modules", "target", "build", "dist", "out", "__pycache__",
        ".pytest_cache", ".mypy_cache", ".ruff_cache", ".venv", "venv", ".analysis", ".parcel-cache", ".pnpm-store",
        ".yarn", "profiles", ".pilot-eval", ".pilot-maintenance");

    private ShadowGitSupport() {
    }

    /** 仅读元数据快速筛出超大文件、符号链接与嵌套子仓库，防止 git add 吃满磁盘或卡死。 */
    static Optional<List<String>> collectDynamicExcludes(Path workspace, Path shadowRoot, Path snapshotRoot) {
        List<String> excludes = new ArrayList<>();
        long deadline = System.nanoTime() + SCAN_BUDGET_NANOS;
        int[] count = {0};
        boolean[] aborted = {false};
        try {
            Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(workspace)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path norm = dir.toAbsolutePath().normalize();
                    String name = dir.getFileName().toString();
                    // 快照目录可能就在工作区里，不能把之前的备份又装进新的备份。
                    if (EXCLUDED_DIRS.contains(name) || norm.startsWith(shadowRoot)
                        || (snapshotRoot != null && norm.startsWith(snapshotRoot))) {
                        excludes.add("/" + toPosix(workspace.relativize(dir)) + "/");
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    // 浅层发现独立的 Git 仓库就跳过，避免把另一个项目的内容收进来。
                    int depth = dir.getNameCount() - workspace.getNameCount();
                    if (Files.isSymbolicLink(dir) || (depth <= NESTED_GIT_PROBE_MAX_DEPTH
                        && Files.exists(dir.resolve(".git"), LinkOption.NOFOLLOW_LINKS))) {
                        excludes.add("/" + toPosix(workspace.relativize(dir)) + "/");
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    count[0]++;
                    // 文件太多或检查超时都要标记为未完成，不能直接使用半份排除清单。
                    if (count[0] > MAX_SCAN_FILES || ((count[0] & 0xFF) == 0 && System.nanoTime() - deadline >= 0)) {
                        aborted[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attrs.isRegularFile() || Files.isSymbolicLink(file) || attrs.size() > MAX_SNAPSHOT_BYTES) {
                        excludes.add("/" + toPosix(workspace.relativize(file)));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    // 某个文件读不到就把它排除，其他文件仍能继续检查。
                    if (!file.equals(workspace)) {
                        excludes.add("/" + toPosix(workspace.relativize(file)));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return Optional.empty();
        }
        return aborted[0] ? Optional.empty() : Optional.of(excludes);
    }

    /** 固定忽略的目录和这次扫描发现的路径一起写入影子仓库的排除文件。 */
    static void writeExcludeFile(Path target, List<String> dynamicExcludes) throws IOException {
        Files.createDirectories(target.getParent());
        StringBuilder sb = new StringBuilder();
        for (String dir : EXCLUDED_DIRS) {
            sb.append(dir).append("/\n");
        }
        sb.append(".git\n");
        for (String extra : dynamicExcludes) {
            sb.append(extra).append('\n');
        }
        Files.writeString(target, sb.toString(), StandardCharsets.UTF_8);
    }

    /** 列出用户 Git 仓里命中 .gitignore 但已强制跟踪的文件。 */
    static List<String> userTrackedIgnoredFiles(Path workspace) {
        // 这里查的是用户自己的 Git 索引，找出现在被忽略但早已纳入版本管理的文件。
        ProcessBuilder pb = new ProcessBuilder("git", "ls-files", "-z", "--ignored", "--exclude-standard", "--cached")
            .directory(workspace.toFile());
        try {
            var captured = ProcessSupport.captureStdoutUtf8(pb, GIT_PROBE_TIMEOUT, MAX_STDOUT_BYTES);
            if (captured.exitCode() != 0 || captured.output().isEmpty()) {
                return List.of();
            }
            return parseNullSeparated(captured.output());
        } catch (IOException | TimeoutException | RuntimeException e) {
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }

    /** 读写影子仓库时指定独立的 Git 目录和工作区，需要时再换用临时索引。 */
    static ExecResult execGit(Path repoDir, Path workspace, Path tempIndex, List<String> command, byte[] stdin) {
        ProcessBuilder pb = new ProcessBuilder(command).directory(workspace.toFile());
        configureEnv(pb, repoDir, workspace, tempIndex);
        try {
            var captured = stdin == null ? ProcessSupport.captureStdoutUtf8(pb, GIT_COMMAND_TIMEOUT, MAX_STDOUT_BYTES)
                : ProcessSupport.captureStdoutUtf8WithStdin(pb, stdin, GIT_COMMAND_TIMEOUT, MAX_STDOUT_BYTES);
            return new ExecResult(captured.exitCode(), captured.output());
        } catch (IOException | TimeoutException | RuntimeException e) {
            return new ExecResult(-1, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ExecResult(-1, "interrupted");
        }
    }

    /** 创建仓库前还没有可切换的 Git 目录，单独准备初始化命令。 */
    static ExecResult execRaw(Path workDir, Path emptyConfig, List<String> command) {
        ProcessBuilder pb = new ProcessBuilder(command).directory(workDir.toFile());
        Map<String, String> env = pb.environment();
        // 不读系统和用户的 Git 配置，也别让后台进程停下来等终端输入。
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", emptyConfig.toString());
        env.put("GIT_TERMINAL_PROMPT", "0");
        try {
            var captured = ProcessSupport.captureStdoutUtf8(pb, GIT_COMMAND_TIMEOUT, MAX_STDOUT_BYTES);
            return new ExecResult(captured.exitCode(), captured.output());
        } catch (IOException | TimeoutException | RuntimeException e) {
            return new ExecResult(-1, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ExecResult(-1, "interrupted");
        }
    }

    /** 流式读取指定树下的单个 blob 原始字节，超过快照上限立即终止子进程。 */
    static Optional<byte[]> readBlobBytes(Path repoDir, Path workspace, String spec) {
        ProcessBuilder pb = new ProcessBuilder("git", "cat-file", "blob", spec);
        configureEnv(pb, repoDir, workspace, null);
        pb.directory(workspace.toFile());
        // 标准输出就是文件原件，不能混入错误信息。
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = null;
        try {
            process = pb.start();
            byte[] bytes = readBoundedProcessStdout(process);
            if (bytes == null) return Optional.empty();
            // 读完数据还要等 Git 正常退出，失败时不能把部分输出当成完整备份。
            if (!process.waitFor(GIT_COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return Optional.empty();
            }
            return process.exitValue() == 0 ? Optional.of(bytes) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return Optional.empty();
        }
    }

    private static byte[] readBoundedProcessStdout(Process process) throws IOException {
        try (InputStream stdout = process.getInputStream()) {
            return readBoundedStream(stdout, process);
        }
    }

    /** 从 Git 读回文件原件，连同二进制内容一起按字节计数。 */
    private static byte[] readBoundedStream(InputStream stdout, Process process) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        long total = 0;
        while ((read = stdout.read(buffer)) != -1) {
            total += read;
            // 超出容量就停止进程，不能把截短的文件留作回滚原件。
            if (total > MAX_SNAPSHOT_BYTES) {
                process.destroyForcibly();
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    /** 先确认命令能实际运行，找不到 Git 时由上层改用文件清单。 */
    static boolean probeGit() {
        ProcessBuilder pb = new ProcessBuilder("git", "--version");
        try {
            var captured = ProcessSupport.captureStdoutUtf8(pb, GIT_PROBE_TIMEOUT, 4096);
            return captured.exitCode() == 0;
        } catch (IOException | TimeoutException | RuntimeException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 仓库和索引指向快照自己的位置，工作目录仍用用户当前的项目。 */
    static void configureEnv(ProcessBuilder pb, Path repoDir, Path workspace, Path tempIndex) {
        Map<String, String> env = pb.environment();
        env.put("GIT_DIR", repoDir.toString());
        env.put("GIT_WORK_TREE", workspace.toString());
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", repoDir.resolve("empty.gitconfig").toString());
        env.put("GIT_TERMINAL_PROMPT", "0");
        if (tempIndex != null) {
            env.put("GIT_INDEX_FILE", tempIndex.toString());
        }
    }

    /** 用工作区完整路径区分同名项目，Windows 还要消除大小写差异。 */
    static String workspaceKey(Path workspace) {
        String key = workspace.toAbsolutePath().normalize().toString();
        if (HostOs.isWindows()) {
            key = key.toLowerCase(Locale.ROOT);
        }
        return Sha256.hex(key.getBytes(StandardCharsets.UTF_8)).substring(0, 16);
    }

    static String toPosix(Path relative) {
        return relative.toString().replace('\\', '/');
    }

    /** 路径里可以包含空格和换行，按 Git 的约定用空字节分开。 */
    static byte[] nullSeparatedBytes(List<String> paths) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String path : paths) {
            out.writeBytes(path.getBytes(StandardCharsets.UTF_8));
            out.write(0);
        }
        return out.toByteArray();
    }

    /** 读回文件清单时统一路径分隔符并去重，保留第一次出现的顺序。 */
    static List<String> parseNullSeparated(String raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> items = new LinkedHashSet<>();
        for (String token : raw.split("\0", -1)) {
            if (!token.isEmpty()) {
                items.add(token.replace('\\', '/'));
            }
        }
        return List.copyOf(items);
    }

    static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("清理影子仓库临时文件 {} 失败：{}", file, e.getMessage());
        }
    }

    @Getter
    static class ExecResult {

        private final int exitCode; // 子进程退出码
        private final String output; // 捕获的标准输出文本

        ExecResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }
}
