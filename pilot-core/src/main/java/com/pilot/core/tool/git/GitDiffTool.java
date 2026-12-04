package com.pilot.core.tool.git;

import java.util.ArrayList;
import java.util.List;

import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/** 并行只读工具：查看工作区或暂存区 Git diff，带按路径过滤与行数截断保护。 */
@ToolMeta(name = GitDiffTool.NAME, parallelSafe = true)
public final class GitDiffTool extends GitReadTool<GitDiffTool.Args> {
    public static final String NAME = "git_diff";
    private static final int DEFAULT_MAX_LINES = 200;

    public record Args(@Param(required = false, desc = "可选：为 true 时查看已暂存改动（--cached），默认 false 看未暂存改动") boolean staged,
        @Param(required = false, desc = "可选：限定查看工作区内的相对文件或目录路径") String path,
        @Param(required = false, name = "stat_only", desc = "可选：为 true 时只返回文件增删统计（--stat），默认 false") boolean statOnly,
        @Param(required = false, name = "max_lines", desc = "可选：最多返回行数（20-800，默认 200）", min = 20, max = 800,
            clamp = true) Integer maxLines) {
    }

    public GitDiffTool(PathValidator paths) {
        this(paths, null);
    }

    public GitDiffTool(PathValidator paths, AgentScope scope) {
        super(Args.class, paths, scope);
    }

    @Override
    public String execute(Args args) {
        int maxLines = args.maxLines() == null ? DEFAULT_MAX_LINES : args.maxLines();
        List<String> command = new ArrayList<>();
        command.add("diff");
        command.add("--no-color");
        if (args.staged()) {
            command.add("--cached");
        }
        if (args.statOnly()) {
            command.add("--stat");
        }
        return runScoped(args.path(), "diff", command, result -> {
            if (!result.ok()) {
                return null;
            }
            if (result.output().strip().isEmpty()) {
                return args.staged() ? "暂存区无差异改动。" : "工作区无未暂存差异改动。";
            }
            return GitReadSupport.truncateLines(result.output(), maxLines, "可传 path 或 stat_only=true 缩小范围");
        });
    }
}
