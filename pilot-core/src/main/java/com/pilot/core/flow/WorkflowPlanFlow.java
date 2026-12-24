package com.pilot.core.flow;

import com.pilot.core.flow.WorkflowGuard.Phase;
import com.pilot.core.flow.WorkflowGuard.PlanApprovalDecision;
import com.pilot.core.flow.WorkflowGuard.PlanApprovalHandler;
import com.pilot.core.flow.WorkflowGuard.PlanSubmission;
import com.pilot.core.flow.WorkflowGuard.PlanSubmissionResult;
import com.pilot.core.flow.WorkflowGuard.RequestCategory;
import com.pilot.core.flow.WorkflowRecordStore.PlanDocument;
import com.pilot.core.flow.WorkflowRecordStore.WorkflowState;
import com.pilot.core.plan.PlanItem;
import lombok.Getter;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * 工作流计划审批与持久化协作者：负责计划暂存校验、plan.md 落盘、审批决议落地、进度同步与 state.json 持久化
 */
class WorkflowPlanFlow {

    /**
     * 暂存待审批的计划快照（供无锁审批期间传递给外部处理器）
     */
    @Getter
    static class PendingPlan {

        private final PlanSubmissionResult earlyResult; // 若前置校验已终结则携带直接返回结果
        private final String summary; // 规范化后的方案摘要
        private final String testStrategy; // 规范化后的验证策略
        private final List<PlanItem> items; // 不可变计划步骤列表
        private final String markdown; // 已渲染的实施计划 Markdown

        PendingPlan(PlanSubmissionResult earlyResult, String summary, String testStrategy,
                    List<PlanItem> items, String markdown) {
            this.earlyResult = earlyResult;
            this.summary = summary;
            this.testStrategy = testStrategy;
            this.items = items;
            this.markdown = markdown;
        }

        static PendingPlan done(PlanSubmissionResult result) {
            return new PendingPlan(result, "", "", List.of(), "");
        }
    }

    private final PlanApprovalHandler approvalHandler; // 外部计划审批回调
    private final BiConsumer<String, String> planArtifactPublisher; // 计划制品发布器

    private volatile String persistedPlanPath = ""; // 最近落盘的 plan.md 相对路径
    private volatile String approvedSummary = ""; // 已获批计划摘要
    private volatile String approvedTestStrategy = ""; // 已获批整体验证策略
    private volatile String approvalFeedback = ""; // 用户审批反馈意见
    private volatile List<PlanItem> approvedPlan = List.of(); // 已获批计划步骤快照

    /**
     * 构造计划审批协作者；外部没传审批处理器时默认一律拒批，防止静默越权放行
     */
    WorkflowPlanFlow(PlanApprovalHandler approvalHandler, BiConsumer<String, String> planArtifactPublisher) {
        this.approvalHandler = approvalHandler == null
                ? (summary, markdown, plan) -> PlanApprovalDecision.reject("未配置计划审批处理器")
                : approvalHandler;
        this.planArtifactPublisher = planArtifactPublisher;
    }

    String persistedPlanPath() {
        return persistedPlanPath;
    }

    /**
     * 续跑恢复时回填此前持久化的计划摘要、验证策略、审批意见与落盘路径
     */
    void restoreFromState(WorkflowState state) {
        this.approvedSummary = safeText(state.summary());
        this.approvedTestStrategy = safeText(state.testStrategy());
        this.approvalFeedback = safeText(state.approvalFeedback());
        this.persistedPlanPath = safeText(state.persistedPlanPath());
    }

