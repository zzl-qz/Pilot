package com.pilot.server.multi;

import java.util.Locale;
import java.util.Map;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * {@code close_agent}：停止运行中的子代理或关闭不再需要的子代理（可选丢弃未合入 Worktree）。
 */
@ToolMeta(name = ToolNames.CLOSE_AGENT, readOnly = true)
public class CloseAgentTool extends BoundTool<CloseAgentTool.Args> {

    public record Args(@Param(required = true, name = "agent_id", desc = "要中止或关闭的子代理 ID") String agentId,
        @Param(required = false, name = "discard_worktree",
            desc = "是否同时丢弃该子代理尚未合入的 Worktree 分支（默认 false，保留有改动的分支供用户审阅）") boolean discardWorktree) {
    }

    private final SubagentService service; // 子代理生命周期服务
    private final String parentSessionId; // 父会话 ID

    public CloseAgentTool(SubagentService service, String parentSessionId) {
        super(Args.class);
        this.service = Checks.isNotNull(service, "service 不能为空");
        this.parentSessionId = Checks.isNotNull(parentSessionId, "parentSessionId 不能为空");
    }

    /** 只停下子代理按只读处理，连同未合入的改动一起丢弃就得走写入检查。 */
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

    /** 判断权限时参数还没绑定到 Args，也要认得字符串形式的开关。 */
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
