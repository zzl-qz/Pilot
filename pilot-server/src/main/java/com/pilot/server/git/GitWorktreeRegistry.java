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

    /** 默认存放位置落在当前仓库里时，改去用户目录，避免把新工作区嵌回原仓库。 */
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

    /** 记住工作区从哪个仓库、哪次提交分出来，交回时按这里的起点算差异。 */
    void store(GitWorktrees.Meta meta) {
        Properties properties = new Properties();
        properties.setProperty("id", meta.id());
        properties.setProperty("path", meta.path());
        properties.setProperty("base", meta.base());
        properties.setProperty("branch", meta.branch());
        properties.setProperty("commit", meta.commit());
        // 来源分支和新工作区自己的分支可能不一样，要分开保存。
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

    /** 读取独立工作区登记，同时兼容早期未写独立分支名的记录。 */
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
        // 编号、实际位置和原仓库缺一个就找不回工作区，不能当作有效登记。
        if (id == null || path == null || base == null) {
            return null;
        }
        return new GitWorktrees.Meta(id, path, base, properties.getProperty("branch", ""),
            properties.getProperty("commit", ""), properties.getProperty("worktreeBranch", ""));
    }

    /** 目录已经删除时也可能留下登记，两步失败的处理方式不同。 */
    void deleteRegistration(String id) {
        try {
            Files.deleteIfExists(registryDir().resolve(id + ".properties"));
        } catch (IOException e) {
            throw new IllegalArgumentException("worktree 已移除，但登记没删掉：" + e.getMessage());
        }
    }

    /** 创建中途失败时，清理错误附在最初的异常后面。 */
    void deleteRegistrationQuietly(String id, RuntimeException failure) {
        try {
            Files.deleteIfExists(registryDir().resolve(id + ".properties"));
        } catch (Exception cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    /** 路径可能有别名或已经被删，真实路径和原来的绝对路径都试一次。 */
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
                // 登记文件不能是链接，文件名还必须和里面的编号一致。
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

    /** 从备份恢复登记也要检查编号，不能把任意路径拼到登记目录下。 */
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

    /** 移除读不出有效记录或目录已经消失的登记，实际工作区文件不在这里删。 */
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
        // 同一仓库可能开了多个独立工作区，分支列表按仓库保存一份。
        Map<String, Map<String, String>> nativeBranchCache = new LinkedHashMap<>();
        for (GitWorktrees.Meta meta : metas) {
            Path base = Path.of(meta.base());
            if (baseFilter != null && !baseFilter.isEmpty() && !RunRegistry.pathsOverlap(baseFilter, List.of(base))) {
                continue;
            }
            Path path = Path.of(meta.path());
            // 目录被手动删掉时也保留这条登记供页面识别。
            boolean exists = Files.isDirectory(path);
            List<String> changed = exists ? changedFiles(meta) : List.of();
            String branchLabel = resolveEntryBranchLabel(meta, base, path, exists, nativeBranchCache);
            entries.add(new GitWorktrees.Entry(meta.id(), meta.path(), meta.base(), meta.branch(), branchLabel,
                meta.commit(), exists, changed));
        }
        return List.copyOf(entries);
    }

    /** 优先展示登记时保存的分支名，旧记录再从 Git 查。 */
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

    /** 一次查出同一仓库各工作区的分支。直接检出某次提交时，显示它的短编号。 */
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

    /** 以创建时保存的提交为起点，列出现在比当时多了哪些改动。 */
    private static List<String> changedFiles(GitWorktrees.Meta meta) {
        Path copy = Path.of(meta.path());
        Path index = null;
        try {
            // 只在临时索引中把所有改动放到一起，不能动用户实际暂存的文件。
            index = GitWorktreeProcess.createTempIndex("pilot-status-");
            Map<String, String> env = GitWorktreeProcess.indexEnv(index);
            if (GitWorktreeProcess.command(copy, env, null, "read-tree", meta.commit()).getExit() != 0) {
                return List.of();
            }
            if (GitWorktreeProcess.command(copy, env, null, "add", "--all", "--", ".").getExit() != 0) {
                return List.of();
            }
            // 只要文件名，按空字符分隔才能保留名称里的空格和换行。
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
