package com.pilot.server.multi;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.WritesFiles;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * {@code merge_agent_worktree}：由父代理将已完成 {@code worker} 子代理的独立 Git Worktree 改动
 * 三方合入主工作区当前分支，并在无冲突合入成功后默认清理临时分支。
 */
@ToolMeta(name = ToolNames.MERGE_AGENT_WORKTREE)
public class MergeAgentWorktreeTool extends BoundTool<MergeAgentWorktreeTool.Args> implements WritesFiles {

    private static final PromptLibrary PROMPTS = PromptLibrary.standard();

    public record Args(
        @Param(required = true, name = "agent_id",
            desc = "要合入的子代理 ID（如 agent_xxxx，须为已完成且保留有独立 Worktree 的子代理）") String agentId,
        @Param(required = false, name = "allow_conflicts",
            desc = "遇到同行文本冲突时是否将标准 <<<<<<< / ======= / >>>>>>> 冲突标记写入主工作区（默认 false 先检测不改主仓；传 true 便于你读取冲突文件结合双方意图消解）") boolean allowConflicts,
        @Param(required = false, name = "delete_branch",
            desc = "无冲突合入成功后是否同时删除临时 pilot/wt_* 分支（默认 true，保持本地分支干净；存在冲突时始终保留分支作备份）") Boolean deleteBranch,
        @Param(required = false, name = "expected_revision",
            desc = "经审阅的 preview_revision。省略时沿用本轮该子代理最近一次预览，版本变化须用 wait_agents 重新预览。") String expectedRevision) {
    }

    private final SubagentService subagents; // 子代理与 Worktree 合并服务
    private final SubagentService.RunContext context; // 当前父运行上下文

    public MergeAgentWorktreeTool(SubagentService subagents, SubagentService.RunContext context) {
        super(Args.class);
        this.subagents = Checks.isNotNull(subagents, "subagents 不能为空");
        this.context = Checks.isNotNull(context, "context 不能为空");
    }

    @Override
    public String description() {
        return PROMPTS.render("tools/merge_agent_worktree", Map.of()).strip();
    }

    @Override
    public String changedPath(ToolCall call) {
        // 合入可能涉及多个文件，实际改动路径统一通过 executeResult().changedPaths() 上报
        return null;
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    /** 把子代理的改动合到主工作区，并交代哪些文件还需要手动处理。 */
    @Override
    protected ToolResult executeResult(Args args) {
        // 合入会直接改主工作区，父任务取消或还没有写权限时要在这里拦下。
        if (context.planMode()) {
            return ToolResult.text("ERROR: 当前处于只读 Plan 模式，禁止把子代理 Worktree 合入主工作区。");
        }
        if (context.parentCancelled().getAsBoolean() || Thread.currentThread().isInterrupted()) {
            return ToolResult.text("ERROR: 父任务已取消，未合入子代理改动。");
        }
        if (!context.nesting().writesAllowed().getAsBoolean()) {
            return ToolResult.text("ERROR: 当前未通过编码前计划审批，禁止合入子代理改动。");
        }
        String agentId = args.agentId();
        boolean allowConflicts = args.allowConflicts();
        boolean deleteBranch = args.deleteBranch() == null || args.deleteBranch();
        try {
            // 带上预览时的版本，让合入前能检查子代理的改动是否又变了。
            SubagentService.MergeResult merged = subagents.mergeWorktree(context.parentSessionId(), agentId,
                allowConflicts, deleteBranch, context.parentRunId(), args.expectedRevision(), context);
            StringBuilder out = new StringBuilder();
            out.append("已将子代理 ").append(agentId).append(" 的 Worktree 改动合入主工作区。\n");
            out.append("- 说明：").append(merged.note()).append('\n');
            if (!merged.mergedFiles().isEmpty()) {
                out.append("- 合入文件：").append(String.join("、", merged.mergedFiles())).append('\n');
            }
            if (merged.cleaned()) {
                out.append("- 清理状态：已清理独立 Worktree 目录")
                    .append(deleteBranch ? "及临时分支 " + merged.worktreeBranch()
                        : "（按要求保留分支 " + merged.worktreeBranch() + "）")
                    .append("。\n");
                out.append("下一步：请在主工作区运行必要的编译/联调回归测试，确认全部通过后再交付用户。");
                return new ToolResult(out.toString(), merged.mergedFiles(), List.of());
            }
            if (merged.conflictedFiles().isEmpty()) {
                return new ToolResult(out.toString(), merged.mergedFiles(), List.of());
            }
            // 已经写入冲突标记，先保留原分支和目录，处理完再清理。
            out.append("- 冲突文件：").append(String.join("、", merged.conflictedFiles())).append('\n');
            out.append("- 备份状态：因存在未解冲突，已安全保留 Worktree 目录与分支 ").append(merged.worktreeBranch()).append("。\n");
            out.append("下一步：请逐一 read_file 这些冲突文件，结合双边意图用 edit_file 消解全部冲突标记并跑通验证测试，完成后调用 close_agent(agent_id=\"")
                .append(agentId).append("\", discard_worktree=true) 清理备份分支。");
            return new ToolResult(out.toString(), merged.mergedFiles(), List.of());
        } catch (NoSuchElementException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            String msg = e.getMessage() == null ? "三方合并失败" : e.getMessage();
            // 没允许写入冲突标记时，先让调用方选择是否重试。
            if (!allowConflicts && msg.contains("冲突")) {
                return ToolResult
                    .text("CONFLICT: " + msg + "\n主工作区尚未被修改。若要由你读取并消解冲突，请再次调用 merge_agent_worktree(agent_id=\""
                        + agentId + "\", allow_conflicts=true) 写入标准冲突标记后再用 edit_file 合并双边意图并重跑测试；或者保留交由用户在界面决定。");
            }
            return ToolResult.text("ERROR: " + msg);
        } catch (IllegalStateException e) {
            String message = e.getMessage();
            if (message != null && message.contains("重新预览")) {
                message += "。调用 wait_agents(agent_ids=[\"" + agentId + "\"]) 查看当前差异后再决定是否合入。";
            }
            return ToolResult.text("ERROR: " + message);
        }
    }
}
