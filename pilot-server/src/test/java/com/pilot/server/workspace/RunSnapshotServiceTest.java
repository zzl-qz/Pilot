package com.pilot.server.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.tool.command.CommandChangeTracker;

import tools.jackson.databind.json.JsonMapper;

class RunSnapshotServiceTest {
    @TempDir
    Path workspace;

    @TempDir
    Path storage;

    private RunSnapshotService snapshots;

    @BeforeEach
    void setUp() {
        snapshots = new RunSnapshotService(JsonMapper.builder().build(), storage);
    }

    @Test
    void conversationRetainsSessionScopedSelectionAfterRestart() throws IOException {
        var chosen = new RunSnapshotService.RunSelection("s1", "max", "relay-one", true);
        snapshots.saveConversation("run_resume", List.of(), List.of(), "act", null, chosen);
        var mapper = JsonMapper.builder().build();
        var checkpoint = new RunSnapshotService(mapper, storage).conversation("run_resume");
        assertEquals(chosen, checkpoint.selection());
        var selection =
            mapper.readTree(Files.readString(storage.resolve("run_resume/conversation.json"))).path("selection");
        assertEquals(4, selection.size());
        assertEquals("s1", selection.path("sessionId").asString());
        assertEquals("relay-one", selection.path("modelProfileId").asString());
        assertEquals("max", selection.path("reasoningEffort").asString());
        assertTrue(selection.path("boost").asBoolean());
    }

    @Test
    void readsLegacyMetaWhenRecoveredIsMissingOrNull() throws IOException {
        Path runDir = storage.resolve("run_legacy");
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("meta.json"), """
            {"runId":"run_legacy","workspace":"E:/workspace","files":[],"completed":true,
             "conflicts":[],"beforeTree":null,"afterTree":null,"recovered":null}
            """);

        RunSnapshotService.SnapshotMeta meta = snapshots.meta("run_legacy");

