package com.pilot.core.tool.command;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * 停止属于当前会话（或指定归属会话）的受管命令进程树
 */
@ToolMeta(name = ToolNames.STOP_COMMAND)
public class StopCommandTool extends BoundTool<StopCommandTool.Args> {

    public record Args(@Param(required = true, desc = "需要停止的命令任务 ID") String taskId, @Param(required = false,
        desc = "可选：该任务所属会话 ID（command_tasks 输出里的会话列）。只在操作不属于当前会话的任务时传；不传就只找当前会话。") String ownerSessionId) {
    }

    private final CommandTaskManager tasks; // 命令任务管理器
    private final String sessionId; // 当前调用所属会话 ID

    public StopCommandTool(CommandTaskManager tasks, String sessionId) {
        super(Args.class);
        this.tasks = Checks.isNotNull(tasks, "命令任务管理器不能为空");
        this.sessionId = Checks.isNotNull(sessionId, "会话 ID 不能为空");
    }

    @Override
    public String execute(Args args) {
        return CommandToolSupport.render(tasks.stop(sessionId, args.taskId(), args.ownerSessionId()), false);
    }
}
