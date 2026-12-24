package com.pilot.server.multi;

import java.util.List;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * {@code wait_agents}：等待一个或多个后台子代理完成并汇总回收结果。
 */
@ToolMeta(name = ToolNames.WAIT_AGENTS, readOnly = true)
public class WaitAgentsTool extends BoundTool.ReadOnly<WaitAgentsTool.Args> {

    public record Args(
        @Param(required = false, name = "agent_ids", desc = "要等待的子代理 ID 列表；留空表示等待当前会话全部运行中的后台子代理") List<
            String> agentIds,
        @Param(required = false, name = "timeout_seconds", min = 1, max = 600, clamp = true,
            desc = "最长等待秒数（默认 240）") Integer timeoutSeconds,
        @Param(required = false, enumValues = {
            "all", "any"}, desc = "all = 等全部完成（默认）；any = 任意一个完成即返回") String mode) {
    }

    private final SubagentService service; // 子代理等待与汇总服务
    private final SubagentService.RunContext context; // 当前父运行上下文

    public WaitAgentsTool(SubagentService service, SubagentService.RunContext context) {
        super(Args.class);
        this.service = Checks.isNotNull(service, "service 不能为空");
        this.context = Checks.isNotNull(context, "context 不能为空");
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    /** 空编号列表交给服务查本会话正在跑的任务，指定 any 时有一个完成就可以返回。 */
    @Override
    protected ToolResult executeResult(Args args) {
        List<String> ids = args.agentIds() == null ? List.of()
            : args.agentIds().stream().filter(s -> s != null && !s.isBlank()).map(String::strip).toList();
        int timeout = args.timeoutSeconds() == null ? 240 : args.timeoutSeconds();
        boolean waitAny = "any".equalsIgnoreCase(args.mode());
        return service.waitAgents(context, ids, timeout, waitAny);
    }
}
