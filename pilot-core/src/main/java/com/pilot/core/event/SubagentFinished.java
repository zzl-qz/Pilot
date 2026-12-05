package com.pilot.core.event;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.kit.util.Checks;

/**
 * 子代理结束。
 *
 * @param agentId        子代理标识
 * @param summary        回传给父代理的结论（成功或阶段交付时非空）
 * @param ok             是否正常完成
 * @param stopReason     结束原因码（如 {@code COMPLETED}、{@code MAX_STEPS}、{@code MODEL_ERROR}）；旧数据为空字符串
 * @param partial        未完整走完但已带回可用阶段结论时为 {@code true}
 * @param childSessionId 关联的真实子会话 ID（可为空以兼容旧事件）
 * @param worktreePath   有未合入改动时保留的 Worktree 目录（无改动或非 Worktree 时为 null）
 * @param worktreeBranch 有未合入改动时保留的 Worktree 分支名
 * @param changedFiles   本次子代理改动的文件列表（无改动时为 null，保持旧事件 JSON 精简）
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SubagentFinished(String agentId, String summary, boolean ok, String stopReason, boolean partial,
    String childSessionId, String worktreePath, String worktreeBranch,
    List<String> changedFiles) implements SessionEvent {
    public SubagentFinished(String agentId, String summary, boolean ok) {
        this(agentId, summary, ok, ok ? "COMPLETED" : "", false, null, null, null, null);
    }

    public SubagentFinished(String agentId, String summary, boolean ok, String stopReason, boolean partial) {
        this(agentId, summary, ok, stopReason, partial, null, null, null, null);
    }

    public SubagentFinished {
        Checks.isTrue(!(agentId == null || agentId.isBlank()),
            () -> new IllegalArgumentException("agentId must not be blank"));
        summary = summary == null ? "" : summary;
        stopReason = stopReason == null ? "" : stopReason.strip();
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
