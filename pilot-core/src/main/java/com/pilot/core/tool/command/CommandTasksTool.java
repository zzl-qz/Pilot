package com.pilot.core.tool.command;

import java.util.List;

import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * 只读列出本机全部会话的受管命令任务（运行中置顶），便于跨会话按 ownerSessionId 接管查状态、读日志或停止
 */
@ToolMeta(name = CommandTasksTool.NAME, parallelSafe = true)
public class CommandTasksTool extends BoundTool.ParallelReadOnly<CommandTasksTool.Args> {

    public static final String NAME = "command_tasks";
    private static final int DEFAULT_LIMIT = 20; // 默认最多列出条数
    private static final int MAX_LIMIT = 128; // 单次查询最大条数
    private static final int COMMAND_MAX_CHARS = 120; // 表格中命令列截断长度

    public record Args(@Param(required = false, desc = "是否连已结束的任务一起列出，默认 true") Boolean includeFinished,
        @Param(required = false, min = 1, max = MAX_LIMIT, clamp = true, desc = "最多列出多少条，默认 20，最大 128") Integer limit) {
    }

    private final CommandTaskManager tasks; // 命令任务管理器

    public CommandTasksTool(CommandTaskManager tasks) {
        super(Args.class);
        this.tasks = Checks.isNotNull(tasks, "命令任务管理器不能为空");
    }

    // 列出本机受管命令任务表格（可选过滤掉已结束任务），并附带跨会话 ownerSessionId 使用提醒
    @Override
    public String execute(Args args) {
        boolean includeFinished = args.includeFinished() == null || args.includeFinished();
        int limit = args.limit() == null ? DEFAULT_LIMIT : args.limit();

        // 从任务管理器取出已按活跃度排序的全局列表，按开关过滤并截断到 limit 条
        List<CommandTaskManager.Task> shown = tasks.listAll().stream()
            .filter(task -> includeFinished || CommandTaskStatus.active(task.status())).limit(limit).toList();
        if (shown.isEmpty()) {
            return "本机没有" + (includeFinished ? "" : "运行中的") + "命令任务。";
        }

        // 拼接汇总头与制表符明细表，末尾说明跨会话接管和重启后 INTERRUPTED 状态的含义
        long running = shown.stream().filter(task -> CommandTaskStatus.active(task.status())).count();
        StringBuilder result = new StringBuilder();
        result.append("共 ").append(shown.size()).append(" 条命令任务，其中运行中 ").append(running).append(" 条");
        if (shown.size() >= limit) {
            result.append("（已截断，调大 limit 继续看）");
        }
        result.append('\n');
        result.append("任务ID\t会话\t状态\t后台\tPID\t工作目录\t命令\n");
        for (CommandTaskManager.Task task : shown) {
            result.append(task.taskId()).append('\t').append(task.sessionId()).append('\t').append(task.status())
                .append('\t').append(task.background()).append('\t').append(task.pid() == null ? "" : task.pid())
                .append('\t').append(task.workdir()).append('\t').append(truncateCommand(task.command())).append('\n');
        }
        result.append("\n不属于当前会话的任务：查状态、读日志、停止时把该行的会话作为 ownerSessionId 传进去。")
            .append("服务重启后仍在运行的任务一律标为 INTERRUPTED，那是旧进程所有权已失效，不要按旧 PID 操作。");
        return result.toString();
    }

    private static String truncateCommand(String command) {
        return command.length() <= COMMAND_MAX_CHARS ? command : command.substring(0, COMMAND_MAX_CHARS) + "…";
    }
}
