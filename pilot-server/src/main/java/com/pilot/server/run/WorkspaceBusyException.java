package com.pilot.server.run;

import java.util.LinkedHashMap;
import java.util.Map;

import com.pilot.server.api.StructuredConflict;

/**
 * 工作区写锁冲突：另一会话或独占操作正占着同一/重叠物理目录，返回结构化 409 供前端一键切 worktree、协同并行、排队或改 plan。
 */
public final class WorkspaceBusyException extends IllegalStateException implements StructuredConflict {
    private final RunStarter.WorkspaceConflict conflict;

    public WorkspaceBusyException(RunStarter.WorkspaceConflict conflict) {
        super(conflict == null ? "工作区正被其他会话写入" : conflict.message());
        this.conflict = conflict;
    }

    public RunStarter.WorkspaceConflict conflict() {
        return conflict;
    }

    @Override
    public String code() {
        return conflict == null ? RunStarter.WorkspaceConflict.CODE : conflict.code();
    }

    @Override
    public Map<String, Object> fields() {
        if (conflict == null) {
            return Map.of();
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("occupantSessionId", conflict.occupantSessionId());
        map.put("occupantSessionTitle", conflict.occupantSessionTitle());
        map.put("occupantRunId", conflict.occupantRunId());
        map.put("workspace", conflict.workspace());
        map.put("gitRepository", conflict.gitRepository());
        map.put("operation", conflict.operation());
        return map;
    }
}
