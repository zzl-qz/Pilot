package com.pilot.core.flow;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.core.flow.WorkflowGuard.Phase;
import com.pilot.core.flow.WorkflowGuard.RequestCategory;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.plan.PlanItem;

/** 工作流守卫的工具参数判定辅助：识别只读内联计划、可写子代理、蜂群写操作与 MapReduce 选择器落盘。 */
final class WorkflowToolRules {
    /** 仅完整匹配简短的进度询问。附带任何其他指令都要重新核对任务范围。 */
    static final Pattern PROGRESS_QUERY =
        Pattern.compile("(?:(?:现在|目前|当前)?(?:进度|进展)(?:如何|怎么样|到哪了|呢)?|(?:any )?(?:progress|status)(?: update)?)[?？]?",
            Pattern.CASE_INSENSITIVE);

    /** 非编码/未审批阶段仍允许的只读元数据工具（不改业务源码）。 */
    private static final Set<String> WORKFLOW_METADATA_TOOLS =
        Set.of(ToolNames.CLASSIFY_REQUEST, ToolNames.UPDATE_PLAN, ToolNames.REQUEST_PLAN_APPROVAL, ToolNames.ASK_USER,
            "enable_tools", ToolNames.USE_SKILL, ToolNames.PROMOTE_GOAL);

