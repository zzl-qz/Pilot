package com.pilot.core.tool.process;

import com.pilot.core.tool.BoundTool;
import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Copies;
import lombok.Getter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * 结构化进程视图：按稳定字段列出本机运行中的进程，供模型观察端口占用与残留进程
 * <p>
 * 仅提供只读视图，不可见字段留空不猜测；终止或接管外部进程不在本工具范围内。
 */
@ToolMeta(name = ProcessListTool.NAME, parallelSafe = true)
public class ProcessListTool extends BoundTool.ParallelReadOnly<ProcessListTool.Args> {

    public static final String NAME = "process_list"; // 工具注册名称

    private static final int DEFAULT_LIMIT = 50; // 默认返回的最大进程条数
    private static final int MAX_LIMIT = 200; // 允许请求的最大进程条数
    private static final int COMMAND_MAX_CHARS = 160; // 单条命令行展示的最大字符长度

    public record Args(
            @Param(required = false, desc = "可选：按命令行或 PID 的子串过滤，不区分大小写") String filter,
            @Param(required = false, min = 1, max = MAX_LIMIT, clamp = true, desc = "最多列出多少条，默认 50，最大 200") Integer limit) {
    }

    @Getter
    private static class ProcessRow {
        private final long pid; // 进程编号
        private final String parentPid; // 父进程编号
        private final String startTime; // 启动时间（ISO-8601）
        private final String user; // 所属用户
        private final String command; // 脱敏并截断后的命令行

        ProcessRow(long pid, String parentPid, String startTime, String user, String command) {
            this.pid = pid;
            this.parentPid = parentPid;
            this.startTime = startTime;
            this.user = user;
            this.command = command;
        }

        String toTsvLine() {
            return pid + "\t" + parentPid + "\t" + startTime + "\t" + user + "\t" + command;
        }
    }

    public ProcessListTool() {
        super(Args.class);
    }

    @Override
    public String execute(Args args) {
        int limit = args.limit() == null ? DEFAULT_LIMIT : args.limit();
        String filter = Copies.text(args.filter()).toLowerCase(Locale.ROOT);

        // 收集当前可见进程并按过滤条件筛选
        List<ProcessRow> rows = new ArrayList<>();
        try (Stream<ProcessHandle> processes = ProcessHandle.allProcesses()) {
            processes.forEach(handle -> {
                String command = redact(commandLine(handle));
                long pid = handle.pid();
                String pidText = String.valueOf(pid);
                if (!filter.isEmpty() && !pidText.contains(filter)
                        && !command.toLowerCase(Locale.ROOT).contains(filter)) {
                    return;
                }
                rows.add(new ProcessRow(pid, parentOf(handle), startOf(handle), userOf(handle), truncate(command)));
            });
        }
        rows.sort(Comparator.comparingLong(ProcessRow::getPid));

        // 组装表头与截断说明
        StringBuilder result = new StringBuilder();
        result.append("进程视图：可见 ").append(rows.size()).append(" 个");
        if (rows.size() > limit) {
            result.append("，按 PID 升序只列前 ").append(limit).append(" 个（调大 limit 或加 filter 继续看）");
        } else if (!filter.isEmpty()) {
            result.append("（filter=").append(filter).append("）");
        }
        result.append('\n');
        result.append("PID\t父PID\t启动时间\t用户\t命令\n");
        rows.stream().limit(limit).forEach(row -> result.append(row.toTsvLine()).append('\n'));
        if (rows.isEmpty()) {
            result.append("没有匹配的进程。\n");
        }
        return result.toString();
    }

    /**
     * 命令行因权限不足或系统进程限制拿不到时返回占位标记，不冒充空字符串
     */
    private static String commandLine(ProcessHandle handle) {
        ProcessHandle.Info info = handle.info();
        String command = info.command().orElse("");
        if (command.isEmpty()) {
            return "<命令不可见>";
        }
        String arguments = info.arguments().map(parts -> String.join(" ", parts)).orElse("");
        return arguments.isEmpty() ? command : command + " " + arguments;
    }

    private static String parentOf(ProcessHandle handle) {
        return handle.parent().map(parent -> String.valueOf(parent.pid())).orElse("");
    }

    private static String startOf(ProcessHandle handle) {
        return handle.info().startInstant().map(Instant::toString).orElse("");
    }

    private static String userOf(ProcessHandle handle) {
        return handle.info().user().orElse("");
    }

    static String redact(String command) {
        return SecretScrubber.scrub(command);
    }

    private static String truncate(String command) {
        return command.length() <= COMMAND_MAX_CHARS ? command : command.substring(0, COMMAND_MAX_CHARS) + "…";
    }
}
