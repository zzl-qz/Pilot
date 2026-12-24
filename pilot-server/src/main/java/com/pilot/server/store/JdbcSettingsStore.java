package com.pilot.server.store;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.pilot.kit.util.Checks;

/**
 * SQLite 版应用设置存储，与其他持久化表共用同一数据库文件
 */
public class JdbcSettingsStore implements SettingsStore {

    private static final String UPSERT_SQL =
        "INSERT INTO settings (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value";

    private final SqliteStore store; // SQLite 持久化底层

    public JdbcSettingsStore(SqliteStore store) {
        this.store = Checks.isNotNull(store, "store 不能为空");
    }

    @Override
    public Optional<String> find(String key) {
        return store.queryOne("SELECT value FROM settings WHERE key = ?", statement -> statement.setString(1, key),
            rows -> rows.getString(1), "读取设置失败: " + key);
    }

    @Override
    public void save(String key, String value) {
        saveAll(Map.of(key, value));
    }

    /** 在同一事务内批量写入全部键值（复用 BEGIN IMMEDIATE 与 BUSY 重试），任一条失败整体回滚 */
    @Override
    public void saveAll(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        List<SqliteStore.Binder> binders = new ArrayList<>(values.size());
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            binders.add(statement -> {
                statement.setString(1, key);
                statement.setString(2, value);
            });
        }
        // 这批设置要么全部生效，要么全部保留旧值，不能只换了模型地址却没换密钥。
        store.inTransaction(connection -> {
            store.batch(connection, UPSERT_SQL, binders);
        }, "批量保存设置失败");
    }
}
