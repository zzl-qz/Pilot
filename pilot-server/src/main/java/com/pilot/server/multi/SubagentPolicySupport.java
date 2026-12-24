package com.pilot.server.multi;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.multi.profile.AgentProfile;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.AgentScope;
import com.pilot.server.multi.SubagentLiveState.ExecutionPlan;

/**
 * 子代理无状态策略与提示词辅助：权限作用域门、后台非交互门、提示词拼装、工具防递归过滤与结果摘要格式化。
 */
final class SubagentPolicySupport {

    private static final Set<String> FORBIDDEN_TOOLS = Set.of(ToolNames.SPAWN_AGENT, ToolNames.SEND_AGENT_MESSAGE,
        ToolNames.WAIT_AGENTS, ToolNames.CLOSE_AGENT, ToolNames.MERGE_AGENT_WORKTREE, ToolNames.COORDINATE_SESSION,
        ToolNames.DELEGATE_SESSION, ToolNames.RUN_PIPELINE, ToolNames.MAP_REDUCE, ToolNames.PROMOTE_GOAL,
        ToolNames.UPDATE_PLAN, ToolNames.STOP_COMMAND, ToolNames.WAIT_UNTIL, ToolNames.RECORD_RESEARCH,
        ToolNames.ASK_USER, ToolNames.BROWSER_AGENT); // 子代理基础工具表禁止继承的递归与会话编排工具集
    private static final PromptLibrary PROMPTS = PromptLibrary.standard(); // 标准子代理提示词模板库

    private SubagentPolicySupport() {
    }

    static AgentScope buildScope(String mode, AgentProfile profile, List<String> ownedPaths) {
        boolean writable = "write".equals(mode);
        AgentScope scope = profile == null
            ? (writable ? AgentScope.readWrite(List.of(), List.of()) : AgentScope.readOnly(List.of(), List.of()))
            : profile.scope().withWritable(writable);
        if (writable && !ownedPaths.isEmpty()) {
            scope = scope.withWritableFiles(ownedPaths);
        }
        return scope;
    }

    static int resolveMaxSteps(AgentProfile profile, SpawnAgentTool.Budget budget) {
        if (profile != null && profile.maxSteps() >= 2) {
            return profile.maxSteps();
        }
        return budget.maxSteps();
    }

    static AgentLoop.Config buildChildConfig(AgentLoop.Config parent, int maxSteps, ExecutionPlan plan,
        AgentScope scope, int childDepth, int maxDepth, boolean hasApprovalBroker) {
        String isolationPrompt =
            "write".equals(plan.mode()) ? SubagentService.WRITE_ISOLATION_PROMPT : (!scope.allowCommands().isEmpty()
                ? SubagentService.VERIFY_ISOLATION_PROMPT : SubagentService.READ_ISOLATION_PROMPT);
        String depthClause = childDepth < maxDepth
            ? " 当前嵌套深度 " + childDepth + "/" + maxDepth + "（必要时可继续派生子代理，受总深度 " + maxDepth + " 层上限约束）。"
            : " 当前已达最大嵌套深度 " + childDepth + "/" + maxDepth + "，严禁再派生子代理。";
        String approvalClause = "";
        if (plan.background()) {
            approvalClause = hasApprovalBroker ? " 你正在后台并行模式下运行：需要确认的工具会挂起到子代理操控台等待用户就地审批，请清晰说明操作意图并避免无谓的高风险调用。"
                : " 你正在后台并行模式下运行：未预审批的工具将被自动拒绝且不会弹窗等待，如遇权限限制请改用只读/已授权工具并在结论中汇报阻塞。";
        }
        AgentLoop.Config base =
            SubagentSupport.subagentConfig(parent, maxSteps, isolationPrompt + depthClause + approvalClause);
        if (plan.profile() == null || plan.profile().prompt().isBlank()) {
            return base;
        }
        return SpawnAgentTool.roleConfig(base, plan.profile());
    }

