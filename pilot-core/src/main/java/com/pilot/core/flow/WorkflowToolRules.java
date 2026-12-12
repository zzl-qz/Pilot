package com.pilot.core.flow;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.plan.PlanItem;

/** 工作流守卫的纯规则判定与解析辅助：参数归类、计划完整性校验、阶段阻断文案与枚举解析。 */
final class WorkflowToolRules {
    private static final Set<String> SWARM_READ_ACTIONS = Set.of("read", "list", "status", "board", "get");
    private static final Set<String> MUTATING_SPAWN_MODES = Set.of("worker", "write", "edit", "coder");

    private WorkflowToolRules() {
    }

    static boolean isInlinePlanArtifact(Map<String, Object> args) {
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

    static boolean isMutatingSpawn(Map<String, Object> args) {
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

    static boolean isMutatingSwarmBoard(Map<String, Object> args) {
        String action = lowerArg(args, "action");
        return !action.isEmpty() && !SWARM_READ_ACTIONS.contains(action);
    }

    static boolean isMutatingMapReduce(Map<String, Object> args) {
        return "save_selector".equals(lowerArg(args, "action"));
    }

    private static String lowerArg(Map<String, Object> args, String key) {
        if (args == null) {
            return "";
        }
        Object val = args.get(key);
        return val == null ? "" : String.valueOf(val).strip().toLowerCase(Locale.ROOT);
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

    static WorkflowGuard.Phase parsePhase(String raw) {
        if (raw == null || raw.isBlank()) {
            return WorkflowGuard.Phase.CLASSIFYING;
        }
        try {
            return WorkflowGuard.Phase.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return WorkflowGuard.Phase.CLASSIFYING;
        }
    }

    static WorkflowGuard.RequestCategory parseCategoryOrDefault(String raw, WorkflowGuard.RequestCategory fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return WorkflowGuard.RequestCategory.parse(raw);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    static String rejectMutatingToolMessage(WorkflowGuard.Phase current, WorkflowGuard.RequestCategory category,
        String toolName) {
        return switch (current) {
            case CLASSIFYING -> "ERROR: [工作流硬门禁·入口分流] 当前尚未完成请求分类，严禁调用写入或修改工具（" + toolName
                + "）。请先调用 classify_request 判断任务类型（PURE_QA / RESEARCH / NEEDS_CLARIFICATION / SIMPLE_EDIT / COMPLEX_CODING）。";
            case READ_ONLY_ANSWER -> "ERROR: [工作流硬门禁·只读模式] 本任务已分类为 " + category + "（无需修改代码），全程禁止调用写文件或修改命令（" + toolName
                + "）。请直接基于只读查询结果回答用户。";
            case CLARIFYING -> "ERROR: [工作流硬门禁·待澄清] 本任务边界模糊（NEEDS_CLARIFICATION），严禁擅自修改文件或执行写命令（" + toolName
                + "）。请直接向用户提出明确的澄清问题并等待回复。";
            case PLAN_ONLY -> "ERROR: [工作流硬门禁·只读规划模式] 当前处于只读 /plan 规划模式，禁止修改文件或执行副作用工具（" + toolName
                + "）。请仅使用只读工具完成分析，并通过 update_plan 或文本输出完整实施计划交由用户确认。";
            case PLANNING, AWAITING_PLAN_APPROVAL -> "ERROR: [工作流硬门禁·计划审批卡点] 编码计划尚未获得用户确认，严禁修改任何文件或执行写命令（" + toolName
                + "）。请先通过 update_plan 完善含「每步验证方式」的任务清单，再调用 request_plan_approval 暂停等待用户确认。";
            default -> "ERROR: [工作流硬门禁] 当前阶段 " + current + " 禁止调用修改类工具（" + toolName + "）。";
        };
    }

    static String planningClassificationMessage(WorkflowGuard.RequestCategory category, String reason) {
        return "[请求分类已锁定] 类型=" + category + "（需要编码）| 原因：" + reason
            + "\n当前进入计划阶段（PLANNING），写工具仍保持锁定。请先只读定位必要代码，用 update_plan 制定含「每步验证方式」的计划，然后调用 request_plan_approval 暂停等待用户确认；确认前不得修改任何文件。";
    }

    static String classificationInputError(boolean lockedReadOnly, WorkflowGuard.Phase phase,
        WorkflowGuard.RequestCategory nextCategory, boolean needsCodeChanges, List<String> questions) {
        if (lockedReadOnly && nextCategory.isCoding()) {
            return "ERROR: 当前会话处于锁定只读阶段（" + phase + "），禁止通过 classify_request 切换为编码修改模式。";
        }
        if (nextCategory.isCoding() && !needsCodeChanges) {
            return "ERROR: 分类 " + nextCategory
                + " 属于编码任务，needsCodeChanges 必须为 true；若不需要改代码，请改选 PURE_QA / RESEARCH / NEEDS_CLARIFICATION。";
        }
        if (!nextCategory.isCoding() && needsCodeChanges) {
            return "ERROR: 分类 " + nextCategory
                + " 属于非编码任务，严禁修改文件，needsCodeChanges 必须为 false；若确实需要改代码，请改选 SIMPLE_EDIT / COMPLEX_CODING。";
        }
        if (nextCategory == WorkflowGuard.RequestCategory.NEEDS_CLARIFICATION
            && (questions == null || questions.stream().allMatch(q -> q == null || q.isBlank()))) {
            return "ERROR: 分类为 NEEDS_CLARIFICATION 时必须在 clarificationQuestions 中列出至少 1 个具体的澄清问题。";
        }
        return null;
    }
}
