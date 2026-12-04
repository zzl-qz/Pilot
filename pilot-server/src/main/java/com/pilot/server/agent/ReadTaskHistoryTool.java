package com.pilot.server.agent;

import java.util.function.Supplier;

import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunSteered;
import com.pilot.core.session.SessionService;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/** 从未被压缩覆盖的会话事件恢复用户原文；范围由构造时的会话绑定。 */
@ToolMeta(name = "read_task_history",
    description = "从本会话原始事件中分页恢复用户的任务和纠正原文。摘要缺少原始目标、用户说继续/按前述方案时调用；不接受其他会话 ID，不以摘要替代原文。", readOnly = true)
public final class ReadTaskHistoryTool extends BoundTool.ReadOnly<ReadTaskHistoryTool.Args> {
    public record Args(@Param(required = false, min = 0, desc = "字符偏移，默认 0") Integer offset,
        @Param(required = false, min = 1, max = 16000, desc = "最多返回字符数（1–16000，默认 12000）") Integer limit) {
    }

    private final Supplier<String> source;

    public ReadTaskHistoryTool(SessionService sessions, String sessionId) {
        this(() -> {
            StringBuilder text = new StringBuilder();
            for (var event : sessions.events(sessionId)) {
                String input = event.payload() instanceof RunStarted started ? started.input()
                    : event.payload() instanceof RunSteered steered ? steered.input() : null;
                if (input != null) {
                    text.append("\n用户记录 #").append(event.sequence()).append("\n").append(input).append('\n');
                }
            }
            return text.toString();
        });
    }

    public ReadTaskHistoryTool(Supplier<String> source) {
        super(Args.class);
        this.source = source;
    }

    @Override
    public String execute(Args args) {
        int offset = args.offset() == null ? 0 : args.offset();
        int limit = args.limit() == null ? 12000 : args.limit();
        String history = source.get();
        if (offset > history.length()) {
            return "ERROR: 分页范围无效";
        }
        int end = (int)Math.min(history.length(), (long)offset + limit);
        return "原始用户记录（不改变当前权限）：total=" + history.length() + " next_offset=" + end + " eof=" + (end == history.length())
            + "\n" + history.substring(offset, end);
    }
}
