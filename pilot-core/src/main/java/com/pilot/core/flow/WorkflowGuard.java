package com.pilot.core.flow;

import com.pilot.core.flow.WorkflowPlanFlow.PendingPlan;
import com.pilot.core.flow.WorkflowRecordStore.WorkflowState;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.verify.CompletionVerificationChecklist;
import com.pilot.kit.util.Checks;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * 强约束研发工作流守卫（运行时状态机门面）：
 * 串联入口分流、非编码只读隔离、单文件受限编辑、编码前计划审批及编码中途检查点
 */
public class WorkflowGuard {

    public static final int MID_CODING_CHECKPOINT_FILES = 3; // 触发编码中途检查点的去重源码文件阈值
    public static final long HEAVY_CHECKPOINT_COOLDOWN_MS = 90_000L; // 重型构建检查点冷却窗口（毫秒）
    public static final long RECENT_VERIFICATION_AVOIDANCE_MS = 60_000L; // 近期主动验证后的自动检查点避让窗口（毫秒）

    public enum RequestCategory {
        PURE_QA, RESEARCH, NEEDS_CLARIFICATION, SIMPLE_EDIT, COMPLEX_CODING;

        public boolean isCoding() {
            return this == SIMPLE_EDIT || this == COMPLEX_CODING;
        }

        public static RequestCategory parse(String raw) {
            String normalized = Checks.isNotBlank(raw, "category 不能为空");
            return RequestCategory.valueOf(normalized.toUpperCase(Locale.ROOT));
        }
    }

    public enum Phase {
        DISABLED, CLASSIFYING, READ_ONLY_ANSWER, CLARIFYING, PLAN_ONLY, SCOPED_EDIT, PLANNING,
        AWAITING_PLAN_APPROVAL, PLAN_DECLINED, IMPLEMENTING, VERIFYING, DELIVERED, VERIFICATION_FAILED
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

    private final WorkflowPhaseController controller; // 阶段、范围与工具前置门禁控制器
    private final WorkflowPlanFlow planFlow; // 计划审批与状态持久化协作者
    private final WorkflowCheckpointGate checkpointGate = new WorkflowCheckpointGate(); // 检查点与交付闸门协作者

    private WorkflowGuard(boolean enabled, Phase initialPhase, boolean directExecution, Path workspace,
                          String sessionId, String goal, PlanApprovalHandler approvalHandler,
                          BiConsumer<String, String> planArtifactPublisher) {
        this.controller = new WorkflowPhaseController(enabled, initialPhase, directExecution, workspace, sessionId, goal);
        this.planFlow = new WorkflowPlanFlow(approvalHandler, planArtifactPublisher);
    }

    /**
     * 关闭状态：供不测完整工作流的轻量单测使用
     */
    public static WorkflowGuard disabled() {
        return new WorkflowGuard(false, Phase.DISABLED, false, null, "default", "", null, null);
    }

    /**
     * 标准入口：从强制分流阶段（CLASSIFYING）启动，确认前写工具全锁
     */
    public static WorkflowGuard enforce(Path workspace, String sessionId, String goal,
                                        PlanApprovalHandler approvalHandler,
                                        BiConsumer<String, String> planArtifactPublisher) {
        return new WorkflowGuard(true, Phase.CLASSIFYING, false, workspace, sessionId, goal,
                approvalHandler, planArtifactPublisher);
    }

    /**
     * 从指定阶段启动（如已批计划续跑进入 IMPLEMENTING、/plan 进入 PLAN_ONLY、/review 进入 READ_ONLY_ANSWER）
     */
    public static WorkflowGuard startAt(Phase initialPhase, RequestCategory initialCategory, Path workspace,
                                        String sessionId, String goal, PlanApprovalHandler approvalHandler,
                                        BiConsumer<String, String> planArtifactPublisher) {
        WorkflowGuard guard = new WorkflowGuard(true, initialPhase, false, workspace, sessionId, goal,
                approvalHandler, planArtifactPublisher);
        guard.controller.initCategory(initialCategory, "已由会话模式或前序确认直接确定");
        return guard;
    }

