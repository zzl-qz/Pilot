package com.pilot.server.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import lombok.extern.slf4j.Slf4j;

/**
 * SQLite 运维与保留期辅助查询：封装历史提交账本、校验待写标记、事件清理、可恢复 ID 查询与 WAL 截断
 */
@Slf4j
final class SqliteStoreMaintenance {

    private SqliteStoreMaintenance() {
    }

    static Optional<String> historyCommit(SqliteStore store, String operationId) {
        return store.queryOne("SELECT result FROM history_commits WHERE operation_id = ?",
            statement -> statement.setString(1, operationId), rows -> rows.getString(1), "读取历史操作提交记录失败");
    }

    /** 记住这次历史操作的结果，重启后可以据此判断哪些操作已经提交。 */
    static void commitHistoryOperation(SqliteStore store, String operationId, String result) {
        store.update("INSERT INTO history_commits(operation_id, result) VALUES (?, ?)", statement -> {
            statement.setString(1, operationId);
            statement.setString(2, result);
        }, "保存历史操作提交记录失败");
    }

    static boolean validationPending(SqliteStore store, String sessionId) {
        return store.queryOne("SELECT 1 FROM validation_pending WHERE session_id = ?",
            statement -> statement.setString(1, sessionId), rows -> true, "读取校验证据待写入状态失败").isPresent();
    }

    static List<String> pendingValidationSessions(SqliteStore store) {
        return store.query("SELECT session_id FROM validation_pending", rows -> rows.getString(1), "读取校验证据待写入状态失败");
    }

    static void setValidationPending(SqliteStore store, String sessionId, boolean pending) {
        String sql = pending ? "INSERT OR IGNORE INTO validation_pending(session_id) VALUES (?)"
            : "DELETE FROM validation_pending WHERE session_id = ?";
        store.update(sql, statement -> statement.setString(1, sessionId), "更新校验证据待写入状态失败");
    }

    /** 删除早于 cutoff 且不属于活跃/保护会话的历史事件，并同步递增受影响会话的 history_revision */
    static int deleteEventsBefore(SqliteStore store, Instant cutoff, Set<String> liveSessions) {
        String timestamp = SqliteStore.canonicalInstant(cutoff);
        String excludeLive = liveSessions.isEmpty() ? ""
            : " AND session_id NOT IN (" + String.join(",", Collections.nCopies(liveSessions.size(), "?")) + ")";
        // 删除时同时排除内存里仍在运行的会话和库里还有机会恢复的检查点。
        return store.transaction(() -> {
            try (Connection connection = store.open();
                PreparedStatement statement = connection.prepareStatement("DELETE FROM events WHERE created_at < ? "
                    + "AND NOT EXISTS (SELECT 1 FROM run_checkpoints c WHERE c.session_id = events.session_id "
                    + "AND (c.status IN ('RUNNING', 'PAUSED') OR (c.status = 'INTERRUPTED' AND c.updated_at >= ?)))"
                    + excludeLive + " RETURNING session_id")) {
                statement.setString(1, timestamp);
                statement.setString(2, timestamp);
                int parameter = 3;
                for (String session : liveSessions) {
                    statement.setString(parameter++, session);
                }
                // 根据实际删掉的事件记录受影响的会话，不能只看原定的截止时间。
                Set<String> changed = new HashSet<>();
                int removed;
                try (ResultSet rows = statement.executeQuery()) {
                    removed = collectDeletedSessions(rows, changed);
                }
                // 一次清理无论删了多少条，同一会话的历史版本只加一次。
                for (String session : changed) {
                    store.exec(connection, "UPDATE sessions SET history_revision = history_revision + 1 WHERE id = ?",
                        update -> update.setString(1, session));
                }
                return removed;
            } catch (SQLException e) {
                throw new IllegalStateException("清理历史事件失败", e);
            }
        });
    }

    /** 每删一条事件就计一次数，会话编号则只需要保留一份。 */
    private static int collectDeletedSessions(ResultSet rows, Set<String> changed) throws SQLException {
        int removed = 0;
        while (rows.next()) {
            changed.add(rows.getString(1));
            removed++;
        }
        return removed;
    }

    /** 中断的任务可以按时间限制保留范围，正在运行或暂停的任务不受这个截止时间影响。 */
    static Set<String> recoverableIds(SqliteStore store, String column, Instant interruptedNotBefore, String failure) {
        if (interruptedNotBefore == null) {
            return Set.copyOf(store.query("SELECT DISTINCT " + column + " FROM run_checkpoints WHERE status IN ("
                + SqliteStore.ACTIVE_CHECKPOINT_STATUSES + ")", rows -> rows.getString(1), failure));
        }
        String cutoff = SqliteStore.canonicalInstant(interruptedNotBefore);
        return Set.copyOf(store.query("SELECT DISTINCT " + column
            + " FROM run_checkpoints WHERE status IN ('RUNNING', 'PAUSED') OR (status = 'INTERRUPTED' AND updated_at >= ?)",
            statement -> statement.setString(1, cutoff), rows -> rows.getString(1), failure));
    }

    /** 查询 events 表中仍存在引用的所有运行 ID 与会话 ID */
    static SqliteStore.EventReferences retainedEventReferences(SqliteStore store) {
        Set<String> runs = new HashSet<>();
        Set<String> sessions = new HashSet<>();
        try (Connection connection = store.open(); Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("SELECT DISTINCT session_id, run_id FROM events")) {
            while (rows.next()) {
                sessions.add(rows.getString(1));
                runs.add(rows.getString(2));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取保留事件引用失败", e);
        }
        return new SqliteStore.EventReferences(Set.copyOf(runs), Set.copyOf(sessions));
    }

    /** 收缩 WAL 文件：删除大量行后截断日志，避免磁盘占用只涨不落 */
    static void checkpoint(SqliteStore store) {
        try (Connection connection = store.open(); Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            if (rows.next() && rows.getInt(1) != 0) {
                log.debug("WAL checkpoint 存在并发读者未完全截断（busy={}, log={}, checkpointed={}）", rows.getInt(1),
                    rows.getInt(2), rows.getInt(3));
            }
        } catch (SQLException e) {
            log.debug("WAL checkpoint 失败（不影响使用）", e);
        }
    }
}
