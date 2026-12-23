package com.pilot.server.git;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.store.PilotDataDir;

class GitWorktreesTest {

    @TempDir
    Path root;

    @Test
    void detectsUnbornBranchAndNonRepositoryWithoutChangingFiles() throws Exception {
        GitWorktrees service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        assertEquals("", service.currentBranch(root));
        assertEquals("", service.currentBranch(root.resolve("missing")));
        git(root, "init", "--initial-branch=feature/ui");
        assertEquals("feature/ui", service.currentBranch(root));
    }

    @Test
    void rejectsOptionLikeAndMalformedBranchNames() throws Exception {
        Path repo = root.resolve("branch-validation");
        Files.createDirectories(repo);
        git(repo, "init");
        GitWorktrees service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        assertThrows(IllegalArgumentException.class, () -> service.create(repo, "--upload-pack"));
        assertThrows(IllegalArgumentException.class, () -> service.create(repo, "bad..ref"));
    }

    @Test
    void boundedDeleteRetryRemovesTree() throws Exception {
        Path tree = Files.createDirectories(root.resolve("transient-tree"));
        Files.writeString(tree.resolve("file"), "data");
        GitWorktrees.deleteWithRetry(tree);
        assertFalse(Files.exists(tree));
    }

    @Test
    void opensADetachedCheckoutAndHandsChangesBack() throws Exception {
        Path repo = root.resolve("repo");
        Files.createDirectories(repo);
        git(repo, "init");
        git(repo, "config", "user.email", "t@example.com");
        git(repo, "config", "user.name", "test");
        // Windows 的 Git 默认 core.autocrlf=true，检出会把 LF 改成 CRLF；用例比较的是文件内容，
        // 必须让测试仓库自己决定换行，不跟随本机全局配置。
        git(repo, "config", "core.autocrlf", "false");
        Files.writeString(repo.resolve("A.txt"), "one\n");
        git(repo, "add", "A.txt");
        git(repo, "commit", "-m", "init");

        GitWorktrees worktrees = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        GitWorktrees.Created created = worktrees.create(repo, "");

        assertTrue(created.worktreeBranch().startsWith("pilot/wt_"));
        assertEquals(created.worktreeBranch(), worktrees.currentBranch(Path.of(created.path())));

        assertFalse(created.path().startsWith(repo.toString()));
        assertEquals("one\n", Files.readString(Path.of(created.path(), "A.txt")));
        assertTrue(worktrees.findByPath(Path.of(created.path())).isPresent());

        Files.writeString(Path.of(created.path(), "A.txt"), "two\n");
        Files.writeString(Path.of(created.path(), "B.txt"), "new\n");
        GitWorktrees.Handoff handed = worktrees.handoff(Path.of(created.path()));

        assertEquals(repo.toRealPath().toString(), Path.of(handed.base()).toRealPath().toString());
        assertEquals("two\n", Files.readString(repo.resolve("A.txt")));
        assertEquals("new\n", Files.readString(repo.resolve("B.txt")));
        assertTrue(Files.exists(Path.of(created.path())));

        worktrees.remove(Path.of(created.path()), true);
        assertTrue(worktrees.findByPath(Path.of(created.path())).isEmpty());
        // 临时分支已随 remove(..., true) 一并删除
        assertFalse(gitOutput(repo, "branch", "--list", created.worktreeBranch()).contains(created.worktreeBranch()));
    }

