package com.pilot.server.run;

/**
 * 工作区写锁冲突：另一会话或独占操作正占着同一/重叠物理目录，返回结构化 409 供前端一键切 worktree、排队或改 plan。
 */
public final class WorkspaceBusyException extends IllegalStateException {
    private final RunStarter.WorkspaceConflict conflict;

    public WorkspaceBusyException(RunStarter.WorkspaceConflict conflict) {
        super(conflict == null ? "工作区正被其他会话写入" : conflict.message());
        this.conflict = conflict;
    }

    public RunStarter.WorkspaceConflict conflict() {
        return conflict;
    }
}
