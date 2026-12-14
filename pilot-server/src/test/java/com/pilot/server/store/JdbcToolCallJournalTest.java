package com.pilot.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.agent.ReadToolOutputTool;
import com.pilot.core.tool.runtime.ToolCallJournal;

import tools.jackson.databind.json.JsonMapper;

/**
 * 幂等重放的安全性：只有文件现状仍与写入后一致时才复用结果。
 * 否则「幂等」会变成「覆盖用户后来的修改」。
 */
class JdbcToolCallJournalTest {

    @TempDir
    Path dir;
    private final StorageHealthService storageHealth = new StorageHealthService();

    private JdbcToolCallJournal journal(Path workspace) {
        return new JdbcToolCallJournal(new SqliteStore(dir.resolve("pilot.db")), JsonMapper.builder().build(), "ses_1",
            workspace, storageHealth);
    }

    private static ToolCall call(String content) {
        return new ToolCall("call_1", "write_file", Map.of("path", "a.txt", "content", content));
    }

    @Test
    void replaysWhenTheFileStillMatches() throws IOException {
        Path workspace = dir.resolve("work");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("a.txt"), "hello");
        JdbcToolCallJournal journal = journal(workspace);
        journal.record("run_1", call("hello"), "已写入 a.txt", List.of("a.txt"), List.of(), true);

