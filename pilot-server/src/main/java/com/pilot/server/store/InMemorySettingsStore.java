package com.pilot.server.store;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 进程内设置存储（用于 pilot.store=memory 与测试）：
 * 写入时整表重建不可变快照再原子替换引用，避免并发读者看到半更新状态
 */
public class InMemorySettingsStore implements SettingsStore {

    private volatile Map<String, String> values = Map.of(); // 当前不可变配置快照

    @Override
    public Optional<String> find(String key) {
        return Optional.ofNullable(values.get(key));
    }

    @Override
    public synchronized void save(String key, String value) {
        saveAll(Map.of(key, value));
    }

    /** 在副本上合并这一批设置，全部有效后再让读者看到新值。 */
    @Override
    public synchronized void saveAll(Map<String, String> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        Map<String, String> next = new HashMap<>(values);
        next.putAll(updates);
        // Map.copyOf 拒绝 null 键值，异常时直接抛出且保持原快照不变
        values = Map.copyOf(next);
    }
}
