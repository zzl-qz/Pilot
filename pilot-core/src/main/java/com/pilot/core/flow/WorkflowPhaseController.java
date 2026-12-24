package com.pilot.core.flow;

import com.pilot.core.flow.WorkflowGuard.Phase;
import com.pilot.core.flow.WorkflowGuard.RequestCategory;
import com.pilot.core.message.ToolNames;
import lombok.Getter;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 工作流阶段与范围控制器：持有阶段状态、任务分类、单文件受限编辑范围与工具调用前置门禁规则
 */
@Getter
class WorkflowPhaseController {

    private final boolean enabled; // 是否启用工作流状态机门禁
    private final Path workspace; // 工作区根目录
    private final String sessionId; // 当前会话标识
    private final String goal; // 本轮用户原始目标文本
    private final boolean classificationAvailable; // 初始是否处于可重新分类的入口态
    private final boolean directExecution; // 是否为默认智能直行模式（不落盘状态、免编码前审批）

    private volatile Phase phase; // 当前工作流阶段
    private volatile boolean confirmedReadOnly; // 是否已由显式模式、只读指令或分类锁定只读口径
    private volatile RequestCategory category; // 当前任务分类结果
    private volatile String categoryReason = ""; // 分类依据说明
    private volatile List<String> clarificationQuestions = List.of(); // 待澄清问题列表
    private volatile boolean allowBrowserAgent; // 是否放行 /browser 模式下的浏览器代理
    private volatile BooleanSupplier fastTrackSimpleEdit = () -> false; // 是否开启 SIMPLE_EDIT 快车道
    private volatile Path recordsRoot; // 自定义追溯目录（缺省回退 workspace）
    private volatile BooleanSupplier singleEditAllowed = () -> false; // 当前权限是否允许单文件免审批快改
    private volatile Path singleEditTarget; // 唯一允许编辑的规范化目标文件路径

    WorkflowPhaseController(boolean enabled, Phase initialPhase, boolean directExecution, Path workspace,
                            String sessionId, String goal) {
        this.enabled = enabled;
        this.phase = enabled ? initialPhase : Phase.DISABLED;
        this.confirmedReadOnly = enabled && isReadOnlyPhase(initialPhase);
        this.classificationAvailable = initialPhase == Phase.CLASSIFYING;
        this.directExecution = enabled && directExecution;
        this.workspace = workspace;
        this.sessionId = sessionId == null ? "default" : sessionId;
        this.goal = goal == null ? "" : goal;
    }

    void initCategory(RequestCategory initialCategory, String reason) {
        this.category = initialCategory;
        this.categoryReason = reason == null ? "" : reason;
    }

    void setCategoryReason(String reason) {
        this.categoryReason = reason == null ? "" : reason;
    }

    void setAllowBrowserAgent(boolean allow) {
        this.allowBrowserAgent = allow;
    }

    void setFastTrackSimpleEdit(BooleanSupplier fastTrack) {
        this.fastTrackSimpleEdit = fastTrack == null ? () -> false : fastTrack;
    }

    void setRecordsRoot(Path recordsRoot) {
        this.recordsRoot = recordsRoot;
    }

    void setSingleFileEdits(BooleanSupplier allowed) {
        this.singleEditAllowed = allowed == null ? () -> false : allowed;
    }

    Path effectiveRecordsRoot() {
        return recordsRoot != null ? recordsRoot : workspace;
    }

    boolean allowsWrites() {
        return !enabled || phase == Phase.IMPLEMENTING || phase == Phase.VERIFYING;
    }

    boolean isImplementing() {
        return enabled && phase == Phase.IMPLEMENTING;
    }

    boolean isClarifying() {
        return enabled && phase == Phase.CLARIFYING;
    }

    boolean isConfirmedReadOnly() {
        return enabled && confirmedReadOnly && isReadOnlyPhase(phase);
    }

    boolean allowsInvestigationEditNudge() {
        return !enabled || phase == Phase.IMPLEMENTING || phase == Phase.SCOPED_EDIT;
    }

    boolean hasSingleEditTarget() {
        return singleEditTarget != null;
    }

    boolean hasEligibleSingleEditTarget() {
        return singleEditAllowed.getAsBoolean() && WorkflowToolRules.singleEditTarget(workspace, goal) != null;
    }

    void setPhase(Phase nextPhase) {
        this.phase = nextPhase;
    }

