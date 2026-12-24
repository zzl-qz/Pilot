package com.pilot.server.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Checks;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import lombok.Getter;

/**
 * SQLite 版对话记忆仓储：每条消息存为一行并按 seq 排序，
 * 落盘时在事务内比对公共前缀，正常步进仅追加尾部，压缩或改写时精准替换分叉点之后的后缀
 */
public class JdbcConversationRepository implements ConversationRepository {

    private static final TypeReference<List<ToolCall>> TOOL_CALLS = new TypeReference<>() {};
    private static final TypeReference<List<Attachment>> ATTACHMENTS = new TypeReference<>() {};
    private static final TypeReference<List<Integer>> IMAGE_POSITIONS = new TypeReference<>() {};

    private final SqliteStore store; // SQLite 持久化底层
    private final ObjectMapper mapper; // 工具调用与附件 JSON 编解码器

    public JdbcConversationRepository(SqliteStore store, ObjectMapper mapper) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    @Override
    public List<Message> load(String sessionId) {
        return store.query(
            "SELECT role, content, tool_calls, tool_call_id, attachments, image_positions, reasoning_content FROM conversation_messages "
                + "WHERE session_id = ? ORDER BY seq",
            statement -> statement.setString(1, sessionId),
            rows -> new Message(rows.getString(1), rows.getString(2), readList(rows.getString(3), TOOL_CALLS),
                rows.getString(4), readList(rows.getString(5), ATTACHMENTS),
                readList(rows.getString(6), IMAGE_POSITIONS), rows.getString(7)),
            "读取对话记忆失败: " + sessionId);
    }

    @Override
    public void save(String sessionId, List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            delete(sessionId);
            return;
        }

        // 先在事务外序列化新消息清单，缩短数据库写锁持有时间
        String now = SqliteStore.canonicalInstant(Instant.now());
        List<SerializedRow> incoming = serializeRows(messages);