    /**
     * 持锁暂存待审批计划、校验完整性并落盘 plan.md（返回后由调用方在无锁区等待用户审批）
     */
    PendingPlan stagePendingPlan(WorkflowPhaseController state, PlanSubmission submission) {
        if (!state.isEnabled()) {
            return PendingPlan.done(new PlanSubmissionResult(true, true, "工作流守卫未启用，已放行。", ""));
        }
        if (state.getPhase() == Phase.PLAN_ONLY) {
            return PendingPlan.done(submitPlanOnly(state, submission));
        }

        // 严格/显式审批模式下，模型直接提交有效计划时自动进入 PLANNING，避免多余分类往返
        if (state.getPhase() == Phase.CLASSIFYING && submission != null
                && submission.plan() != null && !submission.plan().isEmpty()) {
            state.promoteDirectPlanSubmission();
        }

        PlanSubmissionResult early = WorkflowToolRules.earlyPlanError(
                state.getPhase(), state.getCategory(), persistedPlanPath);
        if (early != null) {
            return PendingPlan.done(early);
        }
        if (state.getPhase() == Phase.SCOPED_EDIT) {
            state.setPhase(Phase.PLANNING);
        }

        List<PlanItem> items = submission == null || submission.plan() == null ? List.of() : submission.plan();
        String validationError = WorkflowToolRules.validatePlanItems(items);
        if (validationError != null) {
            return PendingPlan.done(new PlanSubmissionResult(false, false, validationError, ""));
        }

        // 渲染并落盘待审批计划，推送计划审查制品后切入等待审批态
        String summary = safeStrip(submission.summary());
        String testStrategy = safeStrip(submission.testStrategy());
        PlanDocument pendingDoc = new PlanDocument(state.getSessionId(), state.getGoal(), state.getCategory(),
                state.getCategoryReason(), summary, testStrategy, items, "PENDING_APPROVAL", "");
        String planMarkdown = WorkflowRecordStore.renderPlanMarkdown(pendingDoc);
        this.persistedPlanPath = WorkflowRecordStore.savePlan(state.effectiveRecordsRoot(), pendingDoc);
        publishArtifact(planMarkdown);
        state.setPhase(Phase.AWAITING_PLAN_APPROVAL);
        return new PendingPlan(null, summary, testStrategy, List.copyOf(items), planMarkdown);
    }

    /**
     * 在监视器锁外调用外部审批处理器，避免阻塞运行取消与只读状态查询
     */
    PlanApprovalDecision requestApproval(PendingPlan staged) {
        return approvalHandler.requestApproval(staged.getSummary(), staged.getMarkdown(), staged.getItems());
    }

    /**
     * 持锁落地用户审批决议，更新 plan.md、阶段状态与持久化快照
     */
    PlanSubmissionResult applyPlanDecision(WorkflowPhaseController state, PendingPlan staged,
                                           PlanApprovalDecision decision) {
        // 防重入：等待期间若已变成实施态，直接返回已批准提示
        if (state.getPhase() == Phase.IMPLEMENTING) {
            return new PlanSubmissionResult(true, true, "当前计划已获批准并处于编码实施阶段。", persistedPlanPath);
        }

        // 审批通过：清掉单文件限制，记录审批快照并把 plan.md 和 state.json 一起落盘再解锁实施态
        if (decision != null && decision.approved()) {
            state.clearSingleEditTarget();
            this.approvedSummary = staged.getSummary();
            this.approvedTestStrategy = staged.getTestStrategy();
            this.approvalFeedback = decision.feedback();
            this.approvedPlan = staged.getItems();
            PlanDocument approvedDoc = new PlanDocument(state.getSessionId(), state.getGoal(), state.getCategory(),
                    state.getCategoryReason(), staged.getSummary(), staged.getTestStrategy(), staged.getItems(),
                    "APPROVED", decision.feedback());
            this.persistedPlanPath = WorkflowRecordStore.savePlan(state.effectiveRecordsRoot(), approvedDoc);
            state.setPhase(Phase.IMPLEMENTING);
            persistState(state);
            return WorkflowToolRules.planDecisionResult(true, false, "", persistedPlanPath);
        }

        // 审批未通过：带修改意见且非取消的退回 PLANNING 重改，彻底拒绝或取消的进 PLAN_DECLINED 停掉实施
        String feedback = decision == null ? "" : safeStrip(decision.feedback());
        boolean revise = decision != null && !decision.cancelled() && !feedback.isEmpty();
        PlanDocument rejectedDoc = new PlanDocument(state.getSessionId(), state.getGoal(), state.getCategory(),
                state.getCategoryReason(), staged.getSummary(), staged.getTestStrategy(), staged.getItems(),
                revise ? "REVISION_REQUESTED" : "DECLINED", feedback);
        this.persistedPlanPath = WorkflowRecordStore.savePlan(state.effectiveRecordsRoot(), rejectedDoc);
        state.setPhase(revise ? Phase.PLANNING : Phase.PLAN_DECLINED);
        return WorkflowToolRules.planDecisionResult(false, revise, feedback, persistedPlanPath);
    }

