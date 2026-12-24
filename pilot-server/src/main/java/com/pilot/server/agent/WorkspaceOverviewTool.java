package com.pilot.server.agent;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.stream.Collectors;

import com.pilot.core.tool.BoundTool;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.WorkspaceOverviewService;

/**
 * 监督会话用的只读汇总：当前工作区里谁在跑、卡在哪、哪些独立 worktree 活跃。
 * 只读，不返回文件正文，也不提供任何改代码或接受变更的通道。
 */
@ToolMeta(name = "workspace_overview",
    description = "汇总当前工作区里所有会话在跑什么：谁占着运行、哪些后台命令还在跑、活跃的独立 worktree。只读，不返回文件正文，不改任何文件；只给建议，由用户决定怎么处理。",
    readOnly = true)
public class WorkspaceOverviewTool extends BoundTool.ReadOnly<BoundTool.EmptyArgs> {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"); // 汇总时间格式

    private final WorkspaceOverviewService overviews; // 工作区活跃会话与 worktree 聚合服务
    private final Path workspace; // 绑定的本地工作区根目录

    public WorkspaceOverviewTool(WorkspaceOverviewService overviews, Path workspace) {
        super(EmptyArgs.class);
        this.overviews = Checks.isNotNull(overviews, "overviews 不能为空");
        this.workspace = Checks.isNotNull(workspace, "workspace 不能为空");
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

    /** 按会话列出还在运行的命令，再把独立工作树的分支和目录列出来。 */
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
            // 会话即便没在运行，之前启动的后台命令也可能还在占用工作区。
            text.append("- 后台命令：")
                .append(session.runningCommands().isEmpty() ? "无" : session.runningCommands().stream()
                    .map(command -> command.taskId() + " → " + command.command()).collect(Collectors.joining("、")))
                .append('\n');
        }
        // 没有单独检出的目录时，给出会话信息就够了。
        if (overview.worktrees().isEmpty()) return text.toString().stripTrailing();
        text.append("\n## 独立 Worktree\n");
        for (WorkspaceOverviewService.WorktreeView wt : overview.worktrees()) {
            text.append("- ").append(wt.worktreeBranch()).append("（").append(wt.path()).append("）\n");
        }
        return text.toString().stripTrailing();
    }
}
