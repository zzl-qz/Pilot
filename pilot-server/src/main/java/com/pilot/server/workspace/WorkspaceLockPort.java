package com.pilot.server.workspace;

import java.nio.file.Path;
import java.util.Optional;

/**
 * 工作区独占写锁端口：供工作区层控制器在执行人工写操作前互斥占位，避免反向依赖 com.pilot.server.run。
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
