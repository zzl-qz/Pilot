package com.pilot.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.plan.PlanItem;

import tools.jackson.databind.json.JsonMapper;

class JdbcConversationRepositoryTest {
    @TempDir
    Path tempDir;

    private Path database;
    private JdbcConversationRepository conversations;
    private JdbcPlanRepository plans;

    @BeforeEach
    void setUp() {
        database = tempDir.resolve("pilot.db");
        SqliteStore store = new SqliteStore(database);
        JsonMapper mapper = JsonMapper.builder().build();
        conversations = new JdbcConversationRepository(store, mapper);
        plans = new JdbcPlanRepository(store);
    }

    @Test
    void persistsConversationAcrossReopen() throws Exception {
        Path image = tempDir.resolve("attachments").resolve("shot.png").toAbsolutePath();
        Files.createDirectories(image.getParent());
        Files.write(image, new byte[] {1, 2, 3});
        List<
            Message> messages =
                List.of(Message.user("把 P0-1 实现掉", List.of(new Attachment("shot.png", "image/png", image.toString()))),
                    Message.assistant("先读代码",
                        List.of(new ToolCall("c1", "read_file", Map.of("path", "AgentLoop.java"))), "先检查持久化与恢复路径。"),
                    Message.tool("c1", "class AgentLoop { ... }"));

        conversations.save("ses_1", messages);

        // 重新打开同一个库，验证真的落盘
        JdbcConversationRepository reopened =
            new JdbcConversationRepository(new SqliteStore(database), JsonMapper.builder().build());
        List<Message> loaded = reopened.load("ses_1");

        assertEquals(3, loaded.size());
        assertEquals("user", loaded.get(0).role());
        assertEquals("把 P0-1 实现掉", loaded.get(0).content());
        assertEquals(List.of(new Attachment("shot.png", "image/png", image.toString())), loaded.get(0).attachments());
        assertTrue(Files.isRegularFile(Path.of(loaded.get(0).attachments().getFirst().path())),
            "附件引用应继续指向 AttachmentService 的稳定落盘文件");
        assertTrue(loaded.get(1).hasToolCalls());
        assertEquals("先检查持久化与恢复路径。", loaded.get(1).reasoningContent());
        assertEquals("read_file", loaded.get(1).toolCalls().get(0).name());
        assertEquals("AgentLoop.java", loaded.get(1).toolCalls().get(0).args().get("path"));
        assertEquals("c1", loaded.get(2).toolCallId());
    }

    @Test
    void readsLegacyRowsWithoutAttachments() throws Exception {
        try (var connection = new SqliteStore(database).open(); var statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO conversation_messages "
                + "(session_id, seq, role, content, tool_calls, tool_call_id, created_at) VALUES "
                + "('legacy', 1, 'user', '旧消息', NULL, NULL, '2026-01-01T00:00:00Z')");
        }

        List<Message> loaded = conversations.load("legacy");

        assertEquals(1, loaded.size());
        assertTrue(loaded.getFirst().attachments().isEmpty());
        assertEquals("", loaded.getFirst().reasoningContent());
    }

    @Test
    void migratesLegacyConversationSchemaForReasoningContent() throws Exception {
        Path legacyDatabase = tempDir.resolve("legacy.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + legacyDatabase);
            var statement = connection.createStatement()) {
            statement
                .executeUpdate("CREATE TABLE conversation_messages (session_id TEXT NOT NULL, seq INTEGER NOT NULL, "
                    + "role TEXT NOT NULL, content TEXT NOT NULL, tool_calls TEXT, tool_call_id TEXT, created_at TEXT NOT NULL, "
                    + "PRIMARY KEY (session_id, seq))");
            statement.executeUpdate("INSERT INTO conversation_messages VALUES "
                + "('legacy', 1, 'assistant', '旧答复', NULL, NULL, '2026-01-01T00:00:00Z')");
        }

        var migrated = new JdbcConversationRepository(new SqliteStore(legacyDatabase), JsonMapper.builder().build());
        assertEquals("", migrated.load("legacy").getFirst().reasoningContent());
        migrated.save("legacy", List.of(Message.assistant("答复", List.of(), "reasoning")));
        assertEquals("reasoning", migrated.load("legacy").getFirst().reasoningContent());
    }

    @Test
    void replacesPreviousConversationOnSave() {
        conversations.save("ses_1", List.of(Message.user("第一轮"), Message.assistant("好的", List.of())));
        conversations.save("ses_1", List.of(Message.user("压缩后的摘要")));

        assertEquals(1, conversations.load("ses_1").size());
        assertEquals("压缩后的摘要", conversations.load("ses_1").get(0).content());
    }

    @Test
    void incrementalSaveAppendsTailWithoutRewritingUnchangedPrefixAndHandlesCompaction() throws Exception {
        Message m1 = Message.user("第一步");
        Message m2 = Message.assistant("执行中", List.of(new ToolCall("c1", "read_file", Map.of("path", "A.java"))));
        Message m3 = Message.tool("c1", "class A {}");

        conversations.save("ses_inc", List.of(m1, m2));
        List<String> firstStamps = readCreatedAt("ses_inc");
        assertEquals(2, firstStamps.size());

        Thread.sleep(15);
        // 正常步进追加 m3：前缀 1..2 不应被删除重写，仅追加第 3 行
        conversations.save("ses_inc", List.of(m1, m2, m3));
        List<String> afterAppend = readCreatedAt("ses_inc");
        assertEquals(3, afterAppend.size());
        assertEquals(firstStamps.get(0), afterAppend.get(0), "未变化的前缀行 1 不应被重写");
        assertEquals(firstStamps.get(1), afterAppend.get(1), "未变化的前缀行 2 不应被重写");

        Thread.sleep(15);
        // 内容完全相同再次保存：零写入
        conversations.save("ses_inc", List.of(m1, m2, m3));
        assertEquals(afterAppend, readCreatedAt("ses_inc"));

        Thread.sleep(15);
        // 压缩/改写第 2 条起的内容：保留第 1 条，删除旧后缀并写入新行
        Message compacted = Message.assistant("压缩摘要", List.of());
        conversations.save("ses_inc", List.of(m1, compacted));
        List<String> afterCompact = readCreatedAt("ses_inc");
        assertEquals(2, afterCompact.size());
        assertEquals(firstStamps.get(0), afterCompact.get(0), "分叉点之前的行应保持原样");
        assertEquals(List.of(m1, compacted), conversations.load("ses_inc"));
    }

    private List<String> readCreatedAt(String sessionId) {
        return new SqliteStore(database).query(
            "SELECT created_at FROM conversation_messages WHERE session_id = ? ORDER BY seq",
            stmt -> stmt.setString(1, sessionId), rows -> rows.getString(1), "read created_at");
    }

    @Test
    void storesPlanAsWholeList() {
        plans.save("ses_1",
            List.of(new PlanItem("读代码", PlanItem.COMPLETED), new PlanItem("写实现", PlanItem.IN_PROGRESS)));

        JdbcPlanRepository reopened = new JdbcPlanRepository(new SqliteStore(database));
        List<PlanItem> loaded = reopened.load("ses_1");
        assertEquals(2, loaded.size());
        assertEquals(PlanItem.IN_PROGRESS, loaded.get(1).status());

        // update_plan 是整体替换语义
        reopened.save("ses_1", List.of(new PlanItem("新计划", PlanItem.PENDING)));
        assertEquals(1, reopened.load("ses_1").size());
    }
}
