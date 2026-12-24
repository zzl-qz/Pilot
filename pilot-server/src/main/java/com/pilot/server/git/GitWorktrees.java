package com.pilot.server.git;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.pilot.core.nativebridge.PilotNativeGit;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.git.GitWorktreeHandoff.Patch;
import com.pilot.server.git.GitWorktreeHandoff.ThreeWayOutcome;
import com.pilot.server.git.GitWorktreeProcess.CommandResult;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.store.PilotDataDir;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 按 Codex / Cursor 的方式开一个平行检出：从选定分支的当前提交建立独立 worktree，
 * 对话在那份目录里改，交回时把创建基线以来的全部差异应用到原来的检出。
 *
 * <p>不负责把一个子任务的提交自动交给下一个子任务。
 */
@Component
@Slf4j
public class GitWorktrees {

    private final GitWorktreeRegistry store; // worktree 登记与目录存储
    private RunRegistry registry; // 可选工作区运行锁注册表
    private CommandTaskManager commands; // 可选后台命令管理器

    @Autowired
    public GitWorktrees(PilotDataDir dataDir, RunRegistry registry, CommandTaskManager commands) {
        this(dataDir, registry);
        this.commands = commands;
    }

    public GitWorktrees(PilotDataDir dataDir, RunRegistry registry) {
        this(dataDir);
        this.registry = registry;
    }

    public GitWorktrees(PilotDataDir dataDir) {
        this.store = new GitWorktreeRegistry(Checks.isNotNull(dataDir, "dataDir 不能为空"));
    }

    /** 只读展示执行位置；尚无提交的分支也能识别，detached HEAD 明示提交。优先进程内零 fork 读取。 */
    public String currentBranch(Path workspace) {
        return GitWorktreeProcess.currentBranch(workspace);
    }

    /** 只读判断目录是否位于 Git 仓库内（兼容普通仓库与 worktree）。优先进程内零 fork 探测。 */
    public boolean isGitRepository(Path workspace) {
        return GitWorktreeProcess.isGitRepository(workspace);
    }

    /** 只读枚举主仓与全部 linked worktree 元数据（优先进程内解析 {@code .git/worktrees/*} 零 fork）。 */
    public Optional<PilotNativeGit.WorktreesResult> inspectWorktreesNative(Path workspace) {
        return GitWorktreeProcess.inspectWorktreesNative(workspace);
    }

    public Created create(Path workspace, String branch) {
        return create(workspace, branch, CreateOptions.DEFAULT);
    }

    /** 从选定的提交开一个独立工作区，每次都用单独的本地分支。 */
    public Created create(Path workspace, String branch, CreateOptions options) {
        CreateOptions opts = options == null ? CreateOptions.DEFAULT : options;
        Path root = GitWorktreeProcess.toplevel(workspace);
        String selected = Copies.trimmed(branch);
        // 记录用户是否从当前版本开始，后面据此判断能不能带走未提交改动。
        boolean fromCurrentHead = selected.isEmpty() || "HEAD".equals(selected);
        String selectedForMessage = selected;
        Checks.isTrue(
            !selected.startsWith("-") && (selected.isEmpty() || selected.equals("HEAD")
                || GitWorktreeProcess.git(root, "check-ref-format", "--branch", selected).getExit() == 0),
            () -> new IllegalArgumentException("分支名无效：" + selectedForMessage));
        if (selected.isEmpty()) {
            CommandResult current = GitWorktreeProcess.git(root, "rev-parse", "--abbrev-ref", "HEAD");
            Checks.isTrue(current.getExit() == 0,
                () -> new IllegalArgumentException("读不到当前分支（仓库可能尚无提交）：" + current.getOutput().strip()));
            selected = current.getOutput().strip();
        }
        // 把分支名解析成固定提交号，之后即使分支往前走也能找到同一起点。
        CommandResult commit = GitWorktreeProcess.git(root, "rev-parse", "--verify", selected + "^{commit}");
        Checks.isTrue(commit.getExit() == 0, () -> new IllegalArgumentException("分支或提交不存在：" + selectedForMessage));
        String baseCommit = commit.getOutput().strip();
        String id = "wt_" + UUID.randomUUID().toString().substring(0, 8);
        String worktreeBranch = "pilot/" + id;
        Path destination = store.location(root, id);
        try {
            Files.createDirectories(destination.getParent());
        } catch (IOException e) {
            throw new IllegalArgumentException("无法建立 worktree 目录：" + e.getMessage());
        }
        CommandResult added =
            GitWorktreeProcess.git(root, "worktree", "add", "-b", worktreeBranch, destination.toString(), baseCommit);
        if (added.getExit() != 0) {
            try {
                FileTrees.delete(destination);
            } catch (IOException cleanupError) {
                log.debug("创建 worktree 失败后清理残留目录 {} 失败：{}", destination, cleanupError.getMessage());
            }
            throw new IllegalArgumentException("创建 worktree 失败：" + added.getOutput().strip());
        }
        try {
            // 带过来的本地修改要算在起点里，交回时不能把它们再算作新改动。
            String applied = applyOptionalUncommittedBaseline(root, destination, baseCommit, opts, fromCurrentHead);
            String baselineCommit = applied != null ? applied : baseCommit;
            boolean carriedUncommitted = applied != null;
            Meta meta = new Meta(id, destination.toString(), root.toString(), selected, baselineCommit, worktreeBranch);
            store.store(meta);
            return new Created(meta.id(), meta.path(), meta.base(), meta.branch(), meta.commit(), meta.worktreeBranch(),
                carriedUncommitted);
        } catch (RuntimeException failure) {
            // 目录已经创建，后续登记失败时连同这次建的分支一起清理。
            cleanupFailedCreate(root, destination, id, worktreeBranch, failure);
            throw failure;
        }
    }

