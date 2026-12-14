package com.pilot.server.store;

import java.nio.file.Path;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.pilot.core.tool.runtime.ToolCallJournal;

import tools.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

/**
 * 按运行的工作区创建幂等账本。
 *
 * <p>账本必须知道工作区才能核对「文件现在还是不是我写的那份」，
 * 所以不能做成全局单例。内存存储模式返回空实现（没有跨重启的账本）。
 */
@Component
@RequiredArgsConstructor
public class ToolCallJournalFactory {
    private final ObjectProvider<SqliteStore> store;
    private final ObjectMapper mapper;
    private final StorageHealthService storageHealth;

    /** 删除会话时清掉其幂等账本；没有持久化存储时什么都不做。 */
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

    /** 多根工作区：附加根参与「文件是否仍是我写的那份」的路径归属校验。 */
    public ToolCallJournal forWorkspace(String sessionId, Path workspace, List<Path> extraRoots) {
        SqliteStore sqlite = store.getIfAvailable();
        if (sqlite == null || workspace == null) {
            return ToolCallJournal.none();
        }
        return new JdbcToolCallJournal(sqlite, mapper, sessionId, workspace, storageHealth, extraRoots);
    }
}
