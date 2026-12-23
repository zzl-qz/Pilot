package com.pilot.core.event;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.List;

/**
 * 子代理结束事件，回传结论摘要、结束原因、关联子会话及保留的 Worktree 改动信息
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SubagentFinished(
        String agentId,
        String summary,
        boolean ok,
        String stopReason,
        boolean partial,
        String childSessionId,
        String worktreePath,
        String worktreeBranch,
        List<String> changedFiles) implements SessionEvent {

    public SubagentFinished(String agentId, String summary, boolean ok) {
        this(agentId, summary, ok, ok ? "COMPLETED" : "", false, null, null, null, null);
    }

    public SubagentFinished(String agentId, String summary, boolean ok, String stopReason, boolean partial) {
        this(agentId, summary, ok, stopReason, partial, null, null, null, null);
    }

    public SubagentFinished {
        Checks.isNotBlank(agentId, "agentId 不能为空");
        summary = Copies.text(summary);
        stopReason = Copies.trimmed(stopReason);
        childSessionId = blankToNull(childSessionId);
        worktreePath = blankToNull(worktreePath);
        worktreeBranch = blankToNull(worktreeBranch);
        changedFiles = changedFiles == null || changedFiles.isEmpty() ? null : List.copyOf(changedFiles);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    @Override
    public EventType type() {
        return EventType.SUBAGENT_FINISHED;
    }
}
