package com.pilot.server.workspace;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 工作区是否位于 Git 仓库内的判断。
 *
 * <p>快照服务与影子快照存储都要先做同一个判断再调用 {@code git}；规则只留在这里，
 * 避免一处按 16 层祖先查找、另一处忘记上限。
 */
final class WorkspaceGit {
    /** 不跟随过深的目录层级，避免在挂载点或异常路径上无限向上。 */
    private static final int MAX_DEPTH = 16;

    private WorkspaceGit() {
    }

    /** 工作区自身或任一祖先目录含 {@code .git}（文件或目录）即为 Git 仓库内。 */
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
