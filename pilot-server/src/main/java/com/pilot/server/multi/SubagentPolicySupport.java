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

    /** 先确定本轮能否写入，分配了负责路径就再把写入范围限定到这些路径。 */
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

    /** 在父任务配置上补充子代理的限制，让它知道能否继续派活、该找谁审批。 */
    static AgentLoop.Config buildChildConfig(AgentLoop.Config parent, int maxSteps, ExecutionPlan plan,
        AgentScope scope, int childDepth, int maxDepth, boolean hasApprovalBroker) {
        // 只读任务里还有一类能运行检查命令，需要单独说明。
        String isolationPrompt =
            "write".equals(plan.mode()) ? SubagentService.WRITE_ISOLATION_PROMPT : (!scope.allowCommands().isEmpty()
                ? SubagentService.VERIFY_ISOLATION_PROMPT : SubagentService.READ_ISOLATION_PROMPT);
        String depthClause = childDepth < maxDepth
            ? " 当前嵌套深度 " + childDepth + "/" + maxDepth + "（必要时可继续派生子代理，受总深度 " + maxDepth + " 层上限约束）。"
            : " 当前已达最大嵌套深度 " + childDepth + "/" + maxDepth + "，严禁再派生子代理。";
        String approvalClause = "";
        // 后台有没有人能接收审批，决定了遇到未授权操作时应该等待还是换个做法。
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

    /** 交代本轮要做什么、在哪个目录做，以及哪些文件归这个子代理负责。 */
    static String buildPrompt(ExecutionPlan plan, boolean swarmActive) {
        String goal = plan.profile() == null ? plan.task() : plan.profile().prefixGoal(plan.task());
        String prompt;
        // 续跑时已经带着上轮对话，只需说明这次新增的要求。
        if (plan.resuming()) {
            prompt = "继续当前子代理任务。对话历史中已保留你先前的结论与工作上下文，不要从头重复读取未变化文件。新的指令：" + goal;
        } else if ("write".equals(plan.mode())) {
            prompt = PROMPTS.render("subagent/task-write", Map.of("task", goal)).strip();
        } else {
            prompt = PROMPTS.render("subagent/task", Map.of("task", goal)).strip();
        }
        // 工作树可能创建失败，按实际分配结果告诉子代理该用哪个目录。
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
        // 只有开了消息板才交代认领流程，附上成员编号以免同名时认错人。
        if (!swarmActive) return prompt;
        String identity = plan.displayName() != null && !plan.displayName().isBlank()
            && !plan.displayName().equalsIgnoreCase(plan.agentId())
                ? plan.agentId() + "（别名 " + plan.displayName() + "）" : plan.agentId();
        return prompt + "\n[蜂群消息板已启用] 先调用 swarm_board(action=\"status\") 查看共享契约与任务，并用 claim_task 认领子任务；"
            + "遇阻塞或接口变更立即 post(..., content=\"@coordinator ...\")，无法继续时 release_task 释放，完成后务必调用 complete_task 汇报精炼验证结论；"
            + "你的成员标识为 " + identity + "。";
    }

    /** 可写角色能执行命令时也能用验收工具，但明确禁用的工具不能借此放行。 */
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

    /** 给父任务的权限检查再加一层角色限制，先排除子代理无权做的操作。 */
    static PermissionGate scopedPermissionGate(PermissionGate base, AgentScope scope, String roleName,
        boolean allowNestedSpawn) {
        String label = roleName == null || roleName.isBlank() ? "子代理" : "代理 " + roleName;
        return new PermissionGate() {
            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                // 消息板和本轮允许的子任务管理操作单独放行，其余工具按角色检查。
                if (isBypassedControlTool(call.name(), allowNestedSpawn)) {
                    return PermissionResult.allow();
                }
                if (!scope.allowsTool(call.name()) && !allowsE2eTool(scope, call.name())) {
                    return PermissionResult.deny(label + " 不允许使用工具 " + call.name());
                }
                Map<String, Object> callArgs = call.args();
                // 普通命令和启动服务都能执行程序，两个入口都要检查命令范围。
                if (ToolNames.RUN_COMMAND.equals(call.name())) {
                    return checkCommandScope(base, scope, label, call, tool, callArgs);
                }
                PermissionResult serviceDenied = ToolNames.MANAGE_SERVICE.equals(call.name())
                    ? checkManageServiceScope(scope, label, callArgs) : null;
                if (serviceDenied != null) return serviceDenied;
                if (!scope.writable() && !tool.readOnly(callArgs)) {
                    return PermissionResult.deny(label + " 为只读角色，禁止写操作 " + call.name());
                }
                // 路径检查通过后还得遵守父任务的权限设置。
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

    /** 管理服务也可能启动任意命令，要检查命令本身和它运行的目录。 */
    private static PermissionResult checkManageServiceScope(AgentScope scope, String label,
        Map<String, Object> callArgs) {
        if (!scope.writable()) {
            return PermissionResult.deny(label + " 为只读角色，禁止使用 manage_service");
        }
        String action = callArgs == null ? "" : SubagentSupport.text(callArgs.get("action")).toLowerCase(Locale.ROOT);
        // 查询和停止已有服务不会新起进程，只有启动时才需要核对这些参数。
        if (!"start".equals(action)) return null;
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
        return null;
    }

    private static boolean isBypassedControlTool(String toolName, boolean allowNestedSpawn) {
        if (ToolNames.SWARM_BOARD.equals(toolName)) {
            return true;
        }
        return allowNestedSpawn && (ToolNames.SPAWN_AGENT.equals(toolName) || ToolNames.WAIT_AGENTS.equals(toolName)
            || ToolNames.CLOSE_AGENT.equals(toolName));
    }

    /** 只读角色必须明确列出可执行的命令，匹配后还要通过父任务的检查。 */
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

    /** 复制和移动涉及两个位置，来源和目标都要在角色允许的范围内。 */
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

    /** 对话压缩后模型可能已看不到读过的内容，修改文件前需要重新确认。 */
    static void wireContextShrinkListener(AgentLoop loop, ToolRegistry tools) {
        ReadGuard guard = readGuardOf(tools);
        if (guard != null) {
            loop.withContextShrinkListener(guard::invalidateDeliveredViews);
        }
    }

    /** 后台没有人能接收审批时，把需要人工决定的操作直接退回，避免一直挂着。 */
    static PermissionGate backgroundAutoDenyGate(PermissionGate base) {
        return new PermissionGate() {
            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                PermissionResult decision = base.check(call, tool);
                if (decision.decision() == PermissionDecision.ASK) {
                    return PermissionResult.deny("后台子代理运行于非交互模式，未预审批的工具 " + call.name() + " 已自动拒绝（" + decision.reason()
                        + "）；请改用已预审批/只读工具或向父代理汇报阻塞。");
                }
                // 权限检查通过后，工具本身仍可能要求用户亲自确认。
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

    /** 从父任务分来的工具里去掉能继续派活或接管整个会话的操作。 */
    static ToolRegistry withoutRecursion(ToolRegistry parent, ToolRegistry source) {
        ToolRegistry copy = new ToolRegistry(parent);
        source.tools().stream().filter(tool -> !FORBIDDEN_TOOLS.contains(tool.name())).forEach(copy::register);
        // 子工具表关闭时必须一并释放源注册表登记的资源（LSP 管理器、临时会话等），否则每个子代理都漏一份。
        copy.copyCloseHooksFrom(source);
        return copy;
    }

    /** 识别仓库尚未建立或还没有提交的情况，供上层决定是否换用普通目录。 */
    static boolean isRecoverableNonWorktreeError(String reason) {
        if (reason == null) {
            return false;
        }
        String lower = reason.toLowerCase(Locale.ROOT);
        return lower.contains("不是 git 仓库") || lower.contains("没有提交") || lower.contains("尚未提交")
            || lower.contains("not a git repository") || lower.contains("invalid reference") || lower.contains("unborn")
            || lower.contains("no commit");
    }

    /** 把两种路径分隔符统一后去重，保留父任务分派时的顺序。 */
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

    /** 把已改文件、做过的检查和未完成步骤列在一起，便于父任务核对进度。 */
    static String resultManifest(ExecutionPlan plan, int depth, List<String> changed, List<String> checks,
        RunCompleted completed) {
        List<String> openSteps = completed == null ? List.of() : completed.openSteps();
        return "\n\n<subagent_result>\nagent_id: " + plan.agentId() + "\ndepth: " + depth + "\nmode: " + plan.mode()
            + "\nbackground: " + plan.background() + "\nchanged_files: " + changed + "\nchecks: " + checks
            + "\nopen_steps: " + openSteps + "\n</subagent_result>";
    }

    /** 通知父任务哪个后台子代理结束了，以及接下来该检查哪些改动。 */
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
        // 用独立工作树的任务还要带上分支名，方便找到尚未合入的代码。
        if (worktreeBranch != null && !worktreeBranch.isEmpty()) {
            out.append("worktree_branch: ").append(worktreeBranch).append('\n');
        }
        // 通知会进入父任务的对话，只带一小段总结。
        out.append("摘要：").append(abbreviate(summary, 500));
        return out.toString();
    }

    static String abbreviate(String text, int max) {
        String one = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return one.length() <= max ? one : one.substring(0, max - 1) + "…";
    }
}
