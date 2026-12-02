package com.pilot.server.multi;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.WritesFiles;

/**
 * {@code merge_agent_worktree}：由父代理将已完成 {@code worker} 子代理的独立 Git Worktree 改动
 * 三方合入主工作区当前分支，并在无冲突合入成功后默认删除多余的临时分支。
 *
 * <p>合入时传入 {@code parentRunId} 重入父运行持有的主工作区写锁（仍拒绝其他会话写冲突），
 * 串行执行避免多子代理并发回贴竞态；成功合入后把合并文件上报给父循环，驱动父代理做联调验证。
 */
public final class MergeAgentWorktreeTool implements Tool, WritesFiles {
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();

    private final SubagentService subagents;
    private final SubagentService.RunContext context;

    public MergeAgentWorktreeTool(SubagentService subagents, SubagentService.RunContext context) {
        this.subagents = Objects.requireNonNull(subagents, "subagents must not be null");
        this.context = Objects.requireNonNull(context, "context must not be null");
    }

    @Override
    public String name() {
        return ToolNames.MERGE_AGENT_WORKTREE;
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
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("agent_id", ToolSchemas.string("要合入的子代理 ID（如 agent_xxxx，须为已完成且保留有独立 Worktree 的子代理）"));
        props.put("allow_conflicts", ToolSchemas
            .bool("遇到同行文本冲突时是否将标准 <<<<<<< / ======= / >>>>>>> 冲突标记写入主工作区（默认 false 先检测不改主仓；传 true 便于你读取冲突文件结合双方意图消解）"));
        props.put("delete_branch", ToolSchemas.bool("无冲突合入成功后是否同时删除临时 pilot/wt_* 分支（默认 true，保持本地分支干净；存在冲突时始终保留分支作备份）"));
        return ToolSchemas.object(props, List.of("agent_id"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public boolean parallelSafe() {
        return false;
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        if (context.planMode()) {
            return ToolResult.text("ERROR: 当前处于只读 Plan 模式，禁止把子代理 Worktree 合入主工作区。");
        }
        String agentId = args == null ? "" : SubagentSupport.text(args.get("agent_id"));
        if (agentId.isEmpty()) {
            return ToolResult.text("ERROR: agent_id 不能为空");
        }
        boolean allowConflicts = bool(args == null ? null : args.get("allow_conflicts"), false);
        boolean deleteBranch = bool(args == null ? null : args.get("delete_branch"), true);
        try {
            SubagentService.MergeResult merged = subagents.mergeWorktree(context.parentSessionId(), agentId,
                allowConflicts, deleteBranch, context.parentRunId());
            StringBuilder out = new StringBuilder();
            out.append("已将子代理 ").append(agentId).append(" 的 Worktree 改动合入主工作区。\n");
            out.append("- 说明：").append(merged.note()).append('\n');
            if (!merged.mergedFiles().isEmpty()) {
                out.append("- 合入文件：").append(String.join("、", merged.mergedFiles())).append('\n');
            }
            if (merged.cleaned()) {
                out.append("- 清理状态：已清理独立 Worktree 目录")
                    .append(
                        deleteBranch ? "及临时分支 " + merged.worktreeBranch() : "（按要求保留分支 " + merged.worktreeBranch() + "）")
                    .append("。\n");
                out.append("下一步：请在主工作区运行必要的编译/联调回归测试，确认全部通过后再交付用户。");
                return new ToolResult(out.toString(), merged.mergedFiles(), List.of());
            }
            if (!merged.conflictedFiles().isEmpty()) {
                out.append("- 冲突文件：").append(String.join("、", merged.conflictedFiles())).append('\n');
                out.append("- 备份状态：因存在未解冲突，已安全保留 Worktree 目录与分支 ").append(merged.worktreeBranch()).append("。\n");
                out.append("下一步：请逐一 read_file 这些冲突文件，结合双边意图用 edit_file 消解全部冲突标记并跑通验证测试，完成后调用 close_agent(agent_id=\"")
                    .append(agentId).append("\", discard_worktree=true) 清理备份分支。");
                return new ToolResult(out.toString(), merged.mergedFiles(), List.of());
            }
            return new ToolResult(out.toString(), merged.mergedFiles(), List.of());
        } catch (NoSuchElementException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            String msg = e.getMessage() == null ? "三方合并失败" : e.getMessage();
            if (!allowConflicts && msg.contains("冲突")) {
                return ToolResult
                    .text("CONFLICT: " + msg + "\n主工作区尚未被修改。若要由你读取并消解冲突，请再次调用 merge_agent_worktree(agent_id=\""
                        + agentId + "\", allow_conflicts=true) 写入标准冲突标记后再用 edit_file 合并双边意图并重跑测试；或者保留交由用户在界面决定。");
            }
            return ToolResult.text("ERROR: " + msg);
        } catch (IllegalStateException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
    }

    private static boolean bool(Object raw, boolean fallback) {
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        String text = raw.toString().strip();
        if (text.isEmpty()) {
            return fallback;
        }
        return "true".equalsIgnoreCase(text) || "1".equals(text);
    }
}
