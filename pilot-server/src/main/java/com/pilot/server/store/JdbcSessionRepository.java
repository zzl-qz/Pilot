package com.pilot.server.store;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.EventTooLargeException;
import com.pilot.core.session.NoSuchSessionException;
import com.pilot.core.session.Session;
import com.pilot.core.session.SessionRepository;
import com.pilot.core.session.SessionStatus;

import lombok.RequiredArgsConstructor;

/** SQLite 版会话存储：会话与事件两张表，事件序号在事务内自增。 */
@RequiredArgsConstructor
public final class JdbcSessionRepository implements SessionRepository {
    public static final long MAX_EVENT_PAYLOAD_BYTES = 8L * 1024 * 1024;
    private static final int WRITE_ATTEMPTS = 4;
    private static final String COLUMNS =
        "id, title, workspace, created_at, status, project_id, is_blank, archived, parent_session_id, updated_at, pinned, unread, title_manual, history_revision";
    private static final String UPDATED_AT = SqliteStore.normalizedInstantSql("updated_at");
    private static final String ACTIVITY_ORDER = " ORDER BY pinned DESC, " + UPDATED_AT + " DESC, id";

    private final SqliteStore store;
    private final EventCodec codec;

    @Override
    public <T> T transaction(String sessionId, Supplier<T> work) {
        return store.transaction(work);
    }

    @Override
    public long historyRevision(String sessionId) {
        return store
            .queryOne("SELECT history_revision FROM sessions WHERE id = ?",
                statement -> statement.setString(1, sessionId), rows -> rows.getLong(1), "读取历史版本失败")
            .orElseThrow(() -> new NoSuchSessionException(sessionId));
    }

    @Override
    public void advanceHistoryRevision(String sessionId) {
        store.update("UPDATE sessions SET history_revision = history_revision + 1 WHERE id = ?",
            statement -> statement.setString(1, sessionId), "更新历史版本失败");
    }

    @Override
    public Session create(String sessionId, String title, String workspace, Instant createdAt, String projectId,
        boolean isBlank, String parentSessionId) {
        store.update(
            "INSERT INTO sessions (id, title, workspace, created_at, status, sequence, project_id, "
                + "is_blank, archived, parent_session_id, updated_at) VALUES (?, ?, ?, ?, ?, 0, ?, ?, 0, ?, ?)",
            statement -> {
                statement.setString(1, sessionId);
                statement.setString(2, title);
                statement.setString(3, workspace);
                statement.setString(4, createdAt.toString());
                statement.setString(5, SessionStatus.CREATED.name());
                statement.setString(6, projectId);
                statement.setInt(7, isBlank ? 1 : 0);
                statement.setString(8, parentSessionId);
                statement.setString(9, createdAt.toString());
            }, "创建会话失败: " + sessionId);
        return new Session(sessionId, title, createdAt, SessionStatus.CREATED, workspace, projectId, isBlank, false,
            parentSessionId);
    }

    @Override
    public boolean markNotBlank(String sessionId) {
        return store.update("UPDATE sessions SET is_blank = 0 WHERE id = ? AND is_blank = 1",
            statement -> statement.setString(1, sessionId), "清除空白标记失败: " + sessionId) > 0;
    }

    @Override
    public boolean setArchived(String sessionId, boolean archived) {
        return store.update("UPDATE sessions SET archived = ? WHERE id = ?", statement -> {
            statement.setInt(1, archived ? 1 : 0);
            statement.setString(2, sessionId);
        }, "归档会话失败: " + sessionId) > 0;
    }

    @Override
    public Optional<Session> find(String sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        return store.queryOne("SELECT " + COLUMNS + " FROM sessions WHERE id = ?",
            statement -> statement.setString(1, sessionId), JdbcSessionRepository::map, "读取会话失败: " + sessionId);
    }

    @Override
    public List<Session> list() {
        return store.query("SELECT " + COLUMNS + " FROM sessions" + ACTIVITY_ORDER, JdbcSessionRepository::map,
            "读取会话列表失败");
    }

