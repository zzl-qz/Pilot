package com.pilot.core.event;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.kit.util.Checks;

/**
 * 子代理开始工作。子代理有独立上下文，只把最终结论回传给父代理。
 *
 * @param agentId 子代理标识，同一父 run 内唯一
 * @param task    派给它的任务描述
 * @param name    给人看的简短名字（如「统计 Java 文件」）；没起名时为 null，序列化时省略，界面会从任务里推一个
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SubagentStarted(String agentId, String task, String name, String childSessionId, String role, String mode,
    String isolation, String worktreeBranch, Boolean background, List<String> ownedPaths) implements SessionEvent {
    public SubagentStarted {
        Checks.isTrue(!(agentId == null || agentId.isBlank()),
            () -> new IllegalArgumentException("agentId must not be blank"));
        task = task == null ? "" : task;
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
