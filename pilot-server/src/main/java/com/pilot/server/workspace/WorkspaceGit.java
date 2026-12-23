package com.pilot.server.workspace;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 工作区是否位于 Git 仓库内的共享判断（快照服务与影子快照存储复用同一 16 层祖先上限）。
 */
final class WorkspaceGit {

    private static final int MAX_DEPTH = 16; // 向上探测 .git 标记的最大祖先层数

    private WorkspaceGit() {
    }

    /** 工作区自身或任一祖先目录含 .git（文件或目录）即为 Git 仓库内。 */
    static boolean insideGitRepo(Path workspace) {
        Path current = workspace.toAbsolutePath().normalize();
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++, current = current.getParent()) {
            if (Files.exists(current.resolve(".git"))) {
                return true;
            }
        }
        return false;
    }
}