    /**
     * 计划进度变化时同步刷新已落盘的 plan.md，保留审批摘要、验证策略与审批意见
     */
    void syncPlanProgress(WorkflowPhaseController state, List<PlanItem> latestPlan) {
        if (state.isDirectExecution() || !state.isEnabled() || state.effectiveRecordsRoot() == null
                || latestPlan == null || latestPlan.isEmpty()) {
            return;
        }
        Phase phase = state.getPhase();
        if (phase != Phase.IMPLEMENTING && phase != Phase.VERIFYING && phase != Phase.DELIVERED) {
            return;
        }
        this.approvedPlan = List.copyOf(latestPlan);
        WorkflowRecordStore.savePlan(state.effectiveRecordsRoot(), new PlanDocument(state.getSessionId(),
                state.getGoal(), state.getCategory(), state.getCategoryReason(), approvedSummary,
                approvedTestStrategy, latestPlan, "APPROVED", approvalFeedback));
    }

    void syncApprovedPlanIfPresent(WorkflowPhaseController state) {
        if (!approvedPlan.isEmpty()) {
            syncPlanProgress(state, approvedPlan);
        }
    }

    /**
     * 持久化编码或规划态工作流快照，纯问答/调研/单文件小改不污染工作区 .pilot 目录
     */
    void persistState(WorkflowPhaseController state) {
        if (state.isDirectExecution()) {
            return;
        }
        Path storeRoot = state.effectiveRecordsRoot();
        // 单文件范围与本轮用户原话绑定，不能在验证失败后恢复为已有完整计划审批的实施态
        if (!state.isEnabled() || storeRoot == null || state.hasSingleEditTarget()) {
            return;
        }

        // 纯问答/只读调研/待澄清绝不在工作区落盘 .pilot/workflows，避免污染无改动目录
        Phase phase = state.getPhase();
        RequestCategory category = state.getCategory();
        boolean codingOrPlan = (category != null && category.isCoding()) || phase == Phase.PLAN_ONLY;
        if (!codingOrPlan || phase == Phase.CLASSIFYING || phase == Phase.READ_ONLY_ANSWER
                || phase == Phase.CLARIFYING) {
            return;
        }

        WorkflowRecordStore.saveState(storeRoot, new WorkflowState(
                state.getSessionId(), phase.name(), category == null ? "" : category.name(),
                state.getCategoryReason(), approvedSummary, approvedTestStrategy, approvalFeedback,
                persistedPlanPath, Instant.now().toString()));
    }

    /**
     * 只读 /plan 模式提交计划：只校验、落盘并发布计划视图，不解锁写权限
     */
    private PlanSubmissionResult submitPlanOnly(WorkflowPhaseController state, PlanSubmission submission) {
        // 先校验步骤清单非空且每步都写了验证方式
        List<PlanItem> items = submission == null || submission.plan() == null ? List.of() : submission.plan();
        String validationError = WorkflowToolRules.validatePlanItems(items);
        if (validationError != null) {
            return new PlanSubmissionResult(false, false, validationError, "");
        }

        // 渲染落盘并推给界面计划面板，让用户在界面里看清方案再决定是否执行
        String summary = safeStrip(submission.summary());
        String testStrategy = safeStrip(submission.testStrategy());
        PlanDocument planDoc = new PlanDocument(state.getSessionId(), state.getGoal(), state.getCategory(),
                state.getCategoryReason(), summary, testStrategy, items, "PENDING_PLAN_REVIEW", "");
        String planMarkdown = WorkflowRecordStore.renderPlanMarkdown(planDoc);
        this.persistedPlanPath = WorkflowRecordStore.savePlan(state.effectiveRecordsRoot(), planDoc);
        publishArtifact(planMarkdown);
        return WorkflowToolRules.planOnlyResult(persistedPlanPath);
    }

    /**
     * 把渲染好的计划 Markdown 推送给界面制品面板（未配置发布器时跳过）
     */
    private void publishArtifact(String planMarkdown) {
        if (planArtifactPublisher != null) {
            planArtifactPublisher.accept("implementation_plan", planMarkdown);
        }
    }

    private static String safeText(String value) {
        return value == null ? "" : value;
    }

    private static String safeStrip(String value) {
        return value == null ? "" : value.strip();
    }
}