    private static final Set<String> SWARM_READ_ACTIONS = Set.of("read", "list", "status", "board", "get");
    private static final Set<String> MUTATING_SPAWN_MODES = Set.of("worker", "write", "edit", "coder");
    private static final Pattern FILE_MENTION = Pattern.compile(
        "(?<![\\w./\\\\:-])(?:`([^`\\r\\n]+\\.[a-zA-Z]{1,10})`|([\\w./\\\\-]+\\.[a-zA-Z]{1,10}))(?![\\w./\\\\-])");
    private static final Pattern DIRECT_EDIT = Pattern.compile(
        "修改|修复|修正|改成|改为|替换|更正|纠正|改一下|只改|\\b(?:fix|edit|replace|change|correct|update)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern NO_PLAN_REQUESTED =
        Pattern.compile("(?:无需|不用|不需要|不必|不要)(?:再)?(?:提交|列出|列|等我)?(?:确认|审批|计划|方案)"
            + "|\\b(?:without|no|skip) (?:a |my )?(?:plan|approval|confirmation)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern REVIEW_FIRST = Pattern.compile(
        "计划|方案|审批|确认|同意|授权|只读|别(?:把|动|改|修)|不要|不改|禁止|能否|是否|[?？]|重构|跨模块|迁移|权限|鉴权|支付|部署|发布|推送"
            + "|\\b(?:plan|approval|approve|confirm|review|before|wait|refactor|migration|auth|deploy|publish|push|don't|do not)\\b",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern SOURCE_OR_TEXT =
        Pattern.compile("[^/]+\\.(?:java|kt|ts|tsx|js|jsx|mjs|cjs|py|go|rs|c|h|cpp|css|scss|html|vue|md|txt|rst|adoc)",
            Pattern.CASE_INSENSITIVE);

    private WorkflowToolRules() {
    }

    /** 只接纳原话中唯一、已有的工作区相对路径。不能把搜索命中、同名文件或软链目标当作用户指定的文件。 */
    static Path singleEditTarget(Path workspace, String goal) {
        String scope = NO_PLAN_REQUESTED.matcher(goal).replaceAll(" ");
        if (workspace == null || GoalIntent.isExplicitReadOnly(goal) || GoalIntent.looksLikeResearch(goal)
            || REVIEW_FIRST.matcher(scope).find()) {
            return null;
        }
        var mentions = FILE_MENTION.matcher(goal);
        if (!mentions.find()) {
            return null;
        }
        String file = (mentions.group(1) == null ? mentions.group(2) : mentions.group(1)).replace('\\', '/');
        String instruction = goal.substring(0, mentions.start()) + " " + goal.substring(mentions.end());
        if (mentions.find() || !DIRECT_EDIT.matcher(instruction).find()) {
            return null;
        }
        return resolveSingleEdit(workspace, file);
    }

    static Path resolveSingleEdit(Path workspace, String file) {
        if (file == null || file.isBlank() || SensitiveFileGuard.isSensitivePath(file)) {
            return null;
        }
        try {
            Path relative = workspace.getFileSystem().getPath(file);
            if (relative.getRoot() != null || !SOURCE_OR_TEXT.matcher(relative.getFileName().toString()).matches()) {
                return null;
            }
            for (Path part : relative) {
                if (part.toString().startsWith(".") && !part.toString().equals(".")) {
                    return null;
                }
            }
            Path target = workspace.toRealPath().resolve(relative).normalize();
            return Files.isRegularFile(target) && target.equals(target.toRealPath()) ? target : null;
        } catch (IOException | InvalidPathException e) {
            return null;
        }
    }

    static boolean allowedBeforeApproval(Phase phase, String toolName, boolean writesFiles, boolean readOnlyForArgs,
        Map<String, Object> args, boolean allowBrowserAgent) {
        if (phase == Phase.PLAN_DECLINED && ToolNames.REQUEST_PLAN_APPROVAL.equals(toolName)) {
            return false;
        }
        if (WORKFLOW_METADATA_TOOLS.contains(toolName)) {
            return true;
        }
        if ("publish_artifact".equals(toolName)) {
            return isInlinePlanArtifact(args);
        }
        if (ToolNames.BROWSER_AGENT.equals(toolName) || ToolNames.BROWSER.equals(toolName)) {
            return allowBrowserAgent && phase != Phase.PLAN_ONLY;
        }
        if (ToolNames.SWARM_BOARD.equals(toolName) && isMutatingSwarmBoard(args)) {
            return false;
        }
        if (ToolNames.MAP_REDUCE.equals(toolName) && isMutatingMapReduce(args)) {
            return false;
        }
        return !writesFiles && readOnlyForArgs && !(ToolNames.SPAWN_AGENT.equals(toolName) && isMutatingSpawn(args));
    }

    static String denial(Phase current, RequestCategory category, String toolName) {
        return switch (current) {
            case CLASSIFYING -> "ERROR: [工作流硬门禁·入口分流] 当前尚未完成请求分类，严禁调用写入或修改工具（" + toolName
                + "）。请先调用 classify_request 判断任务类型（PURE_QA / RESEARCH / NEEDS_CLARIFICATION / SIMPLE_EDIT / COMPLEX_CODING）。";
            case READ_ONLY_ANSWER -> "ERROR: [工作流硬门禁·只读模式] 本任务已分类为 " + category + "（无需修改代码），全程禁止调用写文件或修改命令（" + toolName
                + "）。请直接基于只读查询结果回答用户。";
            case CLARIFYING -> "ERROR: [工作流硬门禁·待澄清] 本任务边界模糊（NEEDS_CLARIFICATION），严禁擅自修改文件或执行写命令（" + toolName
                + "）。请直接向用户提出明确的澄清问题并等待回复。";
            case PLAN_ONLY -> "ERROR: [工作流硬门禁·只读规划模式] 当前处于只读 /plan 规划模式，禁止修改文件或执行副作用工具（" + toolName
                + "）。请仅使用只读工具完成分析，并通过 update_plan 或文本输出完整实施计划交由用户确认。";
            case SCOPED_EDIT -> "ERROR: 本次小改仅允许用 edit_file 修改用户指定的文件。项目测试由收尾验证执行。"
                + "若确实需要扩大范围或权限已变化，先用 request_plan_approval 提交含验证方式的计划，等待确认。";
            case PLAN_DECLINED -> "ERROR: 计划未获批准，请停止实施，不要重复请求确认。";
            case PLANNING, AWAITING_PLAN_APPROVAL -> "ERROR: [工作流硬门禁·计划审批卡点] 编码计划尚未获得用户确认，严禁修改任何文件或执行写命令（" + toolName
                + "）。请用 request_plan_approval 提交含每步验证方式的计划，等待用户确认。";
            default -> "ERROR: [工作流硬门禁] 当前阶段 " + current + " 禁止调用修改类工具（" + toolName + "）。";
        };
    }

    static String validatePlanItems(List<PlanItem> items) {
        if (items.isEmpty()) {
            return "ERROR: 计划不能为空，请先分解出至少 1 个带验证方式的具体步骤。";
        }
        List<String> missingVerification =
            items.stream().filter(item -> item.verification().isBlank()).map(PlanItem::step).toList();
        if (!missingVerification.isEmpty()) {
            return "ERROR: 以下计划步骤缺少明确的验证方式（verification 字段必填）：" + String.join("；", missingVerification)
                + "。请为每一步补充具体测试命令、单测类名或可观测验收标准后再提交审批。";
        }
        return null;
    }

    private static boolean isInlinePlanArtifact(Map<String, Object> args) {
        if (args == null) {
            return false;
        }
        Object path = args.get("path");
        if (path != null && !String.valueOf(path).isBlank()) {
            return false;
        }
        String kind = lowerArg(args, "kind");
        return "implementation_plan".equals(kind) || "task_list".equals(kind);
    }

    private static boolean isMutatingSpawn(Map<String, Object> args) {
        if (args == null) {
            return false;
        }
        if (Boolean.TRUE.equals(args.get("write")) || Boolean.TRUE.equals(args.get("worktree"))) {
            return true;
        }
        String mode = lowerArg(args, "mode");
        if (MUTATING_SPAWN_MODES.contains(mode)) {
            return true;
        }
        String isolation = lowerArg(args, "isolation");
        if ("worktree".equals(isolation)) {
            return true;
        }
        String agent = lowerArg(args, "agent");
        if (!agent.isEmpty() && !"read".equals(mode)) {
            return true;
        }
        return !lowerArg(args, "resumeAgentId").isEmpty() || !lowerArg(args, "resume_agent_id").isEmpty();
    }

    private static boolean isMutatingSwarmBoard(Map<String, Object> args) {
        String action = lowerArg(args, "action");
        return !action.isEmpty() && !SWARM_READ_ACTIONS.contains(action);
    }

    private static boolean isMutatingMapReduce(Map<String, Object> args) {
        return "save_selector".equals(lowerArg(args, "action"));
    }

    private static String lowerArg(Map<String, Object> args, String key) {
        if (args == null) {
            return "";
        }
        Object val = args.get(key);
        return val == null ? "" : String.valueOf(val).strip().toLowerCase(Locale.ROOT);
    }
}
