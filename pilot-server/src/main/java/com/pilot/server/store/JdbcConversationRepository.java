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

    /** 按消息原来的次序读回对话，附件、图片位置和对应的工具调用一起还原。 */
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

    /** 对比新旧消息，从第一条不同的地方开始替换，前面的对话保持原样。 */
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

    /** 在写入所用的同一个事务里核对旧消息，防止比较完后历史又变了。 */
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

    /** 遇到第一条不同的消息就停止延长公共部分，后面即使偶然相同也得重写。 */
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

    /** 保留的条数正好等于最后一条要留下的序号，后面的旧记录才需要删。 */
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

    /** 只插入从分叉点开始的新消息，整批沿用同一个保存时间。 */
    private void appendTail(Connection connection, String sessionId, List<SerializedRow> incoming,
        int commonPrefix, String now) throws SQLException {
        if (commonPrefix >= incoming.size()) return;
        List<SqliteStore.Binder> tail = new ArrayList<>(incoming.size() - commonPrefix);
        // 公共部分按条数计算，正好是新列表里第一条要写入的下标。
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
        // 所有尾部消息都绑定好参数，再放在当前事务里一起写。
        store.batch(connection, "INSERT INTO conversation_messages "
            + "(session_id, seq, role, content, tool_calls, tool_call_id, attachments, image_positions, reasoning_content, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", tail);
    }

    @Override
    public void delete(String sessionId) {
        store.update("DELETE FROM conversation_messages WHERE session_id = ?",
            statement -> statement.setString(1, sessionId), "删除对话记忆失败: " + sessionId);
    }

    /** 写入前把每条消息整理成能直接和旧行比较的样子。 */
    private List<SerializedRow> serializeRows(List<Message> messages) {
        List<SerializedRow> rows = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            // 没有工具、附件或图片时用空值表示，避免空数组和空值被误判成内容变化。
            String toolCalls = message.toolCalls().isEmpty() ? null : mapper.writeValueAsString(message.toolCalls());
            String attachments =
                message.attachments().isEmpty() ? null : mapper.writeValueAsString(message.attachments());
            String imagePositions =
                message.imagePositions().isEmpty() ? null : mapper.writeValueAsString(message.imagePositions());
            String reasoning = message.reasoningContent().isBlank() ? null : message.reasoningContent();
            // 列表从零开始，库里的消息序号从一开始。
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

        /** 判断历史消息能否原样保留时还要对比附件、图片位置和推理内容，光看正文不够。 */
        boolean matches(ResultSet rows) throws SQLException {
            return rows.getInt(1) == seq && Objects.equals(rows.getString(2), role)
                && Objects.equals(rows.getString(3), content) && Objects.equals(rows.getString(4), toolCalls)
                && Objects.equals(rows.getString(5), toolCallId) && Objects.equals(rows.getString(6), attachments)
                && Objects.equals(rows.getString(7), imagePositions) && Objects.equals(rows.getString(8), reasoning);
        }
    }
}