        ToolCallJournal.Recorded recorded = journal.replay("run_1", call("hello")).orElseThrow();
        assertTrue(recorded.replayable());
        assertEquals("已写入 a.txt", recorded.result());
        assertEquals(List.of("a.txt"), recorded.changedPaths());
    }

    @Test
    void verifiesBinaryWritesAndReportsCorruptJournalMetadata() throws Exception {
        Path file = Files.write(dir.resolve("a.txt"), new byte[] {(byte)0xff, 0});
        JdbcToolCallJournal journal = journal(dir);
        ToolCall call = call("binary");
        journal.record("run_1", call, "已写入", List.of("a.txt"), List.of(), true);
        assertTrue(journal.replay("run_1", call).isPresent());
        Files.write(file, new byte[] {(byte)0xfe, 0});
        assertTrue(journal.replay("run_1", call).isEmpty());
        try (var connection = new SqliteStore(dir.resolve("pilot.db")).open(); var sql = connection.createStatement()) {
            sql.executeUpdate("UPDATE tool_call_journal SET changed_paths = 'invalid json'");
        }
        assertThrows(IllegalStateException.class, () -> journal.replay("run_1", call));
        assertTrue(storageHealth.snapshot().issues().stream().anyMatch(issue -> issue.area().equals("tool-journal")));
    }

    @Test
    void retrievesRawObservationWithoutReplayingTheTool() {
        JdbcToolCallJournal journal = journal(dir);
        ToolCall call = new ToolCall("call_observe", "read_file", Map.of("path", "large.txt"));
        String raw = "原始工具输出".repeat(100);

        journal.recordObservation("run_observe", call, raw);

        assertEquals(raw, journal.observation("run_observe", "call_observe").orElseThrow());
        assertTrue(journal.observation("other_run", "call_observe").isEmpty());
        var other = new JdbcToolCallJournal(new SqliteStore(dir.resolve("pilot.db")), JsonMapper.builder().build(),
            "ses_other", dir, storageHealth);
        assertTrue(other.observation("run_observe", "call_observe").isEmpty());
        other.recordObservation("run_observe", call, "other session cannot overwrite");
        journal.recordObservation("run_observe", call, "duplicate call cannot overwrite");
        assertEquals(raw, journal.observation("run_observe", "call_observe").orElseThrow());
        var reader = new ReadToolOutputTool(journal);
        String page =
            reader.execute(Map.of("run_id", "run_observe", "call_id", "call_observe", "offset", 3, "limit", 10));
        assertTrue(page.endsWith(raw.substring(3, 13)));
        assertTrue(page.contains("next_offset=13"));
        assertTrue(reader.execute(Map.of("run_id", "run_observe", "call_id", "call_observe", "offset", -1))
            .startsWith("ERROR:"));
    }

    @Test
    void archivesOversizedObservationsInChunksInsteadOfDroppingThem() {
        JdbcToolCallJournal journal = journal(dir);
        ToolCall call = new ToolCall("call_big", "read_file", Map.of("path", "huge.txt"));
        String raw = "x".repeat(250_000) + "TAIL";

        journal.recordObservation("run_big", call, raw);

        assertEquals(raw, journal.observation("run_big", "call_big").orElseThrow(),
            "超大输出必须仍能完整读回，不能静默丢弃");
        var reader = new ReadToolOutputTool(journal);
        String tail = reader.execute(
            Map.of("run_id", "run_big", "call_id", "call_big", "offset", raw.length() - 4, "limit", 4));
        assertTrue(tail.endsWith("TAIL"), tail);
        assertTrue(journal.deleteBySession("ses_1") >= 2, "删除会话要连带清掉观察行与分片");
        assertTrue(journal.observation("run_big", "call_big").isEmpty(), "删除会话时必须连带清掉分片");
    }

    @Test
    void resolvesExtraWorkspaceRootsWithoutLooseningTheTraversalBoundary() throws IOException {
        Path workspace = Files.createDirectories(dir.resolve("work"));
        Path extra = Files.createDirectories(dir.resolve("extra"));
        Path shared = Files.writeString(extra.resolve("shared.txt"), "v1");
        JdbcToolCallJournal journal = new JdbcToolCallJournal(new SqliteStore(dir.resolve("pilot.db")),
            JsonMapper.builder().build(), "ses_1", workspace, storageHealth, List.of(extra));
        ToolCall call = new ToolCall("call_extra", "edit_file", Map.of("path", "shared.txt"));

        journal.record("run_1", call, "已修改 shared.txt", List.of(shared.toString()), List.of(), true);
        assertTrue(journal.replay("run_1", call).isPresent(), "附加工作区根下的合法路径不能被判成越界降级");

        Files.writeString(shared, "v2");
        assertTrue(journal.replay("run_1", call).isEmpty(), "文件被改过仍然不能复用");

        ToolCall escape = new ToolCall("call_escape", "edit_file", Map.of("path", "../outside.txt"));
        Files.writeString(dir.resolve("outside.txt"), "outside");
        assertThrows(IllegalStateException.class,
            () -> journal.record("run_1", escape, "已修改", List.of("../outside.txt"), List.of(), true));
        assertTrue(storageHealth.snapshot().issues().stream().anyMatch(issue -> issue.area().equals("tool-journal")),
            "真正越界的路径必须保持拒绝并记录降级");
    }

    @Test
    void emptyObservationRoundTripsWithoutReportingMissingChunks() {
        JdbcToolCallJournal journal = journal(dir);
        ToolCall call = new ToolCall("call_empty", "run_command", Map.of("command", "true"));

        journal.recordObservation("run_empty", call, "");

        assertEquals("", journal.observation("run_empty", "call_empty").orElseThrow(),
            "合法空串观察不能当成「分片缺失」");
        assertTrue(storageHealth.snapshot().issues().isEmpty(),
            "空串观察不应触发存储降级：" + storageHealth.snapshot().issues());
    }

    @Test
    void deletingSessionWorksOnAFreshDatabaseWithoutChunkWrites() {
        JdbcToolCallJournal journal = journal(dir);

        assertEquals(0, journal.deleteBySession("ses_1"),
            "从未写过分片的库也必须能直接删除会话（建表由 schema 保证）");
        assertTrue(storageHealth.snapshot().issues().isEmpty(), storageHealth.snapshot().issues().toString());
    }

    @Test
    void rejectsSymlinkDirectoryEscapeEvenWhenTheTargetFileDoesNotExist() throws IOException {
        Path workspace = Files.createDirectories(dir.resolve("work"));
        Path outside = Files.createDirectories(dir.resolve("outside"));
        try {
            Files.createSymbolicLink(workspace.resolve("escape"), outside);
        } catch (UnsupportedOperationException | IOException unsupported) {
            Assumptions.abort("当前平台不支持创建符号链接：" + unsupported.getMessage());
        }
        JdbcToolCallJournal journal = journal(workspace);
        ToolCall call = new ToolCall("call_escape", "write_file", Map.of("path", "escape/missing.txt"));

        assertThrows(IllegalStateException.class,
            () -> journal.record("run_1", call, "已写入", List.of("escape/missing.txt"), List.of(), true),
            "软链目录指向根外时，目标文件不存在也必须判越界");
        assertTrue(storageHealth.snapshot().issues().stream().anyMatch(issue -> issue.area().equals("tool-journal")));
    }

    @Test
    void acceptsCanonicalAbsolutePathsWhenTheWorkspaceRootIsASymlink() throws IOException {
        Path real = Files.createDirectories(dir.resolve("real"));
        Path link = dir.resolve("link");
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException | IOException unsupported) {
            Assumptions.abort("当前平台不支持创建符号链接：" + unsupported.getMessage());
        }
        Path file = Files.writeString(real.resolve("a.txt"), "v1");
        JdbcToolCallJournal journal = new JdbcToolCallJournal(new SqliteStore(dir.resolve("pilot.db")),
            JsonMapper.builder().build(), "ses_1", link, storageHealth);

        journal.record("run_1", call("v1"), "已写入", List.of(file.toString()), List.of(), true);

        assertTrue(journal.replay("run_1", call("v1")).isPresent(),
            "符号链接根与规范路径指向同一文件时必须放行");
    }

    @Test
    void refusesToReplayAfterTheFileWasEdited() throws IOException {
        Path workspace = dir.resolve("work");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("a.txt"), "hello");
        JdbcToolCallJournal journal = journal(workspace);
        journal.record("run_1", call("hello"), "已写入 a.txt", List.of("a.txt"), List.of(), true);

        Files.writeString(workspace.resolve("a.txt"), "manual edit");

        assertTrue(journal.replay("run_1", call("hello")).isEmpty());
    }

    @Test
    void refusesToReplayAfterTheFileWasDeleted() throws IOException {
        Path workspace = dir.resolve("work");
        Files.createDirectories(workspace);
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "hello");
        JdbcToolCallJournal journal = journal(workspace);
        journal.record("run_1", call("hello"), "已写入 a.txt", List.of("a.txt"), List.of(), true);

        Files.delete(file);

        assertTrue(journal.replay("run_1", call("hello")).isEmpty());
    }

    @Test
    void scopesEntriesToTheRunAndTheExactArguments() throws IOException {
        Path workspace = dir.resolve("work");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("a.txt"), "hello");
        JdbcToolCallJournal journal = journal(workspace);
        journal.record("run_1", call("hello"), "已写入 a.txt", List.of("a.txt"), List.of(), true);

        assertTrue(journal.replay("run_2", call("hello")).isEmpty(), "换一次运行不应复用上一次的结果");
        assertTrue(journal.replay("run_1", call("other")).isEmpty(), "参数不同就是不同的调用");
    }

    @Test
    void neverReplaysWhenTheRecorderMarksItUnsafe() throws IOException {
        Path workspace = dir.resolve("work");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("a.txt"), "hello");
        JdbcToolCallJournal journal = journal(workspace);

        journal.record("run_1", call("hello"), "退出码: 0", List.of("a.txt"), List.of(), false);

        assertTrue(journal.replay("run_1", call("hello")).isEmpty());
    }
}