    private Path repository() throws Exception {
        Path repo = Files.createDirectories(root.resolve("原项目 with spaces"));
        git(repo, "init");
        git(repo, "config", "user.email", "t@example.com");
        git(repo, "config", "user.name", "test");
        git(repo, "config", "core.autocrlf", "false");
        Files.writeString(repo.resolve("A.txt"), "one\n");
        Files.writeString(repo.resolve("删除.txt"), "old\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "初始版本");
        return repo;
    }

    @Test
    void previewIncludesCommitsBinaryDeletionAndNewFilesWithoutChangingRealIndex() throws Exception {
        Path repo = repository();
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.writeString(copy.resolve("A.txt"), "committed\n");
        git(copy, "add", ".");
        git(copy, "commit", "-m", "提交任务改动");
        Files.delete(copy.resolve("删除.txt"));
        byte[] binary = new byte[] {0, 1, -1, 0, 50};
        Files.write(copy.resolve("新增 文件.bin"), binary);
        Path index = Path.of(Files.readString(copy.resolve(".git")).strip().substring(8)).resolve("index");
        byte[] before = Files.readAllBytes(index);
        var preview = service.preview(copy);
        assertTrue(preview.files().containsAll(List.of("A.txt", "删除.txt", "新增 文件.bin")));
        assertEquals("", preview.conflict());
        assertArrayEquals(before, Files.readAllBytes(index));
        assertEquals("one\n", Files.readString(repo.resolve("A.txt")));
        service.handoff(copy, preview.revision());
        assertEquals("committed\n", Files.readString(repo.resolve("A.txt")));
        assertArrayEquals(binary, Files.readAllBytes(repo.resolve("新增 文件.bin")));
        assertFalse(Files.exists(repo.resolve("删除.txt")));
        assertArrayEquals(before, Files.readAllBytes(index));
    }

    @Test
    void conflictAndStalePreviewNeverPartiallyApply() throws Exception {
        Path repo = repository();
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.writeString(copy.resolve("A.txt"), "changed\n");
        Files.writeString(copy.resolve("new.txt"), "agent\n");
        var clean = service.preview(copy);
        Files.writeString(repo.resolve("new.txt"), "user\n");
        assertThrows(IllegalStateException.class, () -> service.handoff(copy, clean.revision()));
        var conflict = service.preview(copy);
        assertFalse(conflict.conflict().isBlank());
        assertThrows(IllegalArgumentException.class, () -> service.handoff(copy, conflict.revision()));
        assertEquals("one\n", Files.readString(repo.resolve("A.txt")));
        assertEquals("user\n", Files.readString(repo.resolve("new.txt")));
        Files.delete(repo.resolve("new.txt"));
        var preview = service.preview(copy);
        Files.writeString(copy.resolve("A.txt"), "later\n");
        assertThrows(IllegalStateException.class, () -> service.handoff(copy, preview.revision()));
        assertEquals("one\n", Files.readString(repo.resolve("A.txt")));
    }

    @Test
    void renameTracksBothPathsAndRejectsSourceEditsAfterPreview() throws Exception {
        Path repo = repository();
        git(repo, "config", "diff.renames", "true");
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.move(copy.resolve("A.txt"), copy.resolve("新 文件.txt"));
        var preview = service.preview(copy);
        assertEquals(Set.of("A.txt", "新 文件.txt"), Set.copyOf(preview.files()));
        Files.writeString(repo.resolve("A.txt"), "user\n");
        assertThrows(IllegalStateException.class, () -> service.handoff(copy,
            new GitWorktrees.HandoffOptions(preview.revision(), null, true, true, true, true)));
        assertEquals("user\n", Files.readString(repo.resolve("A.txt")));
        assertFalse(Files.exists(repo.resolve("新 文件.txt")));
        assertTrue(Files.exists(copy));
    }

    @Test
    void switchingTargetBranchAtSameCommitInvalidatesPreview() throws Exception {
        Path repo = repository();
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.writeString(copy.resolve("A.txt"), "changed\n");
        var preview = service.preview(copy);
        git(repo, "checkout", "-b", "other-target");
        assertThrows(IllegalStateException.class, () -> service.handoff(copy, preview.revision()));
        assertEquals("one\n", Files.readString(repo.resolve("A.txt")));
    }

    @Test
    void threeWayHandoffCanMergeLocalEditAndBrandNewFileTogether() throws Exception {
        Path repo = repository();
        Files.writeString(repo.resolve("A.txt"), "one\ntwo\nthree\nfour\nfive\n");
        git(repo, "commit", "-am", "fixture");
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.writeString(repo.resolve("A.txt"), "one\nuser\nthree\nfour\nfive\n");
        Files.writeString(copy.resolve("A.txt"), "one\ntwo\nthree\nagent\nfive\n");
        Files.writeString(copy.resolve("新增 文件.txt"), "new\n");
        var preview = service.preview(copy);
        var merged =
            service.handoff(copy, new GitWorktrees.HandoffOptions(preview.revision(), null, true, false, true, true));
        assertTrue(merged.threeWay());
        assertEquals("one\nuser\nthree\nagent\nfive\n", Files.readString(repo.resolve("A.txt")));
        assertEquals("new\n", Files.readString(repo.resolve("新增 文件.txt")));
        assertEquals("", gitOutput(repo, "diff", "--cached"));
    }

    @Test
    void threeWayConflictReportsOriginalPathWhenGitQuotesUnicode() throws Exception {
        Path repo = repository();
        git(repo, "config", "core.quotepath", "true");
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.writeString(copy.resolve("删除.txt"), "agent\n");
        Files.writeString(repo.resolve("删除.txt"), "user\n");
        var handed = service.handoff(copy, new GitWorktrees.HandoffOptions(null, null, true, true, true, true));
        assertEquals(List.of("删除.txt"), handed.conflictedFiles());
        assertTrue(Files.readString(repo.resolve("删除.txt")).contains("<<<<<<<"));
        assertTrue(Files.exists(copy));
    }

    @Test
    void handoffKeepsWorktreeLockedThroughoutDiffMergeAndCleanup() throws Exception {
        Path repo = repository();
        RunRegistry registry = new RunRegistry();
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()), registry);
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.writeString(copy.resolve("A.txt"), "merged\n");

