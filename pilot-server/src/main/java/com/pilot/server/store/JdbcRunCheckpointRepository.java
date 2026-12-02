package com.pilot.server.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.pilot.core.session.RunCheckpoint;
import com.pilot.core.session.RunCheckpointRepository;

import lombok.RequiredArgsConstructor;

/**
 * 运行检查点落库。
 *
 * <p>租约抢占用一条带条件的 UPDATE 完成：条件里同时接受「没有持有者」「自己续租」
 * 「上一个租约已经过期」，因此不需要额外的分布式锁，也不会出现两个实例同时接管。
 */
@RequiredArgsConstructor
public final class JdbcRunCheckpointRepository implements RunCheckpointRepository {
    private final SqliteStore store;

    @Override
    public void save(RunCheckpoint checkpoint) {
        store.update("""
            INSERT INTO run_checkpoints (run_id, session_id, phase, step, last_tool_call_id,
                last_successful_step, next_action, workspace, status, owner, lease_expires_at,
                heartbeat_at, updated_at, execution_mode, skill, journal_group_id, deferred_tools)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(run_id) DO UPDATE SET
                phase = excluded.phase, step = excluded.step,
                last_tool_call_id = excluded.last_tool_call_id,
                last_successful_step = excluded.last_successful_step,
                next_action = excluded.next_action, workspace = excluded.workspace,
                status = excluded.status, owner = excluded.owner,
                lease_expires_at = excluded.lease_expires_at,
                heartbeat_at = excluded.heartbeat_at, updated_at = excluded.updated_at,
                execution_mode = excluded.execution_mode, skill = excluded.skill,
                journal_group_id = excluded.journal_group_id, deferred_tools = excluded.deferred_tools
            """, statement -> bindCheckpointColumns(statement, checkpoint, true), "保存运行检查点失败: " + checkpoint.runId());
    }

