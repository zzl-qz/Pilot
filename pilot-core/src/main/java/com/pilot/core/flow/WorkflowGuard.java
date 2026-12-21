package com.pilot.core.flow;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.verify.CompletionVerificationChecklist;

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
    public static final long HEAVY_CHECKPOINT_COOLDOWN_MS = 90_000L;
    public static final long RECENT_VERIFICATION_AVOIDANCE_MS = 60_000L;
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
    private volatile boolean confirmedReadOnly;
    private volatile RequestCategory category;
    private volatile String categoryReason = "";
    private volatile List<String> clarificationQuestions = List.of();
    private volatile String persistedPlanPath = "";
    private volatile String approvedSummary = "";
    private volatile String approvedTestStrategy = "";
    private volatile String approvalFeedback = "";
    private volatile List<PlanItem> approvedPlan = List.of();
    private final boolean classificationAvailable;
    private final boolean directExecution;
    private volatile boolean allowBrowserAgent;
    private volatile BooleanSupplier fastTrackSimpleEdit = () -> false;
    private volatile Path recordsRoot;
    private volatile BooleanSupplier singleEditAllowed = () -> false;
    private volatile Path singleEditTarget;
    private volatile boolean writeAttemptedInTurn;
    private volatile int classifyNudges;
    private volatile int planNudges;
    private final Set<String> editedFilesSinceCheckpoint = new LinkedHashSet<>();
    private volatile boolean checkpointDue;
    private volatile LongSupplier clockMillis = System::currentTimeMillis;
    private long lastCheckpointMillis = Long.MIN_VALUE;
    private long lastVerificationMillis = Long.MIN_VALUE;
    private volatile CompletionVerificationChecklist.Result lastCompletionChecklist;

    private WorkflowGuard(boolean enabled, Phase initialPhase, Path workspace, String sessionId, String goal,
        PlanApprovalHandler approvalHandler, BiConsumer<String, String> planArtifactPublisher) {
        this(enabled, initialPhase, false, workspace, sessionId, goal, approvalHandler, planArtifactPublisher);
    }

    private WorkflowGuard(boolean enabled, Phase initialPhase, boolean directExecution, Path workspace,
        String sessionId, String goal, PlanApprovalHandler approvalHandler,
        BiConsumer<String, String> planArtifactPublisher) {
        this.enabled = enabled;
        this.phase = enabled ? initialPhase : Phase.DISABLED;
        this.confirmedReadOnly = enabled && isReadOnlyPhase(initialPhase);
        this.classificationAvailable = initialPhase == Phase.CLASSIFYING;
        this.directExecution = enabled && directExecution;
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

    /** 默认智能直行模式：显式编码任务直接进入实施态，避免每次修改都弹窗审批；只读边界、显式计划诉求、工具权限与独立验证门禁仍全程生效。 */
    public static WorkflowGuard directExecution(Path workspace, String sessionId, String goal,
        PlanApprovalHandler approvalHandler, BiConsumer<String, String> planArtifactPublisher) {
        WorkflowGuard guard = new WorkflowGuard(true, Phase.IMPLEMENTING, true, workspace, sessionId, goal,
            approvalHandler, planArtifactPublisher);
        guard.category = RequestCategory.SIMPLE_EDIT;
        guard.categoryReason = "默认智能直行模式，无需编码前强制计划审批";
        return guard;
    }

    /** 判定用户原话是否显式要求先提交或确认计划再修改。 */
    public static boolean requiresExplicitPlanApproval(String goal) {
        return WorkflowToolRules.isExplicitPlanApprovalRequest(goal);
    }

    /** 续跑场景恢复已持久化阶段：若该会话曾获批进入 IMPLEMENTING / VERIFYING / VERIFICATION_FAILED，则直接续接实施态避免重复审批。 */
    public static WorkflowGuard restoreForContinuation(Path workspace, String sessionId, String goal,
        PlanApprovalHandler approvalHandler, BiConsumer<String, String> planArtifactPublisher) {
        return restoreForContinuation(workspace, sessionId, goal, approvalHandler, planArtifactPublisher, true);
    }

    /** 续跑场景恢复已持久化阶段，无持久化状态时按是否强制编码前审批回退到对应入口模式。 */
    public static WorkflowGuard restoreForContinuation(Path workspace, String sessionId, String goal,
        PlanApprovalHandler approvalHandler, BiConsumer<String, String> planArtifactPublisher,
        boolean requirePlanWhenMissing) {
        Optional<WorkflowRecordStore.WorkflowState> saved = WorkflowRecordStore.loadState(workspace, sessionId);
        if (saved.isPresent()) {
            WorkflowRecordStore.WorkflowState state = saved.get();
            Phase restored = WorkflowToolRules.parsePhase(state.phase());
            if (restored == Phase.IMPLEMENTING || restored == Phase.VERIFYING
                || restored == Phase.VERIFICATION_FAILED) {
                WorkflowGuard guard = startAt(Phase.IMPLEMENTING,
                    WorkflowToolRules.parseCategoryOrDefault(state.category(), RequestCategory.COMPLEX_CODING),
                    workspace, sessionId, goal, approvalHandler, planArtifactPublisher);
                guard.categoryReason = state.categoryReason() == null ? "" : state.categoryReason();
                guard.approvedSummary = state.summary() == null ? "" : state.summary();
                guard.approvedTestStrategy = state.testStrategy() == null ? "" : state.testStrategy();
                guard.approvalFeedback = state.approvalFeedback() == null ? "" : state.approvalFeedback();
                guard.persistedPlanPath = state.persistedPlanPath() == null ? "" : state.persistedPlanPath();
                return guard;
            }
        }
        return requirePlanWhenMissing ? enforce(workspace, sessionId, goal, approvalHandler, planArtifactPublisher)
            : directExecution(workspace, sessionId, goal, approvalHandler, planArtifactPublisher);
    }

    /** 允许在明确使用 /browser 模式时放行 browser_agent，不要求先提交编码计划。 */
    public WorkflowGuard withAllowBrowserAgent(boolean allow) {
        this.allowBrowserAgent = allow;
        return this;
    }

    /** 开启简单明确局部修改（SIMPLE_EDIT）快车道，直接进入 IMPLEMENTING，无需额外弹窗确认计划。 */
    public WorkflowGuard withFastTrackSimpleEdit(BooleanSupplier fastTrack) {
        this.fastTrackSimpleEdit = fastTrack == null ? () -> false : fastTrack;
        return this;
    }

    /** 自定义工作流追溯文件根目录（plan.md / verification.md / state.json），默认落在 workspace 下。 */
    public WorkflowGuard withRecordsRoot(Path recordsRoot) {
        this.recordsRoot = recordsRoot;
        return this;
    }

    private Path effectiveRecordsRoot() {
        return recordsRoot != null ? recordsRoot : workspace;
    }

    /** 仅由交互会话按当前有效权限启用。每次写入前仍须通过独立的工具权限检查。 */
    public WorkflowGuard withSingleFileEdits(BooleanSupplier allowed) {
        this.singleEditAllowed = allowed == null ? () -> false : allowed;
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
            confirmedReadOnly = true;
        } else if (classificationAvailable && (phase == Phase.SCOPED_EDIT || phase == Phase.CLARIFYING
            || phase == Phase.READ_ONLY_ANSWER || phase == Phase.PLAN_DECLINED)) {
            category = null;
            phase = Phase.CLASSIFYING;
            confirmedReadOnly = false;
            classifyNudges = 0;
            writeAttemptedInTurn = false;
        }
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean isDirectExecution() {
        return directExecution;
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

    /** 是否已通过会话模式、显式只读指令或 classify_request 明确锁定为只读/规划/澄清阶段（不含未分类纯文本直答的自动兜底）。 */
    public boolean isConfirmedReadOnly() {
        return enabled && confirmedReadOnly && isReadOnlyPhase(phase);
    }

    private static boolean isReadOnlyPhase(Phase target) {
        return target == Phase.READ_ONLY_ANSWER || target == Phase.PLAN_ONLY || target == Phase.CLARIFYING;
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
        if (current == Phase.SCOPED_EDIT && ToolNames.RUN_COMMAND.equals(toolName)
            && (readOnlyForArgs || WorkflowToolRules.isScopedVerificationCommand(args))) {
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
        String inputError =
            WorkflowToolRules.classificationInputError(phase, nextCategory, needsCodeChanges, questions);
        if (inputError != null) {
            return inputError;
        }
        if (directExecution || phase == Phase.IMPLEMENTING || phase == Phase.VERIFYING) {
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
            case PURE_QA, RESEARCH -> {
                this.phase = Phase.READ_ONLY_ANSWER;
                this.confirmedReadOnly = true;
                yield WorkflowToolRules.nonCodingClassificationMessage(nextCategory, this.categoryReason);
            }
            case NEEDS_CLARIFICATION -> {
                this.phase = Phase.CLARIFYING;
                this.confirmedReadOnly = true;
                yield WorkflowToolRules.nonCodingClassificationMessage(nextCategory, this.categoryReason);
            }
            case SIMPLE_EDIT, COMPLEX_CODING -> {
                if (phase == Phase.CLASSIFYING && nextCategory == RequestCategory.SIMPLE_EDIT) {
                    if (singleEditAllowed.getAsBoolean()) {
                        singleEditTarget = WorkflowToolRules.singleEditTarget(workspace, goal);
                        if (singleEditTarget != null) {
                            phase = Phase.SCOPED_EDIT;
                            yield WorkflowToolRules.scopedEditMessage();
                        }
                    }
                    if (fastTrackSimpleEdit.getAsBoolean() && !WorkflowToolRules.requiresPlanReview(goal)) {
                        this.phase = Phase.IMPLEMENTING;
                        persistState();
                        yield WorkflowToolRules.fastTrackMessage(this.categoryReason);
                    }
                }
                this.phase = Phase.PLANNING;
                yield WorkflowToolRules.planningClassificationMessage(nextCategory, this.categoryReason);
            }
        };
    }

    /** 校验计划完整性、落盘工作区 plan.md 并等待用户审批；等待外部审批期间释放监视器锁，避免阻塞取消或只读查询。 */
    public PlanSubmissionResult submitPlanForApproval(PlanSubmission submission) {
        PendingPlan staged;
        synchronized (this) {
            staged = stagePendingPlanLocked(submission);
        }
        if (staged.earlyResult() != null) {
            return staged.earlyResult();
        }
        PlanApprovalDecision decision =
            approvalHandler.requestApproval(staged.summary(), staged.markdown(), staged.items());
        synchronized (this) {
            return applyPlanDecisionLocked(staged, decision);
        }
    }

    private record PendingPlan(PlanSubmissionResult earlyResult, String summary, String testStrategy,
        List<PlanItem> items, String markdown) {
        static PendingPlan done(PlanSubmissionResult result) {
            return new PendingPlan(result, "", "", List.of(), "");
        }
    }

    private PendingPlan stagePendingPlanLocked(PlanSubmission submission) {
        if (!enabled) {
            return PendingPlan.done(new PlanSubmissionResult(true, true, "工作流守卫未启用，已放行。", ""));
        }
        if (phase == Phase.PLAN_ONLY) {
            return PendingPlan.done(submitPlanOnly(submission));
        }
        // 在严格/显式计划审批模式下，若模型已直接提交有效计划，自动进入 PLANNING 省去无意义的 classify_request 填表往返。
        if (phase == Phase.CLASSIFYING && submission != null && submission.plan() != null
            && !submission.plan().isEmpty()) {
            this.category = RequestCategory.COMPLEX_CODING;
            this.categoryReason = "直接提交编码实施计划";
            this.phase = Phase.PLANNING;
        }
        PlanSubmissionResult early = WorkflowToolRules.earlyPlanError(phase, category, persistedPlanPath);
        if (early != null) {
            return PendingPlan.done(early);
        }
        if (phase == Phase.SCOPED_EDIT) {
            phase = Phase.PLANNING;
        }
        List<PlanItem> items = submission == null || submission.plan() == null ? List.of() : submission.plan();
        String validationError = WorkflowToolRules.validatePlanItems(items);
        if (validationError != null) {
            return PendingPlan.done(new PlanSubmissionResult(false, false, validationError, ""));
        }
        String summary = submission.summary() == null ? "" : submission.summary().strip();
        String testStrategy = submission.testStrategy() == null ? "" : submission.testStrategy().strip();
        WorkflowRecordStore.PlanDocument pendingDoc = new WorkflowRecordStore.PlanDocument(sessionId, goal, category,
            categoryReason, summary, testStrategy, items, "PENDING_APPROVAL", "");
        String planMarkdown = WorkflowRecordStore.renderPlanMarkdown(pendingDoc);
        this.persistedPlanPath = WorkflowRecordStore.savePlan(effectiveRecordsRoot(), pendingDoc);
        if (planArtifactPublisher != null) {
            planArtifactPublisher.accept("implementation_plan", planMarkdown);
        }
        this.phase = Phase.AWAITING_PLAN_APPROVAL;
        return new PendingPlan(null, summary, testStrategy, List.copyOf(items), planMarkdown);
    }

    private PlanSubmissionResult applyPlanDecisionLocked(PendingPlan staged, PlanApprovalDecision decision) {
        if (phase == Phase.IMPLEMENTING) {
            return new PlanSubmissionResult(true, true, "当前计划已获批准并处于编码实施阶段。", persistedPlanPath);
        }
        if (decision != null && decision.approved()) {
            this.singleEditTarget = null;
            this.approvedSummary = staged.summary();
            this.approvedTestStrategy = staged.testStrategy();
            this.approvalFeedback = decision.feedback();
            this.approvedPlan = staged.items();
            WorkflowRecordStore.PlanDocument approvedDoc =
                new WorkflowRecordStore.PlanDocument(sessionId, goal, category, categoryReason, staged.summary(),
                    staged.testStrategy(), staged.items(), "APPROVED", decision.feedback());
            this.persistedPlanPath = WorkflowRecordStore.savePlan(effectiveRecordsRoot(), approvedDoc);
            this.phase = Phase.IMPLEMENTING;
            persistState();
            return WorkflowToolRules.planDecisionResult(true, false, "", persistedPlanPath);
        }
        String feedback = decision == null || decision.feedback() == null ? "" : decision.feedback().strip();
        boolean revise = decision != null && !decision.cancelled() && !feedback.isEmpty();
        WorkflowRecordStore.PlanDocument rejectedDoc =
            new WorkflowRecordStore.PlanDocument(sessionId, goal, category, categoryReason, staged.summary(),
                staged.testStrategy(), staged.items(), revise ? "REVISION_REQUESTED" : "DECLINED", feedback);
        this.persistedPlanPath = WorkflowRecordStore.savePlan(effectiveRecordsRoot(), rejectedDoc);
        this.phase = revise ? Phase.PLANNING : Phase.PLAN_DECLINED;
        return WorkflowToolRules.planDecisionResult(false, revise, feedback, persistedPlanPath);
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
        this.persistedPlanPath = WorkflowRecordStore.savePlan(effectiveRecordsRoot(), planDoc);
        if (planArtifactPublisher != null) {
            planArtifactPublisher.accept("implementation_plan", planMarkdown);
        }
        return WorkflowToolRules.planOnlyResult(persistedPlanPath);
    }

    /** 计划进度更新时同步刷新已落盘的 plan.md，保留已批准的摘要、验证策略与审批意见。 */
    public synchronized void syncPlanProgress(List<PlanItem> latestPlan) {
        if (directExecution || !enabled || effectiveRecordsRoot() == null || latestPlan == null
            || latestPlan.isEmpty()) {
            return;
        }
        if (phase != Phase.IMPLEMENTING && phase != Phase.VERIFYING && phase != Phase.DELIVERED) {
            return;
        }
        this.approvedPlan = List.copyOf(latestPlan);
        WorkflowRecordStore.savePlan(effectiveRecordsRoot(), new WorkflowRecordStore.PlanDocument(sessionId, goal,
            category, categoryReason, approvedSummary, approvedTestStrategy, latestPlan, "APPROVED", approvalFeedback));
    }

    /** 注入确定性毫秒时钟（供单测验证冷却与近期构建避让）。 */
    public WorkflowGuard withClock(LongSupplier clock) {
        this.clockMillis = clock == null ? System::currentTimeMillis : clock;
        return this;
    }

    /** 编码中检查点追踪：按去重可验证源码路径累计，避免连续修改同一文件反复拉起重型编译。 */
    public synchronized void recordCodeEdit(Collection<String> changedPaths) {
        if (!enabled || phase != Phase.IMPLEMENTING || changedPaths == null || changedPaths.isEmpty()) {
            return;
        }
        boolean added = false;
        for (String path : changedPaths) {
            if (path != null && !path.isBlank() && VerificationCheck.touchesVerifiableCode(List.of(path))) {
                added |= editedFilesSinceCheckpoint.add(path.strip().replace('\\', '/'));
            }
        }
        if (added && editedFilesSinceCheckpoint.size() >= MID_CODING_CHECKPOINT_FILES) {
            checkpointDue = true;
        }
    }

    /** 记录模型主动执行的构建/测试/诊断活动，抑制短期内重复拉起自动中途检查点。 */
    public synchronized void recordVerificationActivity() {
        if (!enabled) {
            return;
        }
        lastVerificationMillis = clockMillis.getAsLong();
        checkpointDue = false;
        editedFilesSinceCheckpoint.clear();
    }

    /** 某个计划步骤标记为 completed 且本步期间修改过源码时，触发一次阶段检查点。 */
    public synchronized void onPlanStepCompleted() {
        if (enabled && phase == Phase.IMPLEMENTING && !editedFilesSinceCheckpoint.isEmpty()) {
            checkpointDue = true;
        }
    }

    public synchronized boolean isMidCodingCheckpointDue() {
        return checkpointDue;
    }

    /** 消费中途检查点触发标记并重置计数。 */
    public synchronized boolean consumeMidCodingCheckpointDue() {
        return consumeMidCodingCheckpointDue(0L, RECENT_VERIFICATION_AVOIDANCE_MS);
    }

    /** 带冷却与近期手动验证避让的中途检查点消费：未达冷却期或模型近期已主动构建/测试时跳过本次自动检查点。 */
    public synchronized boolean consumeMidCodingCheckpointDue(long cooldownMillis, long verificationAvoidanceMillis) {
        if (!checkpointDue) {
            return false;
        }
        long now = clockMillis.getAsLong();
        checkpointDue = false;
        editedFilesSinceCheckpoint.clear();
        if (verificationAvoidanceMillis > 0L && lastVerificationMillis != Long.MIN_VALUE
            && now - lastVerificationMillis < verificationAvoidanceMillis) {
            return false;
        }
        if (cooldownMillis > 0L && lastCheckpointMillis != Long.MIN_VALUE
            && now - lastCheckpointMillis < cooldownMillis) {
            return false;
        }
        lastCheckpointMillis = now;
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
            case PLAN_DECLINED -> new GateAction(GateActionType.HALT_BLOCKED, "计划未获批准，已停止实施", "");
            case PLANNING, AWAITING_PLAN_APPROVAL -> {
                if (planNudges < MAX_STAGE_NUDGES) {
                    planNudges++;
                    yield WorkflowToolRules.planPendingNudge(category);
                }
                yield new GateAction(GateActionType.HALT_BLOCKED, "编码计划未获用户确认，已停止推进", "");
            }
            case CLARIFYING -> new GateAction(GateActionType.HALT_CLARIFYING, "任务边界模糊，已向用户提出澄清问题并等待回复", "");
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
            return WorkflowToolRules.classifyPendingNudge();
        }
        return new GateAction(GateActionType.HALT_BLOCKED, "连续未完成入口请求分类，已阻止未经分流直接结束", "");
    }

    /** 返回最近一次评估的交付前确定性验证清单。 */
    public Optional<CompletionVerificationChecklist.Result> lastCompletionChecklist() {
        return Optional.ofNullable(lastCompletionChecklist);
    }

    /** 评估交付前确定性验证清单（构建/语法清洁、测试零未决失败、UI 0 报错与截图留证），未通过时返回 NUDGE 门禁动作。 */
    public synchronized GateAction evaluateCompletionChecklist(CompletionVerificationChecklist.Input input) {
        CompletionVerificationChecklist.Result checklist = CompletionVerificationChecklist.evaluate(input);
        this.lastCompletionChecklist = checklist;
        if (!enabled || isReadOnlyPhase(phase) || checklist.passed()) {
            return GateAction.allow();
        }
        String reason = "交付前验证清单未全部通过：" + String.join("；", checklist.blockers());
        return new GateAction(GateActionType.NUDGE, reason, checklist.formatMarkdown());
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
        if (directExecution) {
            return;
        }
        Path storeRoot = effectiveRecordsRoot();
        // 单文件范围与本轮用户原话绑定，不能在验证失败后恢复为已有完整计划审批的实施态。
        if (!enabled || storeRoot == null || singleEditTarget != null) {
            return;
        }
        // 纯问答/只读调研/待澄清绝不在工作区落盘 .pilot/workflows，避免污染无改动目录。
        boolean codingOrPlan = (category != null && category.isCoding()) || phase == Phase.PLAN_ONLY;
        if (!codingOrPlan || phase == Phase.CLASSIFYING || phase == Phase.READ_ONLY_ANSWER
            || phase == Phase.CLARIFYING) {
            return;
        }
        WorkflowRecordStore.saveState(storeRoot,
            new WorkflowRecordStore.WorkflowState(sessionId, phase.name(), category == null ? "" : category.name(),
                categoryReason, approvedSummary, approvedTestStrategy, approvalFeedback, persistedPlanPath,
                Instant.now().toString()));
    }
}
