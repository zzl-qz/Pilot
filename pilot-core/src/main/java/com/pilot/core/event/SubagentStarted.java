package com.pilot.core.event;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.List;

/**
 * 子代理启动事件（子代理在独立上下文执行，仅将最终结论回传父代理）
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SubagentStarted(
        String agentId,
        String task,
        String name,
        String childSessionId,
        String role,
        String mode,
        String isolation,
        String worktreeBranch,
        Boolean background,
        List<String> ownedPaths) implements SessionEvent {

    public SubagentStarted {
        Checks.isNotBlank(agentId, "agentId 不能为空");
        task = Copies.text(task);
        name = blankToNull(name);
        childSessionId = blankToNull(childSessionId);
        role = blankToNull(role);
        mode = blankToNull(mode);
        isolation = blankToNull(isolation);
        worktreeBranch = blankToNull(worktreeBranch);
        ownedPaths = ownedPaths == null || ownedPaths.isEmpty() ? null : List.copyOf(ownedPaths);
    }

    public SubagentStarted(String agentId, String task) {
        this(agentId, task, null, null, null, null, null, null, null, null);
    }

    public SubagentStarted(String agentId, String task, String name) {
        this(agentId, task, name, null, null, null, null, null, null, null);
    }

    public SubagentStarted(String agentId, String task, String name, String childSessionId, String role, String mode,
            String isolation, String worktreeBranch, Boolean background) {
        this(agentId, task, name, childSessionId, role, mode, isolation, worktreeBranch, background, null);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    @Override
    public EventType type() {
        return EventType.SUBAGENT_STARTED;
    }
}
