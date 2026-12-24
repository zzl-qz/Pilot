package com.pilot.server.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.repository.RunCheckpointRepository;
import com.pilot.kit.util.Checks;

/**
 * SQLite 版运行检查点仓储：以单条条件 UPDATE 原子完成租约抢占（接受无持有者、本人续租或租约已过期），
 * 无需额外分布式锁即可保证同一运行不被多实例同时接管
 */
public class JdbcRunCheckpointRepository implements RunCheckpointRepository {

    private final SqliteStore store; // SQLite 持久化底层

    public JdbcRunCheckpointRepository(SqliteStore store) {
        this.store = Checks.isNotNull(store, "store 不能为空");
    }

    /** 保存这次运行最新的进度，服务重启时能分辨上一步做完了什么、下一步该做什么。 */
    @Override
    public void save(RunCheckpoint checkpoint) {
        Checks.isNotNull(checkpoint, "checkpoint 不能为空");
        // 同一运行反复保存时更新进度和持有者，保留原先的会话归属。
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

    /** 新建运行时先登记检查点，再确认当前实例有权接着执行。 */
    @Override
    public boolean claimStart(RunCheckpoint checkpoint, Instant now, Duration lease) {
        Checks.isNotNull(checkpoint, "checkpoint 不能为空");
        Instant at = now == null ? Instant.now() : now;
        return store.transaction(() -> {
            // 先忽略冲突写入起点行（不带租约），再通过条件更新抢占租约，避免覆写其他活跃实例的 owner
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

    /** 只看还能活动的检查点，同一会话有多条时取最近更新的。 */
    @Override
    public Optional<RunCheckpoint> activeForSession(String sessionId) {
        return store.queryOne("""
            SELECT * FROM run_checkpoints WHERE session_id = ?
              AND status IN (%s)
            ORDER BY updated_at DESC LIMIT 1
            """.formatted(SqliteStore.ACTIVE_CHECKPOINT_STATUSES), statement -> statement.setString(1, sessionId),
            JdbcRunCheckpointRepository::map, "读取会话检查点失败: " + sessionId);
    }

    @Override
    public Optional<RunCheckpoint> latestForSession(String sessionId) {
        return store.queryOne("""
            SELECT * FROM run_checkpoints WHERE session_id = ?
            ORDER BY updated_at DESC LIMIT 1
            """, statement -> statement.setString(1, sessionId), JdbcRunCheckpointRepository::map,
            "读取会话最新检查点失败: " + sessionId);
    }

    /** 只挑出还能继续执行的检查点，按上次更新时间从早到晚交给恢复流程。 */
    @Override
    public List<RunCheckpoint> resumable() {
        return store.query("""
            SELECT * FROM run_checkpoints WHERE status IN (%s)
            ORDER BY updated_at ASC
            """.formatted(SqliteStore.ACTIVE_CHECKPOINT_STATUSES), JdbcRunCheckpointRepository::map, "读取可恢复检查点失败");
    }

    /** 尝试接管运行，其他实例仍持有有效租约时返回失败。 */
    @Override
    public boolean claimLease(String runId, String owner, Instant now, Duration lease) {
        Instant at = now == null ? Instant.now() : now;
        String canonicalNow = SqliteStore.canonicalInstant(at);
        String canonicalExpiry = SqliteStore.canonicalInstant(RunCheckpoint.leaseExpiry(at, lease));
        // 让数据库在改持有者的同一步检查是否空闲或过期，不能先查再抢。
        int updated = store.update("""
            UPDATE run_checkpoints
               SET owner = ?, lease_expires_at = ?, heartbeat_at = ?, updated_at = ?
             WHERE run_id = ?
               AND (owner IS NULL OR owner = ? OR lease_expires_at IS NULL OR lease_expires_at <= ?)
            """, statement -> {
            statement.setString(1, owner);
            statement.setString(2, canonicalExpiry);
            statement.setString(3, canonicalNow);
            statement.setString(4, canonicalNow);
            statement.setString(5, runId);
            statement.setString(6, owner);
            statement.setString(7, canonicalNow);
        }, "抢占运行租约失败: " + runId);
        return updated > 0;
    }

    /** 正在执行的实例定期续租，告诉其他实例这轮任务仍有人负责。 */
    @Override
    public boolean renewLease(String runId, String owner, Instant now, Duration lease) {
        Instant at = now == null ? Instant.now() : now;
        String canonicalNow = SqliteStore.canonicalInstant(at);
        // 更新时还得对上持有者，旧实例迟到的心跳不能延长新实例的租约。
        int updated = store.update("""
            UPDATE run_checkpoints SET lease_expires_at = ?, heartbeat_at = ?, updated_at = ?
             WHERE run_id = ? AND owner = ?
            """, statement -> {
            statement.setString(1, SqliteStore.canonicalInstant(RunCheckpoint.leaseExpiry(at, lease)));
            statement.setString(2, canonicalNow);
            statement.setString(3, canonicalNow);
            statement.setString(4, runId);
            statement.setString(5, owner);
        }, "续租运行检查点失败: " + runId);
        return updated > 0;
    }

    /** 只允许当前持有者结束运行，同时清掉持有者和到期时间。 */
    @Override
    public void releaseLease(String runId, String owner, String status, Instant now) {
        Instant at = now == null ? Instant.now() : now;
        store.update("""
            UPDATE run_checkpoints SET status = ?, owner = NULL, lease_expires_at = NULL,
                   updated_at = ? WHERE run_id = ? AND owner = ?
            """, statement -> {
            statement.setString(1, status == null ? RunCheckpoint.STATUS_COMPLETED : status);
            statement.setString(2, SqliteStore.canonicalInstant(at));
            statement.setString(3, runId);
            statement.setString(4, owner);
        }, "释放运行租约失败: " + runId);
    }

    /** 新一轮接手后把同一会话旧的暂停、中断记录标为已替代，免得重启时重复恢复。 */
    @Override
    public int retirePriorForSession(String sessionId, String activeRunId) {
        return store.update("""
            UPDATE run_checkpoints
               SET status = ?, owner = NULL, lease_expires_at = NULL
             WHERE session_id = ? AND run_id <> ? AND status IN ('INTERRUPTED', 'PAUSED')
            """, statement -> {
            statement.setString(1, RunCheckpoint.STATUS_SUPERSEDED);
            statement.setString(2, sessionId);
            statement.setString(3, activeRunId);
        }, "收敛会话历史中断检查点失败: " + sessionId);
    }

    @Override
    public int deleteBySession(String sessionId) {
        return store.update("DELETE FROM run_checkpoints WHERE session_id = ?",
            statement -> statement.setString(1, sessionId), "删除会话检查点失败: " + sessionId);
    }

    /** 普通保存和首次登记共用同一组字段，区别在于要不要直接写入租约。 */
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
        // 首次登记先留空，只有后续抢占成功才写上真正的持有者。
        statement.setString(10, includeLease ? checkpoint.owner() : null);
        statement.setString(11, includeLease ? SqliteStore.canonicalInstant(checkpoint.leaseExpiresAt()) : null);
        statement.setString(12, SqliteStore.canonicalInstant(checkpoint.heartbeatAt()));
        statement.setString(13, SqliteStore.canonicalInstant(checkpoint.updatedAt()));
        // 续跑还需要原来的模式、技能以及哪些工具暂时没执行。
        statement.setString(14, checkpoint.executionMode());
        statement.setString(15, checkpoint.skill());
        statement.setString(16, checkpoint.journalGroupId());
        statement.setString(17, encodeTools(checkpoint.deferredTools()));
    }

    /** 读回检查点时连同上次执行的上下文一起恢复，避免接着跑时换了模式。 */
    private static RunCheckpoint map(ResultSet rows) throws SQLException {
        return new RunCheckpoint(rows.getString("run_id"), rows.getString("session_id"), rows.getString("phase"),
            rows.getInt("step"), rows.getString("last_tool_call_id"), rows.getString("last_successful_step"),
            rows.getString("next_action"), rows.getString("workspace"), rows.getString("status"),
            rows.getString("owner"), parseInstant(rows.getString("lease_expires_at")),
            parseInstant(rows.getString("heartbeat_at")), parseInstant(rows.getString("updated_at")),
            rows.getString("execution_mode"), rows.getString("skill"), rows.getString("journal_group_id"),
            decodeTools(rows.getString("deferred_tools")));
    }

    /** 工具名按列表顺序保存，名字里的引号和反斜杠要单独转义。 */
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

    /** 线性扫描解析延迟工具名 JSON 数组，避免引入正则或额外 ObjectMapper 依赖 */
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
        // 只收集引号里的字符，工具名中间即使有逗号也不拆开。
        for (int i = 1; i < trimmed.length() - 1; i++) {
            char ch = trimmed.charAt(i);
            if (!inString && ch != '"') continue;
            if (!inString) {
                inString = true;
                current.setLength(0);
                continue;
            }
            // 反斜杠后的引号属于名字本身，不能当成这一项的结尾。
            if (escaped) {
                current.append(ch);
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (ch == '"') {
                inString = false;
                appendNonEmpty(out, current);
                continue;
            }
            current.append(ch);
        }
        return List.copyOf(out);
    }

    private static void appendNonEmpty(List<String> out, StringBuilder current) {
        String item = current.toString().strip();
        if (!item.isEmpty()) out.add(item);
    }

    private static Instant parseInstant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
