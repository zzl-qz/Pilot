package com.pilot.server.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.model.NoSuchSessionException;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;

/**
 * SQLite 版会话仓储：负责会话元数据 CRUD 与事务管理，事件日志与物化消息块读写委托给 {@link JdbcSessionEventStore}
 */
public class JdbcSessionRepository implements SessionRepository {

    public static final long MAX_EVENT_PAYLOAD_BYTES = 8L * 1024 * 1024; // 单条事件 JSON 载荷上限（8 MiB）

    private static final String COLUMNS =
        "id, title, workspace, created_at, status, project_id, is_blank, archived, parent_session_id, updated_at, pinned, unread, title_manual, history_revision, forked_from_session_id, forked_at_sequence, forked_from_title, scratch";
    private static final String ACTIVITY_ORDER = " ORDER BY pinned DESC, updated_at DESC, id";

    private final SqliteStore store; // SQLite 持久化底层
    private final JdbcSessionEventStore eventStore; // 会话事件日志与物化块协作者

    public JdbcSessionRepository(SqliteStore store, EventCodec codec) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        EventCodec checkedCodec = Checks.isNotNull(codec, "codec 不能为空");
        this.eventStore = new JdbcSessionEventStore(this.store, checkedCodec);
    }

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

    /** 新会话还没产生事件，序号从零起，第一次活动时间就用创建时间。 */
    @Override
    public Session create(String sessionId, String title, String workspace, Instant createdAt, String projectId,
        boolean isBlank, String parentSessionId) {
        store.update(
            "INSERT INTO sessions (id, title, workspace, created_at, status, sequence, project_id, "
                + "is_blank, archived, parent_session_id, updated_at) VALUES (?, ?, ?, ?, ?, 0, ?, ?, 0, ?, ?)",
            statement -> {
                // 两个时间字段复用相同的写法，列表按时间文本排序时才能对得上。
                String canonical = SqliteStore.canonicalInstant(createdAt);
                statement.setString(1, sessionId);
                statement.setString(2, title);
                statement.setString(3, workspace);
                statement.setString(4, canonical);
                statement.setString(5, SessionStatus.CREATED.name());
                statement.setString(6, projectId);
                statement.setInt(7, isBlank ? 1 : 0);
                statement.setString(8, parentSessionId);
                statement.setString(9, canonical);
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

    /** 项目编号为空时只查未归类会话，不能把所有项目都列出来。 */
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

    /** 在写入时再确认用户没有手动改过标题，避免自动命名覆盖刚提交的新名字。 */
    @Override
    public boolean autoRename(String sessionId, String title) {
        return store.update("UPDATE sessions SET title = ? WHERE id = ? AND title_manual = 0", statement -> {
            statement.setString(1, title);
            statement.setString(2, sessionId);
        }, "自动命名失败: " + sessionId) > 0;
    }

    /** 置顶和未读可以分开改，没传的那个标记保留原值。 */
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

    /** 只允许把活动时间往后推，异步回来的旧事件不能让会话排到后面。 */
    @Override
    public boolean touch(String sessionId, Instant timestamp) {
        String canonical = SqliteStore.canonicalInstant(timestamp);
        return store.update("UPDATE sessions SET updated_at = ? WHERE id = ? AND updated_at <= ?", statement -> {
            statement.setString(1, canonical);
            statement.setString(2, sessionId);
            statement.setString(3, canonical);
        }, "更新会话活动时间失败: " + sessionId) > 0;
    }

    /** 消息块、事件和会话记录一起删，中途出错要一起退回去。 */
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
        return eventStore.queryAfter(sessionId, 0L);
    }

    @Override
    public List<EventEnvelope> eventsAfter(String sessionId, long afterSequence) {
        return eventStore.queryAfter(sessionId, afterSequence);
    }

    @Override
    public long eventCount(String sessionId) {
        return eventStore.count(sessionId);
    }

    @Override
    public List<EventEnvelope> eventsPage(String sessionId, Long before, int limit) {
        return eventStore.pageBefore(sessionId, before, limit);
    }

    @Override
    public List<EventEnvelope> eventsPageAfter(String sessionId, long after, int limit) {
        return eventStore.pageAfter(sessionId, after, limit);
    }

    @Override
    public Optional<EventPosition> latestEvent(String sessionId) {
        return eventStore.latestEvent(sessionId);
    }

    @Override
    public List<EventEnvelope> replayPage(String sessionId, long after, long through, int limit) {
        return eventStore.replayPage(sessionId, after, through, limit);
    }

    @Override
    public List<EventEnvelope> eventsOfType(String type, Instant since) {
        return eventStore.eventsOfType(type, since);
    }

    @Override
    public int dropEventsFrom(String sessionId, long fromSequence) {
        return eventStore.dropFrom(sessionId, fromSequence);
    }

    @Override
    public EventEnvelope append(String sessionId, String runId, Instant timestamp, SessionEvent event,
        SessionStatus status) {
        return eventStore.append(sessionId, runId, timestamp, event, status);
    }

    /** 连分叉时的标题一起保留，原会话之后改名或删除也能看出来源。 */
    @Override
    public boolean updateForkOrigin(String sessionId, String forkedFromSessionId, long forkedAtSequence,
        String forkedFromTitle) {
        return store.update(
            "UPDATE sessions SET forked_from_session_id = ?, forked_at_sequence = ?, forked_from_title = ? WHERE id = ?",
            statement -> {
                statement.setString(1, forkedFromSessionId);
                statement.setLong(2, Math.max(0L, forkedAtSequence));
                statement.setString(3, forkedFromTitle);
                statement.setString(4, sessionId);
            }, "记录会话分叉血缘失败: " + sessionId) > 0;
    }

    @Override
    public boolean updateScratch(String sessionId, boolean scratch) {
        return store.update("UPDATE sessions SET scratch = ? WHERE id = ?", statement -> {
            statement.setInt(1, scratch ? 1 : 0);
            statement.setString(2, sessionId);
        }, "更新随手会话标记失败: " + sessionId) > 0;
    }

    /** 把数据库中的标记和时间还原为会话属性，分清侧边会话和从历史创建的分支。 */
    private static Session map(ResultSet rows) throws SQLException {
        return new Session(rows.getString("id"), rows.getString("title"), Instant.parse(rows.getString("created_at")),
            SessionStatus.valueOf(rows.getString("status")), rows.getString("workspace"), rows.getString("project_id"),
            rows.getInt("is_blank") == 1, rows.getInt("archived") == 1, rows.getString("parent_session_id"),
            Instant.parse(rows.getString("updated_at")), rows.getInt("pinned") == 1, rows.getInt("unread") == 1,
            rows.getInt("title_manual") == 1, rows.getLong("history_revision"),
            rows.getString("forked_from_session_id"), rows.getLong("forked_at_sequence"),
            rows.getString("forked_from_title"), rows.getInt("scratch") == 1);
    }
}
