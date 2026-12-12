package com.pilot.core.flow;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.quality.VerificationCheck;

/**
 * 强约束研发工作流守卫（运行时状态机）：
 *
 * <ol>
 *   <li><b>入口分流（CLASSIFYING）</b>：可直接只读查证或回答，写入前经 {@code classify_request} 判定任务类别；</li>
 *   <li><b>非编码只读隔离（READ_ONLY_ANSWER / CLARIFYING）</b>：纯问答、调研、需澄清任务全程禁止写文件；</li>
 *   <li><b>单文件修改（SCOPED_EDIT）</b>：自动模式下，明确点名的低风险局部修改只能精确编辑该文件；</li>
 *   <li><b>编码前计划审批（PLANNING → AWAITING_PLAN_APPROVAL）</b>：其他编码任务提交含「任务分解 + 每步验证方式」的计划，
 *       落盘至工作区 {@code .pilot/workflows/<sessionId>/plan.md} 并经用户确认后才解锁写工具；</li>
 *   <li><b>编码中阶段检查点（IMPLEMENTING）</b>：按步骤完成或每 3 个源码文件触发轻量编译/诊断检查。</li>
 * </ol>
 */
public final class WorkflowGuard {
    public static final int MID_CODING_CHECKPOINT_FILES = 3;
    private static final int MAX_STAGE_NUDGES = 2;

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
        DISABLED, CLASSIFYING, READ_ONLY_ANSWER, CLARIFYING, PLAN_ONLY, SCOPED_EDIT, PLANNING, AWAITING_PLAN_APPROVAL,
        PLAN_DECLINED, IMPLEMENTING, VERIFYING, DELIVERED, VERIFICATION_FAILED
    }

    public record PlanApprovalDecision(boolean approved, String feedback, boolean cancelled) {
        public PlanApprovalDecision(boolean approved, String feedback) {
            this(approved, feedback, false);
        }

        public static PlanApprovalDecision approve() {
            return new PlanApprovalDecision(true, "", false);
        }

        public static PlanApprovalDecision reject(String feedback) {
            return new PlanApprovalDecision(false, feedback == null ? "" : feedback.strip(), false);
        }

        public static PlanApprovalDecision cancelled(String reason) {
            return new PlanApprovalDecision(false, reason == null ? "" : reason.strip(), true);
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
    private volatile String approvedSummary = "";
    private volatile String approvedTestStrategy = "";
    private volatile String approvalFeedback = "";
    private volatile List<PlanItem> approvedPlan = List.of();
    private final boolean classificationAvailable;
    private volatile boolean allowBrowserAgent;
    private volatile BooleanSupplier singleEditAllowed = () -> false;
    private volatile Path singleEditTarget;
    private volatile boolean writeAttemptedInTurn;
    private volatile int classifyNudges;
    private volatile int planNudges;
    private volatile int editsSinceCheckpoint;
    private volatile boolean checkpointDue;

    private WorkflowGuard(boolean enabled, Phase initialPhase, Path workspace, String sessionId, String goal,
        PlanApprovalHandler approvalHandler, BiConsumer<String, String> planArtifactPublisher) {
        this.enabled = enabled;
        this.phase = enabled ? initialPhase : Phase.DISABLED;
        this.classificationAvailable = initialPhase == Phase.CLASSIFYING;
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

    /** 从指定阶段启动（例如：用户已批准的计划续跑直接进入 IMPLEMENTING，或 /plan 进入 PLAN_ONLY，/review 进入 READ_ONLY_ANSWER）。 */
    public static WorkflowGuard startAt(Phase initialPhase, RequestCategory initialCategory, Path workspace,
        String sessionId, String goal, PlanApprovalHandler approvalHandler,
        BiConsumer<String, String> planArtifactPublisher) {
        WorkflowGuard guard =
            new WorkflowGuard(true, initialPhase, workspace, sessionId, goal, approvalHandler, planArtifactPublisher);
        guard.category = initialCategory;
        guard.categoryReason = "已由会话模式或前序确认直接确定";
        return guard;
    }

    /** 续跑场景恢复已持久化阶段：若该会话曾获批进入 IMPLEMENTING / VERIFYING / VERIFICATION_FAILED，则直接续接实施态避免重复审批。 */
    public static WorkflowGuard restoreForContinuation(Path workspace, String sessionId, String goal,
        PlanApprovalHandler approvalHandler, BiConsumer<String, String> planArtifactPublisher) {
        Optional<WorkflowRecordStore.WorkflowState> saved = WorkflowRecordStore.loadState(workspace, sessionId);
        if (saved.isPresent()) {
            WorkflowRecordStore.WorkflowState state = saved.get();
            Phase restored = parsePhase(state.phase());
            if (restored == Phase.IMPLEMENTING || restored == Phase.VERIFYING
                || restored == Phase.VERIFICATION_FAILED) {
                RequestCategory cat = parseCategoryOrDefault(state.category(), RequestCategory.COMPLEX_CODING);
                WorkflowGuard guard = startAt(Phase.IMPLEMENTING, cat, workspace, sessionId, goal, approvalHandler,
                    planArtifactPublisher);
                guard.categoryReason = state.categoryReason() == null ? "" : state.categoryReason();
                guard.approvedSummary = state.summary() == null ? "" : state.summary();
                guard.approvedTestStrategy = state.testStrategy() == null ? "" : state.testStrategy();
                guard.approvalFeedback = state.approvalFeedback() == null ? "" : state.approvalFeedback();
                guard.persistedPlanPath = state.persistedPlanPath() == null ? "" : state.persistedPlanPath();
                return guard;
            }
        }
        return enforce(workspace, sessionId, goal, approvalHandler, planArtifactPublisher);
    }

    /** 允许在明确使用 /browser 模式时放行 browser_agent，不要求先提交编码计划。 */
    public WorkflowGuard withAllowBrowserAgent(boolean allow) {
        this.allowBrowserAgent = allow;
        return this;
    }

    /** 仅由交互会话按当前有效权限启用。每次写入前仍须通过独立的工具权限检查。 */
    public WorkflowGuard withSingleFileEdits(BooleanSupplier allowed) {
        this.singleEditAllowed = allowed;
        return this;
    }

    /** 原任务指定的单文件范围不能沿用到用户的新指令。 */
    public synchronized void onSteering(String text) {
        if (!enabled || phase == Phase.PLAN_ONLY
            || (text != null && WorkflowToolRules.PROGRESS_QUERY.matcher(text.strip()).matches())) {
            return;
        }
        singleEditAllowed = () -> false;
        if (GoalIntent.isExplicitReadOnly(text)) {
            category = RequestCategory.RESEARCH;
            phase = Phase.READ_ONLY_ANSWER;
        } else if (classificationAvailable && (phase == Phase.SCOPED_EDIT || phase == Phase.CLARIFYING
            || phase == Phase.READ_ONLY_ANSWER || phase == Phase.PLAN_DECLINED)) {
            category = null;
            phase = Phase.CLASSIFYING;
            classifyNudges = 0;
            writeAttemptedInTurn = false;
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /** 是否已放行一般写操作和可写子代理。单文件授权仅在 checkToolCall 内逐次核对。 */
    public boolean allowsWrites() {
        return !enabled || phase == Phase.IMPLEMENTING || phase == Phase.VERIFYING;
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

    /** 只在已允许编辑的阶段提示推进，避免反催只读任务写代码。 */
    public boolean allowsInvestigationEditNudge() {
        return !enabled || phase == Phase.IMPLEMENTING || phase == Phase.SCOPED_EDIT;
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
        if (current == Phase.SCOPED_EDIT && ToolNames.EDIT_FILE.equals(toolName) && singleEditAllowed.getAsBoolean()
            && args != null && args.get("path") instanceof String path && singleEditTarget != null
            && singleEditTarget.equals(WorkflowToolRules.resolveSingleEdit(workspace, path))) {
            return null;
        }
        if (WorkflowToolRules.allowedBeforeApproval(current, toolName, writesFiles, readOnlyForArgs, args,
            allowBrowserAgent)) {
            return null;
        }
        if (current == Phase.CLASSIFYING) {
            writeAttemptedInTurn = true;
        }
        return WorkflowToolRules.denial(current, category, toolName);
    }

    /** 记录入口分类结果并推进状态机；允许在 PLANNING 发现无需改码时降级回只读/澄清，严禁从锁定的只读模式（/review、/plan）逃逸到编码态。 */
    public synchronized String recordClassification(RequestCategory nextCategory, String reason,
        boolean needsCodeChanges, List<String> questions) {
        if (!enabled) {
            return "工作流守卫未启用，已记录分类：" + nextCategory;
        }
        if (phase == Phase.PLAN_ONLY || phase == Phase.CLARIFYING || phase == Phase.READ_ONLY_ANSWER
            || phase == Phase.PLAN_DECLINED) {
            return "ERROR: 当前处于 " + phase + " 阶段，不能通过重复分类改变任务范围。";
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
        if (phase == Phase.SCOPED_EDIT && nextCategory == RequestCategory.SIMPLE_EDIT) {
            return "本轮已限定单文件修改，无需重复分类。";
        }
        this.category = nextCategory;
        this.categoryReason = reason == null ? "" : reason.strip();
        this.clarificationQuestions = questions == null ? List.of()
            : questions.stream().filter(q -> q != null && !q.isBlank()).map(String::strip).toList();
        return switch (nextCategory) {
            case PURE_QA -> {
                this.phase = Phase.READ_ONLY_ANSWER;
                yield "[请求分类已锁定] 类型=PURE_QA（无需写代码）| 原因：" + this.categoryReason + "\n写文件与写命令已全程锁定，请直接清晰作答，无需多余工具调用。";
            }
            case RESEARCH -> {
                this.phase = Phase.READ_ONLY_ANSWER;
                yield "[请求分类已锁定] 类型=RESEARCH（无需写代码）| 原因：" + this.categoryReason
                    + "\n写文件与写命令已全程锁定。请并发精准查阅最关键的一手文件或来源，拿到足以支撑结论的证据后尽快收敛作答，避免反复广撒网搜索或重复阅读同类内容。";
            }
            case NEEDS_CLARIFICATION -> {
                this.phase = Phase.CLARIFYING;
                yield "[请求分类已锁定] 类型=NEEDS_CLARIFICATION（边界模糊，先澄清）| 原因：" + this.categoryReason
                    + "\n写文件与写命令已锁定，请向用户输出上述澄清问题并结束本轮等待回复，不要擅自改代码。";
            }
            case SIMPLE_EDIT, COMPLEX_CODING -> {
                if (phase == Phase.CLASSIFYING && nextCategory == RequestCategory.SIMPLE_EDIT
                    && singleEditAllowed.getAsBoolean()) {
                    singleEditTarget = WorkflowToolRules.singleEditTarget(workspace, goal);
                    if (singleEditTarget != null) {
                        phase = Phase.SCOPED_EDIT;
                        yield "已限定单文件修改（SCOPED_EDIT）。读过原文后只用 edit_file 修改用户指定的文件，无需列计划或等待确认。"
                            + "收尾时系统会校验源码改动并运行项目测试。若需扩大范围，先提交计划等待确认。";
                    }
                }
                this.phase = Phase.PLANNING;
                yield "[请求分类已锁定] 类型=" + nextCategory + "（需要编码）| 原因：" + this.categoryReason
                    + "\n当前进入计划阶段（PLANNING）。只读定位后用 request_plan_approval 提交含每步验证方式的计划。"
                    + "已有 update_plan 清单可直接复用。确认前不得修改任何文件。";
            }
        };
    }

    /** 校验计划完整性、落盘工作区 plan.md 并阻塞等待用户审批；仅审批通过才解锁写工具。 */
    public synchronized PlanSubmissionResult submitPlanForApproval(PlanSubmission submission) {
        if (!enabled) {
            return new PlanSubmissionResult(true, true, "工作流守卫未启用，已放行。", "");
        }
        if (phase == Phase.PLAN_ONLY) {
            return submitPlanOnly(submission);
        }
        if (phase == Phase.CLASSIFYING) {
            return new PlanSubmissionResult(false, false, "ERROR: 请先调用 classify_request 完成入口分类，再提交计划审批。", "");
        }
        if (phase == Phase.PLAN_DECLINED) {
            return new PlanSubmissionResult(false, false, "ERROR: 计划未获批准，不要重复提交。", persistedPlanPath);
        }
        if (phase == Phase.READ_ONLY_ANSWER || phase == Phase.CLARIFYING) {
            return new PlanSubmissionResult(false, false, "ERROR: 当前分类为 " + category + "（非编码任务），不应提交编码计划。", "");
        }
        if (phase == Phase.IMPLEMENTING) {
            return new PlanSubmissionResult(true, true, "当前计划已获批准并处于编码实施阶段。", persistedPlanPath);
        }
        if (phase == Phase.SCOPED_EDIT) {
            phase = Phase.PLANNING;
        }
        List<PlanItem> items = submission == null || submission.plan() == null ? List.of() : submission.plan();
        String validationError = WorkflowToolRules.validatePlanItems(items);
        if (validationError != null) {
            return new PlanSubmissionResult(false, false, validationError, "");
        }
        String summary = submission.summary() == null ? "" : submission.summary().strip();
        String testStrategy = submission.testStrategy() == null ? "" : submission.testStrategy().strip();
        WorkflowRecordStore.PlanDocument pendingDoc = new WorkflowRecordStore.PlanDocument(sessionId, goal, category,
            categoryReason, summary, testStrategy, items, "PENDING_APPROVAL", "");
        String planMarkdown = WorkflowRecordStore.renderPlanMarkdown(pendingDoc);
        this.persistedPlanPath = WorkflowRecordStore.savePlan(workspace, pendingDoc);
        if (planArtifactPublisher != null) {
            planArtifactPublisher.accept("implementation_plan", planMarkdown);
        }
        this.phase = Phase.AWAITING_PLAN_APPROVAL;
        PlanApprovalDecision decision = approvalHandler.requestApproval(summary, planMarkdown, items);
        if (decision != null && decision.approved()) {
            this.singleEditTarget = null;
            this.approvedSummary = summary;
            this.approvedTestStrategy = testStrategy;
            this.approvalFeedback = decision.feedback();
            this.approvedPlan = List.copyOf(items);
            WorkflowRecordStore.PlanDocument approvedDoc = new WorkflowRecordStore.PlanDocument(sessionId, goal,
                category, categoryReason, summary, testStrategy, items, "APPROVED", decision.feedback());
            this.persistedPlanPath = WorkflowRecordStore.savePlan(workspace, approvedDoc);
            this.phase = Phase.IMPLEMENTING;
            persistState();
            return new PlanSubmissionResult(true, true,
                "[计划已获用户批准] 计划已落盘至 `" + persistedPlanPath + "`，写工具已解锁，请按计划逐步实施并在完成后通过独立验证门禁。", persistedPlanPath);
        }
        String feedback = decision == null || decision.feedback() == null ? "" : decision.feedback().strip();
        boolean revise = decision != null && !decision.cancelled() && !feedback.isEmpty();
        WorkflowRecordStore.PlanDocument rejectedDoc = new WorkflowRecordStore.PlanDocument(sessionId, goal, category,
            categoryReason, summary, testStrategy, items, revise ? "REVISION_REQUESTED" : "DECLINED", feedback);
        this.persistedPlanPath = WorkflowRecordStore.savePlan(workspace, rejectedDoc);
        if (!revise) {
            this.phase = Phase.PLAN_DECLINED;
            return new PlanSubmissionResult(true, false, "[计划未获批准] 写工具仍锁定。请停止实施，不要重复请求确认。" + feedback,
                persistedPlanPath);
        }
        this.phase = Phase.PLANNING;
        return new PlanSubmissionResult(true, false, "[计划未获批准，写工具仍锁定] 用户反馈：" + feedback + "\n计划记录已更新至 `"
            + persistedPlanPath + "`。请根据反馈修订计划并重新调用 request_plan_approval，或若用户改为放弃编码请直接向用户确认说明。", persistedPlanPath);
    }

    private PlanSubmissionResult submitPlanOnly(PlanSubmission submission) {
        List<PlanItem> items = submission == null || submission.plan() == null ? List.of() : submission.plan();
        String validationError = WorkflowToolRules.validatePlanItems(items);
        if (validationError != null) {
            return new PlanSubmissionResult(false, false, validationError, "");
        }
        String summary = submission.summary() == null ? "" : submission.summary().strip();
        String testStrategy = submission.testStrategy() == null ? "" : submission.testStrategy().strip();
        WorkflowRecordStore.PlanDocument planDoc = new WorkflowRecordStore.PlanDocument(sessionId, goal, category,
            categoryReason, summary, testStrategy, items, "PENDING_PLAN_REVIEW", "");
        String planMarkdown = WorkflowRecordStore.renderPlanMarkdown(planDoc);
        this.persistedPlanPath = WorkflowRecordStore.savePlan(workspace, planDoc);
        if (planArtifactPublisher != null) {
            planArtifactPublisher.accept("implementation_plan", planMarkdown);
        }
        return new PlanSubmissionResult(true, false,
            "[只读规划模式] 计划已落盘至 `" + persistedPlanPath + "` 并发布到计划审查视图。当前为只读 /plan 模式，请直接向用户呈现计划并等待用户在界面批准执行。",
            persistedPlanPath);
    }

    /** 计划进度更新时同步刷新已落盘的 plan.md，保留已批准的摘要、验证策略与审批意见。 */
    public synchronized void syncPlanProgress(List<PlanItem> latestPlan) {
        if (!enabled || workspace == null || latestPlan == null || latestPlan.isEmpty()) {
            return;
        }
        if (phase != Phase.IMPLEMENTING && phase != Phase.VERIFYING && phase != Phase.DELIVERED) {
            return;
        }
        this.approvedPlan = List.copyOf(latestPlan);
        WorkflowRecordStore.savePlan(workspace, new WorkflowRecordStore.PlanDocument(sessionId, goal, category,
            categoryReason, approvedSummary, approvedTestStrategy, latestPlan, "APPROVED", approvalFeedback));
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
        return checkCompletionBeforeVerify(changedFiles, plan, "");
    }

    /** 模型尝试结束当前轮次前的状态机闸门：零写尝试的纯文本知识问答直接按 PURE_QA 平滑放行，避免额外往返与误阻断。 */
    public synchronized GateAction checkCompletionBeforeVerify(Set<String> changedFiles, List<PlanItem> plan,
        String finalText) {
        if (!enabled) {
            return GateAction.allow();
        }
        return switch (phase) {
            case CLASSIFYING -> handleClassifyingCompletion(changedFiles, finalText);
            case PLAN_ONLY -> GateAction.allow();
            case PLAN_DECLINED -> new GateAction(GateActionType.HALT_BLOCKED, "计划未获批准，已停止实施", "");
            case PLANNING, AWAITING_PLAN_APPROVAL -> {
                if (planNudges < MAX_STAGE_NUDGES) {
                    planNudges++;
                    yield new GateAction(GateActionType.NUDGE, "编码任务尚未完成计划审批卡点", "[工作流硬门禁·编码前计划审批] 本任务已分类为 " + category
                        + "（需要编码），但尚未提交计划并取得用户确认。\n"
                        + "请用 request_plan_approval 提交含每步验证方式的计划，等待确认。若查证后确实无需改代码，可改为 RESEARCH 或 NEEDS_CLARIFICATION。");
                }
                yield new GateAction(GateActionType.HALT_BLOCKED, "编码计划未获用户确认，已停止推进", "");
            }
            case CLARIFYING -> new GateAction(GateActionType.HALT_CLARIFYING, "任务边界模糊，已向用户提出澄清问题并等待回复", "");
            case READ_ONLY_ANSWER -> GateAction.allow();
            case IMPLEMENTING, VERIFYING -> GateAction.allow();
            default -> GateAction.allow();
        };
    }

    private GateAction handleClassifyingCompletion(Set<String> changedFiles, String finalText) {
        boolean noWrites = !writeAttemptedInTurn && (changedFiles == null || changedFiles.isEmpty());
        if (noWrites && finalText != null && !finalText.isBlank()
            && !(singleEditAllowed.getAsBoolean() && WorkflowToolRules.singleEditTarget(workspace, goal) != null)) {
            this.category = RequestCategory.PURE_QA;
            this.categoryReason = "零写操作纯文本直答自动归类为只读问答";
            this.phase = Phase.READ_ONLY_ANSWER;
            return GateAction.allow();
        }
        if (classifyNudges < MAX_STAGE_NUDGES) {
            classifyNudges++;
            return new GateAction(GateActionType.NUDGE, "入口分类尚未完成，要求先调用 classify_request",
                "[工作流硬门禁·不可跳过] 你尚未调用 classify_request 完成入口请求分类，不能直接结束。\n"
                    + "请先调用 classify_request 输出分类判断（PURE_QA / RESEARCH / NEEDS_CLARIFICATION / SIMPLE_EDIT / COMPLEX_CODING），再按对应通道处理。");
        }
        return new GateAction(GateActionType.HALT_BLOCKED, "连续未完成入口请求分类，已阻止未经分流直接结束", "");
    }

    public synchronized void enterVerifying() {
        if (enabled && phase == Phase.IMPLEMENTING) {
            phase = Phase.VERIFYING;
            persistState();
        }
    }

    public synchronized void returnToImplementingForFix() {
        if (enabled && phase == Phase.VERIFYING) {
            phase = Phase.IMPLEMENTING;
            persistState();
        }
    }

    public synchronized void markDelivered() {
        if (enabled) {
            phase = Phase.DELIVERED;
            if (!approvedPlan.isEmpty()) {
                syncPlanProgress(approvedPlan);
            }
            persistState();
        }
    }

    public synchronized void markVerificationFailed() {
        if (enabled) {
            phase = Phase.VERIFICATION_FAILED;
            persistState();
        }
    }

    private void persistState() {
        // 单文件范围与本轮用户原话绑定，不能在验证失败后恢复为已有完整计划审批的实施态。
        if (!enabled || workspace == null || singleEditTarget != null) {
            return;
        }
        // 纯问答/只读调研/待澄清绝不在工作区落盘 .pilot/workflows，避免污染无改动目录。
        boolean codingOrPlan = (category != null && category.isCoding()) || phase == Phase.PLAN_ONLY;
        if (!codingOrPlan || phase == Phase.CLASSIFYING || phase == Phase.READ_ONLY_ANSWER
            || phase == Phase.CLARIFYING) {
            return;
        }
        WorkflowRecordStore.saveState(workspace,
            new WorkflowRecordStore.WorkflowState(sessionId, phase.name(), category == null ? "" : category.name(),
                categoryReason, approvedSummary, approvedTestStrategy, approvalFeedback, persistedPlanPath,
                Instant.now().toString()));
    }

    private static Phase parsePhase(String raw) {
        if (raw == null || raw.isBlank()) {
            return Phase.CLASSIFYING;
        }
        try {
            return Phase.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return Phase.CLASSIFYING;
        }
    }

    private static RequestCategory parseCategoryOrDefault(String raw, RequestCategory fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return RequestCategory.parse(raw);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }
}
