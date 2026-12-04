package com.pilot.server.agent;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Collectors;

import com.pilot.core.tool.BoundTool;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.server.multi.WorkspaceOverviewService;

/**
 * 监督会话用的只读汇总：当前工作区里谁在跑、卡在哪、哪些文件撞在一起。
 *
 * <p>只读，不返回文件正文，也不提供任何改代码或接受变更的通道；
 * 它给出的只是建议，最终仍由用户决定。
 */
@ToolMeta(name = "workspace_overview",
    description = "汇总当前工作区里所有会话在跑什么：谁占着运行、哪些后台命令还在跑、活跃的独立 worktree。" + "只读，不返回文件正文，不改任何文件；只给建议，由用户决定怎么处理。",
    readOnly = true)
public final class WorkspaceOverviewTool extends BoundTool.ReadOnly<BoundTool.EmptyArgs> {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final WorkspaceOverviewService overviews;
    private final Path workspace;

    public WorkspaceOverviewTool(WorkspaceOverviewService overviews, Path workspace) {
        super(EmptyArgs.class);
        this.overviews = overviews;
        this.workspace = workspace;
    }

    @Override
    public String execute(EmptyArgs args) {
        WorkspaceOverviewService.Overview overview;
        try {
            overview = overviews.overview(workspace.toString());
        } catch (IllegalArgumentException e) {
            return "ERROR: 工作区不可用：" + e.getMessage();
        }
        return render(overview);
    }

    private String render(WorkspaceOverviewService.Overview overview) {
        StringBuilder text = new StringBuilder();
        text.append("工作区：").append(overview.workspace()).append('\n');
        text.append("生成时刻：").append(TIME.format(overview.generatedAt().atZone(ZoneId.systemDefault()))).append('\n');
        text.append("\n## 会话\n");
        if (overview.sessions().isEmpty()) {
            text.append("（这个工作区里还没有会话）\n");
        }
        for (WorkspaceOverviewService.SessionView session : overview.sessions()) {
            text.append("\n### ").append(session.title()).append("（").append(session.sessionId()).append("）\n");
            text.append("- 运行中：").append(session.running() ? "是" : "否").append('\n');
            text.append("- 后台命令：")
                .append(session.runningCommands().isEmpty() ? "无" : session.runningCommands().stream()
                    .map(command -> command.taskId() + " → " + command.command()).collect(Collectors.joining("、")))
                .append('\n');
        }
        if (!overview.worktrees().isEmpty()) {
            text.append("\n## 独立 Worktree\n");
            for (WorkspaceOverviewService.WorktreeView wt : overview.worktrees()) {
                text.append("- ").append(wt.worktreeBranch()).append("（").append(wt.path()).append("）\n");
            }
        }
        return text.toString().stripTrailing();
    }
}