    void clearSingleEditTarget() {
        this.singleEditTarget = null;
    }

    void promoteDirectPlanSubmission() {
        this.category = RequestCategory.COMPLEX_CODING;
        this.categoryReason = "直接提交编码实施计划";
        this.phase = Phase.PLANNING;
    }

    void markAutoReadOnlyQa() {
        this.category = RequestCategory.PURE_QA;
        this.categoryReason = "零写操作纯文本直答自动归类为只读问答";
        this.phase = Phase.READ_ONLY_ANSWER;
    }

    /**
     * 用户中途追加指令时收回原单文件范围，按新指令切换只读态或重置入口分类
     */
    void onSteering(String text, WorkflowCheckpointGate checkpointGate) {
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
            checkpointGate.resetClassifyingState();
        }
    }

    /**
     * 工具执行前置硬门禁：拦截违背当前阶段的写入与副作用工具，返回 null 表示放行，非空文本表示硬拒绝
     */
    String checkToolCall(String toolName, boolean writesFiles, boolean readOnlyForArgs, Map<String, Object> args,
                         WorkflowCheckpointGate checkpointGate) {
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
            checkpointGate.markWriteAttempted();
        }
        return WorkflowToolRules.denial(current, category, toolName);
    }

    /**
     * 记录入口分类结果并推进状态机；允许在 PLANNING 降级回只读/澄清，严禁从锁定只读态逃逸到编码态
     */
    String recordClassification(RequestCategory nextCategory, String reason, boolean needsCodeChanges,
                                List<String> questions, WorkflowPlanFlow planFlow) {
        if (!enabled) {
            return "工作流守卫未启用，已记录分类：" + nextCategory;
        }
        String inputError = WorkflowToolRules.classificationInputError(phase, nextCategory, needsCodeChanges, questions);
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
            case SIMPLE_EDIT, COMPLEX_CODING -> transitionToCodingPhase(nextCategory, planFlow);
        };
    }

    void enterVerifying(WorkflowPlanFlow planFlow) {
        if (enabled && phase == Phase.IMPLEMENTING) {
            phase = Phase.VERIFYING;
            planFlow.persistState(this);
        }
    }

    void returnToImplementingForFix(WorkflowPlanFlow planFlow) {
        if (enabled && phase == Phase.VERIFYING) {
            phase = Phase.IMPLEMENTING;
            planFlow.persistState(this);
        }
    }

    void markDelivered(WorkflowPlanFlow planFlow) {
        if (enabled) {
            phase = Phase.DELIVERED;
            planFlow.syncApprovedPlanIfPresent(this);
            planFlow.persistState(this);
        }
    }

    void markVerificationFailed(WorkflowPlanFlow planFlow) {
        if (enabled) {
            phase = Phase.VERIFICATION_FAILED;
            planFlow.persistState(this);
        }
    }

    static boolean isReadOnlyPhase(Phase target) {
        return target == Phase.READ_ONLY_ANSWER || target == Phase.PLAN_ONLY || target == Phase.CLARIFYING;
    }

    private String transitionToCodingPhase(RequestCategory nextCategory, WorkflowPlanFlow planFlow) {
        if (phase != Phase.CLASSIFYING || nextCategory != RequestCategory.SIMPLE_EDIT) {
            this.phase = Phase.PLANNING;
            return WorkflowToolRules.planningClassificationMessage(nextCategory, this.categoryReason);
        }
        String scopedMessage = tryEnterScopedEdit();
        if (scopedMessage != null) return scopedMessage;
        if (fastTrackSimpleEdit.getAsBoolean() && !WorkflowToolRules.requiresPlanReview(goal)) {
            this.phase = Phase.IMPLEMENTING;
            planFlow.persistState(this);
            return WorkflowToolRules.fastTrackMessage(this.categoryReason);
        }
        this.phase = Phase.PLANNING;
        return WorkflowToolRules.planningClassificationMessage(nextCategory, this.categoryReason);
    }

    private String tryEnterScopedEdit() {
        if (!singleEditAllowed.getAsBoolean()) return null;
        singleEditTarget = WorkflowToolRules.singleEditTarget(workspace, goal);
        if (singleEditTarget == null) return null;
        phase = Phase.SCOPED_EDIT;
        return WorkflowToolRules.scopedEditMessage();
    }
}
