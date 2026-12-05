package com.pilot.core.tool.agent;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/** 会话作用域内分页恢复原始观察；永不重新执行工具。 */
@ToolMeta(name = ToolNames.READ_TOOL_OUTPUT,
    description = "按存档引用的 run_id、call_id 分页读取本会话原始工具输出，不重放命令或修改。offset 为字符偏移，limit 最大 16000。找不到时明确返回错误。",
    parallelSafe = true)
public final class ReadToolOutputTool extends BoundTool.ParallelReadOnly<ReadToolOutputTool.Args> {
    public record Args(@Param(required = true, name = "run_id", desc = "存档引用的运行 ID") String runId,
        @Param(required = true, name = "call_id", desc = "存档引用的工具调用 ID") String callId,
        @Param(required = false, min = 0, desc = "字符偏移，默认 0") Integer offset,
        @Param(required = false, min = 1, max = 16000, desc = "最多返回字符数（1–16000，默认 8000）") Integer limit) {
    }

    private final ToolCallJournal journal;

    public ReadToolOutputTool(ToolCallJournal journal) {
        super(Args.class);
        this.journal = journal;
    }

    @Override
    public String execute(Args args) {
        int offset = args.offset() == null ? 0 : args.offset();
        int limit = args.limit() == null ? 8000 : args.limit();
        var saved = journal.observation(args.runId(), args.callId());
        if (saved.isEmpty()) {
            return "ERROR: 本会话没有该输出存档（可能未成功归档或已清理）；不要重放有副作用的工具。";
        }
        String value = saved.get();
        if (offset > value.length()) {
            return "ERROR: offset 超出输出长度 " + value.length();
        }
        int end = (int)Math.min(value.length(), (long)offset + limit);
        return "offset=" + offset + " next_offset=" + end + " total=" + value.length() + " eof="
            + (end == value.length()) + "\n" + value.substring(offset, end);
    }
}