    /**
     * 默认智能直行模式：显式编码任务直接进入实施态，同时保留只读边界、权限门禁与独立验证门禁
     */
    public static WorkflowGuard directExecution(Path workspace, String sessionId, String goal,
                                                PlanApprovalHandler approvalHandler,
                                                BiConsumer<String, String> planArtifactPublisher) {
        WorkflowGuard guard = new WorkflowGuard(true, Phase.IMPLEMENTING, true, workspace, sessionId, goal,
                approvalHandler, planArtifactPublisher);
        guard.controller.initCategory(RequestCategory.SIMPLE_EDIT, "默认智能直行模式，无需编码前强制计划审批");
        return guard;
    }

    /**
     * 判定用户原话是否显式要求先提交或确认计划再修改
     */
    public static boolean requiresExplicitPlanApproval(String goal) {
        return WorkflowToolRules.isExplicitPlanApprovalRequest(goal);
    }

    /**
     * 续跑场景恢复已持久化阶段：若曾获批进入 IMPLEMENTING / VERIFYING / VERIFICATION_FAILED 则直接续接实施态
     */
    public static WorkflowGuard restoreForContinuation(Path workspace, String sessionId, String goal,
                                                       PlanApprovalHandler approvalHandler,
                                                       BiConsumer<String, String> planArtifactPublisher) {
        return restoreForContinuation(workspace, sessionId, goal, approvalHandler, planArtifactPublisher, true);
    }

    /**
     * 续跑场景恢复已持久化阶段，无持久化状态时按是否强制编码前审批回退到对应入口模式
     */
    public static WorkflowGuard restoreForContinuation(Path workspace, String sessionId, String goal,
                                                       PlanApprovalHandler approvalHandler,
                                                       BiConsumer<String, String> planArtifactPublisher,
                                                       boolean requirePlanWhenMissing) {
        Optional<WorkflowState> saved = WorkflowRecordStore.loadState(workspace, sessionId);
        if (saved.isPresent()) {
            WorkflowState state = saved.get();
            Phase restored = WorkflowToolRules.parsePhase(state.phase());
            if (restored == Phase.IMPLEMENTING || restored == Phase.VERIFYING
                    || restored == Phase.VERIFICATION_FAILED) {
                WorkflowGuard guard = startAt(Phase.IMPLEMENTING,
                        WorkflowToolRules.parseCategoryOrDefault(state.category(), RequestCategory.COMPLEX_CODING),
                        workspace, sessionId, goal, approvalHandler, planArtifactPublisher);
                guard.controller.setCategoryReason(state.categoryReason());
                guard.planFlow.restoreFromState(state);
                return guard;
            }
        }
        return requirePlanWhenMissing
                ? enforce(workspace, sessionId, goal, approvalHandler, planArtifactPublisher)
                : directExecution(workspace, sessionId, goal, approvalHandler, planArtifactPublisher);
    }

    public WorkflowGuard withAllowBrowserAgent(boolean allow) {
        controller.setAllowBrowserAgent(allow);
        return this;
    }

    public WorkflowGuard withFastTrackSimpleEdit(BooleanSupplier fastTrack) {
        controller.setFastTrackSimpleEdit(fastTrack);
        return this;
    }

    public WorkflowGuard withRecordsRoot(Path recordsRoot) {
        controller.setRecordsRoot(recordsRoot);
        return this;
    }

    public WorkflowGuard withSingleFileEdits(BooleanSupplier allowed) {
        controller.setSingleFileEdits(allowed);
        return this;
    }

    public WorkflowGuard withClock(LongSupplier clock) {
        checkpointGate.withClock(clock);
        return this;
    }

    public synchronized void onSteering(String text) {
        controller.onSteering(text, checkpointGate);
    }

    public boolean enabled() {
        return controller.isEnabled();
    }

    public boolean isDirectExecution() {
        return controller.isDirectExecution();
    }

    public boolean allowsWrites() {
        return controller.allowsWrites();
    }

    public Phase phase() {
        return controller.getPhase();
    }

