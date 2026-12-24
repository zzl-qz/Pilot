package com.pilot.server.results;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.EventType;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.EventCodec;
import com.pilot.server.store.SqliteStore;

import lombok.Getter;

/**
 * 结果收件箱仓储：以运行结束事件为事实来源，只持久化用户的阅读与处理回执。
 */
@Component
public class ResultInboxRepository {

    private static final int SQL_IN_CHUNK_SIZE = 400; // SQLite IN 列表单批绑定上限
    private static final Set<String> RUN_END_TYPES = Set.of(EventType.RUN_COMPLETED.wireName(),
        EventType.RUN_FAILED.wireName(), EventType.RUN_ENDED.wireName(), EventType.RUN_CANCELLED.wireName()); // 视为运行结束的事件类型

    private final SqliteStore store; // 可选 SQLite 持久化存储（未配置时退回内存模式）
    private final EventCodec codec; // 事件载荷编解码器
    private final SessionService sessions; // 内存模式回退查询会话事件用服务
    private final Map<String, Receipt> memory = new HashMap<>(); // 无库模式下的回执缓存

    /** 单条结果对应的阅读与处理回执状态。 */
    @Getter
    public static class Receipt {

        private final String revision; // 已标记对应的结果版本号
        private final boolean seen; // 是否已读
        private final boolean handled; // 是否已处理

        public Receipt(String revision, boolean seen, boolean handled) {
            this.revision = revision;
            this.seen = seen;
            this.handled = handled;
        }
    }

    @Autowired
    public ResultInboxRepository(ObjectProvider<SqliteStore> store, EventCodec codec, SessionService sessions) {
        this(Checks.isNotNull(store, "SqliteStore 提供器不能为空").getIfAvailable(), codec, sessions);
    }

    public ResultInboxRepository(SqliteStore store, EventCodec codec, SessionService sessions) {
        this.store = store;
        this.codec = Checks.isNotNull(codec, "EventCodec 不能为空");
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
    }

    /** 等待唤醒和暂停还不算最终结果，不进入收件箱；下方 SQL 同名过滤条件必须与此保持一致。 */
    public static boolean stillPending(SessionEvent payload) {
        return payload instanceof RunFailed failed
            && WireEnum.in(failed.code(), RunFailureCode.WAITING, RunFailureCode.PAUSED)
            || payload instanceof RunEnded ended
                && (ended.outcome() == RunOutcome.WAITING || ended.outcome() == RunOutcome.PAUSED);
    }

    public List<EventEnvelope> endings(int limit) {
        return endings(limit, Instant.EPOCH);
    }

    /** 每次运行只在收件箱里出现一次，已取消、等待中和已暂停的先不展示。 */
    public List<EventEnvelope> endings(int limit, Instant since) {
        if (store == null) return memoryEndings(limit, since);
        // 同一运行可能被复制到其他会话，优先看最早会话里的最后一条结束事件。
        return store.query("""
            WITH candidates AS (
                SELECT e.*, ROW_NUMBER() OVER (PARTITION BY e.run_id
                    ORDER BY s.created_at, s.id, e.sequence DESC) AS result_rank
                FROM events e JOIN sessions s ON s.id = e.session_id
                WHERE (s.parent_session_id IS NULL OR s.parent_session_id = '')
                AND e.type IN ('run.completed','run.failed','run.ended','run.cancelled')
            )
            SELECT * FROM candidates WHERE result_rank=1 AND type != 'run.cancelled'
            AND (type != 'run.failed' OR COALESCE(json_extract(payload, '$.code'), '') NOT IN ('WAITING','PAUSED'))
            AND (type != 'run.ended' OR COALESCE(json_extract(payload, '$.outcome'), '') NOT IN ('WAITING','PAUSED'))
            AND created_at >= ?
            ORDER BY created_at DESC, session_id, sequence DESC LIMIT ?
            """, q -> {
            // 排好每次运行的先后再按时间截取，不能先截断原始事件。
            q.setString(1, SqliteStore.canonicalInstant(since));
            q.setInt(2, limit);
        }, this::mapEvent, "读取任务结果失败");
    }

    /**
     * 按运行 ID 读取结束事件，不受通知渠道启用时间窗口影响。
     * 计划结果版本号参与投递幂等键，若受渠道时间窗口裁剪会导致开关渠道时重复投递。
     */
    public List<EventEnvelope> endingsForRuns(Collection<String> runIds) {
        List<String> ids = runIds == null ? List.of()
            : runIds.stream().filter(Objects::nonNull).filter(id -> !id.isBlank()).distinct().toList();
        if (ids.isEmpty()) return List.of();
        if (store == null) return memoryEndingsForRuns(ids);
        List<EventEnvelope> result = new ArrayList<>();
        // 计划任务多时分批传运行编号，避免一条 SQL 的参数过多。
        for (int from = 0; from < ids.size(); from += SQL_IN_CHUNK_SIZE) {
            List<String> chunk = ids.subList(from, Math.min(ids.size(), from + SQL_IN_CHUNK_SIZE));
            result.addAll(store.query(
                "SELECT * FROM events WHERE run_id IN (" + placeholders(chunk.size())
                    + ") AND type IN ('run.completed','run.failed','run.ended','run.cancelled') ORDER BY sequence",
                q -> {
                    for (int i = 0; i < chunk.size(); i++) {
                        q.setString(i + 1, chunk.get(i));
                    }
                }, this::mapEvent, "读取计划运行结束事件失败"));
        }
        return result;
    }

