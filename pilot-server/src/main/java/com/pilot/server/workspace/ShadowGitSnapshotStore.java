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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;

import lombok.extern.slf4j.Slf4j;

/**
 * 私有 Shadow Git 对象仓快照引擎：在不触碰用户自身 {@code .git} 目录的前提下，
 * 利用 Git 内容寻址树（{@code write-tree} / {@code diff-tree} / {@code cat-file}）
 * 以毫秒级增量去重的方式捕获工作区状态，替代每条命令整仓复制 128 MB 文件。
 *
 * <p>跨平台与防污染保证：
 * <ul>
 *   <li>每个工作区对应独立 bare 仓库 {@code <shadowRoot>/<hash>/}，通过 {@code GIT_DIR} +
 *       {@code GIT_WORK_TREE} + 每次独占的临时 {@code GIT_INDEX_FILE} 运作，永不修改用户仓库、
 *       不产生 {@code index.lock} 竞争；</li>
 *   <li>通过仓库内的空 {@code empty.gitconfig} + {@code GIT_CONFIG_NOSYSTEM=1} 隔绝全局配置，
 *       Windows/macOS/Linux 表现一致且不依赖 {@code /dev/null} 或 {@code NUL}；</li>
 *   <li>若本机未安装 {@code git} 或超大目录扫描超时，全部方法返回空结果并由
 *       {@link RunSnapshotService} 无缝降级到传统文件快照路径。</li>
 * </ul>
 */
@Slf4j
public final class ShadowGitSnapshotStore {
    private static final long MAX_SNAPSHOT_BYTES = 8L * 1024 * 1024;
    private static final int MAX_SCAN_FILES = 100_000;
    private static final long SCAN_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final Duration GIT_COMMAND_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration GIT_PROBE_TIMEOUT = Duration.ofSeconds(3);
    private static final int MAX_STDOUT_BYTES = 16 * 1024 * 1024;
    private static final Pattern SHA_HEX = Pattern.compile("^[0-9a-f]{40,64}$");

    private static final Set<String> EXCLUDED_DIRS = Set.of(".git", ".pilot", ".gradle", ".idea", ".vscode", ".next",
        ".nuxt", ".turbo", ".cache", "coverage", "node_modules", "target", "build", "dist", "out", "__pycache__",
        ".pytest_cache", ".mypy_cache", ".ruff_cache", ".venv", "venv", ".analysis", ".parcel-cache", ".pnpm-store",
        ".yarn", "profiles", ".pilot-eval", ".pilot-maintenance");

    private final Path shadowRoot;
    private final Path snapshotRoot;
    private final Map<String, Object> repoLocks = new ConcurrentHashMap<>();
    private volatile Boolean gitAvailable;

    public ShadowGitSnapshotStore(Path shadowRoot, Path snapshotRoot) {
        this.shadowRoot = shadowRoot.toAbsolutePath().normalize();
        this.snapshotRoot = snapshotRoot == null ? null : snapshotRoot.toAbsolutePath().normalize();
    }

    /** 本机 {@code git} 是否可用（结果缓存，不重复派生子进程）。 */
    public boolean isAvailable() {
        Boolean cached = gitAvailable;
        if (cached != null) {
            return cached;
        }
        boolean ok = probeGit();
        gitAvailable = ok;
        return ok;
    }