    /** 只有从当前 HEAD 开始时，当前工作区的未提交改动才和选定版本对应。 */
    private static String applyOptionalUncommittedBaseline(Path root, Path destination, String baseCommit,
        CreateOptions opts, boolean fromCurrentHead) {
        if (!opts.includeUncommitted() || !fromCurrentHead) return null;
        return GitWorktreeHandoff.applyUncommittedBaseline(root, destination, baseCommit);
    }

    /** 创建中途出错时，撤掉新目录、临时分支和本次登记。 */
    private void cleanupFailedCreate(Path root, Path destination, String id, String worktreeBranch,
        RuntimeException failure) {
        CommandResult removed = GitWorktreeProcess.git(root, "worktree", "remove", "--force", destination.toString());
        if (removed.getExit() != 0) {
            failure.addSuppressed(new IllegalStateException(removed.getOutput()));
        }
        if (worktreeBranch != null && !worktreeBranch.isBlank()) {
            GitWorktreeProcess.git(root, "branch", "-D", worktreeBranch);
        }
        store.deleteRegistrationQuietly(id, failure);
    }

    public Optional<Meta> findByPath(Path path) {
        return store.findByPath(path);
    }

    /** 仅读取 Pilot 登记文件，工作树内容由备份范围决定。 */
    public List<Meta> registrations() throws IOException {
        return store.registrations();
    }

    public void restoreRegistration(Meta meta) {
        store.restoreRegistration(meta);
    }

    /**
     * 启动时清理目录已经不在的 worktree 登记（崩溃或手工删除后留下的僵尸项）。
     * 只删 Pilot 自己的登记文件，不删用户目录、不执行 git worktree remove；返回清理条数。
     */
    @EventListener(ApplicationReadyEvent.class)
    public int pruneMissingRegistrations() {
        return store.pruneMissingRegistrations();
    }

