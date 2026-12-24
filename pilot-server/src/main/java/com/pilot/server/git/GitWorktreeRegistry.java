package com.pilot.server.git;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.nativebridge.PilotNativeGit;
import com.pilot.kit.util.Checks;
import com.pilot.server.git.GitWorktreeProcess.CommandResult;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.store.PilotDataDir;

import lombok.extern.slf4j.Slf4j;

/**
 * Git worktree 登记存储、路径反查、状态列表与失效登记清理协作者。
 */
@Slf4j
class GitWorktreeRegistry {

    private static final Pattern REGISTRATION_FILE_PATTERN = Pattern.compile("wt_[a-f0-9]{8}\\.properties"); // 合法登记文件名模式
    private static final Pattern WORKTREE_ID_PATTERN = Pattern.compile("wt_[a-f0-9]{8}"); // 合法 worktree 标识模式

    private final PilotDataDir dataDir; // 数据根目录

    GitWorktreeRegistry(PilotDataDir dataDir) {
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
    }

    Path location(Path root, String id) {
        Path inside = dataDir.file("worktrees", id);
        if (!inside.startsWith(root)) {
            return inside;
        }
        String key = Integer.toHexString(root.toString().hashCode());
        return Path.of(System.getProperty("user.home"), ".pilot", "worktrees", key, id);
    }

