package com.pilot.server.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChangeServiceTest {
    @TempDir
    Path workspace;
    private final ChangeService changes = new ChangeService();

    @Test
    void listsTouchedFilesEvenWithoutGit() throws IOException {
        Files.writeString(workspace.resolve("a.txt"), "hello");
        ChangeService.RunChangeReport report =
            changes.inspectRun("run_1", workspace, List.of("a.txt", "missing.txt", "../escape.txt", "./a.txt"));
        assertFalse(report.gitRepository());
        assertEquals(List.of("a.txt", "missing.txt"),
            report.files().stream().map(ChangeService.RunFileChange::path).toList(), "越界路径必须被剔除，重复路径只保留一次");
        assertEquals("M", report.files().get(0).status());
        assertEquals("D", report.files().get(1).status());
        assertEquals(0, report.added());
        assertTrue(report.files().stream().allMatch(file -> file.diff().isEmpty()));
    }

    @Test
    void reportsLineStatsAndDiffForEachFile() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "one\ntwo\n");
        git("add", ".");
        commit();
        Files.writeString(file, "one\nTWO\nthree\n");
        Files.writeString(workspace.resolve("new.txt"), "hello\nworld\n");
        ChangeService.RunChangeReport report = changes.inspectRun("run_1", workspace, List.of("a.txt", "new.txt"));
        assertTrue(report.gitRepository());
        ChangeService.RunFileChange modified = file(report, "a.txt");
        assertEquals("M", modified.status());
        assertEquals(2, modified.added(), "TWO 与新增的 three");
        assertEquals(1, modified.removed(), "被替换掉的 two");
        assertTrue(modified.diff().contains("+TWO"), modified.diff());
        ChangeService.RunFileChange created = file(report, "new.txt");
        assertEquals("??", created.status());
        assertEquals(2, created.added(), "新增文件按当前内容合成全新增的 diff");
        assertEquals(0, created.removed());
        assertTrue(created.diff().contains("+hello"), created.diff());
        assertEquals(4, report.added());
        assertEquals(1, report.removed());
    }

    @Test
    void skipsFilesThatWereWrittenButEndUpUnchanged() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Files.writeString(workspace.resolve("a.txt"), "same\n");
        git("add", ".");
        commit();
        ChangeService.RunChangeReport report = changes.inspectRun("run_1", workspace, List.of("a.txt"));
        assertNotNull(report);
        assertTrue(report.files().isEmpty(), "内容回到 HEAD 一致时不应算作本轮改动");
    }

    @Test
    void handlesDeletionRenameBinaryAndSpecialPaths() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Files.writeString(workspace.resolve("old name.txt"), "old\n");
        Files.writeString(workspace.resolve("删除.txt"), "before\n");
        Files.write(workspace.resolve("image.bin"), new byte[] {0, 1, 2, 3});
        git("add", ".");
        commit();
        Files.delete(workspace.resolve("old name.txt"));
        Files.writeString(workspace.resolve("new name.txt"), "old\n");
        Files.writeString(workspace.resolve("删除.txt"), "after\n");
        Files.write(workspace.resolve("image.bin"), new byte[] {0, 1, 2, 4});
        ChangeService.RunChangeReport report =
            changes.inspectRun("run_1", workspace, List.of("old name.txt", "new name.txt", "删除.txt", "image.bin"));
        assertEquals("D", file(report, "old name.txt").status());
        assertEquals("??", file(report, "new name.txt").status());
        assertTrue(file(report, "删除.txt").diff().contains("+after"));
        assertTrue(file(report, "image.bin").diff().isEmpty(), "二进制内容不应被误呈现为文本");
    }

    @Test
    void capsNumberOfReportedFiles() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        ArrayList<String> paths = new ArrayList<String>();
        for (int i = 0; i < 510; i++) {
            String path = "f" + i + ".txt";
            paths.add(path);
            Files.writeString(workspace.resolve(path), "x\n");
        }
        ChangeService.RunChangeReport report = changes.inspectRun("run_1", workspace, paths);
        assertEquals(500, report.files().size());
        assertTrue(report.truncated());
    }

    /** 源码里以 {@code --} / {@code ++} 开头的行在补丁里同样以 {@code ---}/{@code +++} 开头，不能被当成文件头跳过。 */
    @Test
    void countsLinesWhoseContentLooksLikeDiffHeaders() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Path file = workspace.resolve("notes.txt");
        Files.writeString(file, "a\n-- dash\nb\n");
        git("add", ".");
        commit();
        Files.writeString(file, "a\n++ plus\nb\n");
        ChangeService.RunFileChange change =
            file(changes.inspectRun("run_1", workspace, List.of("notes.txt")), "notes.txt");
        assertEquals(1, change.added(), change.diff());
        assertEquals(1, change.removed(), change.diff());
    }

    /** 已 git add 的改动不在 {@code git diff} 里，必须与 HEAD 比较才能看见。 */
    @Test
    void seesStagedChanges() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Files.writeString(workspace.resolve("existing.txt"), "old\n");
        git("add", ".");
        commit();
        Files.writeString(workspace.resolve("staged.txt"), "x\ny\n");
        Files.writeString(workspace.resolve("existing.txt"), "old\nnew\n");
        git("add", ".");
        ChangeService.RunChangeReport report =
            changes.inspectRun("run_1", workspace, List.of("staged.txt", "existing.txt"));
        ChangeService.RunFileChange added = file(report, "staged.txt");
        assertEquals("A", added.status());
        assertEquals(2, added.added(), added.diff());
        assertEquals(1, file(report, "existing.txt").added());
    }

    /** 还没有任何提交的仓库：没有 HEAD 可比，也要列出文件而不是整体报空。 */
    @Test
    void worksInRepositoryWithoutAnyCommit() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        Files.writeString(workspace.resolve("committed-later.txt"), "hi\n");
        git("add", "committed-later.txt");
        Files.writeString(workspace.resolve("untracked.txt"), "x\n");
        ChangeService.RunChangeReport report =
            changes.inspectRun("run_1", workspace, List.of("committed-later.txt", "untracked.txt"));
        assertTrue(report.gitRepository());
        assertEquals(List.of("committed-later.txt", "untracked.txt"),
            report.files().stream().map(ChangeService.RunFileChange::path).toList());
        assertEquals(1, file(report, "committed-later.txt").added(), "暂存的新文件按当前内容合成 diff");
        assertEquals(1, file(report, "untracked.txt").added());
    }

    /** 重命名的补丁头是 {@code a/旧路径 b/新路径}，必须能对回新路径。 */
    @Test
    void reportsRenamedFileWithItsPatch() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Files.writeString(workspace.resolve("a.txt"), "one\ntwo\nthree\n");
        git("add", ".");
        commit();
        git("mv", "a.txt", "b.txt");
        Files.writeString(workspace.resolve("b.txt"), "one\nTWO\nthree\n");
        ChangeService.RunFileChange change = file(changes.inspectRun("run_1", workspace, List.of("b.txt")), "b.txt");
        assertEquals("R", change.status());
        assertTrue(change.diff().contains("rename from a.txt"), change.diff());
        assertEquals(1, change.added(), change.diff());
        assertEquals(1, change.removed(), change.diff());
    }

    /** 带空格的文件名在 pathspec 与 {@code diff --git} 头里都容易被切错。 */
    @Test
    void handlesTrackedPathWithSpaces() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Path file = workspace.resolve("a b.txt");
        Files.writeString(file, "one\n");
        git("add", ".");
        commit();
        Files.writeString(file, "one\ntwo\n");
        ChangeService.RunFileChange change =
            file(changes.inspectRun("run_1", workspace, List.of("a b.txt")), "a b.txt");
        assertEquals("M", change.status());
        assertEquals(1, change.added(), change.diff());
    }

    /** 新增文件只展示前 400 行，但行数统计必须按整份文件算。 */
    @Test
    void keepsStatsAccurateWhenUntrackedDiffIsTruncated() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        int total = 1000;
        StringBuilder content = new StringBuilder();
        for (int i = 0; i < total; i++) {
            content.append("line ").append(i).append('\n');
        }
        Files.writeString(workspace.resolve("big-new.txt"), content);
        ChangeService.RunChangeReport report = changes.inspectRun("run_1", workspace, List.of("big-new.txt"));
        ChangeService.RunFileChange change = file(report, "big-new.txt");
        assertEquals(total, change.added());
        assertTrue(report.truncated());
        assertTrue(change.diff().contains("… 已省略 600 行 …"), change.diff().substring(0, 200));
        assertFalse(change.diff().contains("+line 400\n"), "超出上限的行不应出现在 diff 里");
        ChangeService.FilePatch patch = changes.fileDiff(workspace, "big-new.txt");
        assertTrue(patch.truncated());
        assertEquals(total, patch.added());
    }

    /** 单个文件的补丁超过上限时截断展示，统计仍按完整补丁算。 */
    @Test
    void truncatesHugeTrackedDiff() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Path file = workspace.resolve("big.txt");
        Files.writeString(file, "old\n");
        git("add", ".");
        commit();
        StringBuilder content = new StringBuilder();
        for (int i = 0; i < 9000; i++) {
            content.append("line ").append(i).append(" with some padding text\n");
        }
        Files.writeString(file, content);
        ChangeService.RunChangeReport report = changes.inspectRun("run_1", workspace, List.of("big.txt"));
        ChangeService.RunFileChange change = file(report, "big.txt");
        assertEquals(9000, change.added());
        assertEquals(1, change.removed());
        assertTrue(report.truncated());
        assertTrue(change.diff().length() <= 60_000 + 40, "单文件 diff 应被截断，实际 " + change.diff().length());
        assertTrue(change.diff().contains("… 该文件 diff 已截断 …"));
        ChangeService.ChangeReport summary = changes.inspect(workspace);
        ChangeService.FilePatch patch = changes.fileDiff(workspace, "big.txt");
        assertTrue(summary.truncated());
        assertTrue(patch.truncated());
        assertEquals(9000, patch.added());
        for (String diff : List.of(change.diff(), summary.diff(), patch.diff())) {
            assertTrue(diff.lines().filter(line -> line.startsWith("+") && !line.startsWith("+++"))
                .allMatch(line -> line.endsWith(" with some padding text")), "截断只能落在完整行的末尾");
        }
    }

    @Test
    void marksFilesOmittedByRunDiffBudget() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        List<String> paths = List.of("first.txt", "second.txt", "third.txt", "fourth.txt", "fifth.txt");
        for (String path : paths) {
            Files.writeString(workspace.resolve(path), "old\n");
        }
        git("add", ".");
        commit();
        String line = "new line " + "改".repeat(32);
        String content = (line + "\n").repeat(2100);
        for (String path : paths) {
            Files.writeString(workspace.resolve(path), content);
        }
        ChangeService.RunChangeReport report = changes.inspectRun("run_1", workspace, paths);
        assertTrue(report.truncated());
        String partial = file(report, "fourth.txt").diff();
        assertTrue(partial.endsWith("… diff 已截断 …"));
        assertTrue(partial.lines().filter(text -> text.startsWith("+") && !text.startsWith("+++"))
            .allMatch(text -> text.equals("+" + line)));
        ChangeService.RunFileChange omitted = file(report, "fifth.txt");
        assertEquals("… diff 已截断 …", omitted.diff());
        assertEquals(2100, omitted.added());
    }

    /** 空的新文件不应该被当成二进制或直接丢掉。 */
    @Test
    void keepsEmptyNewFile() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        Files.writeString(workspace.resolve("empty.txt"), "");
        ChangeService.RunChangeReport report = changes.inspectRun("run_1", workspace, List.of("empty.txt"));
        ChangeService.RunFileChange change = file(report, "empty.txt");
        assertEquals("??", change.status());
        assertEquals(0, change.added());
        assertTrue(change.diff().startsWith("diff --git a/empty.txt"), change.diff());
    }

    /** 会话级审阅面板与运行级同源：已暂存的改动也要出现在 diff 里。 */
    @Test
    void sessionReportIncludesStagedChanges() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Files.writeString(workspace.resolve("a.txt"), "old\n");
        git("add", ".");
        commit();
        Files.writeString(workspace.resolve("a.txt"), "old\nnew\n");
        git("add", "a.txt");
        ChangeService.ChangeReport report = changes.inspect(workspace);
        assertTrue(report.gitRepository());
        assertTrue(report.diff().contains("+new"), report.diff());
        ChangeService.FileChange staged = sessionFile(report, "a.txt");
        assertEquals(1, staged.added(), "已暂存的新增行也要计入，不能显示成 +0");
        assertEquals(0, staged.removed());
    }

    @Test
    void supportsWorkspaceDiffInLinkedGitWorktree() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Files.writeString(workspace.resolve("a.txt"), "old\n");
        git("add", ".");
        commit();
        Path worktree = workspace.resolve("linked worktree");
        assertTrue(git("worktree", "add", "--detach", worktree.toString(), "HEAD"));
        assertTrue(Files.isRegularFile(worktree.resolve(".git")));
        Files.writeString(worktree.resolve("a.txt"), "new\n");
        assertTrue(changes.inspect(worktree).gitRepository());
        assertTrue(changes.fileDiff(worktree, "a.txt").diff().contains("-old\n+new\n"));
    }

    /** 变更面板的 +N −M 跟 git numstat 同一口径：暂存的新文件、未暂存的修改、未跟踪文件都要有行数。 */
    @Test
    void sessionReportCountsLineStatsLikeNumstat() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Files.writeString(workspace.resolve("keep.txt"), "one\ntwo\n");
        git("add", ".");
        commit();
        Files.writeString(workspace.resolve("keep.txt"), "one\nTWO\n");
        Files.writeString(workspace.resolve("Added.java"), "class A {}\nclass B {}\n");
        git("add", "Added.java");
        Files.writeString(workspace.resolve("note.md"), "a\nb\nc\n");
        ChangeService.ChangeReport report = changes.inspect(workspace);
        ChangeService.FileChange modified = sessionFile(report, "keep.txt");
        assertEquals("M", modified.status());
        assertEquals(1, modified.added());
        assertEquals(1, modified.removed());
        ChangeService.FileChange added = sessionFile(report, "Added.java");
        assertEquals("A", added.status());
        assertEquals(2, added.added());
        assertEquals(0, added.removed());
        ChangeService.FileChange untracked = sessionFile(report, "note.md");
        assertEquals("??", untracked.status());
        assertEquals(3, untracked.added());
        assertEquals(0, untracked.removed());
    }

    /** 撤销：已跟踪文件回到 HEAD，未跟踪文件直接删掉，越界路径一律拒绝。 */
    @Test
    void restoresTrackedFileAndDeletesUntracked() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Path tracked = workspace.resolve("a.txt");
        Files.writeString(tracked, "old\n");
        git("add", ".");
        commit();
        Files.writeString(tracked, "agent change\n");
        Path created = workspace.resolve("new.txt");
        Files.writeString(created, "hello\n");
        ChangeService.RestoreReport report =
            changes.restore(workspace, List.of("a.txt", "new.txt", "../escape.txt"), false);
        assertEquals(List.of("a.txt"), report.restored());
        assertEquals(List.of("new.txt"), report.deleted());
        assertEquals(1, report.failed().size(), "越界路径要被拒绝并给出原因");
        assertEquals("../escape.txt", report.failed().get(0).path());
        assertEquals("old\n", Files.readString(tracked));
        assertFalse(Files.exists(created));
        assertNull(report.error());
    }

    /** 已暂存的新增文件撤销后既不在 index 里也不在磁盘上，否则重新打开面板还会看到它。 */
    @Test
    void restoresStagedNewFileByDeletingIt() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Files.writeString(workspace.resolve("keep.txt"), "keep\n");
        git("add", ".");
        commit();
        Path added = workspace.resolve("Added.java");
        Files.writeString(added, "class A {}\n");
        git("add", "Added.java");
        ChangeService.RestoreReport report = changes.restore(workspace, List.of("Added.java"), false);
        assertEquals(List.of("Added.java"), report.deleted());
        assertFalse(Files.exists(added));
        assertFalse(changes.inspect(workspace).files().stream().anyMatch(file -> file.path().equals("Added.java")));
    }

    /** 「撤销全部」覆盖同一份 git status 里的所有条目，撤销完面板应该变空。 */
    @Test
    void restoresEverythingWhenAllRequested() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Path tracked = workspace.resolve("a.txt");
        Files.writeString(tracked, "old\n");
        git("add", ".");
        commit();
        Files.writeString(tracked, "changed\n");
        Files.writeString(workspace.resolve("b.txt"), "new\n");
        ChangeService.RestoreReport report = changes.restore(workspace, List.of(), true);
        assertEquals(List.of("a.txt"), report.restored());
        assertEquals(List.of("b.txt"), report.deleted());
        assertTrue(report.failed().isEmpty(), report.failed().toString());
        assertTrue(changes.inspect(workspace).files().isEmpty());
    }

    /** 不是 git 仓库时给出可读原因，而不是让界面显示「撤销成功」。 */
    @Test
    void refusesRestoreOutsideGitRepository() throws IOException {
        Files.writeString(workspace.resolve("a.txt"), "hello\n");
        ChangeService.RestoreReport report = changes.restore(workspace, List.of("a.txt"), false);
        assertNotNull(report.error());
        assertTrue(report.restored().isEmpty());
        assertTrue(Files.exists(workspace.resolve("a.txt")), "非 git 工作区不能删用户文件");
    }

    @Test
    void discardHunkRevertsOnlySelectedHunkAndRejectsInvalidPatches() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Path file = workspace.resolve("spaced file.sql");
        List<String> base = new ArrayList<>();
        base.add("-- original header comment");
        for (int i = 2; i <= 18; i++) {
            base.add("line " + i);
        }
        base.add("footer line");
        Files.writeString(file, String.join("\n", base) + "\n");
        git("add", ".");
        commit();
        List<String> modified = new ArrayList<>(base);
        modified.set(0, "-- updated header comment");
        modified.set(18, "footer UPDATED");
        Files.writeString(file, String.join("\n", modified) + "\n");
        // 从真实 git diff 中拆出两个 hunk，先单独撤销第 2 个 hunk
        ChangeService.FilePatch fullPatch = changes.fileDiff(workspace, "spaced file.sql");
        String diff = fullPatch.diff();
        int firstAt = diff.indexOf("@@ ");
        int secondAt = diff.indexOf("\n@@ ", firstAt + 1);
        assertTrue(firstAt >= 0 && secondAt > firstAt, "应包含两个独立 hunk: " + diff);
        String firstHunk = diff.substring(firstAt, secondAt + 1);
        String secondHunk = diff.substring(secondAt + 1);
        ChangeService.GitOperationResult discardSecond = changes.discardHunk(workspace, "spaced file.sql", secondHunk);
        assertTrue(discardSecond.ok(), "按块撤销第 2 块应成功: " + discardSecond.error());
        String afterSecond = Files.readString(file);
        assertTrue(afterSecond.contains("-- updated header comment"), "第 1 块改动必须保留");
        assertTrue(afterSecond.contains("footer line"), "第 2 块改动必须已回退");
        assertFalse(afterSecond.contains("footer UPDATED"));
        // 再撤销第 1 个包含 `-- ` 删除行的 hunk（在 diff 中以 `--- ` 开头，不应误报非法文件头）
        ChangeService.GitOperationResult discardFirst = changes.discardHunk(workspace, "spaced file.sql", firstHunk);
        assertTrue(discardFirst.ok(), "含 `-- ` 注释行的差异块撤销应成功: " + discardFirst.error());
        assertEquals(String.join("\n", base) + "\n", Files.readString(file));
        // 边界与安全校验：越界路径、注入 diff 头、多 hunk 拼接、未跟踪文件均必须拒绝
        Files.writeString(file, String.join("\n", modified) + "\n");
        Files.writeString(workspace.resolve("untracked.txt"), "new\n");
        assertFalse(changes.discardHunk(workspace, "../escape.txt", secondHunk).ok());
        assertFalse(changes.discardHunk(workspace, "untracked.txt", secondHunk).ok());
        assertFalse(changes
            .discardHunk(workspace, "spaced file.sql", secondHunk + "diff --git a/other b/other\n@@ -1 +1 @@\n-a\n+b\n")
            .ok());
        assertFalse(changes.discardHunk(workspace, "spaced file.sql", firstHunk + secondHunk).ok());
        assertFalse(changes.discardHunk(workspace, "spaced file.sql", "not-a-hunk\n-a\n+b\n").ok());
    }

    @Test
    void stageUnstageAndDiscardStagedHunkWorkPerHunk() throws IOException {
        assumeTrue(git("--version"), "需要本机可用的 git");
        git("init", "-q");
        git("config", "core.autocrlf", "false");
        Path file = workspace.resolve("hunk.txt");
        List<String> base = new ArrayList<>();
        base.add("top line");
        for (int i = 2; i <= 18; i++) {
            base.add("mid " + i);
        }
        base.add("bottom line");
        Files.writeString(file, String.join("\n", base) + "\n");
        git("add", ".");
        commit();
        List<String> modified = new ArrayList<>(base);
        modified.set(0, "top UPDATED");
        modified.set(18, "bottom UPDATED");
        Files.writeString(file, String.join("\n", modified) + "\n");
        String diff = changes.fileDiff(workspace, "hunk.txt").diff();
        int firstAt = diff.indexOf("@@ ");
        int secondAt = diff.indexOf("\n@@ ", firstAt + 1);
        assertTrue(firstAt >= 0 && secondAt > firstAt);
        String firstHunk = diff.substring(firstAt, secondAt + 1);
        String secondHunk = diff.substring(secondAt + 1);
        // 暂存第 1 块：状态变为 MM，HEAD 报告仍有两块，幂等重暂存也应成功
        assertTrue(changes.stageHunk(workspace, "hunk.txt", firstHunk).ok());
        assertTrue(changes.stageHunk(workspace, "hunk.txt", firstHunk).ok());
        ChangeService.ChangeReport afterStage = changes.inspect(workspace);
        assertEquals("MM", sessionFile(afterStage, "hunk.txt").status());
        // 取消暂存第 1 块：工作区仍保留两处改动，回到未暂存 M
        assertTrue(changes.unstageHunk(workspace, "hunk.txt", firstHunk).ok());
        ChangeService.ChangeReport afterUnstage = changes.inspect(workspace);
        assertEquals("M", sessionFile(afterUnstage, "hunk.txt").status());
        // 重新暂存第 1 块后，拒绝（discardHunk）应同时清掉暂存区与工作区上的第 1 块，而保留第 2 块
        assertTrue(changes.stageHunk(workspace, "hunk.txt", firstHunk).ok());
        ChangeService.GitOperationResult discardStaged = changes.discardHunk(workspace, "hunk.txt", firstHunk);
        assertTrue(discardStaged.ok(), "已暂存块的撤销应同步回退索引与工作区: " + discardStaged.error());
        String afterDiscard = Files.readString(file);
        assertTrue(afterDiscard.contains("top line"), "第 1 块应回到 HEAD 内容");
        assertTrue(afterDiscard.contains("bottom UPDATED"), "第 2 块改动必须保留");
        assertEquals("M", sessionFile(changes.inspect(workspace), "hunk.txt").status());
    }

    private static ChangeService.FileChange sessionFile(ChangeService.ChangeReport report, String path) {
        return report.files().stream().filter(file -> file.path().equals(path)).findFirst()
            .orElseThrow(() -> new AssertionError("缺少文件: " + path));
    }

    private static ChangeService.RunFileChange file(ChangeService.RunChangeReport report, String path) {
        return report.files().stream().filter(file -> file.path().equals(path)).findFirst()
            .orElseThrow(() -> new AssertionError("缺少文件: " + path));
    }

    private void commit() {
        git("-c", "user.name=pilot", "-c", "user.email=pilot@example.com", "commit", "-q", "-m", "init");
    }

    private boolean git(String... args) {
        ArrayList<String> command = new ArrayList<String>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workspace.toFile());
        builder.redirectErrorStream(true);
        try {
            Process process = builder.start();
            process.getOutputStream().close();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