        assertNotNull(meta);
        assertTrue(meta.completed());
        assertFalse(meta.recovered());
    }

    @Test
    void recognizesOnlyChangesRestoredToTheActualRunBaseline() throws IOException {
        Path file = workspace.resolve("A.java");
        // 工作区本来就有未提交内容；基线必须用原始字节，不是 Git HEAD。
        Files.write(file, new byte[] {0, (byte)255, 10});
        snapshots.bind("run_restore", workspace);
        snapshots.beforeWrite(file);
        Files.writeString(file, "temporary");
        assertTrue(snapshots.restoredPaths().isEmpty());
        Files.write(file, new byte[] {0, (byte)255, 10});
        assertEquals(Set.of("A.java"), snapshots.restoredPaths());
        Files.delete(file);
        assertTrue(snapshots.restoredPaths().isEmpty(), "删除原文件不算还原");
        Path created = workspace.resolve("new.java");
        snapshots.beforeWrite(created);
        Files.writeString(created, "new");
        assertTrue(snapshots.restoredPaths().isEmpty());
        Files.delete(created);
        assertEquals(Set.of("new.java"), snapshots.restoredPaths());
        snapshots.clear();
        assertTrue(snapshots.restoredPaths().isEmpty(), "无本轮快照时不能排除任何改动");
    }

    @Test
    void restoresModifiedFileAndDeletesCreatedFile() throws IOException {
        Path existing = workspace.resolve("a.txt");
        Files.writeString(existing, "original");

        snapshots.bind("run_1", workspace);
        snapshots.beforeWrite(existing);
        Files.writeString(existing, "changed once");
        snapshots.beforeWrite(existing);
        Files.writeString(existing, "changed twice");

        Path created = workspace.resolve("dir/b.txt");
        Files.createDirectories(created.getParent());
        snapshots.beforeWrite(created);
        Files.writeString(created, "new file");
        snapshots.finish();
        snapshots.clear();

        RunSnapshotService.RollbackReport report = snapshots.rollback("run_1");

        assertEquals("original", Files.readString(existing), "多次写入只应还原到运行前的内容");
        assertFalse(Files.exists(created));
        assertEquals(List.of("a.txt"), report.restored());
        assertEquals(List.of("dir/b.txt"), report.deleted());
        assertTrue(report.failed().isEmpty());
    }

    @Test
    void retentionKeepsSnapshotsForResumableRuns() throws IOException {
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "original");
        snapshots.bind("run_active", workspace);
        snapshots.beforeWrite(file);
        snapshots.finish();
        snapshots.clear();
        Path snapshot = storage.resolve("run_active");
        Files.setLastModifiedTime(snapshot, FileTime.from(Instant.EPOCH));

        assertEquals(0, snapshots.purgeOlderThan(Instant.now(), Set.of("run_active")));
        assertTrue(Files.exists(snapshot));
        assertEquals(1, snapshots.purgeOlderThan(Instant.now()));
        assertFalse(Files.exists(snapshot));
    }

    @Test
    void restoresRunResultWhenItHasNotBeenModifiedSinceCompletion() throws IOException {
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "original");
        snapshots.bind("run_completed", workspace);
        snapshots.beforeWrite(file);
        Files.writeString(file, "agent change");
        snapshots.finish();
        snapshots.clear();

        RunSnapshotService.RollbackReport report = snapshots.rollback("run_completed");

        assertTrue(report.conflicts().isEmpty());
        assertEquals("original", Files.readString(file));
    }

    @Test
    void refusesRollbackWhenFileWasModifiedAfterRun() throws IOException {
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "original");

        snapshots.bind("run_conflict", workspace);
        snapshots.beforeWrite(file);
        Files.writeString(file, "agent change");
        snapshots.finish();
        snapshots.clear();
        Files.writeString(file, "manual edit");

        RunSnapshotService.RollbackReport report = snapshots.rollback("run_conflict");

        assertEquals(List.of("a.txt"), report.conflicts());
        assertTrue(report.restored().isEmpty());
        assertEquals("manual edit", Files.readString(file));
    }

    @Test
    void ignoresWritesWhenNoRunIsBound() throws IOException {
        Path file = workspace.resolve("c.txt");
        Files.writeString(file, "keep");

        snapshots.beforeWrite(file);

        assertThrows(IllegalArgumentException.class, () -> snapshots.rollback("run_x"));
    }

    @Test
    void exposesRecordedFilesForChangeReview() throws IOException {
        Path existing = workspace.resolve("a.txt");
        Files.writeString(existing, "origin");

        snapshots.bind("run_meta", workspace);
        snapshots.beforeWrite(existing);
        snapshots.beforeWrite(workspace.resolve("dir/new.txt"));
        snapshots.clear();

        RunSnapshotService.SnapshotMeta meta = snapshots.meta("run_meta");

        assertNotNull(meta);
        assertEquals("run_meta", meta.runId());
        assertEquals(List.of("a.txt", "dir/new.txt"),
            meta.files().stream().map(RunSnapshotService.SnapshotEntry::path).toList());
        assertTrue(meta.files().get(0).originalHash() != null);
        assertNull(meta.files().get(1).originalHash());
        assertNull(snapshots.meta("run_absent"), "没写过文件时没有元数据，交给上层按「无改动」处理");
    }

    @Test
    void rejectsPathOutsideWorkspace() {
        Path outside = storage.resolve("outside.txt");

        snapshots.bind("run_2", workspace);
        try {
            assertThrows(IllegalStateException.class, () -> snapshots.beforeWrite(outside));
        } finally {
            snapshots.clear();
        }
    }

    @Test
    void restoresAllLaterRunsToEarliestStateAndPreflightsEveryFile() throws IOException {
        Path file = workspace.resolve("a.txt");
        Path later = workspace.resolve("later.txt");
        Files.writeString(file, "before");
        change("chain_1", file, "first");
        snapshots.bind("chain_2", workspace);
        snapshots.beforeWrite(file);
        Files.writeString(file, "second");
        snapshots.beforeWrite(later);
        Files.writeString(later, "new");
        snapshots.finish();
        snapshots.clear();
        assertTrue(snapshots.preview(List.of("chain_1", "chain_2")).ready());
        Files.writeString(later, "manual");
        RunSnapshotService.RollbackReport blocked = snapshots.rollback(List.of("chain_1", "chain_2"));
        assertEquals(List.of("later.txt"), blocked.conflicts());
        assertEquals("second", Files.readString(file), "任何冲突都应在写文件前拦截");
        Files.writeString(later, "new");
        RunSnapshotService.RollbackReport restored = snapshots.rollback(List.of("chain_1", "chain_2"));
        assertTrue(restored.failed().isEmpty());
        assertEquals("before", Files.readString(file));
        assertFalse(Files.exists(later));
    }

    @Test
    void detectsManualEditsBetweenRunsEvenIfLatestResultMatches() throws IOException {
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "before");
        change("gap_1", file, "first");
        Files.writeString(file, "manual between runs");
        change("gap_2", file, "second");
        assertEquals(List.of("a.txt"), snapshots.rollback(List.of("gap_1", "gap_2")).conflicts());
        assertEquals("second", Files.readString(file));
    }

    @Test
    void missingBackupBlocksEveryFileAndIncompleteRunsCannotRestore() throws IOException {
        Path first = workspace.resolve("a.txt");
        Path second = workspace.resolve("b.txt");
        Files.writeString(first, "old a");
        Files.writeString(second, "old b");
        snapshots.bind("missing_backup", workspace);
        snapshots.beforeWrite(first);
        snapshots.beforeWrite(second);
        Files.writeString(first, "new a");
        Files.writeString(second, "new b");
        assertFalse(snapshots.preview(List.of("missing_backup")).ready());
        snapshots.finish();
        snapshots.clear();
        Files.delete(storage.resolve("missing_backup/files/b.txt"));
        assertEquals(List.of("b.txt"), snapshots.rollback("missing_backup").failed());
        assertEquals("new a", Files.readString(first));
    }

    @Test
    void refusesSymlinkedParentBackup() throws IOException {
        Path file = workspace.resolve("dir/a.txt");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "before");
        change("linked_parent", file, "after");
        Path moved = workspace.resolve("moved");
        Files.move(file.getParent(), moved);
        try {
            Files.createSymbolicLink(file.getParent(), moved);
        } catch (IOException | UnsupportedOperationException e) {
            // Windows 创建符号链接需要 SeCreateSymbolicLinkPrivilege（管理员或开发者模式）。
            // 无特权时跳过而非报错：被测行为依赖符号链接真实存在，环境给不了就换机器再验。
            Assumptions.assumeTrue(false, "本机无法创建符号链接（需要管理员或开发者模式），跳过符号链接拒绝断言");
            return;
        }
        assertEquals(List.of("dir/a.txt"), snapshots.rollback("linked_parent").conflicts());
        assertEquals("after", Files.readString(moved.resolve("a.txt")));
    }

    @Test
    void refusesDirectoryReplacingNewFile() throws IOException {
        Path created = workspace.resolve("new.txt");
        change("directory_collision", created, "new");
        Files.delete(created);
        Files.createDirectory(created);
        assertEquals(List.of("new.txt"), snapshots.rollback("directory_collision").conflicts());
    }

    @Test
    void conversationCheckpointSurvivesServiceRestartWithExactMessages() {
        List<Message> messages = List.of(Message.user("重复"), Message.assistant("之前的回复", List.of()), Message.user("重复"));
        snapshots.saveConversation("conversation", messages, List.of());
        RunSnapshotService reopened = new RunSnapshotService(JsonMapper.builder().build(), storage);
        assertEquals(messages, reopened.conversation("conversation").messages());
        snapshots.bind("empty", workspace);
        snapshots.finish();
        snapshots.clear();
        assertTrue(reopened.preview(List.of("empty")).ready(), "无文件改动和已过期的快照必须能区分");
        assertFalse(reopened.preview(List.of("expired")).ready());
    }

    @Test
    void keepsTheWrittenLinesWhenTheFileIsEditedAgainBeforeTheRunFinishes() throws IOException {
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "before");
        snapshots.bind("mid_run_manual", workspace);
        snapshots.beforeWrite(file);
        Files.writeString(file, "agent");
        snapshots.afterWrite(file);
        // 模型写完之后、本轮结束之前又有人动了这个文件：回滚必须拒绝，改动卡仍要说明这一轮写了什么
        Files.writeString(file, "manual while model thinks");
        snapshots.finish();
        snapshots.clear();
        assertEquals(List.of("a.txt"), snapshots.rollback("mid_run_manual").conflicts());
        assertEquals("manual while model thinks", Files.readString(file));
        ChangeService.RunFileChange change = snapshots.changes("mid_run_manual").files().getFirst();
        assertEquals(1, change.added());
        assertEquals(1, change.removed());
        assertTrue(change.countsKnown());
        assertTrue(change.diff().contains("-before"), change.diff());
        assertTrue(change.diff().contains("+agent"), change.diff());
        assertNull(change.note());
    }

    @Test
    void keepsRunLineCountsAfterTheFileChangesOnDiskLater() throws IOException {
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "before\n");
        snapshots.bind("run_frozen", workspace);
        snapshots.beforeWrite(file);
        Files.writeString(file, "agent\n");
        snapshots.afterWrite(file);
        snapshots.finish();
        snapshots.clear();

        // 轮末之后手工改、甚至删掉文件，都不该把这一轮的数字变成 0
        Files.writeString(file, "manual afterwards\n");
        ChangeService.RunChangeReport report = snapshots.changes("run_frozen");

        assertEquals(1, report.added());
        assertEquals(1, report.removed());
        assertTrue(report.files().getFirst().countsKnown());
        Files.delete(file);
        assertEquals(1, snapshots.changes("run_frozen").added());
    }

    @Test
    void explainsWhySomeChangedFilesHaveNoTextPreview() throws IOException {
        Path binary = workspace.resolve("image.bin");
        Path large = workspace.resolve("large.txt");
        Path noBackup = workspace.resolve("missing.txt");
        Files.writeString(noBackup, "old\n");

        snapshots.bind("preview_limits", workspace);
        snapshots.beforeWrite(binary);
        Files.write(binary, new byte[] {1, 0, 2});
        snapshots.afterWrite(binary);
        snapshots.beforeWrite(large);
        Files.writeString(large, "a".repeat(ChangeService.MAX_TEXT_PREVIEW_BYTES + 1));
        snapshots.afterWrite(large);
        snapshots.beforeWrite(noBackup);
        Files.writeString(noBackup, "new\n");
        snapshots.afterWrite(noBackup);
        Files.delete(storage.resolve("preview_limits/files/missing.txt"));
        snapshots.finish();
        snapshots.clear();

        List<ChangeService.RunFileChange> files = snapshots.changes("preview_limits").files();
        assertEquals(List.of("image.bin", "large.txt", "missing.txt"),
            files.stream().map(ChangeService.RunFileChange::path).toList());
        assertTrue(files.stream().allMatch(file -> file.diff().isEmpty()));
        assertTrue(files.get(0).note().contains("二进制"));
        assertTrue(files.get(1).note().contains("预览上限"));
        assertTrue(files.get(2).note().contains("改前快照"));
        assertTrue(files.stream().noneMatch(ChangeService.RunFileChange::countsKnown), "算不出行数时必须是未知，不能报成 +0 -0");
    }

    @Test
    void incompleteMetadataIsUnavailableInsteadOfOverwritingUnverifiedFiles() throws IOException {
        Path directory = storage.resolve("incomplete");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("meta.json"),
            "{\"runId\":\"incomplete\",\"workspace\":\"/tmp\",\"files\":[],\"completed\":false,\"recovered\":false}");
        assertFalse(snapshots.preview(List.of("incomplete")).ready());
    }

    @Test
    void importsOnlySourceChangesMadeByACommandAndRollsThemBack() throws IOException {
        Path changed = workspace.resolve("src/A.java");
        Path deleted = workspace.resolve("src/Delete.java");
        Path created = workspace.resolve("generated/B.java");
        Files.createDirectories(changed.getParent());
        Files.writeString(changed, "class A { }\n");
        Files.writeString(deleted, "class Delete { }\n");

        snapshots.bind("command_run", workspace);
        CommandChangeTracker.Handle handle = snapshots.begin(workspace);
        Files.writeString(changed, "class A { int value; }\n");
        Files.delete(deleted);
        Files.createDirectories(created.getParent());
        Files.writeString(created, "class B { }\n");
        Path buildNoise = workspace.resolve("target/generated.bin");
        Files.createDirectories(buildNoise.getParent());
        Files.writeString(buildNoise, "artifact");

        CommandChangeTracker.Result changes = snapshots.finish(handle);
        Path commandDir = storage.resolve("command_run/commands").resolve(handle.id());
        assertFalse(Files.exists(commandDir.resolve("files")), "单条命令结算后应立即释放整仓临时副本");
        assertFalse(Files.exists(commandDir.resolve("baseline.json")), "单条命令结算后应移除 baseline.json");
        assertEquals(changes, snapshots.finish(handle), "同轮重复结算命令应保持幂等返回缓存结果");
        snapshots.finish();
        snapshots.clear();

        assertFalse(Files.exists(storage.resolve("command_run/commands")), "完成运行后应回收全部命令临时目录");
        assertTrue(changes.complete(), changes.warning());
        assertEquals(List.of("generated/B.java", "src/A.java", "src/Delete.java"), changes.changedPaths());
        assertFalse(changes.changedPaths().contains("target/generated.bin"));
        ChangeService.RunChangeReport diff = snapshots.changes("command_run");
        assertEquals(List.of("A", "M", "D"), diff.files().stream().map(ChangeService.RunFileChange::status).toList());
        assertEquals(2, diff.added());
        assertEquals(2, diff.removed());
        RunSnapshotService.RollbackReport rollback = snapshots.rollback("command_run");
        assertTrue(rollback.failed().isEmpty(), rollback.failed().toString());
        assertTrue(rollback.conflicts().isEmpty());
        assertEquals("class A { }\n", Files.readString(changed));
        assertEquals("class Delete { }\n", Files.readString(deleted));
        assertFalse(Files.exists(created));
        assertTrue(Files.exists(buildNoise), "ignored build artifacts are not part of source rollback");
    }

    @Test
    void commandBaselineCanFinishInALaterRun() throws IOException {
        Path file = workspace.resolve("src/later.txt");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "before");
        snapshots.bind("launch_run", workspace);
        CommandChangeTracker.Handle handle = snapshots.begin(workspace);
        snapshots.finish();
        snapshots.clear();

        Files.writeString(file, "background change");
        snapshots.bind("status_run", workspace);
        CommandChangeTracker.Result result = snapshots.finish(handle);
        snapshots.finish();
        snapshots.clear();

        assertEquals(List.of("src/later.txt"), result.changedPaths());
        assertEquals("background change", Files.readString(file));
        RunSnapshotService.RollbackReport rollback = snapshots.rollback("status_run");
        assertTrue(rollback.failed().isEmpty());
        assertEquals("before", Files.readString(file));
    }

    /** 单个文件被占用/无权限时只跳过它，其余文件照常进入基线，且结果里说明这些文件没被追踪。 */
    @Test
    void unreadableFileIsSkippedWithoutLosingTheRestOfTheBaseline() throws IOException {
        Path locked = workspace.resolve("data/app.db");
        Path tracked = workspace.resolve("src/App.java");
        Files.createDirectories(locked.getParent());
        Files.writeString(locked, "db-v1");
        Files.createDirectories(tracked.getParent());
        Files.writeString(tracked, "class App { }\n");
        RunSnapshotService lockedService = new RunSnapshotService(JsonMapper.builder().build(), storage) {
            @Override
            CommandFile recordCommandFile(Path file, BasicFileAttributes attributes, Path backupTarget,
                long[] backedUpBytes) throws IOException {
                if (file.getFileName().toString().equals("app.db")) {
                    throw new IOException("另一个程序已锁定文件的一部分，进程无法访问。");
                }
                return super.recordCommandFile(file, attributes, backupTarget, backedUpBytes);
            }
        };

        lockedService.bind("run_locked", workspace);
        CommandChangeTracker.Handle handle = lockedService.begin(workspace);
        Files.writeString(tracked, "class App { int value; }\n");
        Files.writeString(locked, "db-v2");
        CommandChangeTracker.Result result = lockedService.finish(handle);
        lockedService.finish();
        lockedService.clear();

        assertTrue(result.complete(), result.warning());
        assertEquals(List.of("src/App.java"), result.changedPaths());
        assertEquals(List.of("M"),
            lockedService.changes("run_locked").files().stream().map(ChangeService.RunFileChange::status).toList());
        assertTrue(result.warning().contains("data/app.db"), result.warning());
        assertTrue(result.warning().contains("没有进入命令前文件基线"), result.warning());
        assertTrue(result.warning().contains("不能据此认为它们没有改动"), result.warning());
        assertFalse(result.warning().contains("未能建立命令前文件基线"), result.warning());

        RunSnapshotService.RollbackReport rollback = lockedService.rollback("run_locked");
        assertTrue(rollback.failed().isEmpty(), rollback.failed().toString());
        assertEquals("class App { }\n", Files.readString(tracked));
    }

    @Test
    void comparesDegradedBaselineWithoutReportingUnchangedFiles() throws IOException {
        Path unchanged = Files.writeString(workspace.resolve("unchanged.txt"), "before");
        Path modified = Files.writeString(workspace.resolve("modified.txt"), "before");
        Path deleted = Files.writeString(workspace.resolve("deleted.txt"), "before");
        snapshots.bind("run_degraded", workspace);
        CommandChangeTracker.Handle handle = snapshots.begin(workspace, 0);

        Files.writeString(modified, "larger after");
        Files.delete(deleted);
        Files.writeString(workspace.resolve("created.txt"), "new");
        CommandChangeTracker.Result result = snapshots.finish(handle);
        snapshots.finish();
        snapshots.clear();

        assertTrue(result.complete(), result.warning());
        assertEquals(List.of("created.txt", "deleted.txt", "modified.txt"), result.changedPaths());
        assertTrue(result.warning().contains("3 个文件仅按大小和修改时间"), result.warning());
        assertEquals("before", Files.readString(unchanged));
        assertTrue(snapshots.rollback("run_degraded").failed().contains("modified.txt"), "降级基线没有原始字节，不能用于恢复已修改文件");
    }

    @Test
    void commandChangeTrackingFiltersGitIgnoredGeneratedOutputsWhileKeepingTrackedAndUnignoredFiles() throws Exception {
        git(workspace, "init");
        git(workspace, "config", "user.email", "test@example.com");
        git(workspace, "config", "user.name", "test");
        Files.writeString(workspace.resolve(".gitignore"), "generated/static/\n");
        Path trackedIgnored = Files.createDirectories(workspace.resolve("generated/static")).resolve("tracked.txt");
        Files.writeString(trackedIgnored, "v1");
        git(workspace, "add", ".gitignore");
        git(workspace, "add", "-f", "generated/static/tracked.txt");
        git(workspace, "commit", "-m", "init");

        snapshots.bind("run_gitignore", workspace);
        CommandChangeTracker.Handle handle = snapshots.begin(workspace);

        Files.writeString(workspace.resolve("generated/static/bundle.js"), "compiled asset");
        Files.writeString(trackedIgnored, "v2");
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/App.java"), "class App {}\n");

        CommandChangeTracker.Result result = snapshots.finish(handle);
        snapshots.finish();
        snapshots.clear();

        assertTrue(result.complete(), result.warning());
        assertEquals(List.of("generated/static/tracked.txt", "src/App.java"), result.changedPaths(),
            "Git 忽略的未跟踪构建产物应被过滤，已跟踪文件与普通新源码必须保留");
    }

    @Test
    void asyncCommandFinishCapturesChangesAcrossThreadsAndSurvivesInterrupt() throws Exception {
        Path target = Files.writeString(workspace.resolve("async.txt"), "before");
        snapshots.bind("run_async_cross_thread", workspace);
        CommandChangeTracker.Handle handle = snapshots.begin(workspace);
        Files.writeString(target, "after-bg");

        // 模拟 CommandStatusTool 在 ForkJoinPool 异步线程中完成命令快照（无 ThreadLocal）
        CommandChangeTracker.Result asyncResult = CompletableFuture.supplyAsync(() -> snapshots.finish(handle)).join();
        assertTrue(asyncResult.complete(), asyncResult.warning());
        assertEquals(List.of("async.txt"), asyncResult.changedPaths());

        // 模拟取消触发中断位时 persist meta.json 不抛 ClosedByInterruptException 且保留中断标记
        Thread.currentThread().interrupt();
        try {
            snapshots.finish();
            assertTrue(Thread.interrupted(), "持久化完成后应恢复原有中断标记");
        } finally {
            snapshots.clear();
        }

        RunSnapshotService.RollbackReport rollback = snapshots.rollback("run_async_cross_thread");
        assertEquals(List.of("async.txt"), rollback.restored());
        assertTrue(rollback.failed().isEmpty() && rollback.conflicts().isEmpty());
        assertEquals("before", Files.readString(target));
    }

    @Test
    void tracksDiffsRollsBackAndUndoesFilesInsideExtraRoots(@TempDir Path extraDir) throws Exception {
        Path primaryShared = Files.writeString(workspace.resolve("shared.txt"), "primary-before\n");
        Path extraShared = Files.writeString(extraDir.resolve("shared.txt"), "extra-before\n");
        Path extraCreated = extraDir.resolve("nested/new.txt");

        snapshots.bind("run_extra", workspace, List.of(extraDir));
        snapshots.beforeWrite(primaryShared);
        Files.writeString(primaryShared, "primary-after\n");
        snapshots.afterWrite(primaryShared);

        snapshots.beforeWrite(extraShared);
        Files.writeString(extraShared, "extra-after\n");
        snapshots.afterWrite(extraShared);

        Files.createDirectories(extraCreated.getParent());
        snapshots.beforeWrite(extraCreated);
        Files.writeString(extraCreated, "brand-new\n");
        snapshots.afterWrite(extraCreated);

        snapshots.finish();
        snapshots.clear();

        RunSnapshotService.SnapshotMeta meta = snapshots.meta("run_extra");
        assertNotNull(meta);
        assertEquals(3, meta.files().size(), "主工作区与 extraRoots 改动都必须纳入快照元数据");
        ChangeService.RunChangeReport diff = snapshots.changes("run_extra");
        assertNotNull(diff);
        assertEquals(3, diff.files().size(), "extraRoots 改动必须进入本轮差异报告");
        assertTrue(diff.files().stream().anyMatch(f -> f.diff().contains("+extra-after")));

        // 通过 historyChanges + undo 路径验证回退与撤销回退
        List<HistoryFileChange> changes = snapshots.historyChanges(List.of("run_extra"));
        assertEquals(3, changes.size());
        String undoToken = snapshots.saveUndoPoint("ses_extra", changes);
        assertNotNull(undoToken);

        RunSnapshotService.RollbackReport rollback = snapshots.rollback("run_extra");
        assertTrue(rollback.failed().isEmpty(), rollback.failed().toString());
        assertTrue(rollback.conflicts().isEmpty(), rollback.conflicts().toString());
        assertEquals("primary-before\n", Files.readString(primaryShared), "主目录与 extraRoots 同名文件备份不能互串");
        assertEquals("extra-before\n", Files.readString(extraShared));
        assertFalse(Files.exists(extraCreated));

        List<HistoryFileChange> undo = snapshots.undoHistoryChanges("ses_extra", undoToken, false);
        assertEquals(3, undo.size());
        for (HistoryFileChange change : undo) {
            RunSnapshotService.writeContent(change.target(), change.after());
        }
        assertEquals("primary-after\n", Files.readString(primaryShared));
        assertEquals("extra-after\n", Files.readString(extraShared));
        assertEquals("brand-new\n", Files.readString(extraCreated));
    }

    @Test
    void concurrentToolWriteAndAsyncCommandFinishDoNotCorruptSnapshotContext() throws Exception {
        snapshots.bind("run_concurrent", workspace);
        int pairs = 20;
        for (int i = 0; i < pairs; i++) {
            Files.writeString(workspace.resolve("tool_" + i + ".txt"), "v0");
            Files.writeString(workspace.resolve("cmd_" + i + ".txt"), "c0");
        }
        CommandChangeTracker.Handle handle = snapshots.begin(workspace);
        for (int i = 0; i < pairs; i++) {
            Files.writeString(workspace.resolve("cmd_" + i + ".txt"), "c1");
        }
        CompletableFuture<CommandChangeTracker.Result> bg =
            CompletableFuture.supplyAsync(() -> snapshots.finish(handle));
        for (int i = 0; i < pairs; i++) {
            Path f = workspace.resolve("tool_" + i + ".txt");
            snapshots.beforeWrite(f);
            Files.writeString(f, "v1");
            snapshots.afterWrite(f);
        }
        CommandChangeTracker.Result cmdResult = bg.join();
        assertTrue(cmdResult.complete(), cmdResult.warning());
        snapshots.finish();
        snapshots.clear();

        RunSnapshotService.SnapshotMeta meta = snapshots.meta("run_concurrent");
        assertNotNull(meta);
        assertTrue(meta.completed());
        assertEquals(pairs * 2, meta.files().size());
        RunSnapshotService.RollbackReport rollback = snapshots.rollback("run_concurrent");
        assertTrue(rollback.failed().isEmpty(), rollback.failed().toString());
        assertTrue(rollback.conflicts().isEmpty(), rollback.conflicts().toString());
        assertEquals("v0", Files.readString(workspace.resolve("tool_0.txt")));
        assertEquals("c0", Files.readString(workspace.resolve("cmd_0.txt")));
    }

    @Test
    void readOnlyRunReusesBaselineTreeOnFinish() throws Exception {
        Files.writeString(workspace.resolve("existing.txt"), "unchanged");
        snapshots.bind("run_readonly", workspace);
        snapshots.finish();
        snapshots.clear();

        RunSnapshotService.SnapshotMeta meta = snapshots.meta("run_readonly");
        assertNotNull(meta);
        assertTrue(meta.completed());
        assertNotNull(meta.beforeTree());
        assertEquals(meta.beforeTree(), meta.afterTree(), "无写入也无命令追踪的只读运行应直接复用基线树");
    }

    @Test
    void deleteRunsSkipsActiveContextsAndFinishPrunesOnlyStaleCommandBaselines() throws Exception {
        Path fileA = Files.writeString(workspace.resolve("a.txt"), "before-a");
        snapshots.bind("run_a", workspace);
        snapshots.beforeWrite(fileA);
        Files.writeString(fileA, "after-a");
        snapshots.finish();
        snapshots.clear();

        snapshots.bind("run_b_active", workspace);
        Path commandsDir = storage.resolve("run_b_active/commands");
        Path fresh = Files.createDirectories(commandsDir.resolve("command_fresh"));
        Files.writeString(fresh.resolve("baseline.json"), "{}");
        Path stale = Files.createDirectories(commandsDir.resolve("command_stale"));
        Path staleBaseline = Files.writeString(stale.resolve("baseline.json"), "{}");
        Files.setLastModifiedTime(staleBaseline, FileTime.from(Instant.now().minusSeconds(25L * 3600L)));
        Path orphaned = Files.createDirectories(commandsDir.resolve("command_orphan"));
        Files.writeString(orphaned.resolve("scratch.txt"), "x");

        assertEquals(1, snapshots.deleteRuns(List.of("run_a", "run_b_active")), "deleteRuns 只应删除已结束运行");
        assertFalse(Files.exists(storage.resolve("run_a")));
        assertTrue(Files.exists(storage.resolve("run_b_active")), "活跃运行快照不能被 deleteRuns 误删");

        snapshots.finish();
        assertTrue(Files.isDirectory(fresh), "24 小时内的命令基线应在 finish 时保留供后续认领");
        assertFalse(Files.exists(stale), "超过 24 小时的孤立命令基线应被清理");
        assertFalse(Files.exists(orphaned), "无 baseline.json 的命令目录应立即清理");
        snapshots.clear();

        snapshots.bind("run_c_clear", workspace);
        snapshots.beforeWrite(Files.writeString(workspace.resolve("c.txt"), "before-c"));
        assertEquals(0, snapshots.deleteRuns(List.of("run_c_clear")), "未 clear 的活跃运行不得被 deleteRuns 删除");
        snapshots.clear();
        assertEquals(1, snapshots.deleteRuns(List.of("run_c_clear")), "clear() 移除活跃登记后应允许删除该运行快照");
        assertFalse(Files.exists(storage.resolve("run_c_clear")));
    }

    @Test
    void shadowCommandFinishDegradesGracefullyViaGitStatusAndFailsCleanlyWhenFallbackUnavailable() throws Exception {
        git(workspace, "init");
        git(workspace, "config", "user.email", "test@example.com");
        git(workspace, "config", "user.name", "Test");
        Path existing = Files.writeString(workspace.resolve("app.txt"), "v1\n");
        Path dirtyBefore = Files.writeString(workspace.resolve("pre-dirty.txt"), "committed\n");
        Path toDelete = Files.writeString(workspace.resolve("remove-me.txt"), "gone\n");
        git(workspace, "add", ".");
        git(workspace, "commit", "-m", "init");
        // 命令开始前已有的未提交脏改不应被误归因到本次命令
        Files.writeString(dirtyBefore, "dirty-before-command\n");

        // 1. Git 仓库下两次 captureTree 均失败且无新变更：通过 git status 降级返回可信 complete=true
        snapshots.withShadowFallbackOverrides(ws -> Optional.empty(), null);
        snapshots.bind("run_shadow_fallback_clean", workspace);
        CommandChangeTracker.Handle cleanHandle = snapshots.begin(workspace);
        CommandChangeTracker.Result cleanResult = snapshots.finish(cleanHandle);
        snapshots.finish();
        snapshots.clear();
        assertTrue(cleanResult.complete(), cleanResult.warning());
        assertEquals(List.of(), cleanResult.changedPaths());
        assertTrue(cleanResult.warning().contains("git status"), cleanResult.warning());

        // 2. Git 仓库下两次 captureTree 均失败且存在真实修改/新建/删除：准确核对变更并保留可回滚快照
        snapshots.bind("run_shadow_fallback_dirty", workspace);
        CommandChangeTracker.Handle dirtyHandle = snapshots.begin(workspace);
        Files.writeString(existing, "v2\n");
        Path created = Files.writeString(workspace.resolve("created.txt"), "new-file\n");
        Files.delete(toDelete);
        CommandChangeTracker.Result dirtyResult = snapshots.finish(dirtyHandle);
        snapshots.finish();
        snapshots.clear();
        assertTrue(dirtyResult.complete(), dirtyResult.warning());
        assertEquals(List.of("app.txt", "created.txt", "remove-me.txt"), dirtyResult.changedPaths());
        RunSnapshotService.RollbackReport rollback = snapshots.rollback("run_shadow_fallback_dirty");
        assertTrue(rollback.failed().isEmpty() && rollback.conflicts().isEmpty());
        assertEquals("v1\n", Files.readString(existing));
        assertEquals("gone\n", Files.readString(toDelete));
        assertFalse(Files.exists(created));
        assertEquals("dirty-before-command\n", Files.readString(dirtyBefore));

        // 3. 当 git status 降级也失败时才返回 complete=false 与明确失败原因
        snapshots.withShadowFallbackOverrides(ws -> Optional.empty(), ws -> Optional.empty());
        snapshots.bind("run_shadow_fallback_fail", workspace);
        CommandChangeTracker.Handle failedHandle = snapshots.begin(workspace);
        CommandChangeTracker.Result failedResult = snapshots.finish(failedHandle);
        snapshots.finish();
        snapshots.clear();
        assertFalse(failedResult.complete());
        assertTrue(failedResult.warning().contains("降级核对失败"), failedResult.warning());
    }

    @Test
    void shadowCommandFinishDegradesViaLightweightScanInNonGitWorkspace(@TempDir Path nonGitWorkspace)
        throws Exception {
        Path file = Files.writeString(nonGitWorkspace.resolve("note.txt"), "before\n");
        snapshots.withShadowFallbackOverrides(ws -> Optional.empty(), null);
        snapshots.bind("run_shadow_non_git", nonGitWorkspace);
        CommandChangeTracker.Handle handle = snapshots.begin(nonGitWorkspace);
        Files.writeString(file, "after\n");
        CommandChangeTracker.Result result = snapshots.finish(handle);
        snapshots.finish();
        snapshots.clear();

        assertTrue(result.complete(), result.warning());
        assertEquals(List.of("note.txt"), result.changedPaths());
        assertTrue(result.warning().contains("轻量文件变更核对"), result.warning());
    }

    @Test
    void recoversInterruptedRunViaShadowGitAndRestoresFilesWithoutLoopback() throws Exception {
        Path tracked = Files.writeString(workspace.resolve("app.txt"), "v1\n");
        RunSnapshotService live = new RunSnapshotService(JsonMapper.builder().build(), storage);
        live.bind("run_crash_direct", workspace);
        live.beforeWrite(tracked);
        Files.writeString(tracked, "v2-crashed\n");
        Path created = Files.writeString(workspace.resolve("generated.txt"), "cmd-output\n");
        live.clear();

        RunSnapshotService restarted = new RunSnapshotService(JsonMapper.builder().build(), storage);
        assertFalse(restarted.preview(List.of("run_crash_direct")).ready());
        assertEquals(1, restarted.recoverAllInterruptedRuns(List.of("run_crash_direct")));

        RunSnapshotService.SnapshotMeta meta = restarted.meta("run_crash_direct");
        assertNotNull(meta);
        assertTrue(meta.completed() && meta.recovered());

        RunSnapshotService.RestorePreview preview = restarted.preview(List.of("run_crash_direct"));
        assertTrue(preview.ready());
        assertEquals(List.of("app.txt", "generated.txt"), preview.files());
        assertTrue(preview.diffs().stream().anyMatch(d -> d.path().equals("app.txt") && d.diff().contains("+v1")));

        RunSnapshotService.RollbackReport rollback = restarted.rollback("run_crash_direct");
        assertTrue(rollback.failed().isEmpty() && rollback.conflicts().isEmpty());
        assertEquals("v1\n", Files.readString(tracked));
        assertFalse(Files.exists(created));
    }

    @Test
    void greenCheckpointCapturesAndRestoresBothShadowTreeAndDirectoryFallback() throws Exception {
        Path file = Files.writeString(workspace.resolve("state.txt"), "green-v1\n");

        // 1. 默认 Shadow Git 树检查点
        snapshots.bind("run_green_tree", workspace);
        Optional<String> treeHandle = snapshots.captureCheckpoint(workspace);
        assertTrue(treeHandle.isPresent() && treeHandle.get().startsWith("tree:"));
        Files.writeString(file, "broken-v2\n");
        Path extra = Files.writeString(workspace.resolve("temp.txt"), "remove-me\n");
        assertTrue(snapshots.restoreCheckpoint(workspace, treeHandle.get()));
        assertEquals("green-v1\n", Files.readString(file));
        assertFalse(Files.exists(extra));
        snapshots.finish();
        snapshots.clear();

        // 2. 无 Shadow Git 时的目录副本降级检查点（验证 CommandBaseline/CommandFile JSON 序列化与等值比较）
        Path dirStorage = storage.resolve("dir-fallback");
        RunSnapshotService noShadow = new RunSnapshotService(JsonMapper.builder().build(), dirStorage, null);
        noShadow.bind("run_green_dir", workspace);
        Optional<String> dirHandle = noShadow.captureCheckpoint(workspace);
        assertTrue(dirHandle.isPresent() && dirHandle.get().startsWith("dir:"));
        Files.writeString(file, "broken-dir-v3\n");
        Path added = Files.writeString(workspace.resolve("dir-extra.txt"), "delete-me\n");
        assertTrue(noShadow.restoreCheckpoint(workspace, dirHandle.get()));
        assertEquals("green-v1\n", Files.readString(file));
        assertFalse(Files.exists(added));
        noShadow.finish();
        noShadow.clear();
    }

    @Test
    void quotaPurgeReclaimsOldestAndPreservesNewestAndProtectedRuns() throws Exception {
        Path file = Files.writeString(workspace.resolve("big.txt"), "x".repeat(4096));
        change("run_old", file, "a".repeat(4096));
        Files.setLastModifiedTime(storage.resolve("run_old"), FileTime.from(Instant.EPOCH.plusSeconds(10)));
        change("run_protected", file, "b".repeat(4096));
        Files.setLastModifiedTime(storage.resolve("run_protected"), FileTime.from(Instant.EPOCH.plusSeconds(20)));
        change("run_newest", file, "c".repeat(4096));

        RunSnapshotService.SnapshotUsage before = snapshots.snapshotUsage();
        assertTrue(before.runCount() >= 3 && before.bytes() > 0L);

        RunSnapshotService.QuotaPurgeResult result = snapshots.purgeToMaxBytes(1L, Set.of("run_protected"));
        assertEquals(1, result.removedRuns());
        assertTrue(result.reclaimedBytes() > 0L);
        assertFalse(Files.exists(storage.resolve("run_old")));
        assertTrue(Files.exists(storage.resolve("run_protected")));
        assertTrue(Files.exists(storage.resolve("run_newest")));
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
    }

    private void change(String runId, Path file, String content) throws IOException {
        snapshots.bind(runId, workspace);
        snapshots.beforeWrite(file);
        Files.writeString(file, content);
        snapshots.finish();
        snapshots.clear();
    }

}