    /** 列表轮询批量读取回执，避免每条结果单独打开一次 SQLite 连接。 */
    public synchronized Map<String, Receipt> receipts(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return Map.of();
        }
        List<String> ids = requested.stream().filter(Objects::nonNull).distinct().toList();
        if (store == null) return memoryReceipts(ids);
        Map<String, Receipt> result = new HashMap<>();
        // 分批找回已读和已处理标记，没存过回执的条目留给调用方按默认值显示。
        for (int from = 0; from < ids.size(); from += SQL_IN_CHUNK_SIZE) {
            List<String> chunk = ids.subList(from, Math.min(ids.size(), from + SQL_IN_CHUNK_SIZE));
            List<Map.Entry<String, Receipt>> rows = store.query(
                "SELECT * FROM result_receipts WHERE id IN (" + placeholders(chunk.size()) + ")", q -> {
                    for (int i = 0; i < chunk.size(); i++) {
                        q.setString(i + 1, chunk.get(i));
                    }
                }, row -> Map.entry(row.getString("id"), mapReceipt(row)), "读取收件状态失败");
            rows.forEach(row -> result.put(row.getKey(), row.getValue()));
        }
        return result;
    }

    /** 结果更新后旧的已读和已处理标记都要失效，新结果需重新查看。 */
    public synchronized Receipt receipt(String id, String revision) {
        Receipt saved = store == null ? memory.get(id)
            : store.queryOne("SELECT * FROM result_receipts WHERE id = ?", q -> q.setString(1, id), this::mapReceipt,
                "读取收件状态失败").orElse(null);
        return saved != null && Objects.equals(saved.getRevision(), revision) ? saved
            : new Receipt(revision, false, false);
    }

    /** 已读和处理完是两个标记，改成未读时仍保留原来的处理状态。 */
    public synchronized Receipt mark(String id, String revision, String action) {
        Receipt current = receipt(id, revision);
        Receipt next = switch (action) {
            case "read" -> new Receipt(revision, true, current.isHandled());
            case "unread" -> new Receipt(revision, false, current.isHandled());
            case "handle" -> new Receipt(revision, true, true);
            case "reopen" -> new Receipt(revision, true, false);
            default -> throw new IllegalArgumentException("不支持的收件操作");
        };
        // 只记当前版本，下一版结果到达时不能继续沿用旧版的已读标记。
        if (store == null) {
            memory.put(id, next);
        } else {
            store.update("INSERT INTO result_receipts(id, revision, seen, handled) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT(id) DO UPDATE SET revision=excluded.revision, seen=excluded.seen, handled=excluded.handled",
                q -> {
                    q.setString(1, id);
                    q.setString(2, revision);
                    q.setInt(3, next.isSeen() ? 1 : 0);
                    q.setInt(4, next.isHandled() ? 1 : 0);
                }, "保存收件状态失败");
        }
        return next;
    }

    /** 没有数据库时也按会话先后归并，同一次运行只用最早会话里的最后一个结果。 */
    private List<EventEnvelope> memoryEndings(int limit, Instant since) {
        Map<String, EventEnvelope> latest = new HashMap<>();
        sessions.list().stream().filter(s -> !s.isSide())
            .sorted(Comparator.comparing(Session::createdAt).thenComparing(Session::id)).forEach(s -> {
                Map<String, EventEnvelope> byRun = new HashMap<>();
                sessions.events(s.id()).stream().filter(e -> RUN_END_TYPES.contains(e.type()))
                    .forEach(e -> byRun.put(e.runId(), e));
                byRun.forEach(latest::putIfAbsent);
            });
        return latest.values().stream().filter(e -> !e.timestamp().isBefore(since))
            .filter(e -> !(e.payload() instanceof RunCancelled) && !stillPending(e.payload()))
            .sorted(Comparator.comparing(EventEnvelope::timestamp).reversed()).limit(limit).toList();
    }

    /** 计划任务从主会话找结束事件，跳过旁支会话里的副本。 */
    private List<EventEnvelope> memoryEndingsForRuns(List<String> ids) {
        Map<String, EventEnvelope> latest = new LinkedHashMap<>();
        for (Session session : sessions.list()) {
            if (session.isSide()) continue;
            collectRunEndings(session.id(), ids, latest);
        }
        return List.copyOf(latest.values());
    }

    /** 同一轮可能留下多个结束事件，按会话中的顺序读取并保留最后一个。 */
    private void collectRunEndings(String sessionId, List<String> ids, Map<String, EventEnvelope> latest) {
        for (EventEnvelope event : sessions.events(sessionId)) {
            if (!ids.contains(event.runId()) || !RUN_END_TYPES.contains(event.type())) continue;
            latest.put(event.runId(), event);
        }
    }

    private Map<String, Receipt> memoryReceipts(List<String> ids) {
        Map<String, Receipt> result = new HashMap<>();
        for (String id : ids) {
            Receipt saved = memory.get(id);
            if (saved == null) continue;
            result.put(id, saved);
        }
        return result;
    }

    private EventEnvelope mapEvent(ResultSet row) throws SQLException {
        return new EventEnvelope(row.getLong("sequence"), Instant.parse(row.getString("created_at")),
            row.getString("type"), row.getString("session_id"), row.getString("run_id"),
            codec.decode(row.getString("type"), row.getString("payload")));
    }

    private Receipt mapReceipt(ResultSet row) throws SQLException {
        return new Receipt(row.getString("revision"), row.getInt("seen") != 0, row.getInt("handled") != 0);
    }

    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }
}
