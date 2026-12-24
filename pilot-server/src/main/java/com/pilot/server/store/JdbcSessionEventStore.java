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

import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.EventTooLargeException;
import com.pilot.core.session.model.NoSuchSessionException;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.SessionRepository.EventPosition;
import com.pilot.kit.util.Checks;

/**
 * SQLite 会话事件日志与助手消息块物化读写协作者：负责事件分页、回放预算控制、原子追加与作废块清理
 */
class JdbcSessionEventStore {

    private static final int REPLAY_MAX_LIMIT = 512; // 单次回放页最大条数上限
    private static final long REPLAY_PAGE_MAX_BYTES = 1024L * 1024; // 单次回放页软字节预算（至少返回首条）

    private final SqliteStore store; // SQLite 持久化底层
    private final EventCodec codec; // 事件载荷 JSON 编解码器

    JdbcSessionEventStore(SqliteStore store, EventCodec codec) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.codec = Checks.isNotNull(codec, "codec 不能为空");
    }

    /** 按会话全量或增量序号顺序读取事件，会话不存在时抛出 NoSuchSessionException */
    List<EventEnvelope> queryAfter(String sessionId, long afterSequence) {
        String sql = "SELECT sequence, run_id, type, payload, created_at FROM events "
            + "WHERE session_id = ? AND sequence > ? ORDER BY sequence";
        try (Connection connection = store.open()) {
            // 存在性检查和事件查询共用同一连接，避免多一次建连与往返
            requireSessionExists(connection, sessionId);
            return queryEvents(connection, sql, statement -> {
                statement.setString(1, sessionId);
                statement.setLong(2, afterSequence);
            }, sessionId, false);
        } catch (SQLException e) {
            throw new IllegalStateException("读取事件失败: " + sessionId, e);
        }
    }

    /** 统计会话下的事件总数 */
    long count(String sessionId) {
        return store
            .queryOne("SELECT COUNT(*) FROM events WHERE session_id = ?",
                statement -> statement.setString(1, sessionId), rows -> rows.getLong(1), "统计事件失败: " + sessionId)
            .orElse(0L);
    }

    /** 倒序取一页再反转，直接命中 (session_id, sequence) 主键索引而不加载整条历史 */
    List<EventEnvelope> pageBefore(String sessionId, Long before, int limit) {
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

    /** 正向读取指定序号之后的事件分页 */
    List<EventEnvelope> pageAfter(String sessionId, long after, int limit) {
        String sql = "SELECT sequence, run_id, type, payload, created_at FROM events WHERE session_id = ?"
            + " AND sequence > ? ORDER BY sequence ASC LIMIT ?";
        return queryEvents(sql, statement -> {
            statement.setString(1, sessionId);
            statement.setLong(2, after);
            statement.setInt(3, Math.max(1, limit));
        }, sessionId, false, "读取更新历史分页失败: " + sessionId);
    }

    /** 读取会话最新一条事件的序号与运行 ID（不解码载荷） */
    Optional<EventPosition> latestEvent(String sessionId) {
        return store.queryOne("SELECT sequence, run_id FROM events WHERE session_id = ? ORDER BY sequence DESC LIMIT 1",
            statement -> statement.setString(1, sessionId),
            rows -> new EventPosition(rows.getLong(1), rows.getString(2)), "读取会话事件边界失败: " + sessionId);
    }

    /** 在条数与字节预算内读取事件回放页，发现超限毒丸事件立即拒绝 */
    List<EventEnvelope> replayPage(String sessionId, long after, long through, int limit) {
        // 从上次收到的事件之后开始，最多重放到订阅时记下的最后一个序号。
        String sql = "SELECT sequence, run_id, type, payload, created_at, length(CAST(payload AS BLOB)) AS bytes "
            + "FROM events WHERE session_id = ? AND sequence > ? AND sequence <= ? ORDER BY sequence LIMIT ?";
        try (Connection connection = store.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sessionId);
            statement.setLong(2, after);
            statement.setLong(3, through);
            statement.setInt(4, Math.clamp(limit, 1, REPLAY_MAX_LIMIT));
            // 条数合适也可能有很大的输出，取回每条的字节数后再限制整页大小。
            try (ResultSet rows = statement.executeQuery()) {
                return collectReplayPage(rows, sessionId);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("读取回放页失败", failure);
        }
    }

    /** 首条只要没超过单条上限就让它通过，否则翻页可能永远卡在同一条。 */
    private List<EventEnvelope> collectReplayPage(ResultSet rows, String sessionId) throws SQLException {
        List<EventEnvelope> page = new ArrayList<>();
        long bytes = 0;
        while (rows.next()) {
            long rowBytes = rows.getLong("bytes");
            Checks.isTrue(rowBytes <= JdbcSessionRepository.MAX_EVENT_PAYLOAD_BYTES, EventTooLargeException::new);
            bytes += rowBytes;
            if (!page.isEmpty() && bytes > REPLAY_PAGE_MAX_BYTES) break;
            EventEnvelope event = mapEvent(rows, sessionId);
            if (event != null) page.add(event);
        }
        return List.copyOf(page);
    }

    /** 跨会话按事件类型与时间窗口查询，命中 idx_events_result_time 复合索引 */
    List<EventEnvelope> eventsOfType(String type, Instant since) {
        String canonicalSince = SqliteStore.canonicalInstant(since);
        String sql = "SELECT session_id, sequence, run_id, type, payload, created_at FROM events "
            + "WHERE type = ? AND created_at >= ? ORDER BY created_at, session_id, sequence";
        return queryEvents(sql, statement -> {
            statement.setString(1, type);
            statement.setString(2, canonicalSince);
        }, null, false, "跨会话事件查询失败: " + type);
    }

    /** 删除指定序号及之后的全部事件（调用前校验会话存在性） */
    int dropFrom(String sessionId, long fromSequence) {
        boolean exists = sessionId != null && store
            .queryOne("SELECT 1 FROM sessions WHERE id = ?", statement -> statement.setString(1, sessionId),
                rows -> true, "读取会话失败: " + sessionId)
            .isPresent();
        Checks.isTrue(exists, () -> new NoSuchSessionException(sessionId));
        return store.update("DELETE FROM events WHERE session_id = ? AND sequence >= ?", statement -> {
            statement.setString(1, sessionId);
            statement.setLong(2, fromSequence);
        }, "删除事件失败: " + sessionId);
    }

    /** 事务内原子递增会话序号、落盘事件并同步维护物化助手消息块表 */
    EventEnvelope append(String sessionId, String runId, Instant timestamp, SessionEvent event, SessionStatus status) {
        String encoded = codec.encode(event);
        Checks.isTrue(encoded.getBytes(StandardCharsets.UTF_8).length <= JdbcSessionRepository.MAX_EVENT_PAYLOAD_BYTES,
            EventTooLargeException::new);

        // 复用 SqliteStore.inTransaction（BEGIN IMMEDIATE + 最外层 BUSY 退避重试 + 异常安全回滚）
        return store.inTransaction(connection -> {
            // UPDATE ... RETURNING 同时完成序号自增与读回，减少往返并缩小锁窗口
            String canonicalTime = SqliteStore.canonicalInstant(timestamp);
            long sequence = advanceSequence(connection, sessionId, status, canonicalTime);
            insertEventRow(connection, sessionId, sequence, runId, event.type().wireName(), encoded, canonicalTime);
            syncMaterializedBlock(connection, sessionId, runId, sequence, canonicalTime, event);
            return new EventEnvelope(sequence, timestamp, event.type().wireName(), sessionId, runId, event);
        }, "写入事件失败: " + sessionId);
    }

    /** 递增并取回这条事件的序号，迟到的事件不能把会话活跃时间改早。 */
    private long advanceSequence(Connection connection, String sessionId, SessionStatus status, String canonicalTime)
        throws SQLException {
        String sql = "UPDATE sessions SET sequence = sequence + 1, status = ?, updated_at = "
            + "CASE WHEN updated_at > ? THEN updated_at ELSE ? END WHERE id = ? RETURNING sequence";
        try (PreparedStatement bump = connection.prepareStatement(sql)) {
            bump.setString(1, status.name());
            bump.setString(2, canonicalTime);
            bump.setString(3, canonicalTime);
            bump.setString(4, sessionId);
            try (ResultSet rows = bump.executeQuery()) {
                Checks.isTrue(rows.next(), () -> new NoSuchSessionException(sessionId));
                return rows.getLong(1);
            }
        }
    }

    /** 事件沿用这次分配的会话序号和时间，供后续按原顺序回放。 */
    private void insertEventRow(Connection connection, String sessionId, long sequence, String runId, String type,
        String encoded, String canonicalTime) throws SQLException {
        String sql = "INSERT INTO events (session_id, sequence, run_id, type, payload, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement insert = connection.prepareStatement(sql)) {
            insert.setString(1, sessionId);
            insert.setLong(2, sequence);
            insert.setString(3, runId);
            insert.setString(4, type);
            insert.setString(5, encoded);
            insert.setString(6, canonicalTime);
            insert.executeUpdate();
        }
    }

    /** 事件都要保留，供直接查询的消息块则只记完整内容，撤回的及时删除。 */
    private void syncMaterializedBlock(Connection connection, String sessionId, String runId, long sequence,
        String canonicalTime, SessionEvent event) throws SQLException {
        if (!(event instanceof AssistantBlockEvent block)) {
            return;
        }
        if (block.isAborted()) {
            deleteMaterializedBlock(connection, sessionId, block.blockId());
        } else if (block.settled()) {
            upsertMaterializedBlock(connection, sessionId, runId, sequence, canonicalTime, block);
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

    /** 已经显示过的消息块只接受更新的修订，旧版本晚到也不能覆盖它。 */
    private void upsertMaterializedBlock(Connection connection, String sessionId, String runId, long sequence,
        String canonicalTime, AssistantBlockEvent block) throws SQLException {
        // 若该 blockId 已在事件日志中标记作废，禁止更高 revision 重新写入物化表
        if (isBlockAborted(connection, sessionId, block.blockId())) return;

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
            upsert.setString(11, canonicalTime);
            upsert.executeUpdate();
        }
    }

    /** 撤回后消息块表里已经没有这条记录，需要回到原事件中确认。 */
    private boolean isBlockAborted(Connection connection, String sessionId, String blockId) throws SQLException {
        try (PreparedStatement checkAborted = connection.prepareStatement(
            "SELECT 1 FROM events WHERE session_id = ? AND type = 'assistant.block' AND json_valid(payload) = 1 "
                + "AND json_extract(payload,'$.blockId') = ? AND COALESCE(json_extract(payload,'$.aborted'), 0) = 1 "
                + "LIMIT 1")) {
            checkAborted.setString(1, sessionId);
            checkAborted.setString(2, blockId);
            try (ResultSet rows = checkAborted.executeQuery()) {
                return rows.next();
            }
        }
    }

    /** 读不到事件可能是会话为空，也可能是会话已删除，先区分这两种情况。 */
    private void requireSessionExists(Connection connection, String sessionId) throws SQLException {
        if (sessionId == null) {
            throw new NoSuchSessionException(null);
        }
        try (PreparedStatement exists = connection.prepareStatement("SELECT 1 FROM sessions WHERE id = ?")) {
            exists.setString(1, sessionId);
            try (ResultSet rows = exists.executeQuery()) {
                Checks.isTrue(rows.next(), () -> new NoSuchSessionException(sessionId));
            }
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

    /** 从后往前查最近一页时，返回前还原成页面需要的先后顺序。 */
    private List<EventEnvelope> queryEvents(Connection connection, String sql, SqliteStore.Binder binder,
        String sessionId, boolean reverse) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            List<EventEnvelope> result;
            try (ResultSet rows = statement.executeQuery()) {
                result = collectEvents(rows, sessionId);
            }
            if (reverse) Collections.reverse(result);
            return List.copyOf(result);
        }
    }

    /** 跨会话查询时从每行取所属会话，无法还原的事件单独跳过。 */
    private List<EventEnvelope> collectEvents(ResultSet rows, String sessionId) throws SQLException {
        List<EventEnvelope> result = new ArrayList<>();
        while (rows.next()) {
            EventEnvelope event = mapEvent(rows, sessionId != null ? sessionId : rows.getString("session_id"));
            if (event != null) result.add(event);
        }
        return result;
    }

    /** 按事件类型读出具体内容，读不出时不创建只有编号的空事件。 */
    private EventEnvelope mapEvent(ResultSet rows, String sessionId) throws SQLException {
        long sequence = rows.getLong("sequence");
        String runId = rows.getString("run_id");
        String type = rows.getString("type");
        String payload = rows.getString("payload");
        Instant timestamp = Instant.parse(rows.getString("created_at"));
        SessionEvent event = codec.decode(type, payload);
        return event == null ? null : new EventEnvelope(sequence, timestamp, type, sessionId, runId, event);
    }
}