    static String buildPrompt(ExecutionPlan plan, boolean swarmActive) {
        String goal = plan.profile() == null ? plan.task() : plan.profile().prefixGoal(plan.task());
        String prompt;
        if (plan.resuming()) {
            prompt = "继续当前子代理任务。对话历史中已保留你先前的结论与工作上下文，不要从头重复读取未变化文件。新的指令：" + goal;
        } else if ("write".equals(plan.mode())) {
            prompt = PROMPTS.render("subagent/task-write", Map.of("task", goal)).strip();
        } else {
            prompt = PROMPTS.render("subagent/task", Map.of("task", goal)).strip();
        }
        if (plan.worktreePath() != null) {
            prompt = prompt + "\n当前工作目录是独立 Git Worktree：" + plan.worktreePath() + "（分支 " + plan.worktreeBranch()
                + "），不要试图访问或修改父工作区。";
        } else if (!plan.downgradeNote().isEmpty()) {
            prompt = prompt + "\n" + plan.downgradeNote();
        }
        if (!plan.ownedPaths().isEmpty()) {
            prompt = prompt + "\n你的负责可写范围（owned_paths）：" + String.join("、", plan.ownedPaths())
                + "（可读全仓作参考，禁止修改范围外的文件，如需改公共文件请在结论中向父代理说明）。";
        }
        if (swarmActive) {
            String identity = plan.displayName() != null && !plan.displayName().isBlank()
                && !plan.displayName().equalsIgnoreCase(plan.agentId())
                    ? plan.agentId() + "（别名 " + plan.displayName() + "）" : plan.agentId();
            prompt = prompt + "\n[蜂群消息板已启用] 先调用 swarm_board(action=\"status\") 查看共享契约与任务，并用 claim_task 认领子任务；"
                + "遇阻塞或接口变更立即 post(..., content=\"@coordinator ...\")，无法继续时 release_task 释放，完成后务必调用 complete_task 汇报精炼验证结论；"
                + "你的成员标识为 " + identity + "。";
        }
        return prompt;
    }

    static boolean allowsE2eTool(AgentScope scope, String toolName) {
        if (scope == null || !scope.writable()) {
            return false;
        }
        if (!ToolNames.MANAGE_SERVICE.equals(toolName) && !ToolNames.RUN_E2E_SPEC.equals(toolName)) {
            return false;
        }
        if (!AgentScope.readWrite(List.of(), List.of()).withTools(List.of(), scope.denyTools()).allowsTool(toolName)) {
            return false;
        }
        // 显式允许该工具，或已具备 run_command 命令执行能力的可写子代理（如内置 worker）自动透传 E2E 工具
        return scope.allowsTool(toolName) || scope.allowsTool(ToolNames.RUN_COMMAND);
    }

