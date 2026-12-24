package com.pilot.server.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import com.pilot.core.session.model.InterruptedRun;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.kit.util.Checks;

/**
 * SQLite 版运行记录仓储：记录运行起止状态并支持重启时的原子中断收敛
 */
public class JdbcRunRepository implements RunRepository {

    private final SqliteStore store; // SQLite 持久化底层

    public JdbcRunRepository(SqliteStore store) {
        this.store = Checks.isNotNull(store, "store 不能为空");
    }

    /** 运行重新进入执行状态时，清掉上次留下的结束时间。 */
    @Override
    public void started(String runId, String sessionId, Instant at) {
        store.update(
            "INSERT OR REPLACE INTO runs (id, session_id, status, started_at, finished_at) VALUES (?, ?, 'RUNNING', ?, NULL)",
            statement -> {
                statement.setString(1, runId);
                statement.setString(2, sessionId);
                statement.setString(3, SqliteStore.canonicalInstant(at));
            }, "记录运行开始失败: " + runId);
    }

    @Override
    public void finished(String runId, String status, Instant at) {
        store.update("UPDATE runs SET status = ?, finished_at = ? WHERE id = ?", statement -> {
            statement.setString(1, status);
            statement.setString(2, SqliteStore.canonicalInstant(at));
            statement.setString(3, runId);
        }, "记录运行结束失败: " + runId);
    }

    @Override
    public List<String> runIdsBySession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        return store.query("SELECT id FROM runs WHERE session_id = ?", statement -> statement.setString(1, sessionId),
            rows -> rows.getString("id"), "查询会话运行记录失败: " + sessionId);
    }

    @Override
    public int deleteBySession(String sessionId) {
        return store.update("DELETE FROM runs WHERE session_id = ?", statement -> statement.setString(1, sessionId),
            "删除运行记录失败: " + sessionId);
    }

    /** 启动恢复时把上次没有正常结束的运行标为中断，同时返回受影响的会话。 */
    @Override
    public List<InterruptedRun> markInterrupted(Instant at) {
        // 原子事务内先查后改，防止并发新启动的 RUNNING 记录被误标为 INTERRUPTED 却遗漏在返回列表中
        String select = "SELECT id, session_id FROM runs WHERE status = 'RUNNING'";
        String update = "UPDATE runs SET status = 'INTERRUPTED', finished_at = ? WHERE status = 'RUNNING'";
        return store.inTransaction(connection -> {
            List<InterruptedRun> interrupted = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(select);
                ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    interrupted.add(new InterruptedRun(rows.getString("id"), rows.getString("session_id")));
                }
            }
            if (interrupted.isEmpty()) {
                return List.of();
            }
            store.exec(connection, update, statement -> statement.setString(1, SqliteStore.canonicalInstant(at)));
            return List.copyOf(interrupted);
        }, "标记中断运行失败");
    }
}