    @Override
    public List<Session> listByProject(String projectId) {
        if (projectId == null) {
            // 未分组的历史会话：project_id 为空
            return store.query("SELECT " + COLUMNS + " FROM sessions WHERE project_id IS NULL" + ACTIVITY_ORDER,
                JdbcSessionRepository::map, "读取未分组会话失败");
        }
        return store.query("SELECT " + COLUMNS + " FROM sessions WHERE project_id = ?" + ACTIVITY_ORDER,
            statement -> statement.setString(1, projectId), JdbcSessionRepository::map, "读取项目会话失败: " + projectId);
    }

    @Override
    public boolean updateWorkspace(String sessionId, String workspace) {
        return store.update("UPDATE sessions SET workspace = ? WHERE id = ?", statement -> {
            statement.setString(1, workspace);
            statement.setString(2, sessionId);
        }, "切换会话工作区失败: " + sessionId) > 0;
    }

    @Override
    public boolean updateStatus(String sessionId, SessionStatus status) {
        return store.update("UPDATE sessions SET status = ? WHERE id = ?", statement -> {
            statement.setString(1, status.name());
            statement.setString(2, sessionId);
        }, "回退会话状态失败: " + sessionId) > 0;
    }

    @Override
    public boolean rename(String sessionId, String title) {
        return store.update("UPDATE sessions SET title = ?, title_manual = 1 WHERE id = ?", statement -> {
            statement.setString(1, title);
            statement.setString(2, sessionId);
        }, "重命名会话失败: " + sessionId) > 0;
    }

    @Override
    public boolean autoRename(String sessionId, String title) {
        return store.update("UPDATE sessions SET title = ? WHERE id = ? AND title_manual = 0", statement -> {
            statement.setString(1, title);
            statement.setString(2, sessionId);
        }, "自动命名失败: " + sessionId) > 0;
    }

    @Override
    public boolean updatePreferences(String sessionId, Boolean pinned, Boolean unread) {
        return store.update(
            "UPDATE sessions SET pinned = COALESCE(?, pinned), unread = COALESCE(?, unread) WHERE id = ?",
            statement -> {
                statement.setObject(1, pinned == null ? null : pinned ? 1 : 0);
                statement.setObject(2, unread == null ? null : unread ? 1 : 0);
                statement.setString(3, sessionId);
            }, "更新会话标记失败: " + sessionId) > 0;
    }

    @Override
    public boolean touch(String sessionId, Instant timestamp) {
        return store.update("UPDATE sessions SET updated_at = ? WHERE id = ? AND " + UPDATED_AT + " <= ?",
            statement -> {
                statement.setString(1, timestamp.toString());
                statement.setString(2, sessionId);
                statement.setString(3, SqliteStore.canonicalInstant(timestamp));
            }, "更新会话活动时间失败: " + sessionId) > 0;
    }

    @Override
    public boolean delete(String sessionId) {
        return store.inTransaction(connection -> {
            store.exec(connection, "DELETE FROM assistant_blocks WHERE session_id = ?",
                statement -> statement.setString(1, sessionId));
            store.exec(connection, "DELETE FROM events WHERE session_id = ?",
                statement -> statement.setString(1, sessionId));
            return store.exec(connection, "DELETE FROM sessions WHERE id = ?",
                statement -> statement.setString(1, sessionId)) > 0;
        }, "删除会话失败: " + sessionId);
    }

    @Override
    public List<EventEnvelope> events(String sessionId) {
        return query(sessionId, 0L);
    }

    @Override
    public List<EventEnvelope> eventsAfter(String sessionId, long afterSequence) {
        return query(sessionId, afterSequence);
    }

    @Override
    public long eventCount(String sessionId) {
        return store
            .queryOne("SELECT COUNT(*) FROM events WHERE session_id = ?",
                statement -> statement.setString(1, sessionId), rows -> rows.getLong(1), "统计事件失败: " + sessionId)
            .orElse(0L);
    }

    /**
     * 倒序取一页再反转：SQLite 走 {@code (session_id, sequence)} 主键索引，
     * 只读需要的行，不必把整个会话的事件都读进内存再切片。
     */
    @Override
    public List<EventEnvelope> eventsPage(String sessionId, Long before, int limit) {
        String sql = "SELECT sequence, run_id, type, payload, created_at FROM events WHERE session_id = ?"
            + (before != null ? " AND sequence < ?" : "") + " ORDER BY sequence DESC LIMIT ?";
        return queryEvents(sql, statement -> {
            int index = 1;
            statement.setString(index++, sessionId);
            if (before != null) {
                statement.setLong(index++, before);
            }
            statement.setInt(index, Math.max(1, limit));
        }, sessionId, true, "读取事件分页失败: " + sessionId);
    }