    /** 为当前工作区生成一份内容寻址树快照（返回 40 位树 SHA）；不可用或超时时返回空。 */
    public Optional<String> captureTree(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace) || !isAvailable()) {
            return Optional.empty();
        }
        Path normalized = workspace.toAbsolutePath().normalize();
        Optional<Path> repoOpt = ensureRepo(normalized);
        if (repoOpt.isEmpty()) {
            return Optional.empty();
        }
        Path repoDir = repoOpt.get();
        Path tmpDir = repoDir.resolve("tmp");
        String token = UUID.randomUUID().toString().replace("-", "");
        // Git 要求全新的 GIT_INDEX_FILE 路径尚未存在，不能用 createTempFile 创建 0 字节文件。
        Path tempIndex = tmpDir.resolve("idx-" + token);
        Path tempExclude = tmpDir.resolve("exc-" + token);
        try {
            Files.createDirectories(tmpDir);
            Optional<List<String>> extraExcludes = collectDynamicExcludes(normalized);
            if (extraExcludes.isEmpty()) {
                return Optional.empty();
            }
            writeExcludeFile(tempExclude, extraExcludes.get());
            List<String> addCmd = List.of("git", "-c", "core.excludesFile=" + tempExclude.toString().replace('\\', '/'),
                "add", "-A", "--", ".");
            ExecResult added = execGit(repoDir, normalized, tempIndex, addCmd, null);
            if (added.exitCode() != 0) {
                log.debug("Shadow Git add 失败 workspace={} code={} out={}", normalized, added.exitCode(),
                    added.output());
                return Optional.empty();
            }
            // 用户 Git 仓里可能存在被 .gitignore 命中但已强制跟踪的源码文件，显式补进索引。
            if (insideGitRepo(normalized)) {
                List<String> trackedIgnored = userTrackedIgnoredFiles(normalized);
                if (!trackedIgnored.isEmpty()) {
                    byte[] stdin = nullSeparatedBytes(trackedIgnored);
                    execGit(repoDir, normalized, tempIndex,
                        List.of("git", "add", "-f", "--pathspec-from-file=-", "--pathspec-file-nul"), stdin);
                }
            }
            ExecResult tree = execGit(repoDir, normalized, tempIndex, List.of("git", "write-tree"), null);
            if (tree.exitCode() != 0) {
                log.debug("Shadow Git write-tree 失败 workspace={} code={} out={}", normalized, tree.exitCode(),
                    tree.output());
                return Optional.empty();
            }
            String sha = tree.output().strip();
            return SHA_HEX.matcher(sha).matches() ? Optional.of(sha) : Optional.empty();
        } catch (IOException | RuntimeException e) {
            log.debug("Shadow Git 捕获树快照异常 workspace={}", normalized, e);
            return Optional.empty();
        } finally {
            deleteQuietly(tempIndex);
            deleteQuietly(tempExclude);
        }
    }

    /** 对比两棵快照树之间的全部变更路径（新增、修改、删除），按字典序返回 POSIX 相对路径。 */
    public Optional<List<String>> diffNames(Path workspace, String fromTree, String toTree) {
        if (workspace == null || !isValidTree(fromTree) || !isValidTree(toTree) || !isAvailable()) {
            return Optional.empty();
        }
        if (fromTree.equals(toTree)) {
            return Optional.of(List.of());
        }
        Path normalized = workspace.toAbsolutePath().normalize();
        Optional<Path> repoOpt = existingRepo(normalized);
        if (repoOpt.isEmpty()) {
            return Optional.empty();
        }
        ExecResult result = execGit(repoOpt.get(), normalized, null,
            List.of("git", "diff-tree", "-r", "--no-commit-id", "--name-only", "-z", fromTree, toTree), null);
        if (result.exitCode() != 0) {
            log.debug("Shadow Git diff-tree 失败 workspace={} {}..{} out={}", normalized, fromTree, toTree,
                result.output());
            return Optional.empty();
        }
        List<String> paths = parseNullSeparated(result.output());
        return Optional.of(paths.stream().sorted().toList());
    }

    /** 读取指定快照树中某个相对路径的原始字节；该文件在树中不存在或超限时返回空。 */
    public Optional<byte[]> readBlob(Path workspace, String tree, String relativePath) {
        if (workspace == null || !isValidTree(tree) || relativePath == null || relativePath.isBlank()
            || !isAvailable()) {
            return Optional.empty();
        }
        String normalizedPath = relativePath.replace('\\', '/');
        if (normalizedPath.startsWith("/") || normalizedPath.contains("..") || normalizedPath.indexOf('\0') >= 0) {
            return Optional.empty();
        }
        Path normalized = workspace.toAbsolutePath().normalize();
        Optional<Path> repoOpt = existingRepo(normalized);
        if (repoOpt.isEmpty()) {
            return Optional.empty();
        }
        Path repoDir = repoOpt.get();
        String spec = tree + ":" + normalizedPath;
        ProcessBuilder pb = new ProcessBuilder("git", "cat-file", "blob", spec);
        configureEnv(pb, repoDir, normalized, null);
        pb.directory(normalized.toFile());
        Process process = null;
        try {
            process = pb.start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream stdout = process.getInputStream()) {
                byte[] buffer = new byte[8192];
                int read;
                long total = 0;
                while ((read = stdout.read(buffer)) != -1) {
                    total += read;
                    if (total > MAX_SNAPSHOT_BYTES) {
                        process.destroyForcibly();
                        return Optional.empty();
                    }
                    out.write(buffer, 0, read);
                }
            }
            if (!process.waitFor(GIT_COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return Optional.empty();
            }
            return process.exitValue() == 0 ? Optional.of(out.toByteArray()) : Optional.empty();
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

    public static boolean isValidTree(String tree) {
        return tree != null && SHA_HEX.matcher(tree).matches();
    }

    private Optional<Path> existingRepo(Path workspace) {
        Path repoDir = repoDir(workspace);
        return Files.isRegularFile(repoDir.resolve("HEAD")) ? Optional.of(repoDir) : Optional.empty();
    }

    private Optional<Path> ensureRepo(Path workspace) {
        String key = workspaceKey(workspace);
        Object lock = repoLocks.computeIfAbsent(key, ignored -> new Object());
        synchronized (lock) {
            Path repoDir = shadowRoot.resolve(key);
            if (Files.isRegularFile(repoDir.resolve("HEAD"))) {
                return Optional.of(repoDir);
            }
            try {
                Files.createDirectories(repoDir);
                Path emptyConfig = repoDir.resolve("empty.gitconfig");
                if (!Files.exists(emptyConfig)) {
                    Files.writeString(emptyConfig, "", StandardCharsets.UTF_8);
                }
                ExecResult init = execRaw(repoDir, emptyConfig, List.of("git", "init", "--bare", "--quiet"));
                if (init.exitCode() != 0) {
                    log.debug("初始化 Shadow Git 失败 repo={} out={}", repoDir, init.output());
                    return Optional.empty();
                }
                execGit(repoDir, workspace, null, List.of("git", "config", "core.autocrlf", "false"), null);
                execGit(repoDir, workspace, null, List.of("git", "config", "core.safecrlf", "false"), null);
                execGit(repoDir, workspace, null, List.of("git", "config", "core.quotepath", "false"), null);
                execGit(repoDir, workspace, null, List.of("git", "config", "core.longpaths", "true"), null);
                execGit(repoDir, workspace, null, List.of("git", "config", "gc.auto", "256"), null);
                writeExcludeFile(repoDir.resolve("info").resolve("exclude"), List.of());
                return Optional.of(repoDir);
            } catch (IOException | RuntimeException e) {
                log.debug("初始化 Shadow Git 异常 repo={}", repoDir, e);
                return Optional.empty();
            }
        }
    }

    /** 仅读元数据（不读文件内容）快速筛出超大文件、符号链接与嵌套子仓库，防止 git add 吃满磁盘或卡死。 */
    private Optional<List<String>> collectDynamicExcludes(Path workspace) {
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
                    if (EXCLUDED_DIRS.contains(name) || norm.startsWith(shadowRoot)
                        || (snapshotRoot != null && norm.startsWith(snapshotRoot))) {
                        excludes.add("/" + toPosix(workspace.relativize(dir)) + "/");
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (Files.isSymbolicLink(dir) || Files.exists(dir.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
                        excludes.add("/" + toPosix(workspace.relativize(dir)) + "/");
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    count[0]++;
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

    private void writeExcludeFile(Path target, List<String> dynamicExcludes) throws IOException {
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

    private List<String> userTrackedIgnoredFiles(Path workspace) {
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

    private ExecResult execGit(Path repoDir, Path workspace, Path tempIndex, List<String> command, byte[] stdin) {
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

    private ExecResult execRaw(Path workDir, Path emptyConfig, List<String> command) {
        ProcessBuilder pb = new ProcessBuilder(command).directory(workDir.toFile());
        Map<String, String> env = pb.environment();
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

    private static void configureEnv(ProcessBuilder pb, Path repoDir, Path workspace, Path tempIndex) {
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

    private boolean probeGit() {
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

    private Path repoDir(Path workspace) {
        return shadowRoot.resolve(workspaceKey(workspace));
    }

    private static String workspaceKey(Path workspace) {
        String key = workspace.toAbsolutePath().normalize().toString();
        if (HostOs.isWindows()) {
            key = key.toLowerCase(Locale.ROOT);
        }
        return Sha256.hex(key.getBytes(StandardCharsets.UTF_8)).substring(0, 16);
    }

    private static boolean insideGitRepo(Path workspace) {
        Path current = workspace.toAbsolutePath().normalize();
        for (int depth = 0; current != null && depth < 16; depth++, current = current.getParent()) {
            if (Files.exists(current.resolve(".git"))) {
                return true;
            }
        }
        return false;
    }

    private static String toPosix(Path relative) {
        return relative.toString().replace('\\', '/');
    }

    private static byte[] nullSeparatedBytes(List<String> paths) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String p : paths) {
            out.writeBytes(p.getBytes(StandardCharsets.UTF_8));
            out.write(0);
        }
        return out.toByteArray();
    }

    private static List<String> parseNullSeparated(String raw) {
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

    private static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
        }
    }

    private record ExecResult(int exitCode, String output) {
    }
}
