package com.pilot.core.tool.git;

import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import java.util.ArrayList;
import java.util.List;

/**
 * 并行只读工具：查看当前仓库或指定路径的最近提交历史
 */
@ToolMeta(name = GitLogTool.NAME, parallelSafe = true)
public class GitLogTool extends GitReadTool<GitLogTool.Args> {

    public static final String NAME = "git_log"; // 工具注册名称

    private static final int DEFAULT_LIMIT = 10; // 默认返回的最近提交条数
    private static final int MAX_LINES = 250; // 日志输出截断行数上限

    public record Args(
            @Param(required = false, desc = "可选：返回最近提交条数（1-50，默认 10）", min = 1, max = 50, clamp = true) Integer limit,
            @Param(required = false, desc = "可选：限定查看某个相对文件或目录的提交历史") String path,
            @Param(required = false, desc = "可选：为 true 时附带每次提交的文件变更统计，默认 false") boolean stat) {
    }

    public GitLogTool(PathValidator paths) {
        this(paths, null);
    }

    public GitLogTool(PathValidator paths, AgentScope scope) {
        super(Args.class, paths, scope);
    }

    // 拉取最近提交记录（可选附带 --stat），对全新无提交的空仓返回友好提示而不是报错
    @Override
    public String execute(Args args) {
        // 拼装简洁的一行格式 git log 命令，按需附带文件变更统计
        int limit = args.limit() == null ? DEFAULT_LIMIT : args.limit();
        List<String> command = new ArrayList<>();
        command.add("log");
        command.add("-n");
        command.add(String.valueOf(limit));
        command.add("--date=short");
        command.add("--pretty=format:%h %ad %an | %s");
        if (args.stat()) {
            command.add("--stat");
        }

        // 在空仓（尚无任何 commit）时把 git 报错转成可读文案，其余正常输出按 250 行截断
        return runScoped(args.path(), "log", command, result -> {
            if (!result.ok()) {
                String detail = result.getError() != null ? result.getError() : result.getOutput().strip();
                return detail.contains("does not have any commits yet") ? "当前仓库尚无提交记录。" : null;
            }
            if (result.getOutput().strip().isEmpty()) {
                return "未找到匹配的提交记录。";
            }
            return GitReadSupport.truncateLines(result.getOutput(), MAX_LINES, "可调小 limit 或关闭 stat");
        });
    }
}
