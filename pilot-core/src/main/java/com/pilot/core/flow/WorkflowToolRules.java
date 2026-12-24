package com.pilot.core.flow;

import com.pilot.core.flow.WorkflowGuard.GateAction;
import com.pilot.core.flow.WorkflowGuard.GateActionType;
import com.pilot.core.flow.WorkflowGuard.Phase;
import com.pilot.core.flow.WorkflowGuard.PlanSubmissionResult;
import com.pilot.core.flow.WorkflowGuard.RequestCategory;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.quality.VerificationCheck;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工作流守卫的纯规则判定与文案辅助：单文件范围解析、工具放行规则、计划校验、阶段阻断文案与枚举解析
 */
final class WorkflowToolRules {

    // 仅完整匹配简短进度询问；附带其他指令时须重新核对任务范围
    static final Pattern PROGRESS_QUERY = Pattern.compile(
            "(?:(?:现在|目前|当前)?(?:进度|进展)(?:如何|怎么样|到哪了|呢)?|(?:any )?(?:progress|status)(?: update)?)[?？]?",
            Pattern.CASE_INSENSITIVE);

    // 非编码/未审批阶段仍放行的只读元数据工具（不改业务源码）
    private static final Set<String> WORKFLOW_METADATA_TOOLS = Set.of(
            ToolNames.CLASSIFY_REQUEST, ToolNames.UPDATE_PLAN, ToolNames.REQUEST_PLAN_APPROVAL,
            ToolNames.ASK_USER, "enable_tools", ToolNames.USE_SKILL, ToolNames.PROMOTE_GOAL);
    private static final Set<String> SWARM_READ_ACTIONS = Set.of("read", "list", "status", "board", "get");
    private static final Set<String> MUTATING_SPAWN_MODES = Set.of("worker", "write", "edit", "coder");
    private static final Set<String> READ_ONLY_SPAWN_MODES = Set.of("read", "readonly", "read_only");
    private static final Set<String> READ_ONLY_BUILTIN_AGENTS = Set.of(
            "explorer", "research", "researcher", "reviewer", "auditor", "readonly", "read_only");

    private static final Pattern FILE_MENTION = Pattern.compile(
            "(?<![\\w./\\\\:-])(?:`([^`\\r\\n]+\\.[a-zA-Z]{1,10})`|([\\w./\\\\-]+\\.[a-zA-Z]{1,10}))(?![\\w./\\\\-])");
    private static final Pattern DIRECT_EDIT = Pattern.compile(
            "修改|修复|修正|改成|改为|替换|更正|纠正|改一下|只改|\\b(?:fix|edit|replace|change|correct|update)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NO_PLAN_REQUESTED = Pattern.compile(
            "(?:无需|不用|不需要|不必|不要)(?:再)?(?:提交|列出|列|等我)?(?:确认|审批|计划|方案)"
                    + "|\\b(?:without|no|skip) (?:a |my )?(?:plan|approval|confirmation)\\b",
            Pattern.CASE_INSENSITIVE);
    // 单文件免审批快车道（SCOPED_EDIT）的额外风险与疑问守卫
    private static final Pattern SINGLE_EDIT_SCOPE_GUARD = Pattern.compile(
            "计划|方案|审批|确认|同意|授权|只读|别(?:把|动|改|修)|不改|禁止|如何|怎么|能否|是否|跨模块|迁移|权限|鉴权|支付|部署|发布|推送"
                    + "|\\b(?:plan|approval|approve|confirm|migration|auth|deploy|publish|push)\\b",
            Pattern.CASE_INSENSITIVE);
    // 高风险不可逆外部操作：即使启用 SIMPLE_EDIT 快车道仍须审批计划
    private static final Pattern HIGH_RISK_PLAN_REVIEW = Pattern.compile(
            "跨模块|迁移|部署|发布|推送|\\b(?:migration|deploy|publish|push)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXPLICIT_PLAN_APPROVAL_REQUEST = Pattern.compile(
            "(?:先(?:给|出|列|写|提交|制定|看)(?:个|一份|一下)?(?:实施)?(?:计划|方案|规划)"
                    + "|先(?:做好|做个|做一份)?规划"
                    + "|(?:计划|方案|规划)(?:确认|审批|批准)后(?:再|才)"
                    + "|(?:先)?(?:等我|待我)(?:确认|审批|批准|同意)(?:后再|后|再)"
                    + "|(?:提交|发起)(?:实施)?(?:计划|方案)(?:审批|确认)?"
                    + "|\\b(?:plan|propose a plan|show(?: me)? a plan) (?:first|before)\\b"
                    + "|\\b(?:wait for|after|before) (?:my )?(?:approval|confirmation)\\b"
                    + "|\\brequire[sd]? (?:plan )?approval\\b)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SOURCE_OR_TEXT = Pattern.compile(
            "[^/]+\\.(?:java|kt|ts|tsx|js|jsx|mjs|cjs|py|go|rs|c|h|cpp|css|scss|html|vue|md|txt|rst|adoc)",
            Pattern.CASE_INSENSITIVE);

