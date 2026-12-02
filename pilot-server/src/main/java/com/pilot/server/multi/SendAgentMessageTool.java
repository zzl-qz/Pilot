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
 * {@code send_agent_message}：向已有子代理发送追问/返工消息或向运行中后台子代理实时纠偏。
 */
public final class SendAgentMessageTool implements Tool {
    private final SubagentService service;
    private final SubagentService.RunContext context;

    public SendAgentMessageTool(SubagentService service, SubagentService.RunContext context) {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.context = Objects.requireNonNull(context, "context must not be null");
    }

    @Override
    public String name() {
        return ToolNames.SEND_AGENT_MESSAGE;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("agent_id", ToolSchemas.string("目标子代理 ID（由 spawn_agent 返回，如 agent_1a2b3c4d）"));
        props.put("message", ToolSchemas.string("追加问题、返工指令或实时纠偏内容"));
        props.put("wait", ToolSchemas.bool("是否同步等待子代理完成并返回最新结果；对空闲子代理默认 true，对运行中后台子代理默认 false"));
        return ToolSchemas.object(props, List.of("agent_id", "message"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        String agentId = args == null ? "" : SubagentSupport.text(args.get("agent_id"));
        if (agentId.isEmpty()) {
            return true;
        }
        return service.detail(context.parentSessionId(), agentId).map(d -> !"write".equals(d.agent().mode()))
            .orElse(true);
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        String agentId = args == null ? "" : SubagentSupport.text(args.get("agent_id"));
        String message = args == null ? "" : SubagentSupport.text(args.get("message"));
        boolean running = service.detail(context.parentSessionId(), agentId).map(d -> d.agent().live()).orElse(false);
        boolean wait = args != null && args.containsKey("wait") ? parseBool(args.get("wait")) : !running;
        return service.sendMessage(context, agentId, message, wait);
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