    static PermissionGate scopedPermissionGate(PermissionGate base, AgentScope scope, String roleName,
        boolean allowNestedSpawn) {
        String label = roleName == null || roleName.isBlank() ? "子代理" : "代理 " + roleName;
        return new PermissionGate() {
            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                if (isBypassedControlTool(call.name(), allowNestedSpawn)) {
                    return PermissionResult.allow();
                }
                if (!scope.allowsTool(call.name()) && !allowsE2eTool(scope, call.name())) {
                    return PermissionResult.deny(label + " 不允许使用工具 " + call.name());
                }
                Map<String, Object> callArgs = call.args();
                if (ToolNames.RUN_COMMAND.equals(call.name())) {
                    return checkCommandScope(base, scope, label, call, tool, callArgs);
                }
                if (ToolNames.MANAGE_SERVICE.equals(call.name())) {
                    PermissionResult serviceDenied = checkManageServiceScope(scope, label, callArgs);
                    if (serviceDenied != null) {
                        return serviceDenied;
                    }
                }
                if (!scope.writable() && !tool.readOnly(callArgs)) {
                    return PermissionResult.deny(label + " 为只读角色，禁止写操作 " + call.name());
                }
                PermissionResult pathDenied = checkPathScope(scope, roleName, callArgs);
                return pathDenied != null ? pathDenied : base.check(call, tool);
            }

            @Override
            public boolean supportsParallelPrecheck() {
                return base.supportsParallelPrecheck();
            }

            @Override
            public boolean fullyPermissive() {
                return base.fullyPermissive();
            }
        };
    }

    private static PermissionResult checkManageServiceScope(AgentScope scope, String label,
        Map<String, Object> callArgs) {
        if (!scope.writable()) {
            return PermissionResult.deny(label + " 为只读角色，禁止使用 manage_service");
        }
        String action = callArgs == null ? "" : SubagentSupport.text(callArgs.get("action")).toLowerCase(Locale.ROOT);
        if ("start".equals(action)) {
            String cmd = SubagentSupport.text(callArgs.get("command"));
            if (!cmd.isEmpty() && (!scope.allowCommands().isEmpty() || !scope.denyCommands().isEmpty())
                && !scope.allowsCommand(cmd)) {
                return PermissionResult.deny(scope.commandHint(cmd));
            }
            String workdir = SubagentSupport.text(callArgs.get("workdir"));
            if (!workdir.isEmpty() && (!scope.allowFiles().isEmpty() || !scope.denyFiles().isEmpty())
                && !scope.allowsDirectory(workdir)) {
                return PermissionResult.deny("目录 " + workdir + " 不在" + label + "允许范围内");
            }
        }
        return null;
    }

    private static boolean isBypassedControlTool(String toolName, boolean allowNestedSpawn) {
        if (ToolNames.SWARM_BOARD.equals(toolName)) {
            return true;
        }
        return allowNestedSpawn && (ToolNames.SPAWN_AGENT.equals(toolName) || ToolNames.WAIT_AGENTS.equals(toolName)
            || ToolNames.CLOSE_AGENT.equals(toolName));
    }

    private static PermissionResult checkCommandScope(PermissionGate base, AgentScope scope, String label,
        ToolCall call, Tool tool, Map<String, Object> callArgs) {
        String cmd = callArgs == null ? "" : SubagentSupport.text(callArgs.get("command"));
        if (!scope.writable() && scope.allowCommands().isEmpty()) {
            return PermissionResult.deny(label + " 为只读角色且未配置命令白名单，禁止执行 run_command");
        }
        if (!cmd.isEmpty() && (!scope.allowCommands().isEmpty() || !scope.denyCommands().isEmpty())
            && !scope.allowsCommand(cmd)) {
            return PermissionResult.deny(scope.commandHint(cmd));
        }
        return base.check(call, tool);
    }

    private static PermissionResult checkPathScope(AgentScope scope, String roleName, Map<String, Object> callArgs) {
        if (callArgs == null || (scope.allowFiles().isEmpty() && scope.denyFiles().isEmpty())) {
            return null;
        }
        String owner = roleName == null || roleName.isBlank() ? "子代理" : "代理 " + roleName + " ";
        for (String key : List.of("path", "from", "to", "source", "destination")) {
            String raw = SubagentSupport.text(callArgs.get(key));
            if (!raw.isEmpty() && !scope.allowsPath(raw) && !scope.allowsDirectory(raw)) {
                return PermissionResult.deny("路径 " + raw + " 不在" + owner + "允许范围内");
            }
        }
        return null;
    }

    static ReadGuard readGuardOf(ToolRegistry registry) {
        if (registry == null) {
            return null;
        }
        for (Tool tool : registry.tools()) {
            if (tool instanceof ReadFileTool read && read.guard() instanceof ReadTracker tracker) {
                return tracker;
            }
        }
        return null;
    }

    static void wireContextShrinkListener(AgentLoop loop, ToolRegistry tools) {
        ReadGuard guard = readGuardOf(tools);
        if (guard != null) {
            loop.withContextShrinkListener(guard::invalidateDeliveredViews);
        }
    }

    static PermissionGate backgroundAutoDenyGate(PermissionGate base) {
        return new PermissionGate() {
            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                PermissionResult decision = base.check(call, tool);
                if (decision.decision() == PermissionDecision.ASK) {
                    return PermissionResult.deny("后台子代理运行于非交互模式，未预审批的工具 " + call.name() + " 已自动拒绝（" + decision.reason()
                        + "）；请改用已预审批/只读工具或向父代理汇报阻塞。");
                }
                if (decision.decision() == PermissionDecision.ALLOW && tool != null && tool.confirm(call.args())) {
                    return PermissionResult
                        .deny("后台子代理运行于非交互模式，高敏感或需显式确认的工具 " + call.name() + " 已自动拒绝；请改由前台执行或向父代理汇报等待人工确认。");
                }
                return decision;
            }

            @Override
            public boolean supportsParallelPrecheck() {
                return base.supportsParallelPrecheck();
            }
        };
    }

    static ToolRegistry withoutRecursion(ToolRegistry parent, ToolRegistry source) {
        ToolRegistry copy = new ToolRegistry(parent);
        source.tools().stream().filter(tool -> !FORBIDDEN_TOOLS.contains(tool.name())).forEach(copy::register);
        // 子工具表关闭时必须一并释放源注册表登记的资源（LSP 管理器、临时会话等），否则每个子代理都漏一份。
        copy.copyCloseHooksFrom(source);
        return copy;
    }

    static boolean isRecoverableNonWorktreeError(String reason) {
        if (reason == null) {
            return false;
        }
        String lower = reason.toLowerCase(Locale.ROOT);
        return lower.contains("不是 git 仓库") || lower.contains("没有提交") || lower.contains("尚未提交")
            || lower.contains("not a git repository") || lower.contains("invalid reference") || lower.contains("unborn")
            || lower.contains("no commit");
    }

    static List<String> normalizeOwnedPaths(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> cleaned = new LinkedHashSet<>();
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                cleaned.add(item.replace('\\', '/').strip());
            }
        }
        return List.copyOf(cleaned);
    }

    static String agentLine(ExecutionPlan plan) {
        StringBuilder out = new StringBuilder("\nagent_id: ").append(plan.agentId());
        if (!plan.childSessionId().isEmpty()) {
            out.append("\nchild_session_id: ").append(plan.childSessionId());
        }
        return out.toString();
    }

    static String resultManifest(ExecutionPlan plan, int depth, List<String> changed, List<String> checks,
        RunCompleted completed) {
        List<String> openSteps = completed == null ? List.of() : completed.openSteps();
        return "\n\n<subagent_result>\nagent_id: " + plan.agentId() + "\ndepth: " + depth + "\nmode: " + plan.mode()
            + "\nbackground: " + plan.background() + "\nchanged_files: " + changed + "\nchecks: " + checks
            + "\nopen_steps: " + openSteps + "\n</subagent_result>";
    }

    static String buildBackgroundCompletionNotice(ExecutionPlan plan, int depth, String status, String summary,
        List<String> changed, List<String> checks, String worktreeBranch) {
        StringBuilder out = new StringBuilder("[后台子代理完成通知]\n");
        out.append("agent_id: ").append(plan.agentId()).append(" | name: ").append(plan.displayName())
            .append(" | depth: ").append(depth).append(" | status: ").append(status).append('\n');
        if (!changed.isEmpty()) {
            out.append("changed_files: ").append(changed).append('\n');
        }
        if (!checks.isEmpty()) {
            out.append("checks: ").append(checks).append('\n');
        }
        if (worktreeBranch != null && !worktreeBranch.isEmpty()) {
            out.append("worktree_branch: ").append(worktreeBranch).append('\n');
        }
        out.append("摘要：").append(abbreviate(summary, 500));
        return out.toString();
    }

    static String abbreviate(String text, int max) {
        String one = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return one.length() <= max ? one : one.substring(0, max - 1) + "…";
    }
}
