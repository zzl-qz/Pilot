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

    /**
     * 初始化工作流阶段控制器，按初始阶段确定是否已锁定只读口径和能否重分类
     */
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

    /**
     * 启动阶段直接写入初始分类与原因（供 startAt / directExecution 模式使用）
     */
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

    /**
     * 模型未先分类就直接提有效计划时，自动晋升到复杂编码规划态，省去多余往返
     */
    void promoteDirectPlanSubmission() {
        this.category = RequestCategory.COMPLEX_CODING;
        this.categoryReason = "直接提交编码实施计划";
        this.phase = Phase.PLANNING;
    }

    /**
     * 零写尝试纯文本作答收尾时，自动收口为只读问答态
     */
    void markAutoReadOnlyQa() {
        this.category = RequestCategory.PURE_QA;
        this.categoryReason = "零写操作纯文本直答自动归类为只读问答";
        this.phase = Phase.READ_ONLY_ANSWER;
    }

    /**
     * 用户中途追加指令时收回原单文件范围，按新指令切换只读态或重置入口分类
     */
    void onSteering(String text, WorkflowCheckpointGate checkpointGate) {
        // 守卫未开、处于只读 /plan 模式，或用户只是随口问句进度，都不打断当前状态
        if (!enabled || phase == Phase.PLAN_ONLY
                || (text != null && WorkflowToolRules.PROGRESS_QUERY.matcher(text.strip()).matches())) {
            return;
        }

        // 只要用户发了实质性追加指令，原先绑定的单文件免审批特权必须立刻作废
        singleEditAllowed = () -> false;

        // 新指令明确要求只读就锁进只读态；否则如果原本允许分流，就打回 CLASSIFYING 重新判断范围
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

        // 已获批进入实施或验证阶段，所有工具正常放行
        Phase current = phase;
        if (current == Phase.IMPLEMENTING || current == Phase.VERIFYING) {
            return null;
        }

        // SCOPED_EDIT 快车道：只允许 edit_file 改用户点名的那个唯一文件，且只允许跑只读/测试/构建验证命令
        if (current == Phase.SCOPED_EDIT && ToolNames.EDIT_FILE.equals(toolName) && singleEditAllowed.getAsBoolean()
                && args != null && args.get("path") instanceof String path && singleEditTarget != null
                && singleEditTarget.equals(WorkflowToolRules.resolveSingleEdit(workspace, path))) {
            return null;
        }
        if (current == Phase.SCOPED_EDIT && ToolNames.RUN_COMMAND.equals(toolName)
                && (readOnlyForArgs || WorkflowToolRules.isScopedVerificationCommand(args))) {
            return null;
        }

        // 其余未审批阶段只放行纯只读工具和工作流元数据工具
        if (WorkflowToolRules.allowedBeforeApproval(current, toolName, writesFiles, readOnlyForArgs, args,
                allowBrowserAgent)) {
            return null;
        }

        // 还在入口分类态就抢跑写工具，记一笔违规尝试（防止后面被当成纯问答自动放行），再返回阶段拒绝文案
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

        // 先做参数和阶段一致性校验，防止只读态越权改口成编码态，或编码类却传 needsCodeChanges=false
        String inputError = WorkflowToolRules.classificationInputError(phase, nextCategory, needsCodeChanges, questions);
        if (inputError != null) {
            return inputError;
        }

        // 已经在干活或已进入单文件快改态的，提示无需重复分类
        if (directExecution || phase == Phase.IMPLEMENTING || phase == Phase.VERIFYING) {
            return "当前已处于 " + phase + " 阶段，无需重复分类。";
        }
        if (phase == Phase.SCOPED_EDIT && nextCategory == RequestCategory.SIMPLE_EDIT) {
            return "本轮已限定单文件修改，无需重复分类。";
        }

        // 落定分类字段和清洗后的澄清问题列表
        this.category = nextCategory;
        this.categoryReason = reason == null ? "" : reason.strip();
        this.clarificationQuestions = questions == null ? List.of()
                : questions.stream().filter(q -> q != null && !q.isBlank()).map(String::strip).toList();

        // 按分类路由：非编码直接锁只读/澄清，编码类走单独的通道判定（单文件快改/快车道/标准计划审批）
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

    /**
     * 实施完成切入独立验证态，并持久化阶段快照
     */
    void enterVerifying(WorkflowPlanFlow planFlow) {
        if (enabled && phase == Phase.IMPLEMENTING) {
            phase = Phase.VERIFYING;
            planFlow.persistState(this);
        }
    }

    /**
     * 独立验证没过时退回实施态继续修代码，并刷新持久化快照
     */
    void returnToImplementingForFix(WorkflowPlanFlow planFlow) {
        if (enabled && phase == Phase.VERIFYING) {
            phase = Phase.IMPLEMENTING;
            planFlow.persistState(this);
        }
    }

    /**
     * 标记任务已通过验收正式交付，同时同步最新计划进度并落盘
     */
    void markDelivered(WorkflowPlanFlow planFlow) {
        if (enabled) {
            phase = Phase.DELIVERED;
            planFlow.syncApprovedPlanIfPresent(this);
            planFlow.persistState(this);
        }
    }

    /**
     * 标记最终验证失败并落盘，便于后续续跑恢复状态
     */
    void markVerificationFailed(WorkflowPlanFlow planFlow) {
        if (enabled) {
            phase = Phase.VERIFICATION_FAILED;
            planFlow.persistState(this);
        }
    }

    static boolean isReadOnlyPhase(Phase target) {
        return target == Phase.READ_ONLY_ANSWER || target == Phase.PLAN_ONLY || target == Phase.CLARIFYING;
    }

    /**
     * 编码类任务通道分发：按优先级依次尝试单文件快改、SIMPLE_EDIT 快车道，其余一律进 PLANNING 等计划审批
     */
    private String transitionToCodingPhase(RequestCategory nextCategory, WorkflowPlanFlow planFlow) {
        // 复杂编码或并非从初始分类进来的，必须老老实实走计划审批
        if (phase != Phase.CLASSIFYING || nextCategory != RequestCategory.SIMPLE_EDIT) {
            this.phase = Phase.PLANNING;
            return WorkflowToolRules.planningClassificationMessage(nextCategory, this.categoryReason);
        }

        // 优先尝试单文件受限快改（用户明确点名单个源码文件且权限允许）
        String scopedMessage = tryEnterScopedEdit();
        if (scopedMessage != null) return scopedMessage;

        // 其次看是否开了 SIMPLE_EDIT 快车道且不含高风险/显式要求先审计划的措辞
        if (fastTrackSimpleEdit.getAsBoolean() && !WorkflowToolRules.requiresPlanReview(goal)) {
            this.phase = Phase.IMPLEMENTING;
            planFlow.persistState(this);
            return WorkflowToolRules.fastTrackMessage(this.categoryReason);
        }

        // 兜底进标准规划态
        this.phase = Phase.PLANNING;
        return WorkflowToolRules.planningClassificationMessage(nextCategory, this.categoryReason);
    }

    /**
     * 尝试激活单文件受限编辑通道，不满足条件时返回 null
     */
    private String tryEnterScopedEdit() {
        if (!singleEditAllowed.getAsBoolean()) return null;
        singleEditTarget = WorkflowToolRules.singleEditTarget(workspace, goal);
        if (singleEditTarget == null) return null;
        phase = Phase.SCOPED_EDIT;
        return WorkflowToolRules.scopedEditMessage();
    }
}
