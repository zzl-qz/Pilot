package com.pilot.server.git;

import java.io.BufferedReader;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.nativebridge.PilotNativeGit;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.store.PilotDataDir;

/**
 * 按 Codex / Cursor 的方式开一个平行检出：从选定分支的当前提交建立 detached worktree，
 * 对话在那份目录里改，交回时把创建基线以来的全部差异应用到原来的检出。
 *
 * <p>不负责把一个子任务的提交自动交给下一个子任务。
 */
@Component
public class GitWorktrees {
    private static final System.Logger LOG = System.getLogger(GitWorktrees.class.getName());
    private static final int PATHSPEC_BATCH_SIZE = 100;
    private final PilotDataDir dataDir;
    private RunRegistry registry;
    private CommandTaskManager commands;

    @org.springframework.beans.factory.annotation.Autowired
    public GitWorktrees(PilotDataDir dataDir, RunRegistry registry, CommandTaskManager commands) {
        this(dataDir, registry);
        this.commands = commands;
    }

    public GitWorktrees(PilotDataDir dataDir, RunRegistry registry) {
        this(dataDir);
        this.registry = registry;
    }

    public GitWorktrees(PilotDataDir dataDir) {
        this.dataDir = dataDir;
    }

    /** 只读展示执行位置；尚无提交的分支也能识别，detached HEAD 明示提交。优先进程内零 fork 读取。 */
    public String currentBranch(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return "";
        }
        var nativeInfo = PilotNativeGit.repoInfo(workspace);
        if (nativeInfo.isPresent()) {
            PilotNativeGit.RepoInfo info = nativeInfo.get();
            if (!info.gitRepo()) {
                return "";
            }
            if (!info.branch().isBlank()) {
                return info.branch();
            }
            if (info.detached() && !info.headSha().isBlank()) {
                return "detached @ " + info.headSha().substring(0, Math.min(7, info.headSha().length()));
            }
        }
        Exec branch = git(workspace, "symbolic-ref", "--short", "-q", "HEAD");
        if (branch.exit == 0) {
            return branch.output.strip();
        }
        Exec commit = git(workspace, "rev-parse", "--short", "HEAD");
        return commit.exit == 0 ? "detached @ " + commit.output.strip() : "";
    }

    /** 只读判断目录是否位于 Git 仓库内（兼容普通仓库与 worktree）。优先进程内零 fork 探测。 */
    public boolean isGitRepository(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return false;
        }
        var nativeInfo = PilotNativeGit.repoInfo(workspace);
        if (nativeInfo.isPresent()) {
            return nativeInfo.get().gitRepo();
        }
        return git(workspace.toAbsolutePath().normalize(), "rev-parse", "--show-toplevel").exit == 0;
    }

    /** 只读枚举主仓与全部 linked worktree 元数据（优先进程内解析 {@code .git/worktrees/*} 零 fork）。 */
    public Optional<PilotNativeGit.WorktreesResult> inspectWorktreesNative(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return Optional.empty();
        }
        return PilotNativeGit.worktrees(workspace).filter(PilotNativeGit.WorktreesResult::gitRepo);
    }

    public Created create(Path workspace, String branch) {
        return create(workspace, branch, CreateOptions.DEFAULT);
    }

    public Created create(Path workspace, String branch, CreateOptions options) {
        CreateOptions opts = options == null ? CreateOptions.DEFAULT : options;
        Path root = toplevel(workspace);
        String selected = Copies.trimmed(branch);
        boolean fromCurrentHead = selected.isEmpty() || "HEAD".equals(selected);
        String selectedForMessage = selected;
        Checks.isTrue(
            !selected.startsWith("-") && (selected.isEmpty() || selected.equals("HEAD")
                || git(root, "check-ref-format", "--branch", selected).exit == 0),
            () -> new IllegalArgumentException("分支名无效：" + selectedForMessage));
        if (selected.isEmpty()) {
            Exec current = git(root, "rev-parse", "--abbrev-ref", "HEAD");
            Checks.isTrue(current.exit == 0,
                () -> new IllegalArgumentException("读不到当前分支（仓库可能尚无提交）：" + current.output.strip()));
            selected = current.output.strip();
            if ("HEAD".equals(selected)) {
                selected = "HEAD";
            }
        }
        Exec commit = git(root, "rev-parse", "--verify", selected + "^{commit}");
        Checks.isTrue(commit.exit == 0, () -> new IllegalArgumentException("分支或提交不存在：" + selectedForMessage));
        String baseCommit = commit.output.strip();
        String id = "wt_" + UUID.randomUUID().toString().substring(0, 8);
        String worktreeBranch = "pilot/" + id;
        Path destination = location(root, id);
        try {
            Files.createDirectories(destination.getParent());
        } catch (IOException e) {
            throw new IllegalArgumentException("无法建立 worktree 目录：" + e.getMessage());
        }
        Exec added = git(root, "worktree", "add", "-b", worktreeBranch, destination.toString(), baseCommit);
        if (added.exit != 0) {
            try {
                FileTrees.delete(destination);
            } catch (IOException ignored) {
            }
            throw new IllegalArgumentException("创建 worktree 失败：" + added.output.strip());
        }
        String baselineCommit = baseCommit;
        boolean carriedUncommitted = false;
        try {
            if (opts.includeUncommitted() && fromCurrentHead) {
                String applied = applyUncommittedBaseline(root, destination, baseCommit);
                if (applied != null) {
                    baselineCommit = applied;
                    carriedUncommitted = true;
                }
            }
            Meta meta = new Meta(id, destination.toString(), root.toString(), selected, baselineCommit, worktreeBranch);
            store(meta);
            return new Created(meta.id, meta.path, meta.base, meta.branch, meta.commit, meta.worktreeBranch,
                carriedUncommitted);
        } catch (RuntimeException failure) {
            cleanupFailedCreate(root, destination, id, worktreeBranch, failure);
            throw failure;
        }
    }

    /**
     * 通过临时 index 把原目录当前未提交改动安全带入新建 worktree 并记为基线提交：
     * 不修改原目录及其 .git/index；后续 handoff 从基线提交起算 diff，不会重复应用原目录已有脏改动。
     */
    private String applyUncommittedBaseline(Path root, Path destination, String baseCommit) {
        String dirtyDiff = captureDirtyDiff(root, baseCommit);
        if (dirtyDiff.isBlank()) {
            return null;
        }
        Exec applied = command(destination, Map.of(), dirtyDiff, "apply", "--binary", "--whitespace=nowarn");
        Checks.isTrue(applied.exit == 0, () -> new IllegalArgumentException("带入当前未提交改动失败：" + applied.output.strip()));
        checked(git(destination, "add", "--all", "--", "."));
        commitAsRepoUser(destination, "worktree baseline from uncommitted changes");
        return checked(git(destination, "rev-parse", "HEAD")).strip();
    }

    /**
     * 严格沿用仓库/全局 Git 用户身份提交；仅在用户未配置 git user.name/user.email 时，
     * 优先继承 HEAD 提交作者，其次回退到本机系统用户名，绝不把 Pilot 写入贡献者记录。
     */
    private static void commitAsRepoUser(Path directory, String message) {
        List<String> args = new ArrayList<>();
        if (git(directory, "config", "--get", "user.name").output.isBlank()) {
            String fallbackName = resolveFallbackIdentity(directory, "%an", System.getProperty("user.name", "local"));
            args.addAll(List.of("-c", "user.name=" + fallbackName));
        }
        if (git(directory, "config", "--get", "user.email").output.isBlank()) {
            String osUser = System.getProperty("user.name", "local").replaceAll("\\s+", "");
            String fallbackEmail =
                resolveFallbackIdentity(directory, "%ae", (osUser.isBlank() ? "local" : osUser) + "@localhost");
            args.addAll(List.of("-c", "user.email=" + fallbackEmail));
        }
        args.addAll(List.of("commit", "--no-verify", "-m", message));
        checked(git(directory, args.toArray(String[]::new)));
    }

    private static String resolveFallbackIdentity(Path directory, String format, String defaultValue) {
        Exec head = git(directory, "log", "-1", "--format=" + format);
        if (head.exit == 0 && !head.output.isBlank()) {
            return head.output.strip();
        }
        return defaultValue.isBlank() ? "local" : defaultValue.strip();
    }

    private String captureDirtyDiff(Path root, String baseCommit) {
        Path index = null;
        try {
            index = Files.createTempFile("pilot-baseline-", ".index");
            Files.delete(index);
            var env = Map.of("GIT_INDEX_FILE", index.toAbsolutePath().toString());
            checked(command(root, env, null, "read-tree", baseCommit));
            checked(command(root, env, null, "add", "-u", "--", "."));
            skipTrackedSpecialEntries(root, env, baseCommit);
            List<String> untracked = collectSafeUntracked(root, env);
            runBatchedPathCommand(root, env, List.of("--literal-pathspecs", "add", "--"), untracked);
            return checked(command(root, env, null, "diff", "--cached", "--binary", "--full-index", "--no-renames",
                baseCommit, "--"));
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取当前未提交改动：" + e.getMessage(), e);
        } finally {
            if (index != null) {
                try {
                    Files.deleteIfExists(index);
                    Files.deleteIfExists(Path.of(index + ".lock"));
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void skipTrackedSpecialEntries(Path root, Map<String, String> env, String baseCommit) {
        String raw =
            checked(command(root, env, null, "diff", "--cached", "--raw", "--no-renames", "-z", baseCommit, "--"));
        if (raw.isEmpty()) {
            return;
        }
        String[] tokens = raw.split("\\u0000");
        List<String> skipped = new ArrayList<>();
        for (int i = 0; i + 1 < tokens.length; i++) {
            String meta = tokens[i];
            if (!meta.startsWith(":")) {
                continue;
            }
            String path = tokens[++i];
            if (path.isEmpty()) {
                continue;
            }
            String[] parts = meta.substring(1).split(" ");
            String srcMode = parts.length > 0 ? parts[0] : "";
            String dstMode = parts.length > 1 ? parts[1] : "";
            boolean specialMode = "160000".equals(srcMode) || "160000".equals(dstMode) || "120000".equals(srcMode)
                || "120000".equals(dstMode);
            if (specialMode || hasSymlinkComponent(root, path) || isSubmoduleOrNestedRepo(root, path)) {
                skipped.add(path);
            }
        }
        runBatchedPathCommand(root, env, List.of("--literal-pathspecs", "reset", "-q", baseCommit, "--"), skipped);
    }

    private static List<String> collectSafeUntracked(Path root, Map<String, String> env) {
        String raw = checked(command(root, env, null, "ls-files", "--others", "--exclude-standard", "-z", "--", "."));
        if (raw.isEmpty()) {
            return List.of();
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        List<String> safe = new ArrayList<>();
        for (String path : raw.split("\\u0000")) {
            if (path.isEmpty() || path.endsWith("/")) {
                continue;
            }
            Path resolved = normalizedRoot.resolve(path).normalize();
            if (!resolved.startsWith(normalizedRoot) || hasSymlinkComponent(normalizedRoot, path)
                || isSubmoduleOrNestedRepo(normalizedRoot, path)
                || !Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            safe.add(path);
        }
        return safe;
    }

    private static void runBatchedPathCommand(Path root, Map<String, String> env, List<String> prefix,
        List<String> paths) {
        for (int i = 0; i < paths.size(); i += PATHSPEC_BATCH_SIZE) {
            List<String> batch = paths.subList(i, Math.min(paths.size(), i + PATHSPEC_BATCH_SIZE));
            List<String> args = new ArrayList<>(prefix.size() + batch.size());
            args.addAll(prefix);
            args.addAll(batch);
            checked(command(root, env, null, args.toArray(String[]::new)));
        }
    }

    private static boolean hasSymlinkComponent(Path root, String relativePath) {
        Path current = root.toAbsolutePath().normalize();
        for (String part : relativePath.split("/")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSubmoduleOrNestedRepo(Path root, String relativePath) {
        if (relativePath.endsWith("/")) {
            return true;
        }
        Path target = root.resolve(relativePath);
        return Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)
            && Files.exists(target.resolve(".git"), LinkOption.NOFOLLOW_LINKS);
    }

    private void cleanupFailedCreate(Path root, Path destination, String id, String worktreeBranch,
        RuntimeException failure) {
        Exec removed = git(root, "worktree", "remove", "--force", destination.toString());
        if (removed.exit != 0) {
            failure.addSuppressed(new IllegalStateException(removed.output));
        }
        if (worktreeBranch != null && !worktreeBranch.isBlank()) {
            git(root, "branch", "-D", worktreeBranch);
        }
        try {
            Files.deleteIfExists(registryDir().resolve(id + ".properties"));
        } catch (Exception cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    public Optional<Meta> findByPath(Path path) {
        if (path == null) {
            return Optional.empty();
        }
        String wantedReal = normalizePath(path);
        Path wantedAbs = path.toAbsolutePath().normalize();
        try (Stream<Path> files = Files.list(registryDir())) {
            for (Path file : files.filter(item -> item.getFileName().toString().endsWith(".properties")).toList()) {
                Meta meta = load(file);
                if (meta != null) {
                    Path metaPath = Path.of(meta.path);
                    if (normalizePath(metaPath).equals(wantedReal)
                        || metaPath.toAbsolutePath().normalize().equals(wantedAbs)) {
                        return Optional.of(meta);
                    }
                }
            }
        } catch (IOException e) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    /** 仅读取 Pilot 登记文件，工作树内容由备份范围决定。 */
    public List<Meta> registrations() throws IOException {
        Path directory = dataDir.file("worktrees");
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (var files = Files.list(directory)) {
            List<Meta> result = new ArrayList<>();
            for (Path file : files.filter(item -> item.getFileName().toString().matches("wt_[a-f0-9]{8}\\.properties"))
                .sorted().toList()) {
                Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS),
                    () -> new IOException("worktree 登记不可读取：" + file));
                Meta meta = load(file);
                Checks.isTrue(meta != null && file.getFileName().toString().equals(meta.id() + ".properties"),
                    () -> new IOException("worktree 登记无效：" + file));
                result.add(meta);
            }
            return List.copyOf(result);
        }
    }

    public void restoreRegistration(Meta meta) {
        Checks.isTrue(meta.id().matches("wt_[a-f0-9]{8}"), () -> new IllegalArgumentException("worktree 登记标识无效"));
        store(meta);
    }

    /**
     * 启动时清理目录已经不在的 worktree 登记（崩溃或手工删除后留下的僵尸项）。
     *
     * <p>只删 Pilot 自己的登记文件，不删用户目录、不执行 git worktree remove；返回清理条数。
     */
    @org.springframework.context.event.EventListener(ApplicationReadyEvent.class)
    public int pruneMissingRegistrations() {
        Path directory = dataDir.file("worktrees");
        if (!Files.isDirectory(directory)) {
            return 0;
        }
        int removed = 0;
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.filter(item -> item.getFileName().toString().endsWith(".properties")).toList()) {
                Meta meta = load(file);
                boolean missing = meta == null || !Files.exists(Path.of(meta.path()));
                if (!missing) {
                    continue;
                }
                if (Files.deleteIfExists(file)) {
                    removed++;
                }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "清理 worktree 登记失败", e);
        }
        if (removed > 0) {
            LOG.log(System.Logger.Level.INFO, "已清理 {0} 个失效 worktree 登记", removed);
        }
        return removed;
    }

    /** 完整交回包：临时 Git index 捕获相对创建基线的提交、工作区修改和新增文件。 */
    public record Preview(String base, String path, String commit, List<String> files, String diff, boolean truncated,
        String revision, String conflict) {
    }

    private record Patch(Meta meta, List<String> files, String diff, String revision, String conflict) {
    }

    public Preview preview(Path worktree) {
        Patch patch = patch(worktree);
        return new Preview(patch.meta.base, patch.meta.path, patch.meta.commit, patch.files,
            patch.diff.substring(0, Math.min(200_000, patch.diff.length())), patch.diff.length() > 200_000,
            patch.revision, patch.conflict);
    }

    public Handoff handoff(Path worktree) {
        return handoff(worktree, HandoffOptions.STRICT);
    }

    public synchronized Handoff handoff(Path worktree, String expectedRevision) {
        return handoff(worktree, expectedRevision, null);
    }

    public synchronized Handoff handoff(Path worktree, String expectedRevision, String parentRunId) {
        return handoff(worktree, new HandoffOptions(expectedRevision, parentRunId, false, false, false, false));
    }

    public synchronized Handoff handoff(Path worktree, HandoffOptions options) {
        HandoffOptions opts = options == null ? HandoffOptions.STRICT : options;
        Meta meta = findByPath(worktree).orElseThrow(() -> new IllegalArgumentException("这不是 worktree 对话"));
        // 一次原子锁住「执行目录 + 原目录」：默认布局下 worktree 就落在 <repo>/.pilot/worktrees 里，
        // 父子目录互相重叠，分两次加锁会被 overlaps 判成自我冲突，必须用同一个 operation 一次锁双目录。
        String operation = "handoff_" + UUID.randomUUID();
        boolean locked = registry == null;
        boolean cleaned = false;
        boolean mergedThreeWay = false;
        List<String> conflictedFiles = List.of();
        Patch patch;
        try {
            if (registry != null) {
                locked = registry.lockWorkspace(operation, List.of(Path.of(meta.path), Path.of(meta.base)),
                    opts.parentRunId());
                Checks.isTrue(locked, () -> new IllegalStateException("执行目录或原目录仍有任务运行，请等待结束后交回"));
            }
            Checks.isTrue(
                commands == null || (!commands.hasRunningInWorkspace(Path.of(meta.path))
                    && !commands.hasRunningInWorkspace(Path.of(meta.base))),
                () -> new IllegalStateException("执行目录或原目录仍有后台命令运行，请结束后交回"));
            patch = patch(worktree);
            Checks.isTrue(opts.expectedRevision() == null || opts.expectedRevision().equals(patch.revision),
                () -> new IllegalStateException("预览后目标分支或文件已变化，请重新预览再交回"));
            if (!patch.diff.isBlank()) {
                Path basePath = Path.of(meta.base);
                List<String> existingConflicts = existingConflicts(basePath, patch.files);
                Checks.isTrue(existingConflicts.isEmpty(), () -> new IllegalArgumentException(
                    "原目录存在未解决的合并冲突（" + String.join("、", existingConflicts) + "），请先处理后再交回"));
                if (patch.conflict.isBlank()) {
                    Exec applied = command(basePath, Map.of(), patch.diff, "apply", "--binary", "--whitespace=nowarn");
                    Checks.isTrue(applied.exit == 0,
                        () -> new IllegalArgumentException("交回失败，请检查原目录：" + applied.output.strip()));
                } else {
                    Checks.isTrue(opts.threeWay(), () -> new IllegalArgumentException(patch.conflict));
                    Map<Path, byte[]> backup = snapshotTargets(basePath, patch.files);
                    ThreeWayOutcome outcome = applyThreeWayWithTempIndex(basePath, patch.diff, patch.files);
                    mergedThreeWay = true;
                    if (outcome.exit() != 0) {
                        conflictedFiles = outcome.conflictedFiles();
                        if (!opts.allowConflicts() || conflictedFiles.isEmpty()) {
                            restoreTargets(basePath, backup);
                            throw new IllegalArgumentException("三方合并存在冲突，尚未交回任何改动：" + outcome.output());
                        }
                    }
                }
            }
            // diff 与合并都在两把工作区锁内完成；worktree 目录清理同样必须持锁，因此在释放锁之前收口。
            if (opts.cleanupAfterHandoff() && conflictedFiles.isEmpty()) {
                remove(worktree, opts.deleteBranch(), registry == null ? null : operation);
                cleaned = true;
            }
        } finally {
            if (registry != null) {
                registry.unregister(operation);
            }
        }
        String note;
        if (patch.files.isEmpty()) {
            note = cleaned ? "没有需要交回的改动，独立工作区已清理" : "没有需要交回的改动";
        } else if (!conflictedFiles.isEmpty()) {
            note = "已按三方合并写回原目录，以下文件含冲突标记需解决：" + String.join("、", conflictedFiles);
        } else if (mergedThreeWay) {
            note = cleaned ? "已通过三方合并交回原目录，并清理独立工作区" : "已通过三方合并交回原目录，独立工作区保留";
        } else {
            note = cleaned ? "改动已交回原目录，并清理独立工作区" : "改动已交回原目录，独立工作区保留";
        }
        return new Handoff(meta.base, patch.files.size(), note, mergedThreeWay, conflictedFiles, meta.worktreeBranch,
            cleaned);
    }

    /**
     * 在临时 GIT_INDEX_FILE 中对原目录当前工作区状态建索引并执行 {@code git apply --3way}：
     * 1. 原目录存在未暂存改动（如前一个 worktree 刚交回或用户本地修改）时也能正常三方合并，不会报 does not match index；
     * 2. 不污染用户真实的 .git/index 暂存区。
     */
    private static ThreeWayOutcome applyThreeWayWithTempIndex(Path basePath, String diff, List<String> files) {
        Path index = null;
        try {
            index = Files.createTempFile("pilot-3way-", ".index");
            Files.delete(index);
            var env = Map.of("GIT_INDEX_FILE", index.toAbsolutePath().toString());
            Exec head = git(basePath, "rev-parse", "--verify", "HEAD^{tree}");
            if (head.exit == 0) {
                checked(command(basePath, env, null, "read-tree", "HEAD"));
            }
            if (!files.isEmpty()) {
                // 新文件在主目录和 HEAD 中都可能不存在，git add 会因单个路径不匹配而放弃整批本地修改。
                String paths = String.join("\0", files) + "\0";
                checked(command(basePath, env, paths, "update-index", "--add", "--remove", "-z", "--stdin"));
            }
            Exec merged = command(basePath, env, diff, "apply", "--3way", "--binary", "--whitespace=nowarn");
            List<String> conflicted = merged.exit == 0 ? List.of() : unmergedFiles(basePath, env);
            return new ThreeWayOutcome(merged.exit, merged.output.strip(), conflicted);
        } catch (IOException e) {
            return new ThreeWayOutcome(-1, "准备三方合并临时索引失败：" + e.getMessage(), List.of());
        } finally {
            if (index != null) {
                try {
                    Files.deleteIfExists(index);
                    Files.deleteIfExists(Path.of(index + ".lock"));
                } catch (IOException ignored) {
                }
            }
        }
    }

    private record ThreeWayOutcome(int exit, String output, List<String> conflictedFiles) {
    }

    private static List<String> unmergedFiles(Path basePath, Map<String, String> env) {
        Exec exec = command(basePath, env, null, "diff", "--name-only", "-z", "--diff-filter=U");
        if (exec.exit != 0 || exec.output.isBlank()) {
            return List.of();
        }
        return Arrays.stream(exec.output.split("\\u0000")).filter(s -> !s.isEmpty()).toList();
    }

    private static List<String> existingConflicts(Path basePath, List<String> targetFiles) {
        LinkedHashSet<String> conflicts = new LinkedHashSet<>(unmergedFiles(basePath, Map.of()));
        Path normalizedBase = basePath.toAbsolutePath().normalize();
        for (String name : targetFiles) {
            Path target = normalizedBase.resolve(name).normalize();
            if (target.startsWith(normalizedBase) && hasConflictMarkers(target)) {
                conflicts.add(name);
            }
        }
        return List.copyOf(conflicts);
    }

    private static boolean hasConflictMarkers(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            if (Files.size(file) > 10_000_000L) {
                return false;
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "读取文件大小跳过冲突标记检查: " + file, e);
            return false;
        }
        boolean sawStart = false;
        boolean sawMid = false;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!sawStart && (line.equals("<<<<<<<") || line.startsWith("<<<<<<< "))) {
                    sawStart = true;
                } else if (sawStart && !sawMid && "=======".equals(line)) {
                    sawMid = true;
                } else if (sawStart && sawMid && (line.equals(">>>>>>>") || line.startsWith(">>>>>>> "))) {
                    return true;
                }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "读取文件内容跳过冲突标记检查: " + file, e);
        }
        return false;
    }

    private static Map<Path, byte[]> snapshotTargets(Path basePath, List<String> files) {
        Map<Path, byte[]> backup = new LinkedHashMap<>();
        for (String name : files) {
            Path target = basePath.resolve(name).normalize();
            if (!target.startsWith(basePath.normalize())) {
                continue;
            }
            try {
                backup.put(target, Files.isRegularFile(target) ? Files.readAllBytes(target) : null);
            } catch (IOException ignored) {
            }
        }
        return backup;
    }

    private static void restoreTargets(Path basePath, Map<Path, byte[]> backup) {
        for (Map.Entry<Path, byte[]> entry : backup.entrySet()) {
            try {
                if (entry.getValue() == null) {
                    Files.deleteIfExists(entry.getKey());
                } else {
                    if (entry.getKey().getParent() != null) {
                        Files.createDirectories(entry.getKey().getParent());
                    }
                    Files.write(entry.getKey(), entry.getValue());
                }
            } catch (IOException ignored) {
            }
        }
    }

    private Patch patch(Path worktree) {
        Meta meta = findByPath(worktree).orElseThrow(() -> new IllegalArgumentException("这不是 worktree 对话"));
        Path copy = Path.of(meta.path);
        Path base = Path.of(meta.base);
        Path index = null;
        try {
            index = Files.createTempFile("pilot-handoff-", ".index");
            Files.delete(index); // Git 不接受空文件作为 index。
            var env = Map.of("GIT_INDEX_FILE", index.toAbsolutePath().toString());
            checked(command(copy, env, null, "read-tree", meta.commit));
            checked(command(copy, env, null, "add", "--all", "--", "."));
            String modes = checked(command(copy, env, null, "diff", "--cached", "--raw", meta.commit, "--"));
            Checks.isTrue(!Pattern.compile("(?m)^:(?:160000 [0-9]{6}|[0-9]{6} 160000) ").matcher(modes).find(),
                () -> new IllegalArgumentException("交回涉及子模块，请在 Git 中手动处理"));
            String diff =
                checked(command(copy, env, null, "diff", "--cached", "--binary", "--full-index", meta.commit, "--"));
            // 补丁保留 Git 的重命名信息，清单则必须同时覆盖旧路径和新路径，供权限检查、预览校验和冲突回滚使用。
            String names = checked(
                command(copy, env, null, "diff", "--cached", "--no-renames", "--name-only", "-z", meta.commit, "--"));
            List<String> files = Arrays.stream(names.split("\\u0000")).filter(n -> !n.isEmpty()).toList();
            var digest = Sha256.newDigest();
            digest.update(meta.id.getBytes(StandardCharsets.UTF_8));
            digest.update(meta.commit.getBytes(StandardCharsets.UTF_8));
            digest.update(diff.getBytes(StandardCharsets.UTF_8));
            digest.update(checked(git(base, "rev-parse", "HEAD", "--symbolic-full-name", "HEAD"))
                .getBytes(StandardCharsets.UTF_8));
            for (String name : files) {
                Path destination = base.resolve(name).normalize();
                Checks.isTrue(destination.startsWith(base.normalize()),
                    () -> new IllegalArgumentException("拒绝越界路径：" + name));
                Path parent = destination;
                while (parent != null && parent.startsWith(base)) {
                    Checks.isTrue(!Files.isSymbolicLink(parent),
                        () -> new IllegalArgumentException("交回涉及符号链接，请手动处理：" + name));
                    parent = parent.getParent();
                }
                Checks.isTrue(!Files.isSymbolicLink(copy.resolve(name)),
                    () -> new IllegalArgumentException("交回涉及符号链接，请手动处理：" + name));
                digest.update(name.getBytes(StandardCharsets.UTF_8));
                digest.update((byte)0);
                if (Files.isRegularFile(destination)) {
                    digest.update((byte)1);
                    Sha256.update(digest, destination);
                } else {
                    digest.update((byte)(Files.exists(destination) ? 2 : 3));
                }
            }
            Exec check = diff.isBlank() ? new Exec(0, "")
                : command(base, Map.of(), diff, "apply", "--check", "--binary", "--whitespace=nowarn");
            return new Patch(meta, files, diff, Sha256.finishHex(digest),
                check.exit == 0 ? "" : "原目录存在冲突，尚未交回任何改动：" + check.output.strip());
        } catch (IOException e) {
            throw new IllegalArgumentException("无法准备交回预览：" + e.getMessage(), e);
        } finally {
            if (index != null) {
                try {
                    Files.deleteIfExists(index);
                    Files.deleteIfExists(Path.of(index + ".lock"));
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String checked(Exec result) {
        Checks.isTrue(result.exit == 0, () -> new IllegalArgumentException("Git 操作失败：" + result.output.strip()));
        return result.output;
    }

    public synchronized void remove(Path worktree) {
        remove(worktree, false);
    }

    public synchronized void remove(Path worktree, boolean deleteBranch) {
        remove(worktree, deleteBranch, null);
    }

    /** 交回流程已经持有 worktree 锁：必须传入持锁操作 ID，否则删除时的自我加锁会失败而使清理整体回滚。 */
    public synchronized void remove(Path worktree, boolean deleteBranch, String heldOperation) {
        Meta meta = findByPath(worktree).orElseThrow(() -> new IllegalArgumentException("这不是 worktree 对话"));
        Path base = Path.of(meta.base);
        Path target = Path.of(meta.path);
        String operation = heldOperation == null ? "remove_wt_" + UUID.randomUUID() : heldOperation;
        try {
            Checks.isTrue(heldOperation != null || registry == null || registry.lockWorkspace(operation, target),
                () -> new IllegalStateException("worktree 目录仍有任务运行，请先停止后再删除"));
            Checks.isTrue(commands == null || !commands.hasRunningInWorkspace(target),
                () -> new IllegalStateException("worktree 目录仍有后台命令运行，请先停止后再删除"));
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                Exec removed = git(base, "worktree", "remove", "--force", meta.path);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        deleteWithRetry(target);
                    } catch (IOException e) {
                        throw new IllegalArgumentException("worktree 文件仍被占用，清理失败：" + e.getMessage(), e);
                    }
                    if (removed.exit != 0) {
                        checked(git(base, "worktree", "prune"));
                    }
                } else if (removed.exit != 0) {
                    checked(removed);
                }
            } else if (Files.isDirectory(base)) {
                git(base, "worktree", "prune");
            }
            if (deleteBranch && meta.worktreeBranch != null && !meta.worktreeBranch.isBlank()
                && Files.isDirectory(base)) {
                String baseCurrent = currentBranch(base);
                if (!meta.worktreeBranch.equals(baseCurrent)) {
                    git(base, "branch", "-D", meta.worktreeBranch);
                }
            }
            try {
                Files.deleteIfExists(registryDir().resolve(meta.id + ".properties"));
            } catch (IOException e) {
                throw new IllegalArgumentException("worktree 已移除，但登记没删掉：" + e.getMessage());
            }
        } finally {
            if (heldOperation == null && registry != null) {
                registry.unregister(operation);
            }
        }
    }

    /** 列出所有已登记的 worktree；{@code baseFilter} 非空时只返回属于该基础仓库（或其重叠范围）的条目。 */
    public List<Entry> list(List<Path> baseFilter) {
        List<Meta> metas;
        try {
            metas = registrations();
        } catch (IOException e) {
            return List.of();
        }
        List<Entry> entries = new ArrayList<>();
        Map<String, Map<String, String>> nativeBranchCache = new LinkedHashMap<>();
        for (Meta meta : metas) {
            Path base = Path.of(meta.base);
            if (baseFilter != null && !baseFilter.isEmpty() && !RunRegistry.pathsOverlap(baseFilter, List.of(base))) {
                continue;
            }
            Path path = Path.of(meta.path);
            boolean exists = Files.isDirectory(path);
            List<String> changed = exists ? changedFiles(meta) : List.of();
            String branchLabel = resolveEntryBranchLabel(meta, base, path, exists, nativeBranchCache);
            entries
                .add(new Entry(meta.id, meta.path, meta.base, meta.branch, branchLabel, meta.commit, exists, changed));
        }
        return List.copyOf(entries);
    }

    private String resolveEntryBranchLabel(Meta meta, Path base, Path path, boolean exists,
        Map<String, Map<String, String>> nativeBranchCache) {
        if (meta.worktreeBranch != null && !meta.worktreeBranch.isBlank()) {
            return meta.worktreeBranch;
        }
        if (!exists) {
            return "";
        }
        Map<String, String> byPath = nativeBranchCache.computeIfAbsent(normalizePath(base), ignored -> {
            Map<String, String> map = new LinkedHashMap<>();
            inspectWorktreesNative(base).ifPresent(res -> {
                for (PilotNativeGit.WorktreeInfo wt : res.worktrees()) {
                    String label = !wt.branch().isBlank() ? wt.branch() : (wt.detached() && !wt.headSha().isBlank()
                        ? "detached @ " + wt.headSha().substring(0, Math.min(7, wt.headSha().length())) : "");
                    map.put(normalizePath(Path.of(wt.path())), label);
                }
            });
            return map;
        });
        String cached = byPath.get(normalizePath(path));
        return cached != null ? cached : currentBranch(path);
    }

    /** 清理没有活跃会话绑定、且当前未运行的孤儿 worktree。 */
    public synchronized PruneResult pruneOrphans(Set<String> activeSessionWorkspaces, boolean deleteBranch) {
        Set<String> normalizedActive = new LinkedHashSet<>();
        if (activeSessionWorkspaces != null) {
            for (String item : activeSessionWorkspaces) {
                if (item != null && !item.isBlank()) {
                    normalizedActive.add(normalizePath(Path.of(item)));
                }
            }
        }
        List<String> removed = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<Meta> metas;
        try {
            metas = registrations();
        } catch (IOException e) {
            return new PruneResult(List.of(), List.of("无法读取 worktree 登记：" + e.getMessage()));
        }
        for (Meta meta : metas) {
            String key = normalizePath(Path.of(meta.path));
            if (normalizedActive.contains(key)) {
                continue;
            }
            try {
                remove(Path.of(meta.path), deleteBranch);
                removed.add(meta.id);
            } catch (RuntimeException e) {
                skipped.add(meta.id + ": " + e.getMessage());
            }
        }
        return new PruneResult(List.copyOf(removed), List.copyOf(skipped));
    }

    private List<String> changedFiles(Meta meta) {
        Path copy = Path.of(meta.path);
        Path index = null;
        try {
            index = Files.createTempFile("pilot-status-", ".index");
            Files.delete(index);
            var env = Map.of("GIT_INDEX_FILE", index.toAbsolutePath().toString());
            if (command(copy, env, null, "read-tree", meta.commit).exit != 0) {
                return List.of();
            }
            if (command(copy, env, null, "add", "--all", "--", ".").exit != 0) {
                return List.of();
            }
            Exec names = command(copy, env, null, "diff", "--cached", "--name-only", "-z", meta.commit, "--");
            if (names.exit != 0 || names.output.isEmpty()) {
                return List.of();
            }
            return Arrays.stream(names.output.split("\\u0000")).filter(n -> !n.isEmpty()).toList();
        } catch (IOException e) {
            return List.of();
        } finally {
            if (index != null) {
                try {
                    Files.deleteIfExists(index);
                    Files.deleteIfExists(Path.of(index + ".lock"));
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String normalizePath(Path path) {
        try {
            return path.toRealPath().toString();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize().toString();
        }
    }

    static void deleteWithRetry(Path path) throws IOException {
        IOException failure = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            try {
                FileTrees.delete(path);
                return;
            } catch (IOException e) {
                failure = e;
                if (attempt == 3) {
                    break;
                }
                try {
                    Thread.sleep(50L << attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    e.addSuppressed(interrupted);
                    throw e;
                }
            }
        }
        throw failure;
    }

    private Path location(Path root, String id) {
        Path inside = dataDir.file("worktrees", id);
        if (!inside.startsWith(root)) {
            return inside;
        }
        String key = Integer.toHexString(root.toString().hashCode());
        return Path.of(System.getProperty("user.home"), ".pilot", "worktrees", key, id);
    }

    private Path registryDir() {
        Path dir = dataDir.file("worktrees");
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalArgumentException("无法建立 worktree 登记目录：" + e.getMessage());
        }
        return dir;
    }

    private void store(Meta meta) {
        Properties properties = new Properties();
        properties.setProperty("id", meta.id);
        properties.setProperty("path", meta.path);
        properties.setProperty("base", meta.base);
        properties.setProperty("branch", meta.branch);
        properties.setProperty("commit", meta.commit);
        if (meta.worktreeBranch != null && !meta.worktreeBranch.isBlank()) {
            properties.setProperty("worktreeBranch", meta.worktreeBranch);
        }
        Path file = registryDir().resolve(meta.id + ".properties");
        try (OutputStreamWriter writer = new OutputStreamWriter(Files.newOutputStream(file), StandardCharsets.UTF_8)) {
            properties.store(writer, "pilot worktree");
        } catch (IOException e) {
            throw new IllegalArgumentException("无法登记 worktree：" + e.getMessage());
        }
    }

    private Meta load(Path file) {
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
        return new Meta(id, path, base, properties.getProperty("branch", ""), properties.getProperty("commit", ""),
            properties.getProperty("worktreeBranch", ""));
    }

    private static Path toplevel(Path workspace) {
        Exec exec = git(workspace.toAbsolutePath().normalize(), "rev-parse", "--show-toplevel");
        Checks.isTrue(exec.exit == 0, () -> new IllegalArgumentException("当前目录不是 git 仓库"));
        return Path.of(exec.output.strip());
    }

    private static Exec git(Path directory, String... args) {
        return command(directory, Map.of(), null, args);
    }

    /** 输出落临时文件后再等进程，避免输出管道填满或 readAllBytes 绕过超时。 */
    private static Exec command(Path directory, Map<String, String> env, String input, String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-c");
        command.add("core.longpaths=true");
        command.addAll(List.of(args));
        Path output = null;
        Process process = null;
        try {
            output = Files.createTempFile("pilot-git-", ".out");
            ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(output.toFile());
            builder.environment().putAll(env);
            process = builder.start();
            Process child = process;
            Thread writer = Thread.ofVirtual().start(() -> {
                try (var stream = child.getOutputStream()) {
                    if (input != null) {
                        stream.write(input.getBytes(StandardCharsets.UTF_8));
                    }
                } catch (IOException ignored) {
                }
            });
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                return new Exec(-1, "git 超时");
            }
            writer.join(1000);
            if (Files.size(output) > 20_000_000) {
                return new Exec(-1, "改动超过 20 MB，请拆分或手动交回");
            }
            return new Exec(process.exitValue(), ProcessSupport.decode(Files.readAllBytes(output)));
        } catch (IOException e) {
            return new Exec(-1, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Exec(-1, "git 被中断");
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            if (output != null) {
                try {
                    Files.deleteIfExists(output);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public record CreateOptions(boolean includeUncommitted) {
        public static final CreateOptions DEFAULT = new CreateOptions(false);
        public static final CreateOptions WITH_UNCOMMITTED = new CreateOptions(true);
    }

    public record HandoffOptions(String expectedRevision, String parentRunId, boolean threeWay, boolean allowConflicts,
        boolean cleanupAfterHandoff, boolean deleteBranch) {
        public static final HandoffOptions STRICT = new HandoffOptions(null, null, false, false, false, false);
    }

    public record Created(String id, String path, String base, String branch, String commit, String worktreeBranch,
        boolean carriedUncommitted) {
        public Created(String id, String path, String base, String branch, String commit) {
            this(id, path, base, branch, commit, "", false);
        }
    }

    public record Meta(String id, String path, String base, String branch, String commit, String worktreeBranch) {
        public Meta(String id, String path, String base, String branch, String commit) {
            this(id, path, base, branch, commit, "");
        }
    }

    public record Handoff(String base, int files, String note, boolean threeWay, List<String> conflictedFiles,
        String worktreeBranch, boolean cleaned) {
        public Handoff {
            conflictedFiles = Copies.list(conflictedFiles);
            worktreeBranch = Copies.text(worktreeBranch);
        }

        public Handoff(String base, int files, String note) {
            this(base, files, note, false, List.of(), "", false);
        }
    }

    public record Entry(String id, String path, String base, String baseBranch, String worktreeBranch, String commit,
        boolean exists, List<String> changedFiles) {
    }

    public record PruneResult(List<String> removed, List<String> skipped) {
    }

    private record Exec(int exit, String output) {
    }

}
