package com.pilot.core.tool.command;

import java.util.Objects;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/** 日志游标由管理器产生，每次只读取有界文本。 */
@ToolMeta(name = ToolNames.COMMAND_LOGS, readOnly = true, parallelSafe = true)
public final class CommandLogsTool extends BoundTool.ParallelReadOnly<CommandLogsTool.Args> {
    public record Args(@Param(required = true, desc = "run_command 返回的任务 ID") String taskId,
        @Param(required = false, min = 0, desc = "首次传 0，之后原样传上次 nextOffset") Long offset,
        @Param(required = false, min = 1, max = 32000, desc = "最多读取字符数，默认 12000，最大 32000") Integer limit,
        @Param(required = false,
            desc = "可选：该任务所属会话 ID（command_tasks 输出里的会话列）。只在操作不属于当前会话的任务时传；不传就只找当前会话。") String ownerSessionId) {
    }

    private final CommandTaskManager tasks;
    private final String sessionId;

    public CommandLogsTool(CommandTaskManager tasks, String sessionId) {
        super(Args.class);
        this.tasks = Objects.requireNonNull(tasks);
        this.sessionId = Objects.requireNonNull(sessionId);
    }

    @Override
    public String execute(Args args) {
        long offset = args.offset() == null ? 0L : args.offset();
        int limit = args.limit() == null ? 12000 : args.limit();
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
