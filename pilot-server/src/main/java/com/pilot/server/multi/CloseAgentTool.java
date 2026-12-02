package com.pilot.server.multi;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSchemas;

/**
 * {@code close_agent}：停止运行中的子代理或关闭不再需要的子代理（可选丢弃其未合入 Worktree）。
 */
public final class CloseAgentTool implements Tool {
    private final SubagentService service;
    private final String parentSessionId;

    public CloseAgentTool(SubagentService service, String parentSessionId) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.parentSessionId = Objects.requireNonNull(parentSessionId, "parentSessionId must not be null");
    }

    @Override
    public String name() {
        return ToolNames.CLOSE_AGENT;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("agent_id", ToolSchemas.string("要中止或关闭的子代理 ID"));
        props.put("discard_worktree", ToolSchemas.bool("是否同时丢弃该子代理尚未合入的 Worktree 分支（默认 false，保留有改动的分支供用户审阅）"));
        return ToolSchemas.object(props, List.of("agent_id"));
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
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        String agentId = args == null ? "" : SubagentSupport.text(args.get("agent_id"));
        boolean discard = parseBool(args == null ? null : args.get("discard_worktree"));
        return service.closeAgent(parentSessionId, agentId, discard);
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
