package com.pilot.server.store;

import java.util.Map;
import java.util.Optional;

/**
 * 应用级键值对设置存储：持久化进程重启后仍需保留的用户配置
 */
public interface SettingsStore {

    Optional<String> find(String key);

    void save(String key, String value);

    /** 原子保存全部键值，任一项失败则保持原存储状态不变 */
    void saveAll(Map<String, String> values);
}
