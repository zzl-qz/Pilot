package com.pilot.server.run;

import java.util.LinkedHashMap;
import java.util.Map;

import com.pilot.server.api.StructuredConflict;

/**
 * 工作区正被占用时，随 HTTP 409 一起返回冲突信息，方便用户找到占用者。
 */
public class WorkspaceBusyException extends IllegalStateException implements StructuredConflict {

    private final RunStarter.WorkspaceConflict conflict; // 结构化冲突上下文详情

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

    /** 把占用方和工作区单独交给界面，用户可以直接去找冲突的会话。 */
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
