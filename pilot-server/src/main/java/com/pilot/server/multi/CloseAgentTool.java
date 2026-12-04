package com.pilot.server.multi;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.kit.schema.Param;

/**
 * {@code close_agent}：停止运行中的子代理或关闭不再需要的子代理（可选丢弃其未合入 Worktree）。
 */
public final class CloseAgentTool extends BoundTool<CloseAgentTool.Args> {
    public record Args(@Param(required = true, name = "agent_id", desc = "要中止或关闭的子代理 ID") String agentId,
        @Param(required = false, name = "discard_worktree",
            desc = "是否同时丢弃该子代理尚未合入的 Worktree 分支（默认 false，保留有改动的分支供用户审阅）") boolean discardWorktree) {
    }

    private final SubagentService service;
    private final String parentSessionId;

    public CloseAgentTool(SubagentService service, String parentSessionId) {
        super(ToolNames.CLOSE_AGENT, Args.class);
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.parentSessionId = Objects.requireNonNull(parentSessionId, "parentSessionId must not be null");
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        return !parseBool(args == null ? null : args.get("discard_worktree"));
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    @Override
    protected ToolResult executeResult(Args args) {
        return service.closeAgent(parentSessionId, args.agentId(), args.discardWorktree());
    }

    private static boolean parseBool(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value == null) {
            return false;
        }
        String text = String.valueOf(value).strip().toLowerCase(Locale.ROOT);
        return "true".equals(text) || "1".equals(text);
    }
}
