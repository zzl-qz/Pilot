package com.pilot.core.tool.command;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * 按游标分页读取受管命令日志，每次返回有界文本并附带嵌套沙箱环境提示
 */
@ToolMeta(name = ToolNames.COMMAND_LOGS, readOnly = true, parallelSafe = true)
public class CommandLogsTool extends BoundTool.ParallelReadOnly<CommandLogsTool.Args> {

    public record Args(@Param(required = true, desc = "run_command 返回的任务 ID") String taskId,
        @Param(required = false, min = 0, desc = "首次传 0，之后原样传上次 nextOffset") Long offset,
        @Param(required = false, min = 1, max = 32000, desc = "最多读取字符数，默认 12000，最大 32000") Integer limit,
        @Param(required = false,
            desc = "可选：该任务所属会话 ID（command_tasks 输出里的会话列）。只在操作不属于当前会话的任务时传；不传就只找当前会话。") String ownerSessionId) {
    }

    private static final int DEFAULT_LIMIT = 12_000; // 单次默认读取字符上限

    private final CommandTaskManager tasks; // 命令任务管理器
    private final String sessionId; // 当前调用所属会话 ID

    public CommandLogsTool(CommandTaskManager tasks, String sessionId) {
        super(Args.class);
        this.tasks = Checks.isNotNull(tasks, "命令任务管理器不能为空");
        this.sessionId = Checks.isNotNull(sessionId, "会话 ID 不能为空");
    }

    // 按 offset + limit 拉取一段任务日志，若文本命中嵌套沙箱拒绝特征则在顶部置入诊断提示
    @Override
    public String execute(Args args) {
        long offset = args.offset() == null ? 0L : args.offset();
        int limit = args.limit() == null ? DEFAULT_LIMIT : args.limit();
        CommandTaskManager.LogChunk chunk = tasks.logs(sessionId, args.taskId(), offset, limit, args.ownerSessionId());
        if (chunk == null) {
            return "ERROR: 当前会话没有该命令任务";
        }
        String sandboxHint = CommandToolSupport.nestedSandboxHint(chunk.text(), null);
        String prefix = sandboxHint.isEmpty() ? "" : sandboxHint + "\n";
        return prefix + "任务ID: " + chunk.taskId() + "\noffset: " + chunk.offset() + "\nnextOffset: "
            + chunk.nextOffset() + "\neof: " + chunk.eof() + "\ntruncated: " + chunk.truncated() + "\n输出:\n"
            + chunk.text();
    }
}