    private WorkflowToolRules() {
    }

    /**
     * 只接纳原话中唯一且已存在的工作区相对路径；不将搜索命中、同名文件或软链目标当作用户指定文件
     */
    static Path singleEditTarget(Path workspace, String goal) {
        // 先剔除“无需计划”之类的话，防止误触发下面的计划/审批守卫词，再拦掉只读、调研和高风险请求
        String scope = NO_PLAN_REQUESTED.matcher(goal).replaceAll(" ");
        if (workspace == null || GoalIntent.isExplicitReadOnly(goal) || GoalIntent.isResearchOnly(goal)
                || SINGLE_EDIT_SCOPE_GUARD.matcher(scope).find()) {
            return null;
        }

        // 从原话里捞文件提及：必须恰好只提了一个文件，且剩下文本里有明确的直接修改动词
        Matcher mentions = FILE_MENTION.matcher(goal);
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

    /**
     * 校验并规范化单文件快改目标：禁敏感文件、禁绝对路径、禁隐藏目录、禁软链逃逸
     */
    static Path resolveSingleEdit(Path workspace, String file) {
        if (file == null || file.isBlank() || SensitiveFileGuard.isSensitivePath(file)) {
            return null;
        }

        // 只接受工作区下的普通源码/文本相对路径，并比对 realPath 防止通过软链绕出边界
        try {
            Path relative = workspace.getFileSystem().getPath(file);
            if (relative.getRoot() != null
                    || !SOURCE_OR_TEXT.matcher(relative.getFileName().toString()).matches()
                    || hasHiddenPathSegment(relative)) {
                return null;
            }
            Path target = workspace.toRealPath().resolve(relative).normalize();
            return Files.isRegularFile(target) && target.equals(target.toRealPath()) ? target : null;
        } catch (IOException | InvalidPathException e) {
            return null;
        }
    }

    /**
     * 检查相对路径里是否包含以点开头的隐藏目录/文件（放行当前目录 "."）
     */
    private static boolean hasHiddenPathSegment(Path relative) {
        for (Path part : relative) {
            String name = part.toString();
            if (name.startsWith(".") && !".".equals(name)) return true;
        }
        return false;
    }

    /**
     * 判断某个工具在“计划未获批/非编码阶段”是否允许放行
     */
    static boolean allowedBeforeApproval(Phase phase, String toolName, boolean writesFiles, boolean readOnlyForArgs,
                                         Map<String, Object> args, boolean allowBrowserAgent) {
        // 计划已经被用户拒了，就不许再调 request_plan_approval 死缠烂打
        if (phase == Phase.PLAN_DECLINED && ToolNames.REQUEST_PLAN_APPROVAL.equals(toolName)) {
            return false;
        }
        if (WORKFLOW_METADATA_TOOLS.contains(toolName)) {
            return true;
        }
        if ("publish_artifact".equals(toolName)) {
            return isInlinePlanArtifact(args);
        }

        // 浏览器代理只在明确开启且非 /plan 只读规划模式下放行
        if (ToolNames.BROWSER_AGENT.equals(toolName) || ToolNames.BROWSER.equals(toolName)) {
            return allowBrowserAgent && phase != Phase.PLAN_ONLY;
        }

        // 拦截带写副作用的蜂群协作、批处理与子代理派生调用，纯只读工具才放行
        if (ToolNames.SWARM_BOARD.equals(toolName) && isMutatingSwarmBoard(args)) {
            return false;
        }
        if (ToolNames.MAP_REDUCE.equals(toolName) && isMutatingMapReduce(args)) {
            return false;
        }
        return !writesFiles && readOnlyForArgs && !(ToolNames.SPAWN_AGENT.equals(toolName) && isMutatingSpawn(args));
    }

    /**
     * 按当前所处阶段拼出对应的硬拒绝报错文案，明确告诉模型下一步该干什么
     */
    static String denial(Phase current, RequestCategory category, String toolName) {
        // 按阶段分支给出可执行的纠偏指引，避免只丢一句冷冰冰的拒绝
        return switch (current) {
            case CLASSIFYING -> "ERROR: [工作流硬门禁·入口分流] 当前尚未完成请求分类，严禁调用写入或修改工具（" + toolName
                    + "）。请先调用 classify_request 判断任务类型（PURE_QA / RESEARCH / NEEDS_CLARIFICATION / SIMPLE_EDIT / COMPLEX_CODING）。";
            case READ_ONLY_ANSWER -> ToolNames.RUN_COMMAND.equals(toolName)
                    ? "ERROR: [工作流硬门禁·只读模式] 本任务已分类为 " + category
                    + "（无需修改代码），禁止执行可能修改工作区的命令；仅放行安全只读诊断命令（如 which/where/command -v、--version/-V、pip list、git status/diff/log 等）。请改用只读诊断命令或只读文件工具完成排查。"
                    : "ERROR: [工作流硬门禁·只读模式] 本任务已分类为 " + category + "（无需修改代码），全程禁止调用写文件或修改命令（" + toolName
                    + "）。请直接基于只读查询结果回答用户。";
            case CLARIFYING -> "ERROR: [工作流硬门禁·待澄清] 本任务边界模糊（NEEDS_CLARIFICATION），严禁擅自修改文件或执行写命令（" + toolName
                    + "）。请直接向用户提出明确的澄清问题并等待回复。";
            case PLAN_ONLY -> "ERROR: [工作流硬门禁·只读规划模式] 当前处于只读 /plan 规划模式，禁止修改文件或执行副作用工具（" + toolName
                    + "）。请仅使用只读工具完成分析，并通过 update_plan 或文本输出完整实施计划交由用户确认。";
            case SCOPED_EDIT -> "ERROR: 本次小改仅允许用 edit_file 修改用户指定的文件，以及运行只读/测试/构建类命令验证。"
                    + "若确实需要扩大范围或权限已变化，先用 request_plan_approval 提交含验证方式的计划，等待确认。";
            case PLAN_DECLINED -> "ERROR: 计划未获批准，请停止实施，不要重复请求确认。";
            case PLANNING, AWAITING_PLAN_APPROVAL -> "ERROR: [工作流硬门禁·计划审批卡点] 编码计划尚未获得用户确认，严禁修改任何文件或执行写命令（" + toolName
                    + "）。请用 request_plan_approval 提交含每步验证方式的计划，等待用户确认。";
            default -> "ERROR: [工作流硬门禁] 当前阶段 " + current + " 禁止调用修改类工具（" + toolName + "）。";
        };
    }

    /**
     * 校验计划步骤是否非空且每一步都填了明确验证方式，通过返回 null
     */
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

    /**
     * 安全解析持久化的阶段名，空值或未知旧枚举兜底回退 CLASSIFYING
     */
    static Phase parsePhase(String raw) {
        if (raw == null || raw.isBlank()) {
            return Phase.CLASSIFYING;
        }
        try {
            return Phase.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return Phase.CLASSIFYING;
        }
    }

    /**
     * 安全解析持久化的任务分类名，失败时返回调用方指定的兜底分类
     */
    static RequestCategory parseCategoryOrDefault(String raw, RequestCategory fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return RequestCategory.parse(raw);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    /**
     * 判断该目标是否必须走编码前计划审批（只读、用户显式要求先看计划，或涉及部署/迁移等高风险操作）
     */
    static boolean requiresPlanReview(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        String scope = NO_PLAN_REQUESTED.matcher(goal).replaceAll(" ");
        return GoalIntent.isExplicitReadOnly(goal) || isExplicitPlanApprovalRequest(goal)
                || HIGH_RISK_PLAN_REVIEW.matcher(scope).find();
    }

    /**
     * 判断用户原话有没有明说“先给计划/等我确认后再改”
     */
    static boolean isExplicitPlanApprovalRequest(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        String scope = NO_PLAN_REQUESTED.matcher(goal).replaceAll(" ");
        return EXPLICIT_PLAN_APPROVAL_REQUEST.matcher(scope).find();
    }

    static String scopedEditMessage() {
        return "已限定单文件修改（SCOPED_EDIT）。读过原文后只用 edit_file 修改用户指定的文件，无需列计划或等待确认。"
                + "完成后自行运行项目测试或构建验证。若需扩大范围，先提交计划等待确认。";
    }

    /**
     * 限定单文件修改阶段仍允许运行只读、测试或构建类命令；其他命令仍需走计划确认
     */
    static boolean isScopedVerificationCommand(Map<String, Object> args) {
        Object raw = args == null ? null : args.get("command");
        if (raw == null || raw.toString().isBlank()) {
            return false;
        }
        return VerificationCheck.classifyCommand(raw.toString()) != VerificationCheck.Kind.OTHER;
    }

    static String fastTrackMessage(String reason) {
        return "[请求分类已锁定] 类型=SIMPLE_EDIT（局部明确改动·快车道）| 原因：" + reason
                + "\n写工具已直接解锁。请先阅读相关上下文再精准编辑，并在完成后通过真实构建或测试验证。";
    }

    /**
     * 拼出非编码分类锁定后的返回提示文案
     */
    static String nonCodingClassificationMessage(RequestCategory category, String reason) {
        return switch (category) {
            case PURE_QA -> "[请求分类已锁定] 类型=PURE_QA（无需写代码）| 原因：" + reason
                    + "\n写文件与写命令已全程锁定，请直接清晰作答，无需多余工具调用。";
            case RESEARCH -> "[请求分类已锁定] 类型=RESEARCH（无需写代码）| 原因：" + reason
                    + "\n写文件与写命令已全程锁定。请并发精准查阅最关键的一手文件或来源，拿到足以支撑结论的证据后尽快收敛作答，避免反复广撒网搜索或重复阅读同类内容。";
            case NEEDS_CLARIFICATION -> "[请求分类已锁定] 类型=NEEDS_CLARIFICATION（边界模糊，先澄清）| 原因：" + reason
                    + "\n写文件与写命令已锁定，请向用户输出上述澄清问题并结束本轮等待回复，不要擅自改代码。";
            default -> "";
        };
    }

    static String planningClassificationMessage(RequestCategory category, String reason) {
        return "[请求分类已锁定] 类型=" + category + "（需要编码）| 原因：" + reason
                + "\n当前进入计划阶段（PLANNING）。只读定位后用 request_plan_approval 提交含每步验证方式的计划。"
                + "已有 update_plan 清单可直接复用。确认前不得修改任何文件。";
    }

    static GateAction planPendingNudge(RequestCategory category) {
        return new GateAction(GateActionType.NUDGE, "编码任务尚未完成计划审批卡点",
                "[工作流硬门禁·编码前计划审批] 本任务已分类为 " + category + "（需要编码），但尚未提交计划并取得用户确认。\n"
                        + "请用 request_plan_approval 提交含每步验证方式的计划，等待确认。若查证后确实无需改代码，可改为 RESEARCH 或 NEEDS_CLARIFICATION。");
    }

    static GateAction classifyPendingNudge() {
        return new GateAction(GateActionType.NUDGE, "入口分类尚未完成，要求先调用 classify_request",
                "[工作流硬门禁·不可跳过] 你尚未调用 classify_request 完成入口请求分类，不能直接结束。\n"
                        + "请先调用 classify_request 输出分类判断（PURE_QA / RESEARCH / NEEDS_CLARIFICATION / SIMPLE_EDIT / COMPLEX_CODING），再按对应通道处理。");
    }

    /**
     * 检查当前阶段能否提交计划审批，不能提交（或已经批准过）时返回提前终结结果
     */
    static PlanSubmissionResult earlyPlanError(Phase phase, RequestCategory category, String persistedPlanPath) {
        return switch (phase) {
            case CLASSIFYING -> new PlanSubmissionResult(false, false,
                    "ERROR: 请先调用 classify_request 完成入口分类，再提交计划审批。", "");
            case PLAN_DECLINED -> new PlanSubmissionResult(false, false,
                    "ERROR: 计划未获批准，不要重复提交。", persistedPlanPath);
            case READ_ONLY_ANSWER, CLARIFYING -> new PlanSubmissionResult(false, false,
                    "ERROR: 当前分类为 " + category + "（非编码任务），不应提交编码计划。", "");
            case IMPLEMENTING -> new PlanSubmissionResult(true, true,
                    "当前计划已获批准并处于编码实施阶段。", persistedPlanPath);
            default -> null;
        };
    }

    /**
     * 根据审批结果（批准/退回修订/彻底拒批）生成给模型的下一步指令
     */
    static PlanSubmissionResult planDecisionResult(boolean approved, boolean revise, String feedback, String planPath) {
        if (approved) {
            return new PlanSubmissionResult(true, true,
                    "[计划已获用户批准] 计划已落盘至 `" + planPath + "`，写工具已解锁，请按计划逐步实施并在完成后通过独立验证门禁。", planPath);
        }
        if (!revise) {
            return new PlanSubmissionResult(true, false,
                    "[计划未获批准] 写工具仍锁定。请停止实施，不要重复请求确认。" + feedback, planPath);
        }
        return new PlanSubmissionResult(true, false,
                "[计划未获批准，写工具仍锁定] 用户反馈：" + feedback + "\n计划记录已更新至 `"
                        + planPath + "`。请根据反馈修订计划并重新调用 request_plan_approval，或若用户改为放弃编码请直接向用户确认说明。",
                planPath);
    }

    static PlanSubmissionResult planOnlyResult(String planPath) {
        return new PlanSubmissionResult(true, false,
                "[只读规划模式] 计划已落盘至 `" + planPath + "` 并发布到计划审查视图。当前为只读 /plan 模式，请直接向用户呈现计划并等待用户在界面批准执行。",
                planPath);
    }

    /**
     * 校验入口分类入参和当前阶段是否自洽，发现矛盾或越权时返回报错文案
     */
    static String classificationInputError(Phase phase, RequestCategory nextCategory, boolean needsCodeChanges,
                                           List<String> questions) {
        // 已锁定的只读/待澄清/拒批态，禁止靠再次分类偷偷解锁写权限
        if (phase == Phase.PLAN_ONLY || phase == Phase.CLARIFYING || phase == Phase.READ_ONLY_ANSWER
                || phase == Phase.PLAN_DECLINED) {
            return "ERROR: 当前处于 " + phase + " 阶段，不能通过重复分类改变任务范围。";
        }

        // 校验分类枚举和 needsCodeChanges 标志不能自相矛盾
        if (nextCategory.isCoding() && !needsCodeChanges) {
            return "ERROR: 分类 " + nextCategory
                    + " 属于编码任务，needsCodeChanges 必须为 true；若不需要改代码，请改选 PURE_QA / RESEARCH / NEEDS_CLARIFICATION。";
        }
        if (!nextCategory.isCoding() && needsCodeChanges) {
            return "ERROR: 分类 " + nextCategory
                    + " 属于非编码任务，严禁修改文件，needsCodeChanges 必须为 false；若确实需要改代码，请改选 SIMPLE_EDIT / COMPLEX_CODING。";
        }

        // 选了需要澄清就必须把具体问题列出来，不能空手卡住流程
        if (nextCategory == RequestCategory.NEEDS_CLARIFICATION
                && (questions == null || questions.stream().allMatch(q -> q == null || q.isBlank()))) {
            return "ERROR: 分类为 NEEDS_CLARIFICATION 时必须在 clarificationQuestions 中列出至少 1 个具体的澄清问题。";
        }
        return null;
    }

    /**
     * 判断 publish_artifact 是否只是发布内联计划/任务清单（不写工作区文件），这类才在审批前放行
     */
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

    /**
     * 判断 spawn_agent 是否可能带写权限或恢复旧写代理，避免在未审批阶段绕过主循环门禁
     */
    private static boolean isMutatingSpawn(Map<String, Object> args) {
        if (args == null) {
            return false;
        }

        // 显式要求写权限、隔离 worktree 或写类模式的一律算带写副作用
        if (Boolean.TRUE.equals(args.get("write")) || Boolean.TRUE.equals(args.get("worktree"))) {
            return true;
        }
        String mode = lowerArg(args, "mode");
        if (MUTATING_SPAWN_MODES.contains(mode)) {
            return true;
        }
        if ("worktree".equals(lowerArg(args, "isolation"))) {
            return true;
        }

        // 指定了非内置只读代理，或者恢复已有子代理会话的，也按有写风险拦下
        String agent = lowerArg(args, "agent");
        if (!agent.isEmpty() && !READ_ONLY_SPAWN_MODES.contains(mode) && !READ_ONLY_BUILTIN_AGENTS.contains(agent)) {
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

    /**
     * 安全取出参数字典里的字段并转成去空格小写字符串，缺省返回空串
     */
    private static String lowerArg(Map<String, Object> args, String key) {
        if (args == null) {
            return "";
        }
        Object val = args.get(key);
        return val == null ? "" : String.valueOf(val).strip().toLowerCase(Locale.ROOT);
    }
}