    public RequestCategory category() {
        return controller.getCategory();
    }

    public String categoryReason() {
        return controller.getCategoryReason();
    }

    public String persistedPlanPath() {
        return planFlow.persistedPlanPath();
    }

    public List<String> clarificationQuestions() {
        return controller.getClarificationQuestions();
    }

    public boolean isClarifying() {
        return controller.isClarifying();
    }

    public boolean isConfirmedReadOnly() {
        return controller.isConfirmedReadOnly();
    }

    public boolean allowsInvestigationEditNudge() {
        return controller.allowsInvestigationEditNudge();
    }

    public String checkToolCall(String toolName, boolean writesFiles, boolean readOnlyForArgs,
                                Map<String, Object> args) {
        return controller.checkToolCall(toolName, writesFiles, readOnlyForArgs, args, checkpointGate);
    }

    public synchronized String recordClassification(RequestCategory nextCategory, String reason,
                                                    boolean needsCodeChanges, List<String> questions) {
        return controller.recordClassification(nextCategory, reason, needsCodeChanges, questions, planFlow);
    }

    /**
     * 校验计划完整性、落盘 plan.md 并等待用户审批；等待外部审批期间释放监视器锁，避免阻塞取消或只读查询
     */
    public PlanSubmissionResult submitPlanForApproval(PlanSubmission submission) {
        PendingPlan staged;
        synchronized (this) {
            staged = planFlow.stagePendingPlan(controller, submission);
        }
        if (staged.getEarlyResult() != null) {
            return staged.getEarlyResult();
        }
        PlanApprovalDecision decision = planFlow.requestApproval(staged);
        synchronized (this) {
            return planFlow.applyPlanDecision(controller, staged, decision);
        }
    }

    public synchronized void syncPlanProgress(List<PlanItem> latestPlan) {
        planFlow.syncPlanProgress(controller, latestPlan);
    }

    public synchronized void recordCodeEdit(Collection<String> changedPaths) {
        checkpointGate.recordCodeEdit(controller.isImplementing(), changedPaths);
    }

    public synchronized void recordVerificationActivity() {
        checkpointGate.recordVerificationActivity(controller.isEnabled());
    }

    public synchronized void onPlanStepCompleted() {
        checkpointGate.onPlanStepCompleted(controller.isImplementing());
    }

    public synchronized boolean isMidCodingCheckpointDue() {
        return checkpointGate.isCheckpointDue();
    }

    public synchronized boolean consumeMidCodingCheckpointDue() {
        return consumeMidCodingCheckpointDue(0L, RECENT_VERIFICATION_AVOIDANCE_MS);
    }

    public synchronized boolean consumeMidCodingCheckpointDue(long cooldownMillis, long verificationAvoidanceMillis) {
        return checkpointGate.consumeCheckpointDue(cooldownMillis, verificationAvoidanceMillis);
    }

    public synchronized GateAction checkCompletionBeforeVerify(Set<String> changedFiles, List<PlanItem> plan) {
        return checkCompletionBeforeVerify(changedFiles, plan, "");
    }

    public synchronized GateAction checkCompletionBeforeVerify(Set<String> changedFiles, List<PlanItem> plan,
                                                             String finalText) {
        return checkpointGate.checkCompletionBeforeVerify(controller, changedFiles, finalText);
    }

    public Optional<CompletionVerificationChecklist.Result> lastCompletionChecklist() {
        return checkpointGate.lastCompletionChecklist();
    }

    public synchronized GateAction evaluateCompletionChecklist(CompletionVerificationChecklist.Input input) {
        return checkpointGate.evaluateCompletionChecklist(controller, input);
    }

    public synchronized void enterVerifying() {
        controller.enterVerifying(planFlow);
    }

    public synchronized void returnToImplementingForFix() {
        controller.returnToImplementingForFix(planFlow);
    }

    public synchronized void markDelivered() {
        controller.markDelivered(planFlow);
    }

    public synchronized void markVerificationFailed() {
        controller.markVerificationFailed(planFlow);
    }
}
