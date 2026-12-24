package com.pilot.server.workspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;
import com.pilot.server.workspace.ShadowGitSupport.ExecResult;

import lombok.extern.slf4j.Slf4j;

/**
 * 私有 Shadow Git 对象仓快照引擎：在不触碰用户自身 {@code .git} 目录的前提下，
 * 利用独立 bare 仓库、独占临时索引与空全局配置实现跨平台增量去重树快照。
 */
@Slf4j
public class ShadowGitSnapshotStore {

    private static final Pattern SHA_HEX = Pattern.compile("^[0-9a-f]{40,64}$"); // Git 树对象 SHA 格式校验

    private final Path shadowRoot; // Shadow Git 对象仓根目录
    private final Path snapshotRoot; // 运行快照根目录（扫描排除用，可为空）
    private final Map<String, Object> repoLocks = new ConcurrentHashMap<>(); // 按工作区隔离的仓库初始化锁
    private volatile Boolean gitAvailable; // 本机 git 可用性缓存

    public ShadowGitSnapshotStore(Path shadowRoot, Path snapshotRoot) {
        this.shadowRoot = Checks.isNotNull(shadowRoot, "shadowRoot 不能为空").toAbsolutePath().normalize();
        this.snapshotRoot = snapshotRoot == null ? null : snapshotRoot.toAbsolutePath().normalize();
    }

    /** 本机 {@code git} 是否可用（结果缓存，不重复派生子进程）。 */
    public boolean isAvailable() {
        Boolean cached = gitAvailable;
        if (cached != null) {
            return cached;
        }
        boolean ok = ShadowGitSupport.probeGit();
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
        // Git 要求全新的 GIT_INDEX_FILE 路径尚未存在，不能用 createTempFile 创建 0 字节文件
        Path tempIndex = tmpDir.resolve("idx-" + token);
        Path tempExclude = tmpDir.resolve("exc-" + token);
        try {
            Files.createDirectories(tmpDir);
            // 先排除存放快照的目录，免得把上次的备份也算进这次快照。
            Optional<List<String>> extraExcludes =
                ShadowGitSupport.collectDynamicExcludes(normalized, shadowRoot, snapshotRoot);
            if (extraExcludes.isEmpty()) {
                return Optional.empty();
            }
            ShadowGitSupport.writeExcludeFile(tempExclude, extraExcludes.get());
            List<String> addCmd = List.of("git", "-c", "core.excludesFile=" + tempExclude.toString().replace('\\', '/'),
                "add", "-A", "--", ".");
            ExecResult added = ShadowGitSupport.execGit(repoDir, normalized, tempIndex, addCmd, null);
            if (added.getExitCode() != 0) {
                log.debug("Shadow Git add 失败 workspace={} code={} out={}", normalized, added.getExitCode(),
                    added.getOutput());
                return Optional.empty();
            }
            // 用户 Git 仓里可能存在被 .gitignore 命中但已强制跟踪的源码文件，显式补进索引
            stageUserTrackedIgnoredFiles(repoDir, normalized, tempIndex);
            // 这里只写出目录树，不需要在用户的仓库里生成一次提交。
            ExecResult tree = ShadowGitSupport.execGit(repoDir, normalized, tempIndex, List.of("git", "write-tree"),
                null);
            if (tree.getExitCode() != 0) {
                log.debug("Shadow Git write-tree 失败 workspace={} code={} out={}", normalized, tree.getExitCode(),
                    tree.getOutput());
                return Optional.empty();
            }
            String sha = tree.getOutput().strip();
            return SHA_HEX.matcher(sha).matches() ? Optional.of(sha) : Optional.empty();
        } catch (IOException | RuntimeException e) {
            log.debug("Shadow Git 捕获树快照异常 workspace={}", normalized, e);
            return Optional.empty();
        } finally {
            ShadowGitSupport.deleteQuietly(tempIndex);
            ShadowGitSupport.deleteQuietly(tempExclude);
        }
    }

    /** 对比两棵快照树之间的全部变更路径（新增、修改、删除），按字典序返回 POSIX 相对路径。 */
    public Optional<List<String>> diffNames(Path workspace, String fromTree, String toTree) {
        if (workspace == null || !isValidTree(fromTree) || !isValidTree(toTree) || !isAvailable()) {
            return Optional.empty();
        }
        // 树编号相同才可以直接说没有改动，这和取不到对比结果不同。
        if (fromTree.equals(toTree)) {
            return Optional.of(List.of());
        }
        Path normalized = workspace.toAbsolutePath().normalize();
        Optional<Path> repoOpt = existingRepo(normalized);
        if (repoOpt.isEmpty()) {
            return Optional.empty();
        }
        // 递归列出变化的文件名，用空字符分隔，保留路径里的换行。
        ExecResult result = ShadowGitSupport.execGit(repoOpt.get(), normalized, null,
            List.of("git", "diff-tree", "-r", "--no-commit-id", "--name-only", "-z", fromTree, toTree), null);
        if (result.getExitCode() != 0) {
            log.debug("Shadow Git diff-tree 失败 workspace={} {}..{} out={}", normalized, fromTree, toTree,
                result.getOutput());
            return Optional.empty();
        }
        List<String> paths = ShadowGitSupport.parseNullSeparated(result.getOutput());
        return Optional.of(paths.stream().sorted().toList());
    }

