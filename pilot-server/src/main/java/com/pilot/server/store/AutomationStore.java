package com.pilot.server.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;

/**
 * 自动化配置、模板与投递记录共用的乐观锁版本化存储，支持 SQLite 持久化与进程内内存回退
 */
@Component
public class AutomationStore {

    /** 带乐观锁版本号的通用文档条目 */
    public record Document(String id, long version, String payload) {
    }

    private final SqliteStore store; // SQLite 持久化底层（内存模式下为 null）
    private final Map<String, Map<String, Document>> memory = new HashMap<>(); // 内存模式按 kind 隔离的文档表

    @Autowired
    public AutomationStore(ObjectProvider<SqliteStore> provider) {
        this(Checks.isNotNull(provider, "provider 不能为空").getIfAvailable());
    }

    public AutomationStore(SqliteStore store) {
        this.store = store;
    }

    public synchronized List<Document> list(String kind) {
        if (store == null) {
            return List.copyOf(memory.getOrDefault(kind, Map.of()).values());
        }
        return store.query("SELECT * FROM automation_documents WHERE kind=? ORDER BY id", q -> q.setString(1, kind),
            AutomationStore::mapRow, "读取自动化记录失败");
    }

    /** 按 ID 字面前缀读取文档，避免将无关会话的全部历史加载到内存 */
    public synchronized List<Document> list(String kind, String prefix) {
        Checks.isNotNull(prefix, "prefix 不能为空");
        if (store == null) {
            return memory.getOrDefault(kind, Map.of()).values().stream()
                .filter(document -> document.id().startsWith(prefix)).sorted(Comparator.comparing(Document::id))
                .toList();
        }
        // SQLite GLOB 区分大小写，转义元字符以确保与 String.startsWith 字面语义一致
        String pattern = prefix.replace("[", "[[]").replace("*", "[*]").replace("?", "[?]") + "*";
        return store.query("SELECT * FROM automation_documents WHERE kind=? AND id GLOB ? ORDER BY id", q -> {
            q.setString(1, kind);
            q.setString(2, pattern);
        }, AutomationStore::mapRow, "读取自动化记录失败");
    }

    /** 预筛处于待投递或重试中的通知候选记录（具体开放态仍由服务层复核） */
    public synchronized List<Document> deliveryCandidates() {
        if (store == null) {
            return list("delivery");
        }
        return store.query(
            "SELECT * FROM automation_documents WHERE kind='delivery' AND json_extract(payload,'$.state') IN ('PENDING','RETRY','SENDING') ORDER BY rowid",
            AutomationStore::mapRow, "读取待投递通知失败");
    }

    /** 取最近插入的几条记录，内存和数据库都按新增顺序倒着读。 */
    public synchronized List<Document> latest(String kind, int limit) {
        if (store == null) {
            List<Document> rows = new ArrayList<>(list(kind));
            Collections.reverse(rows);
            return rows.stream().limit(limit).toList();
        }
        return store.query("SELECT * FROM automation_documents WHERE kind=? ORDER BY rowid DESC LIMIT ?", q -> {
            q.setString(1, kind);
            q.setInt(2, limit);
        }, AutomationStore::mapRow, "读取最新记录失败");
    }

    /** 编号只在各自的记录类型里查，避免不同类型的同名记录混在一起。 */
    public synchronized Optional<Document> get(String kind, String id) {
        if (store == null) {
            return Optional.ofNullable(memory.getOrDefault(kind, Map.of()).get(id));
        }
        return store.queryOne("SELECT * FROM automation_documents WHERE kind=? AND id=?", q -> {
            q.setString(1, kind);
            q.setString(2, id);
        }, AutomationStore::mapRow, "读取自动化记录失败");
    }

    /** 按期望版本执行 CAS 写入（expected 为 0 表示仅新建，正数表示版本匹配时更新） */
    public synchronized boolean put(String kind, String id, long expected, String payload) {
        Document next = new Document(id, expected + 1, payload);
        if (store == null) {
            Map<String, Document> bucket = memory.computeIfAbsent(kind, key -> new LinkedHashMap<>());
            Document old = bucket.get(id);
            // 期望版本为零表示只能新增，其他值必须和现有版本一致。
            if (expected == 0 ? old != null : old == null || old.version() != expected) {
                return false;
            }
            bucket.put(id, next);
            return true;
        }
        // 两个请求同时新增同一个编号时，只让先写入的那一个成功。
        if (expected == 0) {
            return store.update("INSERT OR IGNORE INTO automation_documents(kind,id,version,payload) VALUES (?,?,1,?)",
                q -> {
                    q.setString(1, kind);
                    q.setString(2, id);
                    q.setString(3, payload);
                }, "保存自动化记录失败") == 1;
        }
        // 直接在更新语句里核对旧版本，查完到落笔之间也可能有别人写入。
        return store.update("UPDATE automation_documents SET version=?,payload=? WHERE kind=? AND id=? AND version=?",
            q -> {
                q.setLong(1, expected + 1);
                q.setString(2, payload);
                q.setString(3, kind);
                q.setString(4, id);
                q.setLong(5, expected);
            }, "更新自动化记录失败") == 1;
    }

    /** 按期望版本执行 CAS 删除，版本不匹配返回 false */
    public synchronized boolean delete(String kind, String id, long version) {
        if (store == null) {
            Document old = get(kind, id).orElse(null);
            return old != null && old.version() == version && memory.get(kind).remove(id, old);
        }
        return store.update("DELETE FROM automation_documents WHERE kind=? AND id=? AND version=?", q -> {
            q.setString(1, kind);
            q.setString(2, id);
            q.setLong(3, version);
        }, "删除自动化记录失败") == 1;
    }

    private static Document mapRow(ResultSet rows) throws SQLException {
        return new Document(rows.getString("id"), rows.getLong("version"), rows.getString("payload"));
    }
}
