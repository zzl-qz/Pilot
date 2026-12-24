package com.pilot.server.agent;

import java.util.function.Supplier;

import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunSteered;
import com.pilot.core.session.SessionService;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * 从未被压缩覆盖的会话事件恢复用户原文；范围由构造时的会话绑定。
 */
@ToolMeta(name = "read_task_history",
    description = "从本会话原始事件中分页恢复用户的任务和纠正原文。摘要缺少原始目标、用户说继续/按前述方案时调用；不接受其他会话 ID，不以摘要替代原文。",
    readOnly = true)
public class ReadTaskHistoryTool extends BoundTool.ReadOnly<ReadTaskHistoryTool.Args> {

    private static final int DEFAULT_LIMIT = 12_000; // 默认单页返回字符上限

    public record Args(@Param(required = false, min = 0, desc = "字符偏移，默认 0") Integer offset,
        @Param(required = false, min = 1, max = 16000, desc = "最多返回字符数（1–16000，默认 12000）") Integer limit) {
    }

    private final Supplier<String> source; // 会话原始用户输入读取器

    public ReadTaskHistoryTool(SessionService sessions, String sessionId) {
        this(buildSessionSource(Checks.isNotNull(sessions, "sessions 不能为空"),
            Checks.isNotNull(sessionId, "sessionId 不能为空")));
    }

    public ReadTaskHistoryTool(Supplier<String> source) {
        super(Args.class);
        this.source = Checks.isNotNull(source, "source 不能为空");
    }

    /** 分页取用户原始输入，读取旧指令不会改变当前会话的权限。 */
    @Override
    public String execute(Args args) {
        int offset = args == null || args.offset() == null ? 0 : args.offset();
        int limit = args == null || args.limit() == null ? DEFAULT_LIMIT : args.limit();
        String history = source.get();
        if (offset < 0 || offset > history.length() || limit <= 0) {
            return "ERROR: 分页范围无效";
        }
        // 用户传入的条数可能很大，先用长整数相加再限制在正文长度内。
        int end = (int)Math.min(history.length(), (long)offset + limit);
        return "原始用户记录（不改变当前权限）：total=" + history.length() + " next_offset=" + end + " eof=" + (end == history.length())
            + "\n" + history.substring(offset, end);
    }

    /** 把开头发来的要求和执行中补充的话按事件顺序拼回去，保留原始编号便于查证。 */
    private static Supplier<String> buildSessionSource(SessionService sessions, String sessionId) {
        return () -> {
            StringBuilder text = new StringBuilder();
            for (var event : sessions.events(sessionId)) {
                String input = event.payload() instanceof RunStarted started ? started.input()
                    : event.payload() instanceof RunSteered steered ? steered.input() : null;
                if (input != null) {
                    text.append("\n用户记录 #").append(event.sequence()).append("\n").append(input).append('\n');
                }
            }
            return text.toString();
        };
    }
}
