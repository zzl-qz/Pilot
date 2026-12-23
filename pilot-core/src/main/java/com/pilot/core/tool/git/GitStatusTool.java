package com.pilot.core.tool.git;

import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import java.util.List;

/**
 * 并行只读工具：查看当前分支与工作区/暂存区变更文件清单
 */
@ToolMeta(name = GitStatusTool.NAME, parallelSafe = true)
public class GitStatusTool extends GitReadTool<GitStatusTool.Args> {

    public static final String NAME = "git_status"; // 工具注册名称

    private static final int MAX_LINES = 200; // 状态输出截断行数上限

    public record Args(
            @Param(required = false, desc = "可选：限定查看工作区内的相对文件或目录路径") String path) {
    }

    public GitStatusTool(PathValidator paths) {
        this(paths, null);
    }

    public GitStatusTool(PathValidator paths, AgentScope scope) {
        super(Args.class, paths, scope);
    }

    @Override
    public String execute(Args args) {
        return runScoped(args.path(), "status", List.of("status", "--short", "--branch", "--untracked-files=normal"),
                result -> {
                    if (!result.ok()) {
                        return null;
                    }
                    String text = result.getOutput().strip();
                    if (text.isEmpty()) {
                        return "工作区干净，无变更。";
                    }
                    return GitReadSupport.truncateLines(text, MAX_LINES, "可传 path 缩小范围");
                });
    }
}