    Path registryDir() {
        Path dir = dataDir.file("worktrees");
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalArgumentException("无法建立 worktree 登记目录：" + e.getMessage());
        }
        return dir;
    }

    void store(GitWorktrees.Meta meta) {
        Properties properties = new Properties();
        properties.setProperty("id", meta.id());
        properties.setProperty("path", meta.path());
        properties.setProperty("base", meta.base());
        properties.setProperty("branch", meta.branch());
        properties.setProperty("commit", meta.commit());
        if (meta.worktreeBranch() != null && !meta.worktreeBranch().isBlank()) {
            properties.setProperty("worktreeBranch", meta.worktreeBranch());
        }
        Path file = registryDir().resolve(meta.id() + ".properties");
        try (OutputStreamWriter writer = new OutputStreamWriter(Files.newOutputStream(file), StandardCharsets.UTF_8)) {
            properties.store(writer, "pilot worktree");
        } catch (IOException e) {
            throw new IllegalArgumentException("无法登记 worktree：" + e.getMessage());
        }
    }

    GitWorktrees.Meta load(Path file) {
        Properties properties = new Properties();
        try (InputStreamReader reader = new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            return null;
        }
        String id = properties.getProperty("id");
        String path = properties.getProperty("path");
        String base = properties.getProperty("base");
        if (id == null || path == null || base == null) {
            return null;
        }
        return new GitWorktrees.Meta(id, path, base, properties.getProperty("branch", ""),
            properties.getProperty("commit", ""), properties.getProperty("worktreeBranch", ""));
    }

    void deleteRegistration(String id) {
        try {
            Files.deleteIfExists(registryDir().resolve(id + ".properties"));
        } catch (IOException e) {
            throw new IllegalArgumentException("worktree 已移除，但登记没删掉：" + e.getMessage());
        }
    }

    void deleteRegistrationQuietly(String id, RuntimeException failure) {
        try {
            Files.deleteIfExists(registryDir().resolve(id + ".properties"));
        } catch (Exception cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    Optional<GitWorktrees.Meta> findByPath(Path path) {
        if (path == null) return Optional.empty();
        String wantedReal = GitWorktreeProcess.normalizePath(path);
        Path wantedAbs = path.toAbsolutePath().normalize();
        try (Stream<Path> files = Files.list(registryDir())) {
            List<Path> propFiles = files.filter(item -> item.getFileName().toString().endsWith(".properties")).toList();
            return findMatchingRegistration(propFiles, wantedReal, wantedAbs);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private Optional<GitWorktrees.Meta> findMatchingRegistration(List<Path> propFiles, String wantedReal,
        Path wantedAbs) {
        for (Path file : propFiles) {
            GitWorktrees.Meta meta = load(file);
            if (meta == null) continue;
            Path metaPath = Path.of(meta.path());
            if (GitWorktreeProcess.normalizePath(metaPath).equals(wantedReal)
                || metaPath.toAbsolutePath().normalize().equals(wantedAbs)) {
                return Optional.of(meta);
            }
        }
        return Optional.empty();
    }

    /** 仅读取 Pilot 登记文件，工作树内容由备份范围决定。 */
    List<GitWorktrees.Meta> registrations() throws IOException {
        Path directory = dataDir.file("worktrees");
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (var files = Files.list(directory)) {
            List<GitWorktrees.Meta> result = new ArrayList<>();
            for (Path file : files
                .filter(item -> REGISTRATION_FILE_PATTERN.matcher(item.getFileName().toString()).matches()).sorted()
                .toList()) {
                Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS),
                    () -> new IOException("worktree 登记不可读取：" + file));
                GitWorktrees.Meta meta = load(file);
                Checks.isTrue(meta != null && file.getFileName().toString().equals(meta.id() + ".properties"),
                    () -> new IOException("worktree 登记无效：" + file));
                result.add(meta);
            }
            return List.copyOf(result);
        }
    }

    void restoreRegistration(GitWorktrees.Meta meta) {
        Checks.isNotNull(meta, "meta 不能为空");
        Checks.isTrue(meta.id() != null && WORKTREE_ID_PATTERN.matcher(meta.id()).matches(), "worktree 登记标识无效");
        store(meta);
    }

    /**
     * 清理目录已经不在的 worktree 登记（崩溃或手工删除后留下的僵尸项）。
     * 只删 Pilot 自己的登记文件，不删用户目录、不执行 git worktree remove；返回清理条数。
     */
    int pruneMissingRegistrations() {
        Path directory = dataDir.file("worktrees");
        if (!Files.isDirectory(directory)) return 0;
        int removed = 0;
        try (Stream<Path> files = Files.list(directory)) {
            List<Path> propFiles = files.filter(item -> item.getFileName().toString().endsWith(".properties")).toList();
            removed = deleteMissingRegistrations(propFiles);
        } catch (IOException e) {
            log.warn("清理 worktree 登记失败", e);
        }
        if (removed > 0) log.info("已清理 {} 个失效 worktree 登记", removed);
        return removed;
    }

    private int deleteMissingRegistrations(List<Path> propFiles) throws IOException {
        int removed = 0;
        for (Path file : propFiles) {
            GitWorktrees.Meta meta = load(file);
            boolean missing = meta == null || !Files.exists(Path.of(meta.path()));
            if (!missing) continue;
            if (Files.deleteIfExists(file)) removed++;
        }
        return removed;
    }

    /** 列出所有已登记的 worktree；{@code baseFilter} 非空时只返回属于该基础仓库（或其重叠范围）的条目。 */
    List<GitWorktrees.Entry> list(List<Path> baseFilter) {
        List<GitWorktrees.Meta> metas;
        try {
            metas = registrations();
        } catch (IOException e) {
            return List.of();
        }
        List<GitWorktrees.Entry> entries = new ArrayList<>();
        Map<String, Map<String, String>> nativeBranchCache = new LinkedHashMap<>();
        for (GitWorktrees.Meta meta : metas) {
            Path base = Path.of(meta.base());
            if (baseFilter != null && !baseFilter.isEmpty() && !RunRegistry.pathsOverlap(baseFilter, List.of(base))) {
                continue;
            }
            Path path = Path.of(meta.path());
            boolean exists = Files.isDirectory(path);
            List<String> changed = exists ? changedFiles(meta) : List.of();
            String branchLabel = resolveEntryBranchLabel(meta, base, path, exists, nativeBranchCache);
            entries.add(new GitWorktrees.Entry(meta.id(), meta.path(), meta.base(), meta.branch(), branchLabel,
                meta.commit(), exists, changed));
        }
        return List.copyOf(entries);
    }

    private String resolveEntryBranchLabel(GitWorktrees.Meta meta, Path base, Path path, boolean exists,
        Map<String, Map<String, String>> nativeBranchCache) {
        if (meta.worktreeBranch() != null && !meta.worktreeBranch().isBlank()) {
            return meta.worktreeBranch();
        }
        if (!exists) {
            return "";
        }
        Map<String, String> byPath = nativeBranchCache.computeIfAbsent(GitWorktreeProcess.normalizePath(base),
            ignored -> loadNativeBranches(base));
        String cached = byPath.get(GitWorktreeProcess.normalizePath(path));
        return cached != null ? cached : GitWorktreeProcess.currentBranch(path);
    }

    private static Map<String, String> loadNativeBranches(Path base) {
        Map<String, String> map = new LinkedHashMap<>();
        GitWorktreeProcess.inspectWorktreesNative(base).ifPresent(res -> {
            for (PilotNativeGit.WorktreeInfo wt : res.worktrees()) {
                String label = !wt.branch().isBlank() ? wt.branch()
                    : (wt.detached() && !wt.headSha().isBlank()
                        ? "detached @ " + wt.headSha().substring(0, Math.min(7, wt.headSha().length())) : "");
                map.put(GitWorktreeProcess.normalizePath(Path.of(wt.path())), label);
            }
        });
        return map;
    }

    private static List<String> changedFiles(GitWorktrees.Meta meta) {
        Path copy = Path.of(meta.path());
        Path index = null;
        try {
            index = GitWorktreeProcess.createTempIndex("pilot-status-");
            Map<String, String> env = GitWorktreeProcess.indexEnv(index);
            if (GitWorktreeProcess.command(copy, env, null, "read-tree", meta.commit()).getExit() != 0) {
                return List.of();
            }
            if (GitWorktreeProcess.command(copy, env, null, "add", "--all", "--", ".").getExit() != 0) {
                return List.of();
            }
            CommandResult names =
                GitWorktreeProcess.command(copy, env, null, "diff", "--cached", "--name-only", "-z", meta.commit(),
                    "--");
            if (names.getExit() != 0 || names.getOutput().isEmpty()) {
                return List.of();
            }
            return Arrays.stream(names.getOutput().split("\\u0000")).filter(n -> !n.isEmpty()).toList();
        } catch (IOException e) {
            return List.of();
        } finally {
            GitWorktreeProcess.deleteTempIndex(index);
        }
    }
}