        store.inTransaction(connection -> {
            PrefixMatch match = matchExistingPrefix(connection, sessionId, incoming);
            // 内容与库中完全一致时跳过全部写入
            if (match.getCommonPrefix() == match.getExistingCount() && match.getCommonPrefix() == incoming.size()) {
                return;
            }
            // 仅删除分叉点之后的旧行，保留未变化的前缀行
            deleteSuffix(connection, sessionId, match.getExistingCount(), match.getCommonPrefix());
            // 批量追加新增或改写后的尾部消息
            appendTail(connection, sessionId, incoming, match.getCommonPrefix(), now);
        }, "保存对话记忆失败: " + sessionId);
    }

    private PrefixMatch matchExistingPrefix(Connection connection, String sessionId,
        List<SerializedRow> incoming) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT seq, role, content, tool_calls, tool_call_id, attachments, image_positions, reasoning_content "
                + "FROM conversation_messages WHERE session_id = ? ORDER BY seq")) {
            query.setString(1, sessionId);
            try (ResultSet rows = query.executeQuery()) {
                return countPrefixMatch(rows, incoming);
            }
        }
    }

    private static PrefixMatch countPrefixMatch(ResultSet rows, List<SerializedRow> incoming) throws SQLException {
        int existingCount = 0;
        int commonPrefix = 0;
        boolean prefixBroken = false;
        while (rows.next()) {
            int index = existingCount++;
            if (!prefixBroken && index < incoming.size() && incoming.get(index).matches(rows)) {
                commonPrefix = index + 1;
            } else {
                prefixBroken = true;
            }
        }
        return new PrefixMatch(existingCount, commonPrefix);
    }

    private void deleteSuffix(Connection connection, String sessionId, int existingCount, int commonPrefix)
        throws SQLException {
        if (commonPrefix >= existingCount) return;
        if (commonPrefix == 0) {
            store.exec(connection, "DELETE FROM conversation_messages WHERE session_id = ?",
                statement -> statement.setString(1, sessionId));
            return;
        }
        store.exec(connection, "DELETE FROM conversation_messages WHERE session_id = ? AND seq > ?", statement -> {
            statement.setString(1, sessionId);
            statement.setInt(2, commonPrefix);
        });
    }

    private void appendTail(Connection connection, String sessionId, List<SerializedRow> incoming,
        int commonPrefix, String now) throws SQLException {
        if (commonPrefix >= incoming.size()) return;
        List<SqliteStore.Binder> tail = new ArrayList<>(incoming.size() - commonPrefix);
        for (int i = commonPrefix; i < incoming.size(); i++) {
            SerializedRow row = incoming.get(i);
            tail.add(statement -> {
                statement.setString(1, sessionId);
                statement.setInt(2, row.getSeq());
                statement.setString(3, row.getRole());
                statement.setString(4, row.getContent());
                statement.setString(5, row.getToolCalls());
                statement.setString(6, row.getToolCallId());
                statement.setString(7, row.getAttachments());
                statement.setString(8, row.getImagePositions());
                statement.setString(9, row.getReasoning());
                statement.setString(10, now);
            });
        }
        store.batch(connection, "INSERT INTO conversation_messages "
            + "(session_id, seq, role, content, tool_calls, tool_call_id, attachments, image_positions, reasoning_content, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", tail);
    }

    @Override
    public void delete(String sessionId) {
        store.update("DELETE FROM conversation_messages WHERE session_id = ?",
            statement -> statement.setString(1, sessionId), "删除对话记忆失败: " + sessionId);
    }

    private List<SerializedRow> serializeRows(List<Message> messages) {
        List<SerializedRow> rows = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            String toolCalls = message.toolCalls().isEmpty() ? null : mapper.writeValueAsString(message.toolCalls());
            String attachments =
                message.attachments().isEmpty() ? null : mapper.writeValueAsString(message.attachments());
            String imagePositions =
                message.imagePositions().isEmpty() ? null : mapper.writeValueAsString(message.imagePositions());
            String reasoning = message.reasoningContent().isBlank() ? null : message.reasoningContent();
            rows.add(new SerializedRow(i + 1, message.role(), message.content(), toolCalls, message.toolCallId(),
                attachments, imagePositions, reasoning));
        }
        return rows;
    }

    private <T> List<T> readList(String json, TypeReference<List<T>> type) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return mapper.readValue(json, type);
    }

    @Getter
    private static class PrefixMatch {

        private final int existingCount; // 库中已有消息条数
        private final int commonPrefix; // 公共未变前缀条数

        private PrefixMatch(int existingCount, int commonPrefix) {
            this.existingCount = existingCount;
            this.commonPrefix = commonPrefix;
        }
    }

    @Getter
    private static class SerializedRow {

        private final int seq; // 消息顺序号（从 1 开始）
        private final String role; // 角色名（user / assistant / tool）
        private final String content; // 消息正文
        private final String toolCalls; // 序列化后的工具调用列表
        private final String toolCallId; // 关联工具调用 ID
        private final String attachments; // 序列化后的附件列表
        private final String imagePositions; // 序列化后的图片占位索引列表
        private final String reasoning; // 推理过程文本

        SerializedRow(int seq, String role, String content, String toolCalls, String toolCallId, String attachments,
            String imagePositions, String reasoning) {
            this.seq = seq;
            this.role = role;
            this.content = content;
            this.toolCalls = toolCalls;
            this.toolCallId = toolCallId;
            this.attachments = attachments;
            this.imagePositions = imagePositions;
            this.reasoning = reasoning;
        }

        boolean matches(ResultSet rows) throws SQLException {
            return rows.getInt(1) == seq && Objects.equals(rows.getString(2), role)
                && Objects.equals(rows.getString(3), content) && Objects.equals(rows.getString(4), toolCalls)
                && Objects.equals(rows.getString(5), toolCallId) && Objects.equals(rows.getString(6), attachments)
                && Objects.equals(rows.getString(7), imagePositions) && Objects.equals(rows.getString(8), reasoning);
        }
    }
}
