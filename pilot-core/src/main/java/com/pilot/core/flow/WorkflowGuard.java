package com.pilot.core.flow;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.quality.VerificationCheck;

/**
 * 强约束研发工作流守卫（运行时状态机）：
 *
 * <ol>
 *   <li><b>入口强制分流（CLASSIFYING）</b>：物理锁死全部写文件与写命令，必须先经 {@code classify_request} 判定任务类别；</li>
 *   <li><b>非编码只读隔离（READ_ONLY_ANSWER / CLARIFYING）</b>：纯问答、调研、需澄清任务全程禁止写文件；</li>
 *   <li><b>编码前计划审批卡点（PLANNING → AWAITING_PLAN_APPROVAL）</b>：所有编码任务必须提交含「任务分解 + 每步验证方式」的计划，
 *       落盘至工作区 {@code .pilot/workflows/<sessionId>/plan.md} 并经用户确认后才解锁写工具；</li>
 *   <li><b>编码中阶段检查点（IMPLEMENTING）</b>：按步骤完成或每 3 个源码文件触发轻量编译/诊断检查。</li>
 * </ol>
 */
public final class WorkflowGuard {
    public static final int MID_CODING_CHECKPOINT_FILES = 3;
    private static final int MAX_STAGE_NUDGES = 2;

    /** 非编码/未审批阶段仍允许的只读元数据工具（不改业务源码）。 */
    private static final Set<String> WORKFLOW_METADATA_TOOLS =
        Set.of(ToolNames.CLASSIFY_REQUEST, ToolNames.UPDATE_PLAN, ToolNames.REQUEST_PLAN_APPROVAL, ToolNames.ASK_USER,
            "enable_tools", ToolNames.USE_SKILL, ToolNames.PROMOTE_GOAL);

    public enum RequestCategory {
        PURE_QA, RESEARCH, NEEDS_CLARIFICATION, SIMPLE_EDIT, COMPLEX_CODING;

        public boolean isCoding() {
            return this == SIMPLE_EDIT || this == COMPLEX_CODING;
        }

