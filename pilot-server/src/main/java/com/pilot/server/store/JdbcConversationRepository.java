package com.pilot.server.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.session.repository.ConversationRepository;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

/**
 * SQLite 版对话记忆：一条消息一行，按 seq 排序读回。
 *
 * <p>在事务内按前缀比对增量落盘：正常步进只追加新增尾部消息（避免每步全删全插的 O(N^2) 写放大），
 * 上下文压缩、截断或改写时再精准删除分叉点之后的旧行并写入新后缀，兼顾确定性与吞吐。
 */
@RequiredArgsConstructor
public final class JdbcConversationRepository implements ConversationRepository {
    private static final TypeReference<List<ToolCall>> TOOL_CALLS = new TypeReference<>() {};
    private static final TypeReference<List<Attachment>> ATTACHMENTS = new TypeReference<>() {};
    private static final TypeReference<List<Integer>> IMAGE_POSITIONS = new TypeReference<>() {};

    private final SqliteStore store;
    private final ObjectMapper mapper;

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
        String now = SqliteStore.canonicalInstant(Instant.now());
        List<SerializedRow> incoming = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            String toolCalls = message.toolCalls().isEmpty() ? null : mapper.writeValueAsString(message.toolCalls());
            String attachments =
                message.attachments().isEmpty() ? null : mapper.writeValueAsString(message.attachments());
            String imagePositions =
                message.imagePositions().isEmpty() ? null : mapper.writeValueAsString(message.imagePositions());
            String reasoning = message.reasoningContent().isBlank() ? null : message.reasoningContent();
            incoming.add(new SerializedRow(i + 1, message.role(), message.content(), toolCalls, message.toolCallId(),
                attachments, imagePositions, reasoning));
        }
        store.inTransaction(connection -> {
            int existingCount = 0;
            int commonPrefix = 0;
            boolean prefixBroken = false;
            try (PreparedStatement query = connection.prepareStatement(
                "SELECT seq, role, content, tool_calls, tool_call_id, attachments, image_positions, reasoning_content "
                    + "FROM conversation_messages WHERE session_id = ? ORDER BY seq")) {
                query.setString(1, sessionId);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        int index = existingCount++;
                        if (!prefixBroken && index < incoming.size() && incoming.get(index).matches(rows)) {
                            commonPrefix = index + 1;
                        } else {
                            prefixBroken = true;
                        }
                    }
                }
            }
            if (commonPrefix == existingCount && commonPrefix == incoming.size()) {
                return;
            }
            if (commonPrefix < existingCount) {
                if (commonPrefix == 0) {
                    store.exec(connection, "DELETE FROM conversation_messages WHERE session_id = ?",
                        statement -> statement.setString(1, sessionId));
                } else {
                    int keepThrough = commonPrefix;
                    store.exec(connection, "DELETE FROM conversation_messages WHERE session_id = ? AND seq > ?",
                        statement -> {
                            statement.setString(1, sessionId);
                            statement.setInt(2, keepThrough);
                        });
                }
            }
            if (commonPrefix < incoming.size()) {
                List<SqliteStore.Binder> tail = new ArrayList<>(incoming.size() - commonPrefix);
                for (int i = commonPrefix; i < incoming.size(); i++) {
                    SerializedRow row = incoming.get(i);
                    tail.add(statement -> {
                        statement.setString(1, sessionId);
                        statement.setInt(2, row.seq);
                        statement.setString(3, row.role);
                        statement.setString(4, row.content);
                        statement.setString(5, row.toolCalls);
                        statement.setString(6, row.toolCallId);
                        statement.setString(7, row.attachments);
                        statement.setString(8, row.imagePositions);
                        statement.setString(9, row.reasoning);
                        statement.setString(10, now);
                    });
                }
                store.batch(connection, "INSERT INTO conversation_messages "
                    + "(session_id, seq, role, content, tool_calls, tool_call_id, attachments, image_positions, reasoning_content, created_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", tail);
            }
        }, "保存对话记忆失败: " + sessionId);
    }

    @Override
    public void delete(String sessionId) {
        store.update("DELETE FROM conversation_messages WHERE session_id = ?",
            statement -> statement.setString(1, sessionId), "删除对话记忆失败: " + sessionId);
    }

    private <T> List<T> readList(String json, TypeReference<List<T>> type) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return mapper.readValue(json, type);
    }

    private record SerializedRow(int seq, String role, String content, String toolCalls, String toolCallId,
        String attachments, String imagePositions, String reasoning) {
        boolean matches(ResultSet rows) throws java.sql.SQLException {
            return rows.getInt(1) == seq && Objects.equals(rows.getString(2), role)
                && Objects.equals(rows.getString(3), content) && Objects.equals(rows.getString(4), toolCalls)
                && Objects.equals(rows.getString(5), toolCallId) && Objects.equals(rows.getString(6), attachments)
                && Objects.equals(rows.getString(7), imagePositions) && Objects.equals(rows.getString(8), reasoning);
        }
    }
}