    /** 预览只生成补丁和版本号，真正交回时仍要根据最新状态重算。 */
    public Preview preview(Path worktree) {
        Meta meta = requireMeta(worktree);
        return GitWorktreeHandoff.toPreview(GitWorktreeHandoff.buildPatch(meta));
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

    /** 把独立工作区的改动交回原目录，由调用方决定合并后是否清理。 */
    public synchronized Handoff handoff(Path worktree, HandoffOptions options) {
        HandoffOptions opts = options == null ? HandoffOptions.STRICT : options;
        Meta meta = requireMeta(worktree);
        // 一次锁住原目录和独立工作区。两条路径有父子关系时，分开加锁会把自己当成另一个任务。
        String operation = "handoff_" + UUID.randomUUID();
        boolean cleaned = false;
        boolean mergedThreeWay = false;
        List<String> conflictedFiles = List.of();
        Patch patch;
        try {
            if (registry != null) {
                boolean locked = registry.lockWorkspace(operation, List.of(Path.of(meta.path()), Path.of(meta.base())),
                    opts.parentRunId());
                Checks.isTrue(locked, () -> new IllegalStateException("执行目录或原目录仍有任务运行，请等待结束后交回"));
            }
            Checks.isTrue(
                commands == null || (!commands.hasRunningInWorkspace(Path.of(meta.path()))
                    && !commands.hasRunningInWorkspace(Path.of(meta.base()))),
                () -> new IllegalStateException("执行目录或原目录仍有后台命令运行，请结束后交回"));
            // 拿到两边工作区的锁后再算一次，确认用户看到预览后没有人改过文件。
            patch = GitWorktreeHandoff.buildPatch(meta);
            Checks.isTrue(opts.expectedRevision() == null || opts.expectedRevision().equals(patch.getRevision()),
                () -> new IllegalStateException("预览后目标分支或文件已变化，请重新预览再交回"));
            HandoffApplyResult applyResult = applyHandoffDiff(Path.of(meta.base()), patch, opts);
            mergedThreeWay = applyResult.isMergedThreeWay();
            conflictedFiles = applyResult.getConflictedFiles();
            // 清理也要在解锁前完成。有冲突时保留独立工作区，方便用户继续处理。
            if (opts.cleanupAfterHandoff() && conflictedFiles.isEmpty()) {
                remove(worktree, opts.deleteBranch(), registry == null ? null : operation);
                cleaned = true;
            }
        } finally {
            if (registry != null) registry.unregister(operation);
        }
        String note =
            GitWorktreeHandoff.buildHandoffNote(patch.getFiles(), conflictedFiles, mergedThreeWay, cleaned);
        return new Handoff(meta.base(), patch.getFiles().size(), note, mergedThreeWay, conflictedFiles,
            meta.worktreeBranch(), cleaned);
    }

    /** 原目录的冲突先由用户处理，避免和这次交回产生的冲突混在一起。 */
    private static HandoffApplyResult applyHandoffDiff(Path basePath, Patch patch, HandoffOptions opts) {
        if (patch.getDiff().isBlank()) return new HandoffApplyResult(false, List.of());
        List<String> existingConflicts = GitWorktreeHandoff.existingConflicts(basePath, patch.getFiles());
        Checks.isTrue(existingConflicts.isEmpty(), () -> new IllegalArgumentException(
            "原目录存在未解决的合并冲突（" + String.join("、", existingConflicts) + "），请先处理后再交回"));
        if (patch.getConflict().isBlank()) {
            GitWorktreeHandoff.applyDirect(basePath, patch.getDiff());
            return new HandoffApplyResult(false, List.of());
        }
        return applyThreeWayHandoff(basePath, patch, opts);
    }

    /** 三方合并可能写出冲突标记，只有用户允许保留冲突时才把它们留在原目录。 */
    private static HandoffApplyResult applyThreeWayHandoff(Path basePath, Patch patch, HandoffOptions opts) {
        Checks.isTrue(opts.threeWay(), () -> new IllegalArgumentException(patch.getConflict()));
        Map<Path, byte[]> backup = GitWorktreeHandoff.snapshotTargets(basePath, patch.getFiles());
        ThreeWayOutcome outcome =
            GitWorktreeHandoff.applyThreeWayWithTempIndex(basePath, patch.getDiff(), patch.getFiles());
        if (outcome.getExit() == 0) return new HandoffApplyResult(true, List.of());
        List<String> conflictedFiles = outcome.getConflictedFiles();
        if (!opts.allowConflicts() || conflictedFiles.isEmpty()) {
            GitWorktreeHandoff.restoreTargets(backup);
            throw new IllegalArgumentException("三方合并存在冲突，尚未交回任何改动：" + outcome.getOutput());
        }
        return new HandoffApplyResult(true, conflictedFiles);
    }

    public synchronized void remove(Path worktree) {
        remove(worktree, false);
    }

    public synchronized void remove(Path worktree, boolean deleteBranch) {
        remove(worktree, deleteBranch, null);
    }

    /** 交回流程已经持有 worktree 锁：必须传入持锁操作 ID，否则删除时的自我加锁会失败而使清理整体回滚。 */
    public synchronized void remove(Path worktree, boolean deleteBranch, String heldOperation) {
        Meta meta = requireMeta(worktree);
        Path base = Path.of(meta.base());
        Path target = Path.of(meta.path());
        String operation = heldOperation == null ? "remove_wt_" + UUID.randomUUID() : heldOperation;
        try {
            // 交回后顺带清理时沿用已经拿到的锁，单独删除时则要先抢占工作区。
            Checks.isTrue(heldOperation != null || registry == null || registry.lockWorkspace(operation, target),
                () -> new IllegalStateException("worktree 目录仍有任务运行，请先停止后再删除"));
            Checks.isTrue(commands == null || !commands.hasRunningInWorkspace(target),
                () -> new IllegalStateException("worktree 目录仍有后台命令运行，请先停止后再删除"));
            // 先确认目录能移除，最后才删登记，避免失败后再也找不到它。
            removeWorktreeDirectory(base, target, meta.path());
            deleteWorktreeBranchIfUnused(base, meta.worktreeBranch(), deleteBranch);
            store.deleteRegistration(meta.id());
        } finally {
            if (heldOperation == null && registry != null) registry.unregister(operation);
        }
    }

    /** 优先让 Git 移除工作区，用户已经手动删掉目录时只清理失效记录。 */
    private static void removeWorktreeDirectory(Path base, Path target, String targetPath) {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isDirectory(base)) GitWorktreeProcess.git(base, "worktree", "prune");
            return;
        }
        CommandResult removed = GitWorktreeProcess.git(base, "worktree", "remove", "--force", targetPath);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (removed.getExit() != 0) GitWorktreeProcess.checked(removed);
            return;
        }
        deleteTargetWithRetry(target);
        if (removed.getExit() != 0) GitWorktreeProcess.checked(GitWorktreeProcess.git(base, "worktree", "prune"));
    }

    private static void deleteTargetWithRetry(Path target) {
        try {
            deleteWithRetry(target);
        } catch (IOException e) {
            throw new IllegalArgumentException("worktree 文件仍被占用，清理失败：" + e.getMessage(), e);
        }
    }

    /** 只有明确要求清理分支且原仓库没有切到该分支时才尝试删除。 */
    private void deleteWorktreeBranchIfUnused(Path base, String worktreeBranch, boolean deleteBranch) {
        if (!deleteBranch || worktreeBranch == null || worktreeBranch.isBlank() || !Files.isDirectory(base)) return;
        if (worktreeBranch.equals(currentBranch(base))) return;
        GitWorktreeProcess.git(base, "branch", "-D", worktreeBranch);
    }

    /** 列出所有已登记的 worktree；{@code baseFilter} 非空时只返回属于该基础仓库（或其重叠范围）的条目。 */
    public List<Entry> list(List<Path> baseFilter) {
        return store.list(baseFilter);
    }

    /** 清理没有活跃会话绑定、且当前未运行的孤儿 worktree。 */
    public synchronized PruneResult pruneOrphans(Set<String> activeSessionWorkspaces, boolean deleteBranch) {
        Set<String> normalizedActive = normalizeActiveWorkspaces(activeSessionWorkspaces);
        List<String> removed = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<Meta> metas;
        try {
            metas = store.registrations();
        } catch (IOException e) {
            return new PruneResult(List.of(), List.of("无法读取 worktree 登记：" + e.getMessage()));
        }
        for (Meta meta : metas) {
            // 仍有关联会话的目录不能清理，比较时也要认出指向同一目录的路径别名。
            String key = GitWorktreeProcess.normalizePath(Path.of(meta.path()));
            if (normalizedActive.contains(key)) continue;
            try {
                remove(Path.of(meta.path()), deleteBranch);
                removed.add(meta.id());
            } catch (RuntimeException e) {
                // 一个工作区仍被占用不影响其他目录，单独返回跳过的原因。
                skipped.add(meta.id() + ": " + e.getMessage());
            }
        }
        return new PruneResult(List.copyOf(removed), List.copyOf(skipped));
    }

    private static Set<String> normalizeActiveWorkspaces(Set<String> activeSessionWorkspaces) {
        if (activeSessionWorkspaces == null || activeSessionWorkspaces.isEmpty()) return Set.of();
        Set<String> normalized = new LinkedHashSet<>();
        for (String item : activeSessionWorkspaces) {
            if (item == null || item.isBlank()) continue;
            normalized.add(GitWorktreeProcess.normalizePath(Path.of(item)));
        }
        return normalized;
    }

    static void deleteWithRetry(Path path) throws IOException {
        GitWorktreeProcess.deleteWithRetry(path);
    }

    private Meta requireMeta(Path worktree) {
        return findByPath(worktree).orElseThrow(() -> new IllegalArgumentException("这不是 worktree 对话"));
    }

    /** 完整交回包：临时 Git index 捕获相对创建基线的提交、工作区修改和新增文件。 */
    public record Preview(String base, String path, String commit, List<String> files, String diff, boolean truncated,
        String revision, String conflict) {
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

    @Getter
    private static class HandoffApplyResult {
        private final boolean mergedThreeWay; // 是否走了三方合并路径
        private final List<String> conflictedFiles; // 保留在工作区中的冲突文件列表

        HandoffApplyResult(boolean mergedThreeWay, List<String> conflictedFiles) {
            this.mergedThreeWay = mergedThreeWay;
            this.conflictedFiles = conflictedFiles;
        }
    }
}