    @Override
    public boolean claimStart(RunCheckpoint checkpoint, Instant now, Duration lease) {
        Instant at = now == null ? Instant.now() : now;
        return store.transaction(() -> {
            store.update("""
                INSERT OR IGNORE INTO run_checkpoints (run_id, session_id, phase, step, last_tool_call_id,
                    last_successful_step, next_action, workspace, status, owner, lease_expires_at,
                    heartbeat_at, updated_at, execution_mode, skill, journal_group_id, deferred_tools)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, statement -> bindCheckpointColumns(statement, checkpoint, false),
                "创建运行检查点起点失败: " + checkpoint.runId());
            return claimLease(checkpoint.runId(), checkpoint.owner(), at, lease);
        });
    }

    @Override
    public Optional<RunCheckpoint> find(String runId) {
        return store.queryOne("SELECT * FROM run_checkpoints WHERE run_id = ?",
            statement -> statement.setString(1, runId), JdbcRunCheckpointRepository::map, "读取运行检查点失败: " + runId);
    }

    @Override
    public Optional<RunCheckpoint> activeForSession(String sessionId) {
        String updatedAt = SqliteStore.normalizedInstantSql("updated_at");
        return store.queryOne("""
            SELECT * FROM run_checkpoints WHERE session_id = ?
              AND status IN (%s)
            ORDER BY %s DESC LIMIT 1
            """.formatted(SqliteStore.ACTIVE_CHECKPOINT_STATUSES, updatedAt),
            statement -> statement.setString(1, sessionId), JdbcRunCheckpointRepository::map,
            "读取会话检查点失败: " + sessionId);
    }

    @Override
    public Optional<RunCheckpoint> latestForSession(String sessionId) {
        String updatedAt = SqliteStore.normalizedInstantSql("updated_at");
        return store.queryOne("""
            SELECT * FROM run_checkpoints WHERE session_id = ?
            ORDER BY %s DESC LIMIT 1
            """.formatted(updatedAt), statement -> statement.setString(1, sessionId), JdbcRunCheckpointRepository::map,
            "读取会话最新检查点失败: " + sessionId);
    }

    @Override
    public List<RunCheckpoint> resumable() {
        String updatedAt = SqliteStore.normalizedInstantSql("updated_at");
        return store.query("""
            SELECT * FROM run_checkpoints WHERE status IN (%s)
            ORDER BY %s ASC
            """.formatted(SqliteStore.ACTIVE_CHECKPOINT_STATUSES, updatedAt), JdbcRunCheckpointRepository::map,
            "读取可恢复检查点失败");
    }

    @Override
    public boolean claimLease(String runId, String owner, Instant now, Duration lease) {
        Instant at = now == null ? Instant.now() : now;
        String leaseExpiry = SqliteStore.normalizedInstantSql("lease_expires_at");
        int updated = store.update("""
            UPDATE run_checkpoints
               SET owner = ?, lease_expires_at = ?, heartbeat_at = ?, updated_at = ?
             WHERE run_id = ?
               AND (owner IS NULL OR owner = ? OR lease_expires_at IS NULL OR %s <= ?)
            """.formatted(leaseExpiry), statement -> {
            statement.setString(1, owner);
            statement.setString(2, RunCheckpoint.leaseExpiry(at, lease).toString());
            statement.setString(3, at.toString());
            statement.setString(4, at.toString());
            statement.setString(5, runId);
            statement.setString(6, owner);
            statement.setString(7, SqliteStore.canonicalInstant(at));
        }, "抢占运行租约失败: " + runId);
        return updated > 0;
    }

    @Override
    public boolean renewLease(String runId, String owner, Instant now, Duration lease) {
        Instant at = now == null ? Instant.now() : now;
        int updated = store.update("""
            UPDATE run_checkpoints SET lease_expires_at = ?, heartbeat_at = ?, updated_at = ?
             WHERE run_id = ? AND owner = ?
            """, statement -> {
            statement.setString(1, RunCheckpoint.leaseExpiry(at, lease).toString());
            statement.setString(2, at.toString());
            statement.setString(3, at.toString());
            statement.setString(4, runId);
            statement.setString(5, owner);
        }, "续租运行检查点失败: " + runId);
        return updated > 0;
    }

    @Override
    public void releaseLease(String runId, String owner, String status, Instant now) {
        Instant at = now == null ? Instant.now() : now;
        store.update("""
            UPDATE run_checkpoints SET status = ?, owner = NULL, lease_expires_at = NULL,
                   updated_at = ? WHERE run_id = ? AND owner = ?
            """, statement -> {
            statement.setString(1, status == null ? RunCheckpoint.STATUS_COMPLETED : status);
            statement.setString(2, at.toString());
            statement.setString(3, runId);
            statement.setString(4, owner);
        }, "释放运行租约失败: " + runId);
    }

    @Override
    public int deleteBySession(String sessionId) {
        return store.update("DELETE FROM run_checkpoints WHERE session_id = ?",
            statement -> statement.setString(1, sessionId), "删除会话检查点失败: " + sessionId);
    }

    private static void bindCheckpointColumns(PreparedStatement statement, RunCheckpoint checkpoint,
        boolean includeLease) throws SQLException {
        statement.setString(1, checkpoint.runId());
        statement.setString(2, checkpoint.sessionId());
        statement.setString(3, checkpoint.phase());
        statement.setInt(4, checkpoint.step());
        statement.setString(5, checkpoint.lastToolCallId());
        statement.setString(6, checkpoint.lastSuccessfulStep());
        statement.setString(7, checkpoint.nextAction());
        statement.setString(8, checkpoint.workspace());
        statement.setString(9, checkpoint.status());
        statement.setString(10, includeLease ? checkpoint.owner() : null);
        statement.setString(11, includeLease ? text(checkpoint.leaseExpiresAt()) : null);
        statement.setString(12, text(checkpoint.heartbeatAt()));
        statement.setString(13, text(checkpoint.updatedAt()));
        statement.setString(14, checkpoint.executionMode());
        statement.setString(15, checkpoint.skill());
        statement.setString(16, checkpoint.journalGroupId());
        statement.setString(17, encodeTools(checkpoint.deferredTools()));
    }

    private static RunCheckpoint map(ResultSet rows) throws SQLException {
        return new RunCheckpoint(rows.getString("run_id"), rows.getString("session_id"), rows.getString("phase"),
            rows.getInt("step"), rows.getString("last_tool_call_id"), rows.getString("last_successful_step"),
            rows.getString("next_action"), rows.getString("workspace"), rows.getString("status"),
            rows.getString("owner"), instant(rows.getString("lease_expires_at")),
            instant(rows.getString("heartbeat_at")), instant(rows.getString("updated_at")),
            optionalString(rows, "execution_mode"), optionalString(rows, "skill"),
            optionalString(rows, "journal_group_id"), decodeTools(optionalString(rows, "deferred_tools")));
    }

    private static String optionalString(ResultSet rows, String column) {
        try {
            return rows.getString(column);
        } catch (SQLException ignored) {
            return null;
        }
    }

    private static String encodeTools(List<String> tools) {
        if (tools == null || tools.isEmpty()) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < tools.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String value = tools.get(i).replace("\\", "\\\\").replace("\"", "\\\"");
            sb.append('"').append(value).append('"');
        }
        return sb.append(']').toString();
    }

    private static List<String> decodeTools(String raw) {
        if (raw == null || raw.isBlank() || "[]".equals(raw.strip())) {
            return List.of();
        }
        String trimmed = raw.strip();
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inString = false;
        boolean escaped = false;
        for (int i = 1; i < trimmed.length() - 1; i++) {
            char ch = trimmed.charAt(i);
            if (!inString) {
                if (ch == '"') {
                    inString = true;
                    current.setLength(0);
                }
                continue;
            }
            if (escaped) {
                current.append(ch);
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (ch == '"') {
                inString = false;
                String item = current.toString().strip();
                if (!item.isEmpty()) {
                    out.add(item);
                }
            } else {
                current.append(ch);
            }
        }
        return List.copyOf(out);
    }

    private static Instant instant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }

    private static String text(Instant value) {
        return value == null ? null : value.toString();
    }
}
