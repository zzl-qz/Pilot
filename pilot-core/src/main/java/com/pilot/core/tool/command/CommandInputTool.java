package com.pilot.core.tool.command;

import java.util.Locale;
import java.util.Objects;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * 向以 {@code interactive=true} 启动的命令写标准输入。
 *
 * <p>交互式程序（npm init、REPL、等密码提示）在管道 stdin 下会一直等，模型只有这里能推进它。
 * 写的是纯文本加管道，不是终端：程序若依赖 isatty（行编辑、彩色提示、进度条）仍会走非交互分支，
 * 需要真终端时得另配 PTY。
 */
@ToolMeta(name = ToolNames.COMMAND_INPUT)
public final class CommandInputTool extends BoundTool<CommandInputTool.Args> {
    public record Args(@Param(required = true, desc = "run_command 返回的任务 ID") String taskId,
        @Param(required = false, strip = false, desc = "要写入标准输入的内容；不自动补换行，该回车就自己写 \\n") String text,
        @Param(required = false, desc = "写完关闭标准输入（发送 EOF），之后不能再写；默认 false") boolean endInput,
        @Param(required = false, enumValues = {
            "SIGINT", "CTRL_C"}, desc = "可选：向运行中命令发送中断信号（SIGINT / Ctrl+C）") String signal,
        @Param(required = false,
            desc = "可选：该任务所属会话 ID（command_tasks 输出里的会话列）。只在操作不属于当前会话的任务时传；不传就只找当前会话。") String ownerSessionId){
    }

    private final CommandTaskManager tasks;
    private final String sessionId;

    public CommandInputTool(CommandTaskManager tasks, String sessionId) {
        super(Args.class);
        this.tasks = Objects.requireNonNull(tasks);
        this.sessionId = Objects.requireNonNull(sessionId);
    }

    @Override
    public String execute(Args args) {
        String signal = args.signal() == null ? "" : args.signal().strip().toUpperCase(Locale.ROOT);
        if (!signal.isEmpty()) {
            return sendInterrupt(args.taskId(), args.ownerSessionId());
        }
        String text = args.text() == null ? "" : args.text();
        if (text.isEmpty() && !args.endInput()) {
            return "ERROR: text、endInput 和 signal 至少给一个，否则这次调用什么也没做";
        }
        return write(args.taskId(), text, args.endInput(), args.ownerSessionId());
    }

    private String sendInterrupt(String id, String owner) {
        CommandTaskManager.InterruptResult result = tasks.interrupt(sessionId, id, owner);
        if (result == null) {
            return "ERROR: 当前会话没有该命令任务";
        }
        return result.note() + "\n" + CommandToolSupport.render(result.task(), false);
    }

    private String write(String id, String text, boolean endInput, String owner) {
        CommandTaskManager.Task task = tasks.input(sessionId, id, text, endInput, owner);
        if (task == null) {
            return "ERROR: 当前会话没有该命令任务";
        }
        return "已写入 " + text.length() + " 字符" + (endInput ? "，并关闭标准输入" : "") + "\n"
            + CommandToolSupport.render(task, false) + "\n输入不会回显到日志；用 command_logs 看程序响应。";
    }
}