    @Override
    public List<EventEnvelope> eventsPageAfter(String sessionId, long after, int limit) {
        String sql = "SELECT sequence, run_id, type, payload, created_at FROM events WHERE session_id = ?"
            + " AND sequence > ? ORDER BY sequence ASC LIMIT ?";
        return queryEvents(sql, statement -> {
            statement.setString(1, sessionId);
            statement.setLong(2, after);
            statement.setInt(3, Math.max(1, limit));
        }, sessionId, false, "读取更新历史分页失败: " + sessionId);
    }

    @Override
    public Optional<EventPosition> latestEvent(String sessionId) {
        return store.queryOne("SELECT sequence, run_id FROM events WHERE session_id = ? ORDER BY sequence DESC LIMIT 1",
            statement -> statement.setString(1, sessionId),
            rows -> new EventPosition(rows.getLong(1), rows.getString(2)), "读取会话事件边界失败: " + sessionId);
    }

    @Override
    public List<EventEnvelope> replayPage(String sessionId, long after, long through, int limit) {
        String sql = "SELECT sequence, run_id, type, payload, created_at, length(CAST(payload AS BLOB)) AS bytes "
            + "FROM events WHERE session_id = ? AND sequence > ? AND sequence <= ? ORDER BY sequence LIMIT ?";
        try (Connection connection = store.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sessionId);
            statement.setLong(2, after);
            statement.setLong(3, through);
            statement.setInt(4, Math.max(1, Math.min(limit, 512)));
            List<EventEnvelope> page = new ArrayList<>();
            long bytes = 0;
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    long rowBytes = rows.getLong("bytes");
                    if (rowBytes > MAX_EVENT_PAYLOAD_BYTES) {
                        throw new EventTooLargeException();
                    }
                    bytes += rowBytes;
                    if (!page.isEmpty() && bytes > 1024 * 1024) {
                        break;
                    }
                    EventEnvelope event = mapEvent(rows, sessionId);
                    if (event != null) {
                        page.add(event);
                    }
                }
            }
            return List.copyOf(page);
        } catch (SQLException failure) {
            throw new IllegalStateException("读取回放页失败", failure);
        }
    }

    /**
     * 跨会话按类型与时间窗口查询：先用可走索引 {@code idx_events_result_time(type, created_at DESC)} 的秒级前缀过滤，
     * 再用归一化纳秒表达式做精确过滤，兼容旧库变长小数秒格式的同时避免全表扫描。
     */
    @Override
    public List<EventEnvelope> eventsOfType(String type, Instant since) {
        String createdAt = SqliteStore.normalizedInstantSql("created_at");
        String canonicalSince = SqliteStore.canonicalInstant(since);
        boolean canUsePrefixIndex = since.getEpochSecond() >= 0 && canonicalSince.length() >= 19;
        String rangeGuard = canUsePrefixIndex ? " AND created_at >= ?" : "";
        String sql = "SELECT session_id, sequence, run_id, type, payload, created_at FROM events " + "WHERE type = ?"
            + rangeGuard + " AND " + createdAt + " >= ? ORDER BY " + createdAt + ", session_id, sequence";
        return queryEvents(sql, statement -> {
            int idx = 1;
            statement.setString(idx++, type);
            if (canUsePrefixIndex) {
                statement.setString(idx++, canonicalSince.substring(0, 19));
            }
            statement.setString(idx, canonicalSince);
        }, null, false, "跨会话事件查询失败: " + type);
    }

    @Override
    public int dropEventsFrom(String sessionId, long fromSequence) {
        if (find(sessionId).isEmpty()) {
            throw new NoSuchSessionException(sessionId);
        }
        return store.update("DELETE FROM events WHERE session_id = ? AND sequence >= ?", statement -> {
            statement.setString(1, sessionId);
            statement.setLong(2, fromSequence);
        }, "删除事件失败: " + sessionId);
    }

    @Override
    public EventEnvelope append(String sessionId, String runId, Instant timestamp, SessionEvent event,
        SessionStatus status) {
        String encoded = codec.encode(event);
        if (encoded.getBytes(StandardCharsets.UTF_8).length > MAX_EVENT_PAYLOAD_BYTES) {
            throw new EventTooLargeException();
        }
        SQLException last = null;
        for (int attempt = 1; attempt <= WRITE_ATTEMPTS; attempt++) {
            try {
                return appendOnce(sessionId, runId, timestamp, event, encoded, status);
            } catch (SQLException e) {
                last = e;
                if (!SqliteStore.isBusy(e)) {
                    break;
                }
                SqliteStore.sleepBeforeRetry(attempt);
            }
        }
        throw new IllegalStateException("写入事件失败: " + sessionId, last);
    }

    private EventEnvelope appendOnce(String sessionId, String runId, Instant timestamp, SessionEvent event,
        String encodedPayload, SessionStatus status) throws SQLException {
        try (Connection connection = store.open()) {
            connection.setAutoCommit(false);
            try {
                // 一条 UPDATE ... RETURNING 同时完成「序号自增」和「读回新序号」，
                // 比 UPDATE + SELECT 少一次往返，也少一次 BUSY 窗口。
                long sequence;
                try (PreparedStatement bump = connection.prepareStatement(
                    "UPDATE sessions SET sequence = sequence + 1, status = ?, updated_at = " + "CASE WHEN " + UPDATED_AT
                        + " > ? THEN updated_at ELSE ? END WHERE id = ? RETURNING sequence")) {
                    bump.setString(1, status.name());
                    bump.setString(2, SqliteStore.canonicalInstant(timestamp));
                    bump.setString(3, timestamp.toString());
                    bump.setString(4, sessionId);
                    try (ResultSet rows = bump.executeQuery()) {
                        if (!rows.next()) {
                            connection.rollback();
                            throw new NoSuchSessionException(sessionId);
                        }
                        sequence = rows.getLong(1);
                    }
                }

                try (PreparedStatement insert = connection
                    .prepareStatement("INSERT INTO events (session_id, sequence, run_id, type, payload, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")) {
                    insert.setString(1, sessionId);
                    insert.setLong(2, sequence);
                    insert.setString(3, runId);
                    insert.setString(4, event.type().wireName());
                    insert.setString(5, encodedPayload);
                    insert.setString(6, timestamp.toString());
                    insert.executeUpdate();
                }

                if (event instanceof AssistantBlockEvent block) {
                    if (block.isAborted()) {
                        deleteMaterializedBlock(connection, sessionId, block.blockId());
                    } else if (block.settled()) {
                        upsertMaterializedBlock(connection, sessionId, runId, sequence, timestamp, block);
                    }
                }

                connection.commit();
                return new EventEnvelope(sequence, timestamp, event.type().wireName(), sessionId, runId, event);
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    private void deleteMaterializedBlock(Connection connection, String sessionId, String blockId) throws SQLException {
        try (PreparedStatement delete =
            connection.prepareStatement("DELETE FROM assistant_blocks WHERE session_id = ? AND block_id = ?")) {
            delete.setString(1, sessionId);
            delete.setString(2, blockId);
            delete.executeUpdate();
        }
    }

    private void upsertMaterializedBlock(Connection connection, String sessionId, String runId, long sequence,
        Instant timestamp, AssistantBlockEvent block) throws SQLException {
        // 如果该 blockId 已在事件日志中标记作废，不允许更高 revision 复活进物化表。
        try (PreparedStatement checkAborted = connection.prepareStatement(
            "SELECT 1 FROM events WHERE session_id = ? AND type = 'assistant.block' AND json_valid(payload) = 1 "
                + "AND json_extract(payload,'$.blockId') = ? AND COALESCE(json_extract(payload,'$.aborted'), 0) = 1 "
                + "LIMIT 1")) {
            checkAborted.setString(1, sessionId);
            checkAborted.setString(2, block.blockId());
            try (ResultSet rows = checkAborted.executeQuery()) {
                if (rows.next()) {
                    return;
                }
            }
        }
        try (PreparedStatement upsert = connection.prepareStatement(
            "INSERT INTO assistant_blocks (session_id, run_id, block_id, sequence, ordinal, kind, phase, "
                + "revision, text, tool_json, settled, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?) "
                + "ON CONFLICT(session_id, block_id) DO UPDATE SET run_id = excluded.run_id, "
                + "sequence = excluded.sequence, ordinal = excluded.ordinal, kind = excluded.kind, "
                + "phase = excluded.phase, revision = excluded.revision, text = excluded.text, "
                + "tool_json = excluded.tool_json, settled = 1, updated_at = excluded.updated_at "
                + "WHERE excluded.revision > assistant_blocks.revision")) {
            upsert.setString(1, sessionId);
            upsert.setString(2, runId);
            upsert.setString(3, block.blockId());
            upsert.setLong(4, sequence);
            upsert.setInt(5, block.ordinal());
            upsert.setString(6, block.kind().wireName());
            upsert.setString(7, block.phase() == null ? null : block.phase().wireName());
            upsert.setInt(8, block.revision());
            upsert.setString(9, block.text() == null ? "" : block.text());
            upsert.setString(10, codec.encodeValue(block.toolCall()));
            upsert.setString(11, timestamp.toString());
            upsert.executeUpdate();
        }
    }

    private List<EventEnvelope> query(String sessionId, long afterSequence) {
        String sql = "SELECT sequence, run_id, type, payload, created_at FROM events "
            + "WHERE session_id = ? AND sequence > ? ORDER BY sequence";
        try (Connection connection = store.open()) {
            // 存在性检查和事件查询共用一个连接：分开查会多一次建连与一次往返
            try (PreparedStatement exists = connection.prepareStatement("SELECT 1 FROM sessions WHERE id = ?")) {
                exists.setString(1, sessionId);
                try (ResultSet rows = exists.executeQuery()) {
                    if (!rows.next()) {
                        throw new NoSuchSessionException(sessionId);
                    }
                }
            }
            return queryEvents(connection, sql, statement -> {
                statement.setString(1, sessionId);
                statement.setLong(2, afterSequence);
            }, sessionId, false);
        } catch (SQLException e) {
            throw new IllegalStateException("读取事件失败: " + sessionId, e);
        }
    }

    private List<EventEnvelope> queryEvents(String sql, SqliteStore.Binder binder, String sessionId, boolean reverse,
        String failure) {
        try (Connection connection = store.open()) {
            return queryEvents(connection, sql, binder, sessionId, reverse);
        } catch (SQLException e) {
            throw new IllegalStateException(failure, e);
        }
    }

    private List<EventEnvelope> queryEvents(Connection connection, String sql, SqliteStore.Binder binder,
        String sessionId, boolean reverse) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            ArrayList<EventEnvelope> result = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    EventEnvelope event = mapEvent(rows, sessionId != null ? sessionId : rows.getString("session_id"));
                    if (event != null) {
                        result.add(event);
                    }
                }
            }
            if (reverse) {
                Collections.reverse(result);
            }
            return List.copyOf(result);
        }
    }

    private EventEnvelope mapEvent(ResultSet rows, String sessionId) throws SQLException {
        long sequence = rows.getLong("sequence");
        String runId = rows.getString("run_id");
        String type = rows.getString("type");
        String payload = rows.getString("payload");
        Instant timestamp = Instant.parse(rows.getString("created_at"));
        var event = codec.decode(type, payload);
        return event == null ? null : new EventEnvelope(sequence, timestamp, type, sessionId, runId, event);
    }

    private static Session map(ResultSet rows) throws SQLException {
        return new Session(rows.getString("id"), rows.getString("title"), Instant.parse(rows.getString("created_at")),
            SessionStatus.valueOf(rows.getString("status")), rows.getString("workspace"), rows.getString("project_id"),
            rows.getInt("is_blank") == 1, rows.getInt("archived") == 1, rows.getString("parent_session_id"),
            Instant.parse(rows.getString("updated_at")), rows.getInt("pinned") == 1, rows.getInt("unread") == 1,
            rows.getInt("title_manual") == 1, rows.getLong("history_revision"));
    }
}