        var handoff = service.handoff(copy);
        assertEquals(1, handoff.files());
        assertEquals("merged\n", Files.readString(repo.resolve("A.txt")));
        // 交回结束后两把锁都必须释放，其他运行可以立即重新拿到这两个目录。
        assertTrue(registry.lockWorkspace("after", copy));
        registry.unregister("after");
        assertTrue(registry.lockWorkspace("after-base", repo));
        registry.unregister("after-base");
    }

    @Test
    void handoffLocksBothWorkspacesAtomicallyAndCleansUpBeforeRelease() throws Exception {
        Path repo = repository();
        Path[] copyRef = new Path[1];
        List<List<Path>> lockedDuringHandoff = new CopyOnWriteArrayList<>();
        List<Boolean> thirdPartyDenied = new CopyOnWriteArrayList<>();
        RunRegistry observing = new RunRegistry() {
            @Override
            public synchronized boolean lockWorkspace(String operationId, List<Path> workspaces, String allowedRunId) {
                boolean locked = super.lockWorkspace(operationId, workspaces, allowedRunId);
                if (locked && operationId.startsWith("handoff_")) {
                    lockedDuringHandoff.add(List.copyOf(workspaces));
                    // 交回期间第三方两个目录都必须进不来，否则 diff/合并/清理又是无锁执行。
                    thirdPartyDenied.add(!super.lockWorkspace("probe-copy", List.of(copyRef[0]), null));
                    thirdPartyDenied.add(!super.lockWorkspace("probe-base", List.of(repo), null));
                }
                return locked;
            }
        };
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()), observing);
        Path copy = Path.of(service.create(repo, "HEAD").path());
        copyRef[0] = copy;
        lockedDuringHandoff.clear();
        Files.writeString(copy.resolve("A.txt"), "clean-me\n");

        var handoff = service.handoff(copy, new GitWorktrees.HandoffOptions(null, null, true, false, true, true));

        assertTrue(handoff.cleaned());
        assertFalse(Files.exists(copy), "交回后 worktree 目录必须被真删除");
        // 两个目录必须一次原子加锁：分两次加锁在父子目录重叠时会自锁失败。
        assertEquals(1, lockedDuringHandoff.size(), lockedDuringHandoff.toString());
        List<String> lockedPaths = lockedDuringHandoff.get(0).stream().map(Path::toString).toList();
        assertTrue(lockedPaths.stream().anyMatch(path -> path.equals(copy.toString())), lockedPaths.toString());
        assertTrue(lockedPaths.stream().anyMatch(path -> path.endsWith("原项目 with spaces")), lockedPaths.toString());
        assertEquals(List.of(true, true), thirdPartyDenied, "交回期间 worktree 与原目录都必须锁住");
        assertTrue(observing.lockWorkspace("recheck", copy), "清理完成后两个工作区锁都必须已释放");
        observing.unregister("recheck");
        assertTrue(observing.lockWorkspace("recheck-base", repo), "原目录锁也必须已释放");
        observing.unregister("recheck-base");
    }

    @Test
    void nestedDefaultLayoutHandoffWorksWhileParentRunOwnsBaseWorkspace() throws Exception {
        Path repo = repository();
        Path[] copyRef = new Path[1];
        List<Boolean> thirdPartyDenied = new CopyOnWriteArrayList<>();
        RunRegistry registry = new RunRegistry() {
            @Override
            public synchronized boolean lockWorkspace(String operationId, List<Path> workspaces, String allowedRunId) {
                boolean locked = super.lockWorkspace(operationId, workspaces, allowedRunId);
                if (locked && operationId.startsWith("handoff_")) {
                    thirdPartyDenied.add(!super.lockWorkspace("probe-copy", List.of(copyRef[0]), null));
                    thirdPartyDenied.add(!super.lockWorkspace("probe-base", List.of(repo), null));
                }
                return locked;
            }
        };
        // 生产默认布局：数据目录在仓库内部，worktree 与原目录父子重叠。
        var service = new GitWorktrees(new PilotDataDir(repo.resolve(".pilot").toString()), registry);
        Path copy = Path.of(service.create(repo, "HEAD").path());
        copyRef[0] = copy;
        assertTrue(copy.startsWith(repo), "默认布局下 worktree 必须落在原目录内部：" + copy);
        Files.writeString(copy.resolve("A.txt"), "nested\n");

        String parentRunId = "run_parent";
        assertTrue(registry.claim(parentRunId, "ses_parent", List.of(repo), false), "父 run 必须先持锁原目录");
        var handoff =
            service.handoff(copy, new GitWorktrees.HandoffOptions(null, parentRunId, false, false, true, false));

        assertEquals(1, handoff.files());
        assertEquals("nested\n", Files.readString(repo.resolve("A.txt")));
        assertTrue(handoff.cleaned(), "cleanupAfterHandoff=true 时必须清理 worktree");
        assertFalse(Files.exists(copy));
        assertEquals(List.of(true, true), thirdPartyDenied, "交回期间两个目录都必须锁住");
        registry.unregister(parentRunId);
    }

    @Test
    void activeWorkspaceRefusesHandoffAndReleasesPartialLock() throws Exception {
        Path repo = repository();
        var registry = new RunRegistry();
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()), registry);
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.writeString(copy.resolve("A.txt"), "changed\n");
        assertTrue(registry.lockWorkspace("busy", repo));
        assertThrows(IllegalStateException.class, () -> service.handoff(copy));
        assertTrue(registry.lockWorkspace("probe", copy));
        registry.unregister("probe");
        registry.unregister("busy");
        service.handoff(copy);
        assertEquals("changed\n", Files.readString(repo.resolve("A.txt")));
    }

    @Test
    void backgroundCommandsBlockHandoffEvenAfterAgentEnds() throws Exception {
        Path repo = repository();
        var registry = new RunRegistry();
        var commands = Mockito.mock(CommandTaskManager.class);
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()), registry, commands);
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.writeString(copy.resolve("A.txt"), "finished\n");
        Mockito.when(commands.hasRunningInWorkspace(copy)).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> service.handoff(copy));
        assertEquals("one\n", Files.readString(repo.resolve("A.txt")));
        Mockito.when(commands.hasRunningInWorkspace(copy)).thenReturn(false);
        service.handoff(copy);
        assertEquals("finished\n", Files.readString(repo.resolve("A.txt")));
    }

    @Test
    void symlinkDestinationIsRejectedWithoutWritingOutsideWorkspace() throws Exception {
        Path repo = repository();
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.writeString(copy.resolve("A.txt"), "changed\n");
        Path outside = root.resolve("outside.txt");
        Files.writeString(outside, "outside");
        Files.delete(repo.resolve("A.txt"));
        try {
            Files.createSymbolicLink(repo.resolve("A.txt"), outside);
        } catch (UnsupportedOperationException | FileSystemException e) {
            Assumptions.abort("平台不允许创建符号链接");
        }
        assertThrows(IllegalArgumentException.class, () -> service.preview(copy));
        assertEquals("outside", Files.readString(outside));
    }

    @Test
    void handoffSucceedsWhenParentRunOwnsBaseWorkspaceLockAndRejectsOtherOwner(@TempDir Path root) throws Exception {
        Path repo = root.resolve("repo");
        Files.createDirectories(repo);
        git(repo, "init");
        git(repo, "config", "user.email", "test@pilot.local");
        git(repo, "config", "user.name", "Pilot Test");
        git(repo, "config", "core.autocrlf", "false");
        Files.writeString(repo.resolve("A.txt"), "base\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "init");

        var registry = new RunRegistry();
        registry.register("run_parent", "ses_parent", repo);
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()), registry, null);
        Path copy = Path.of(service.create(repo, "HEAD").path());
        Files.writeString(copy.resolve("A.txt"), "updated\n");

        assertThrows(IllegalStateException.class, () -> service.handoff(copy, null, "run_other"), "非持锁 run 仍应被工作区锁拒绝");
        var handoff = service.handoff(copy, null, "run_parent");
        assertEquals(1, handoff.files());
        assertEquals("updated\n", Files.readString(repo.resolve("A.txt")));
    }

    @Test
    void carriesUncommittedChangesAsBaselineWithoutMutatingBaseAndHandsBackOnlyNewEdits() throws Exception {
        Path repo = repository();
        Files.writeString(repo.resolve("A.txt"), "dirty-from-user\n");
        Files.writeString(repo.resolve("local-draft.txt"), "draft\n");

        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        GitWorktrees.Created created = service.create(repo, "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
        Path copy = Path.of(created.path());

        assertTrue(created.carriedUncommitted());
        String baselineAuthor = gitOutput(copy, "log", "-1", "--format=%an <%ae>").strip();
        assertEquals("test <t@example.com>", baselineAuthor, "worktree 基线提交必须沿用仓库真实用户身份，绝不写入 Pilot <pilot@local>");
        assertEquals("dirty-from-user\n", Files.readString(copy.resolve("A.txt")));
        assertEquals("draft\n", Files.readString(copy.resolve("local-draft.txt")));
        // 原目录的未提交内容保持原样
        assertEquals("dirty-from-user\n", Files.readString(repo.resolve("A.txt")));

        Files.writeString(copy.resolve("A.txt"), "dirty-from-user\nagent-addition\n");
        Files.writeString(copy.resolve("agent-new.txt"), "created-in-wt\n");
        var handed = service.handoff(copy, new GitWorktrees.HandoffOptions(null, null, true, false, true, true));

        assertEquals(2, handed.files());
        assertTrue(handed.cleaned());
        assertEquals("dirty-from-user\nagent-addition\n", Files.readString(repo.resolve("A.txt")));
        assertEquals("created-in-wt\n", Files.readString(repo.resolve("agent-new.txt")));
        assertFalse(Files.exists(copy));
    }

    @Test
    void threeWayHandoffMergesAdjacentEditsAndHandlesSameLineConflictsSafely() throws Exception {
        Path repo = repository();
        Files.writeString(repo.resolve("M.txt"), "line1\nline2\nline3\nline4\nline5\nline6\n");
        git(repo, "add", "M.txt");
        git(repo, "commit", "-m", "add M");

        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()));
        Path wt1 = Path.of(service.create(repo, "").path());
        Path wt2 = Path.of(service.create(repo, "").path());

        // wt1 改第 2 行并交回；wt2 改第 4 行（落在 3 行上下文窗口内，普通 git apply 会失败）
        Files.writeString(wt1.resolve("M.txt"), "line1\nLINE2_WT1\nline3\nline4\nline5\nline6\n");
        service.handoff(wt1, new GitWorktrees.HandoffOptions(null, null, true, false, true, true));

        Files.writeString(wt2.resolve("M.txt"), "line1\nline2\nline3\nLINE4_WT2\nline5\nline6\n");
        assertThrows(IllegalArgumentException.class, () -> service.handoff(wt2));
        var merged = service.handoff(wt2, new GitWorktrees.HandoffOptions(null, null, true, false, true, false));
        assertTrue(merged.threeWay());
        assertTrue(merged.conflictedFiles().isEmpty());
        assertTrue(merged.cleaned());
        assertEquals("line1\nLINE2_WT1\nline3\nLINE4_WT2\nline5\nline6\n", Files.readString(repo.resolve("M.txt")));
        // deleteBranch=false 时保留临时分支便于推送/提 PR
        assertTrue(gitOutput(repo, "branch", "--list", merged.worktreeBranch()).contains(merged.worktreeBranch()));

        // 同行冲突：严格模式原子回退不污染原目录；允许冲突标记模式写入标记并回报冲突清单
        Path wt3 = Path.of(service.create(repo, "").path());
        Files.writeString(repo.resolve("M.txt"), "line1\nOURS\nline3\nLINE4_WT2\nline5\nline6\n");
        Files.writeString(wt3.resolve("M.txt"), "line1\nTHEIRS\nline3\nline4\nline5\nline6\n");
        assertThrows(IllegalArgumentException.class,
            () -> service.handoff(wt3, new GitWorktrees.HandoffOptions(null, null, true, false, false, false)));
        assertEquals("line1\nOURS\nline3\nLINE4_WT2\nline5\nline6\n", Files.readString(repo.resolve("M.txt")));

        var withMarkers = service.handoff(wt3, new GitWorktrees.HandoffOptions(null, null, true, true, false, false));
        assertTrue(withMarkers.threeWay());
        assertEquals(List.of("M.txt"), withMarkers.conflictedFiles());
        assertTrue(Files.readString(repo.resolve("M.txt")).contains("<<<<<<<"));
    }

    @Test
    void removeRejectsActiveWorktreeAndPruneCleansOnlyOrphans() throws Exception {
        Path repo = repository();
        var registry = new RunRegistry();
        var service = new GitWorktrees(new PilotDataDir(root.resolve("data").toString()), registry, null);
        var active = service.create(repo, "");
        var orphan = service.create(repo, "");

        assertTrue(registry.claim("run_wt", "ses_wt", Path.of(active.path()), false));
        assertThrows(IllegalStateException.class, () -> service.remove(Path.of(active.path()), true));

        var pruned = service.pruneOrphans(Set.of(active.path()), true);
        assertEquals(List.of(orphan.id()), pruned.removed());
        assertTrue(pruned.skipped().isEmpty());
        assertFalse(Files.exists(Path.of(orphan.path())));
        assertTrue(Files.exists(Path.of(active.path())));

        registry.unregister("run_wt");
        service.remove(Path.of(active.path()), true);
        assertFalse(Files.exists(Path.of(active.path())));
    }

    @Test
    void captureDirtyDiffSkipsSymlinksAndNestedReposWhileRespectingGitignore() throws Exception {
        Path repo = repository();
        Files.writeString(repo.resolve(".gitignore"), "*.log\n");
        git(repo, "add", ".gitignore");
        git(repo, "commit", "-m", "add gitignore");

        Files.writeString(repo.resolve("A.txt"), "dirty-tracked\n");
        Files.writeString(repo.resolve("keep.txt"), "keep-untracked\n");
        Files.writeString(repo.resolve("ignored.log"), "secret-ignored\n");
        Path nested = Files.createDirectories(repo.resolve("nested-sub"));
        git(nested, "init");

        boolean symlinkCreated = false;
        try {
            Files.createSymbolicLink(repo.resolve("link.txt"), repo.resolve("A.txt"));
            symlinkCreated = true;
        } catch (UnsupportedOperationException | IOException e) {
            symlinkCreated = false;
        }

        var service = new GitWorktrees(new PilotDataDir(root.resolve("data-dirty-filter").toString()));
        var created = service.create(repo, "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
        Path copy = Path.of(created.path());
        assertTrue(created.carriedUncommitted());
        assertEquals("dirty-tracked\n", Files.readString(copy.resolve("A.txt")));
        assertEquals("keep-untracked\n", Files.readString(copy.resolve("keep.txt")));
        assertFalse(Files.exists(copy.resolve("ignored.log")), ".gitignore 忽略的未追踪文件不得带入工作树");
        assertFalse(Files.exists(copy.resolve("nested-sub")), "嵌套空仓库不得导致失败或被带入工作树");
        if (symlinkCreated) {
            assertFalse(Files.exists(copy.resolve("link.txt"), LinkOption.NOFOLLOW_LINKS), "符号链接应被跳过");
        }
        service.remove(copy, true);
    }

    @Test
    void handoffRejectsDoubleMergeWhenConflictMarkersAlreadyExist() throws Exception {
        Path repo = repository();
        Files.writeString(repo.resolve("M.txt"), "line1\nline2\nline3\nline4\nline5\nline6\n");
        git(repo, "add", "M.txt");
        git(repo, "commit", "-m", "add M");

        var service = new GitWorktrees(new PilotDataDir(root.resolve("data-double-merge").toString()));
        Path wt1 = Path.of(service.create(repo, "").path());
        Files.writeString(repo.resolve("M.txt"), "line1\nOURS\nline3\nline4\nline5\nline6\n");
        Files.writeString(wt1.resolve("M.txt"), "line1\nTHEIRS\nline3\nline4\nline5\nline6\n");
        var marked = service.handoff(wt1, new GitWorktrees.HandoffOptions(null, null, true, true, false, false));
        assertEquals(List.of("M.txt"), marked.conflictedFiles());
        String beforeDouble = Files.readString(repo.resolve("M.txt"));
        assertTrue(beforeDouble.contains("<<<<<<<"));

        Path wt2 = Path.of(service.create(repo, "").path());
        Files.writeString(wt2.resolve("M.txt"), "line1\nSECOND\nline3\nline4\nline5\nline6\n");
        IllegalArgumentException blocked = assertThrows(IllegalArgumentException.class,
            () -> service.handoff(wt2, new GitWorktrees.HandoffOptions(null, null, true, true, false, false)));
        assertTrue(blocked.getMessage().contains("合并冲突"), blocked.getMessage());
        assertEquals(beforeDouble, Files.readString(repo.resolve("M.txt")));
    }

    private static String gitOutput(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return new String(process.getInputStream().readAllBytes());
    }

    private static void git(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
    }
}
