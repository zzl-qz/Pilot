package com.pilot.server.schedule;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.ObjectMapper;

/**
 * 定时任务仓储：基于 SQLite 乐观锁版本 CAS 防止到期领取、暂停与取消互相覆盖；无库实例时退化为内存模式供测试使用。
 */
@Component
public class ScheduleRepository {

    private final SqliteStore store; // 可选 SQLite 持久化存储（为 null 时使用内存映射）
    private final ObjectMapper mapper; // 定时任务 JSON 序列化器
    private final Map<String, ScheduledTask> memory = new LinkedHashMap<>(); // 测试用内存表

    @Autowired
    public ScheduleRepository(ObjectProvider<SqliteStore> store, ObjectMapper mapper) {
        this(Checks.isNotNull(store, "store 不能为空").getIfAvailable(), mapper);
    }

    public ScheduleRepository(SqliteStore store, ObjectMapper mapper) {
        this.store = store;
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    public synchronized List<ScheduledTask> list() {
        if (store == null) {
            return List.copyOf(memory.values());
        }
        return store.query("SELECT payload FROM scheduled_tasks ORDER BY rowid DESC", s -> {
        }, r -> mapper.readValue(r.getString(1), ScheduledTask.class), "读取定时任务失败");
    }

    public synchronized Optional<ScheduledTask> find(String id) {
        if (store == null) {
            return Optional.ofNullable(memory.get(id));
        }
        return store.queryOne("SELECT payload FROM scheduled_tasks WHERE id = ?", s -> s.setString(1, id),
            r -> mapper.readValue(r.getString(1), ScheduledTask.class), "读取定时任务失败");
    }

    /** 同一个计划编号只能首次写入，已存在的轮次不能被新数据重置。 */
    public synchronized void insert(ScheduledTask task) {
        Checks.isNotNull(task, "task 不能为空");
        if (store == null) {
            ScheduledTask existing = memory.putIfAbsent(task.id(), task);
            Checks.isTrue(existing == null, () -> new IllegalStateException("计划已存在"));
            return;
        }
        store.update("INSERT INTO scheduled_tasks(id, version, payload) VALUES (?, ?, ?)", s -> {
            s.setString(1, task.id());
            s.setLong(2, task.version());
            s.setString(3, mapper.writeValueAsString(task));
        }, "保存定时任务失败");
    }

    /** 只允许从读到的版本更新到下一版，返回失败说明中途有人先改了计划。 */
    public synchronized boolean replace(ScheduledTask old, ScheduledTask next) {
        Checks.isNotNull(old, "old 不能为空");
        Checks.isNotNull(next, "next 不能为空");
        Checks.isTrue(next.version() == old.version() + 1, "计划版本必须递增");
        if (store == null) {
            return memory.replace(old.id(), old, next);
        }
        return store.update("UPDATE scheduled_tasks SET version = ?, payload = ? WHERE id = ? AND version = ?", s -> {
            s.setLong(1, next.version());
            s.setString(2, mapper.writeValueAsString(next));
            s.setString(3, old.id());
            s.setLong(4, old.version());
        }, "更新定时任务失败") == 1;
    }
}
