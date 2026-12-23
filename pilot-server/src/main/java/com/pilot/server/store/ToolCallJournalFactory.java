package com.pilot.server.store;

import java.nio.file.Path;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.ObjectMapper;

/**
 * 按会话工作区创建工具调用幂等账本：需绑定工作区根路径核对文件现状，内存模式退化为空实现
 */
@Component
public class ToolCallJournalFactory {

    private final ObjectProvider<SqliteStore> store; // 延迟解析的 SQLite 存储提供者（内存模式下为空）
    private final ObjectMapper mapper; // 路径与检查项 JSON 编解码器
    private final StorageHealthService storageHealth; // 存储健康降级上报器

    public ToolCallJournalFactory(ObjectProvider<SqliteStore> store, ObjectMapper mapper,
        StorageHealthService storageHealth) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.storageHealth = Checks.isNotNull(storageHealth, "storageHealth 不能为空");
    }

    /** 删除会话时清理其幂等账本与观察分片；无持久化存储时直接返回 0 */
    public int deleteSession(String sessionId) {
        SqliteStore sqlite = store.getIfAvailable();
        if (sqlite == null) {
            return 0;
        }
        return new JdbcToolCallJournal(sqlite, mapper, sessionId, null, storageHealth).deleteBySession(sessionId);
    }

    public ToolCallJournal forWorkspace(String sessionId, Path workspace) {
        return forWorkspace(sessionId, workspace, List.of());
    }

    /** 多根工作区入口：附加根与主工作区同级参与文件路径归属校验 */
    public ToolCallJournal forWorkspace(String sessionId, Path workspace, List<Path> extraRoots) {
        SqliteStore sqlite = store.getIfAvailable();
        if (sqlite == null || workspace == null) {
            return ToolCallJournal.none();
        }
        return new JdbcToolCallJournal(sqlite, mapper, sessionId, workspace, storageHealth, extraRoots);
    }
}