        public static RequestCategory parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("category 不能为空");
            }
            return RequestCategory.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        }
    }

    public enum Phase {
        DISABLED, CLASSIFYING, READ_ONLY_ANSWER, CLARIFYING, PLANNING, AWAITING_PLAN_APPROVAL, IMPLEMENTING, VERIFYING,
        DELIVERED, VERIFICATION_FAILED
    }

    public record PlanApprovalDecision(boolean approved, String feedback) {
        public static PlanApprovalDecision approve() {
            return new PlanApprovalDecision(true, "");
        }

        public static PlanApprovalDecision reject(String feedback) {
            return new PlanApprovalDecision(false, feedback == null ? "" : feedback.strip());
        }
    }

    @FunctionalInterface
    public interface PlanApprovalHandler {
        PlanApprovalDecision requestApproval(String summary, String planMarkdown, List<PlanItem> plan);
    }

    public record PlanSubmission(String summary, String testStrategy, List<PlanItem> plan) {
    }

    public record PlanSubmissionResult(boolean accepted, boolean approved, String message, String planPath) {
    }

    public enum GateActionType {
        ALLOW, NUDGE, HALT_CLARIFYING, HALT_BLOCKED
    }

    public record GateAction(GateActionType type, String reason, String guidance) {
        public static GateAction allow() {
            return new GateAction(GateActionType.ALLOW, "", "");
        }
    }

    private final boolean enabled;
    private final Path workspace;
    private final String sessionId;
    private final String goal;
    private final PlanApprovalHandler approvalHandler;
    private final BiConsumer<String, String> planArtifactPublisher;

    private volatile Phase phase;
    private volatile RequestCategory category;
    private volatile String categoryReason = "";
    private volatile List<String> clarificationQuestions = List.of();
    private volatile String persistedPlanPath = "";
    private volatile List<PlanItem> approvedPlan = List.of();
    private volatile int classifyNudges;
    private volatile int planNudges;
    private volatile int editsSinceCheckpoint;
    private volatile boolean checkpointDue;

    private WorkflowGuard(boolean enabled, Phase initialPhase, Path workspace, String sessionId, String goal,
        PlanApprovalHandler approvalHandler, BiConsumer<String, String> planArtifactPublisher) {
        this.enabled = enabled;
        this.phase = enabled ? initialPhase : Phase.DISABLED;
        this.workspace = workspace;
        this.sessionId = sessionId == null ? "default" : sessionId;
        this.goal = goal == null ? "" : goal;
        this.approvalHandler =
            approvalHandler == null ? (s, md, p) -> PlanApprovalDecision.reject("未配置计划审批处理器") : approvalHandler;
        this.planArtifactPublisher = planArtifactPublisher;
    }

    /** 关闭状态：供不测完整工作流的轻量单测使用。 */
    public static WorkflowGuard disabled() {
        return new WorkflowGuard(false, Phase.DISABLED, null, "default", "", null, null);
    }

    /** 标准入口：从强制分流阶段（CLASSIFYING）启动，确认前写工具全锁。 */
    public static WorkflowGuard enforce(Path workspace, String sessionId, String goal,
        PlanApprovalHandler approvalHandler, BiConsumer<String, String> planArtifactPublisher) {
        return new WorkflowGuard(true, Phase.CLASSIFYING, workspace, sessionId, goal, approvalHandler,
            planArtifactPublisher);
    }

    /** 从指定阶段启动（例如：用户已批准的计划续跑直接进入 IMPLEMENTING，或 /plan 进入 PLANNING，/review 进入 READ_ONLY_ANSWER）。 */
    public static WorkflowGuard startAt(Phase initialPhase, RequestCategory initialCategory, Path workspace,
        String sessionId, String goal, PlanApprovalHandler approvalHandler,
        BiConsumer<String, String> planArtifactPublisher) {
        WorkflowGuard guard =
            new WorkflowGuard(true, initialPhase, workspace, sessionId, goal, approvalHandler, planArtifactPublisher);
        guard.category = initialCategory;
        guard.categoryReason = "已由会话模式或前序确认直接确定";
        return guard;
    }

    public boolean enabled() {
        return enabled;
    }

    public Phase phase() {
        return phase;
    }

    public RequestCategory category() {
        return category;
    }

    public String categoryReason() {
        return categoryReason;
    }

    public String persistedPlanPath() {
        return persistedPlanPath;
    }

    public List<String> clarificationQuestions() {
        return clarificationQuestions;
    }

    /** 是否处于需要等待用户澄清回复的终态。 */
    public boolean isClarifying() {
        return enabled && phase == Phase.CLARIFYING;
    }

    /** 仅在明确获得批准进入 IMPLEMENTING 阶段时允许防停滞催改逻辑，杜绝非编码任务被反催写代码。 */
    public boolean allowsInvestigationEditNudge() {
        return !enabled || phase == Phase.IMPLEMENTING;
    }

    /**
     * 工具执行前置硬门禁：在 {@code PermissionGate} 之前拦截一切违背当前阶段的写入与副作用工具。
     * 返回 {@code null} 表示放行；返回非空文本表示硬拒绝（直接作为工具错误返回模型）。
     */
    public String checkToolCall(String toolName, boolean writesFiles, boolean readOnlyForArgs,
        Map<String, Object> args) {
        if (!enabled) {
            return null;
        }
        Phase current = phase;
        if (current == Phase.IMPLEMENTING || current == Phase.VERIFYING) {
            return null;
        }
        if (WORKFLOW_METADATA_TOOLS.contains(toolName)) {
            return null;
        }
        if ("publish_artifact".equals(toolName) && isInlinePlanArtifact(args)) {
            return null;
        }
        boolean mutatingSpawn = ToolNames.SPAWN_AGENT.equals(toolName) && isMutatingSpawn(args);
        if (!writesFiles && readOnlyForArgs && !mutatingSpawn) {
            return null;
        }
        return switch (current) {
            case CLASSIFYING -> "ERROR: [工作流硬门禁·入口分流] 当前尚未完成请求分类，严禁调用写入或修改工具（" + toolName
                + "）。请先调用 classify_request 判断任务类型（PURE_QA / RESEARCH / NEEDS_CLARIFICATION / SIMPLE_EDIT / COMPLEX_CODING）。";
            case READ_ONLY_ANSWER -> "ERROR: [工作流硬门禁·只读模式] 本任务已分类为 " + category + "（无需修改代码），全程禁止调用写文件或修改命令（" + toolName
                + "）。请直接基于只读查询结果回答用户。";
            case CLARIFYING -> "ERROR: [工作流硬门禁·待澄清] 本任务边界模糊（NEEDS_CLARIFICATION），严禁擅自修改文件或执行写命令（" + toolName
                + "）。请直接向用户提出明确的澄清问题并等待回复。";
            case PLANNING, AWAITING_PLAN_APPROVAL -> "ERROR: [工作流硬门禁·计划审批卡点] 编码计划尚未获得用户确认，严禁修改任何文件或执行写命令（" + toolName
                + "）。请先通过 update_plan 完善含「每步验证方式」的任务清单，再调用 request_plan_approval 暂停等待用户确认。";
            default -> "ERROR: [工作流硬门禁] 当前阶段 " + current + " 禁止调用修改类工具（" + toolName + "）。";
        };
    }

    /** 记录入口分类结果并推进状态机；允许在 PLANNING 发现无需改码时降级回只读/澄清，但严禁从只读态未经审批私自切编码态。 */
    public synchronized String recordClassification(RequestCategory nextCategory, String reason,
        boolean needsCodeChanges, List<String> questions) {
        if (!enabled) {
            return "工作流守卫未启用，已记录分类：" + nextCategory;
        }
        if (nextCategory.isCoding() && !needsCodeChanges) {
            return "ERROR: 分类 " + nextCategory
                + " 属于编码任务，needsCodeChanges 必须为 true；若不需要改代码，请改选 PURE_QA / RESEARCH / NEEDS_CLARIFICATION。";
        }
        if (!nextCategory.isCoding() && needsCodeChanges) {
            return "ERROR: 分类 " + nextCategory
                + " 属于非编码任务，严禁修改文件，needsCodeChanges 必须为 false；若确实需要改代码，请改选 SIMPLE_EDIT / COMPLEX_CODING。";
        }
        if (nextCategory == RequestCategory.NEEDS_CLARIFICATION
            && (questions == null || questions.stream().allMatch(q -> q == null || q.isBlank()))) {
            return "ERROR: 分类为 NEEDS_CLARIFICATION 时必须在 clarificationQuestions 中列出至少 1 个具体的澄清问题。";
        }
        if (phase == Phase.IMPLEMENTING || phase == Phase.VERIFYING) {
            return "当前已处于 " + phase + " 阶段，无需重复分类。";
        }
        this.category = nextCategory;
        this.categoryReason = reason == null ? "" : reason.strip();
        this.clarificationQuestions = questions == null ? List.of()
            : questions.stream().filter(q -> q != null && !q.isBlank()).map(String::strip).toList();
        return switch (nextCategory) {
            case PURE_QA, RESEARCH -> {
                this.phase = Phase.READ_ONLY_ANSWER;
                yield "[请求分类已锁定] 类型=" + nextCategory + "（无需写代码）| 原因：" + this.categoryReason
                    + "\n写文件与写命令已全程锁定，请直接基于只读查证回答用户。";
            }
            case NEEDS_CLARIFICATION -> {
                this.phase = Phase.CLARIFYING;
                yield "[请求分类已锁定] 类型=NEEDS_CLARIFICATION（边界模糊，先澄清）| 原因：" + this.categoryReason
                    + "\n写文件与写命令已锁定，请向用户输出上述澄清问题并结束本轮等待回复，不要擅自改代码。";
            }
            case SIMPLE_EDIT, COMPLEX_CODING -> {
                this.phase = Phase.PLANNING;
                yield "[请求分类已锁定] 类型=" + nextCategory + "（需要编码）| 原因：" + this.categoryReason
                    + "\n当前进入计划阶段（PLANNING），写工具仍保持锁定。请先只读定位必要代码，用 update_plan 制定含「每步验证方式」的计划，然后调用 request_plan_approval 暂停等待用户确认；确认前不得修改任何文件。";
            }
        };
    }

    /** 校验计划完整性、落盘工作区 plan.md 并阻塞等待用户审批；仅审批通过才解锁写工具。 */
    public synchronized PlanSubmissionResult submitPlanForApproval(PlanSubmission submission) {
        if (!enabled) {
            return new PlanSubmissionResult(true, true, "工作流守卫未启用，已放行。", "");
        }
        if (phase == Phase.CLASSIFYING) {
            return new PlanSubmissionResult(false, false, "ERROR: 请先调用 classify_request 完成入口分类，再提交计划审批。", "");
        }
        if (phase == Phase.READ_ONLY_ANSWER || phase == Phase.CLARIFYING) {
            return new PlanSubmissionResult(false, false, "ERROR: 当前分类为 " + category + "（非编码任务），不应提交编码计划。", "");
        }
        if (phase == Phase.IMPLEMENTING) {
            return new PlanSubmissionResult(true, true, "当前计划已获批准并处于编码实施阶段。", persistedPlanPath);
        }
        List<PlanItem> items = submission == null || submission.plan() == null ? List.of() : submission.plan();
        if (items.isEmpty()) {
            return new PlanSubmissionResult(false, false, "ERROR: 计划不能为空，请先分解出至少 1 个带验证方式的具体步骤。", "");
        }
        List<String> missingVerification =
            items.stream().filter(item -> item.verification().isBlank()).map(PlanItem::step).toList();
        if (!missingVerification.isEmpty()) {
            return new PlanSubmissionResult(false, false, "ERROR: 以下计划步骤缺少明确的验证方式（verification 字段必填）："
                + String.join("；", missingVerification) + "。请为每一步补充具体测试命令、单测类名或可观测验收标准后再提交审批。", "");
        }
        WorkflowRecordStore.PlanDocument pendingDoc = new WorkflowRecordStore.PlanDocument(sessionId, goal, category,
            categoryReason, submission.summary(), submission.testStrategy(), items, "PENDING_APPROVAL", "");
        String planMarkdown = WorkflowRecordStore.renderPlanMarkdown(pendingDoc);
        this.persistedPlanPath = WorkflowRecordStore.savePlan(workspace, pendingDoc);
        if (planArtifactPublisher != null) {
            planArtifactPublisher.accept("implementation_plan", planMarkdown);
        }
        this.phase = Phase.AWAITING_PLAN_APPROVAL;
        PlanApprovalDecision decision = approvalHandler.requestApproval(submission.summary(), planMarkdown, items);
        if (decision != null && decision.approved()) {
            WorkflowRecordStore.PlanDocument approvedDoc =
                new WorkflowRecordStore.PlanDocument(sessionId, goal, category, categoryReason, submission.summary(),
                    submission.testStrategy(), items, "APPROVED", decision.feedback());
            this.persistedPlanPath = WorkflowRecordStore.savePlan(workspace, approvedDoc);
            this.approvedPlan = List.copyOf(items);
            this.phase = Phase.IMPLEMENTING;
            return new PlanSubmissionResult(true, true,
                "[计划已获用户批准] 计划已落盘至 `" + persistedPlanPath + "`，写工具已解锁，请按计划逐步实施并在完成后通过独立验证门禁。", persistedPlanPath);
        }
        String feedback =
            decision == null || decision.feedback().isBlank() ? "用户未批准当前计划，请按意见修订后重新提交。" : decision.feedback();
        WorkflowRecordStore.PlanDocument rejectedDoc = new WorkflowRecordStore.PlanDocument(sessionId, goal, category,
            categoryReason, submission.summary(), submission.testStrategy(), items, "REVISION_REQUESTED", feedback);
        this.persistedPlanPath = WorkflowRecordStore.savePlan(workspace, rejectedDoc);
        this.phase = Phase.PLANNING;
        return new PlanSubmissionResult(true, false, "[计划未获批准，写工具仍锁定] 用户反馈：" + feedback + "\n计划记录已更新至 `"
            + persistedPlanPath + "`。请根据反馈修订计划并重新调用 request_plan_approval，或若用户改为放弃编码请直接向用户确认说明。", persistedPlanPath);
    }

    /** 计划进度更新时同步刷新已落盘的 plan.md，确保工作区记录始终反映最新步骤状态。 */
    public synchronized void syncPlanProgress(List<PlanItem> latestPlan) {
        if (!enabled || workspace == null || latestPlan == null || latestPlan.isEmpty()) {
            return;
        }
        if (phase != Phase.IMPLEMENTING && phase != Phase.VERIFYING && phase != Phase.DELIVERED) {
            return;
        }
        this.approvedPlan = List.copyOf(latestPlan);
        WorkflowRecordStore.savePlan(workspace, new WorkflowRecordStore.PlanDocument(sessionId, goal, category,
            categoryReason, "", "", latestPlan, "APPROVED", ""));
    }

    /** 编码中检查点追踪：记录已修改的可验证源码文件数。 */
    public synchronized void recordCodeEdit(Collection<String> changedPaths) {
        if (!enabled || phase != Phase.IMPLEMENTING || changedPaths == null || changedPaths.isEmpty()) {
            return;
        }
        int verifiable = 0;
        for (String path : changedPaths) {
            if (VerificationCheck.touchesVerifiableCode(List.of(path))) {
                verifiable++;
            }
        }
        if (verifiable > 0) {
            editsSinceCheckpoint += verifiable;
            if (editsSinceCheckpoint >= MID_CODING_CHECKPOINT_FILES) {
                checkpointDue = true;
            }
        }
    }

    /** 某个计划步骤标记为 completed 且本步期间修改过源码时，触发一次阶段检查点。 */
    public synchronized void onPlanStepCompleted() {
        if (enabled && phase == Phase.IMPLEMENTING && editsSinceCheckpoint > 0) {
            checkpointDue = true;
        }
    }

    /** 消费中途检查点触发标记并重置计数。 */
    public synchronized boolean consumeMidCodingCheckpointDue() {
        if (!checkpointDue) {
            return false;
        }
        checkpointDue = false;
        editsSinceCheckpoint = 0;
        return true;
    }

    /** 模型尝试结束当前轮次前的状态机闸门（在独立验证门禁之前运行）。 */
    public synchronized GateAction checkCompletionBeforeVerify(Set<String> changedFiles, List<PlanItem> plan) {
        if (!enabled) {
            return GateAction.allow();
        }
        return switch (phase) {
            case CLASSIFYING -> {
                if (classifyNudges < MAX_STAGE_NUDGES) {
                    classifyNudges++;
                    yield new GateAction(GateActionType.NUDGE, "入口分类尚未完成，要求先调用 classify_request",
                        "[工作流硬门禁·不可跳过] 你尚未调用 classify_request 完成入口请求分类，不能直接结束。\n"
                            + "请先调用 classify_request 输出分类判断（PURE_QA / RESEARCH / NEEDS_CLARIFICATION / SIMPLE_EDIT / COMPLEX_CODING），再按对应通道处理。");
                }
                yield new GateAction(GateActionType.HALT_BLOCKED, "连续未完成入口请求分类，已阻止未经分流直接结束", "");
            }
            case PLANNING, AWAITING_PLAN_APPROVAL -> {
                if (planNudges < MAX_STAGE_NUDGES) {
                    planNudges++;
                    yield new GateAction(GateActionType.NUDGE, "编码任务尚未完成计划审批卡点", "[工作流硬门禁·编码前计划审批] 本任务已分类为 " + category
                        + "（需要编码），但尚未提交计划并取得用户确认。\n"
                        + "请先通过 update_plan 准备含「每步验证方式」的步骤清单，然后调用 request_plan_approval 暂停等待用户确认；若经只读核查确认实际无需改代码，可重新调用 classify_request 调整为 RESEARCH 或 NEEDS_CLARIFICATION。");
                }
                yield new GateAction(GateActionType.HALT_BLOCKED, "编码计划未获用户确认，未修改任何文件并已停止推进", "");
            }
            case CLARIFYING -> new GateAction(GateActionType.HALT_CLARIFYING, "任务边界模糊，已向用户提出澄清问题并等待回复", "");
            case READ_ONLY_ANSWER -> GateAction.allow();
            case IMPLEMENTING, VERIFYING -> GateAction.allow();
            default -> GateAction.allow();
        };
    }

    public synchronized void enterVerifying() {
        if (enabled && phase == Phase.IMPLEMENTING) {
            phase = Phase.VERIFYING;
        }
    }

    public synchronized void returnToImplementingForFix() {
        if (enabled && phase == Phase.VERIFYING) {
            phase = Phase.IMPLEMENTING;
        }
    }

    public synchronized void markDelivered() {
        if (enabled) {
            phase = Phase.DELIVERED;
            if (!approvedPlan.isEmpty()) {
                syncPlanProgress(approvedPlan);
            }
        }
    }

    public synchronized void markVerificationFailed() {
        if (enabled) {
            phase = Phase.VERIFICATION_FAILED;
        }
    }

    private static boolean isInlinePlanArtifact(Map<String, Object> args) {
        if (args == null) {
            return false;
        }
        Object path = args.get("path");
        if (path != null && !String.valueOf(path).isBlank()) {
            return false;
        }
        String kind = args.get("kind") == null ? "" : String.valueOf(args.get("kind")).strip().toLowerCase(Locale.ROOT);
        return "implementation_plan".equals(kind) || "task_list".equals(kind);
    }

    private static boolean isMutatingSpawn(Map<String, Object> args) {
        if (args == null) {
            return false;
        }
        if (Boolean.TRUE.equals(args.get("write")) || Boolean.TRUE.equals(args.get("worktree"))) {
            return true;
        }
        String mode = args.get("mode") == null ? "" : String.valueOf(args.get("mode")).strip().toLowerCase(Locale.ROOT);
        return "worker".equals(mode) || "write".equals(mode) || "edit".equals(mode) || "coder".equals(mode);
    }
}
