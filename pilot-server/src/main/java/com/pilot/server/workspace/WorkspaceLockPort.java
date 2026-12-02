package com.pilot.server.workspace;

import java.nio.file.Path;
import java.util.Optional;

/**
 * 工作区独占写锁端口：供 {@link ChangeController} 等工作区层接口在执行人工 Git 写操作前
 * 互斥占位，而无需反向依赖 {@code com.pilot.server.run} 包。
 */
public interface WorkspaceLockPort {
    default boolean lockWorkspace(String operationId, Path workspace) {
        return true;
    }

    default void abandon(String runId) {
    }

    default Optional<String> workspaceOccupant(Path workspace) {
        return Optional.empty();
    }
}