    /** 读取指定快照树中某个相对路径的原始字节；该文件在树中不存在或超限时返回空。 */
    public Optional<byte[]> readBlob(Path workspace, String tree, String relativePath) {
        if (workspace == null || !isValidTree(tree) || relativePath == null || relativePath.isBlank()
            || !isAvailable()) {
            return Optional.empty();
        }
        // 路径要作为树中的文件名使用，先排除绝对路径和非法片段。
        String normalizedPath = relativePath.replace('\\', '/');
        if (normalizedPath.startsWith("/") || normalizedPath.contains("..") || normalizedPath.indexOf('\0') >= 0) {
            return Optional.empty();
        }
        Path normalized = workspace.toAbsolutePath().normalize();
        Optional<Path> repoOpt = existingRepo(normalized);
        if (repoOpt.isEmpty()) {
            return Optional.empty();
        }
        // 从指定的历史版本读原始字节，不看当前磁盘上的文件。
        return ShadowGitSupport.readBlobBytes(repoOpt.get(), normalized, tree + ":" + normalizedPath);
    }

    public static boolean isValidTree(String tree) {
        return tree != null && SHA_HEX.matcher(tree).matches();
    }

    /** 用户仓库已经跟踪的文件，即使后来被忽略也得补进影子仓库。 */
    private static void stageUserTrackedIgnoredFiles(Path repoDir, Path normalized, Path tempIndex) {
        if (!WorkspaceGit.insideGitRepo(normalized)) return;
        List<String> trackedIgnored = ShadowGitSupport.userTrackedIgnoredFiles(normalized);
        if (trackedIgnored.isEmpty()) return;
        byte[] stdin = ShadowGitSupport.nullSeparatedBytes(trackedIgnored);
        ShadowGitSupport.execGit(repoDir, normalized, tempIndex,
            List.of("git", "add", "-f", "--pathspec-from-file=-", "--pathspec-file-nul"), stdin);
    }

    /** 查历史时只找已有仓库，不能临时建一个空仓库冒充旧记录。 */
    private Optional<Path> existingRepo(Path workspace) {
        Path repoDir = shadowRoot.resolve(ShadowGitSupport.workspaceKey(workspace));
        return Files.isRegularFile(repoDir.resolve("HEAD")) ? Optional.of(repoDir) : Optional.empty();
    }

    /** 每个工作区用自己的影子仓库存快照，不占用用户正在操作的 Git 仓库。 */
    private Optional<Path> ensureRepo(Path workspace) {
        String key = ShadowGitSupport.workspaceKey(workspace);
        // 同一个工作区第一次可能有几个请求同时进来，只允许初始化一次。
        Object lock = repoLocks.computeIfAbsent(key, ignored -> new Object());
        synchronized (lock) {
            Path repoDir = shadowRoot.resolve(key);
            if (Files.isRegularFile(repoDir.resolve("HEAD"))) {
                return Optional.of(repoDir);
            }
            try {
                Files.createDirectories(repoDir);
                // 准备独立的空配置，不让用户全局 Git 设置影响快照。
                Path emptyConfig = repoDir.resolve("empty.gitconfig");
                if (!Files.exists(emptyConfig)) {
                    Files.writeString(emptyConfig, "", StandardCharsets.UTF_8);
                }
                ExecResult init =
                    ShadowGitSupport.execRaw(repoDir, emptyConfig, List.of("git", "init", "--bare", "--quiet"));
                if (init.getExitCode() != 0) {
                    log.debug("初始化 Shadow Git 失败 repo={} out={}", repoDir, init.getOutput());
                    return Optional.empty();
                }
                // 快照要保留原来的换行符，也要能处理长路径和非英文文件名。
                ShadowGitSupport.execGit(repoDir, workspace, null, List.of("git", "config", "core.autocrlf", "false"),
                    null);
                ShadowGitSupport.execGit(repoDir, workspace, null, List.of("git", "config", "core.safecrlf", "false"),
                    null);
                ShadowGitSupport.execGit(repoDir, workspace, null, List.of("git", "config", "core.quotepath", "false"),
                    null);
                ShadowGitSupport.execGit(repoDir, workspace, null, List.of("git", "config", "core.longpaths", "true"),
                    null);
                ShadowGitSupport.execGit(repoDir, workspace, null, List.of("git", "config", "gc.auto", "256"), null);
                ShadowGitSupport.writeExcludeFile(repoDir.resolve("info").resolve("exclude"), List.of());
                return Optional.of(repoDir);
            } catch (IOException | RuntimeException e) {
                log.debug("初始化 Shadow Git 异常 repo={}", repoDir, e);
                return Optional.empty();
            }
        }
    }
}
