package com.pilot.server.store;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 按会话持久化的用户排队与引导消息仓储，支持 SQLite 落盘与进程内内存模式
 */
public class QueuedMessageRepository {

    private final SqliteStore store; // SQLite 持久化底层（内存模式下为 null）
    private final ConcurrentMap<String, List<String>> memory = new ConcurrentHashMap<>(); // 内存模式各会话排队内容
    private final Set<String> held = ConcurrentHashMap.newKeySet(); // 内存模式被手动暂停的会话集合

    public QueuedMessageRepository(SqliteStore store) {
        this.store = store;
    }

    public QueuedMessageRepository() {
        this.store = null;
    }

    public List<String> load(String sessionId) {
        if (store == null) {
            return memory.getOrDefault(sessionId, List.of());
        }
        return store.query("SELECT content FROM queued_messages WHERE session_id = ? ORDER BY position",
            statement -> statement.setString(1, sessionId), rows -> rows.getString(1), "读取排队消息失败");
    }

    public void save(String sessionId, List<String> messages) {
        saveAll(Map.of(sessionId, messages));
    }

    /** 查询会话队列是否处于手动暂停状态（暂停仅阻断自动开始下一条，不影响当前运行） */
    public boolean held(String sessionId) {
        if (store == null) {
            return held.contains(sessionId);
        }
        return store
            .queryOne("SELECT held FROM queue_holds WHERE session_id = ?",
                statement -> statement.setString(1, sessionId), rows -> rows.getInt(1) != 0, "读取队列暂停状态失败")
            .orElse(false);
    }

    public void setHeld(String sessionId, boolean value) {
        if (store == null) {
            if (value) {
                held.add(sessionId);
            } else {
                held.remove(sessionId);
            }
            return;
        }
        if (value) {
            store.update(
                "INSERT INTO queue_holds(session_id, held) VALUES (?, 1) ON CONFLICT(session_id) DO UPDATE SET held = 1",
                statement -> statement.setString(1, sessionId), "保存队列暂停状态失败");
        } else {
            store.update("DELETE FROM queue_holds WHERE session_id = ?", statement -> statement.setString(1, sessionId),
                "清理队列暂停状态失败");
        }
    }

    /** 删除会话时清理暂停状态（队列行本身由 save(sessionId, List.of()) 清理） */
    public void clearHold(String sessionId) {
        setHeld(sessionId, false);
        held.remove(sessionId);
    }

    /** 在同一事务内原子更新多组队列（如普通队列与引导队列互移），任一步失败整体回滚 */
    public synchronized void saveAll(Map<String, List<String>> queues) {
        if (store == null) {
            queues.forEach((id, values) -> memory.put(id, List.copyOf(values)));
            return;
        }
        store.inTransaction(connection -> {
            for (Map.Entry<String, List<String>> entry : queues.entrySet()) {
                String sessionId = entry.getKey();
                List<String> messages = entry.getValue();
                List<SqliteStore.Binder> rows = new ArrayList<>(messages.size());
                for (int position = 0; position < messages.size(); position++) {
                    String content = messages.get(position);
                    int index = position;
                    rows.add(statement -> {
                        statement.setString(1, sessionId);
                        statement.setInt(2, index);
                        statement.setString(3, content);
                    });
                }
                store.exec(connection, "DELETE FROM queued_messages WHERE session_id = ?",
                    statement -> statement.setString(1, sessionId));
                store.batch(connection, "INSERT INTO queued_messages(session_id, position, content) VALUES (?, ?, ?)",
                    rows);
            }
        }, "保存排队消息失败");
    }
}
