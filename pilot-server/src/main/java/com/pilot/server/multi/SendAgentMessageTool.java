package com.pilot.server.multi;

import java.util.Map;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * {@code send_agent_message}：向已有子代理发送追问/返工消息或向运行中后台子代理实时纠偏。
 */
@ToolMeta(name = ToolNames.SEND_AGENT_MESSAGE)
public class SendAgentMessageTool extends BoundTool<SendAgentMessageTool.Args> {

    public record Args(
        @Param(required = true, name = "agent_id", desc = "目标子代理 ID（由 spawn_agent 返回，如 agent_1a2b3c4d）") String agentId,
        @Param(required = true, desc = "追加问题、返工指令或实时纠偏内容") String message, @Param(required = false, name = "wait",
            desc = "是否同步等待子代理完成并返回最新结果；对空闲子代理默认 true，对运行中后台子代理默认 false") Boolean waitForReply) {
    }

    private final SubagentService service; // 子代理消息与续跑服务
    private final SubagentService.RunContext context; // 当前父运行上下文

    public SendAgentMessageTool(SubagentService service, SubagentService.RunContext context) {
        super(Args.class);
        this.service = Checks.isNotNull(service, "service 不能为空");
        this.context = Checks.isNotNull(context, "context 不能为空");
    }

    /** 一条消息就可能让子代理继续改文件，所以要按接收方的模式判断写权限。 */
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
    public String execute(Args args) {
        return executeResult(args).text();
    }

    /** 默认让正在忙的子代理接着跑，发给空闲子代理时则等这轮回复。 */
    @Override
    protected ToolResult executeResult(Args args) {
        boolean running =
            service.detail(context.parentSessionId(), args.agentId()).map(d -> d.agent().live()).orElse(false);
        boolean wait = args.waitForReply() != null ? args.waitForReply() : !running;
        return service.sendMessage(context, args.agentId(), args.message(), wait);
    }
}
