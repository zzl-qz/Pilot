package com.pilot.core.flow;

import com.pilot.core.flow.WorkflowGuard.GateAction;
import com.pilot.core.flow.WorkflowGuard.GateActionType;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.verify.CompletionVerificationChecklist;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 工作流编码中途检查点与交付前闸门追踪器：管理源码编辑去重计数、冷却/近期验证避让、分类与计划催促预算以及交付清单评估
 */
class WorkflowCheckpointGate {

    private static final int MAX_STAGE_NUDGES = 2; // 单阶段最多允许催促推进的次数

    private volatile boolean writeAttemptedInTurn; // 当前轮次在未分类态是否尝试过写操作
    private volatile int classifyNudges; // 入口分类阶段已发出的催促次数
    private volatile int planNudges; // 计划审批阶段已发出的催促次数
    private final Set<String> editedFilesSinceCheckpoint = new LinkedHashSet<>(); // 上次检查点以来修改的去重源码路径
    private volatile boolean checkpointDue; // 是否已达到编码中途检查点触发条件
    private volatile LongSupplier clockMillis = System::currentTimeMillis; // 毫秒时钟（单测可注入确定性时钟）
    private long lastCheckpointMillis = Long.MIN_VALUE; // 上次自动触发重型检查点的时间戳
    private long lastVerificationMillis = Long.MIN_VALUE; // 最近一次模型主动执行构建/测试的时间戳
    private volatile CompletionVerificationChecklist.Result lastCompletionChecklist; // 最近一次交付前确定性验证清单结果

    void withClock(LongSupplier clock) {
        this.clockMillis = clock == null ? System::currentTimeMillis : clock;
    }

    void markWriteAttempted() {
        this.writeAttemptedInTurn = true;
    }

    /**
     * 重置入口分类态计数（用户中途转向重新分流时调用）
     */
    void resetClassifyingState() {
        this.classifyNudges = 0;
        this.writeAttemptedInTurn = false;
    }

    /**
     * 按去重后的可验证源码路径累计编码改动，避免重复修改同一文件误触发重型编译检查点
     */
    void recordCodeEdit(boolean activeImplementing, Collection<String> changedPaths) {
        if (!activeImplementing || changedPaths == null || changedPaths.isEmpty()) {
            return;
        }

        // 只统计真正需要编译/测试验证的源码文件，且统一用正斜杠去重
        boolean added = false;
        for (String path : changedPaths) {
            if (path != null && !path.isBlank() && VerificationCheck.touchesVerifiableCode(List.of(path))) {
                added |= editedFilesSinceCheckpoint.add(path.strip().replace('\\', '/'));
            }
        }

        // 攒够阈值个不同源码文件就立起检查点旗标，提醒中途跑一次构建
        if (added && editedFilesSinceCheckpoint.size() >= WorkflowGuard.MID_CODING_CHECKPOINT_FILES) {
            checkpointDue = true;
        }
    }

    /**
     * 记录模型主动执行的构建/测试/诊断活动，抑制短期内重复拉起自动中途检查点
     */
    void recordVerificationActivity(boolean enabled) {
        if (!enabled) {
            return;
        }
        lastVerificationMillis = clockMillis.getAsLong();
        checkpointDue = false;
        editedFilesSinceCheckpoint.clear();
    }

    /**
     * 计划步骤完成且期间修改过源码时标记阶段检查点到期
     */
    void onPlanStepCompleted(boolean activeImplementing) {
        if (activeImplementing && !editedFilesSinceCheckpoint.isEmpty()) {
            checkpointDue = true;
        }
    }

    boolean isCheckpointDue() {
        return checkpointDue;
    }

    /**
     * 消费中途检查点触发标记；处于冷却期或模型近期已主动构建/测试时自动避让
     */
    boolean consumeCheckpointDue(long cooldownMillis, long verificationAvoidanceMillis) {
        if (!checkpointDue) {
            return false;
        }

        // 不管最终放不放行，先消费掉本次到期标记并清空累计文件，免得每步都被同一个标记重复触发
        long now = clockMillis.getAsLong();
        checkpointDue = false;
        editedFilesSinceCheckpoint.clear();

        // 模型刚主动跑过构建或测试就别插队重跑了，省时间也少打扰
        if (verificationAvoidanceMillis > 0L && lastVerificationMillis != Long.MIN_VALUE
                && now - lastVerificationMillis < verificationAvoidanceMillis) {
            return false;
        }

        // 距上次自动检查点还没过冷却期同样避让
        if (cooldownMillis > 0L && lastCheckpointMillis != Long.MIN_VALUE
                && now - lastCheckpointMillis < cooldownMillis) {
            return false;
        }

        lastCheckpointMillis = now;
        return true;
    }

    /**
     * 独立验证门禁之前的轮次收尾闸门：零写尝试纯文本知识问答按 PURE_QA 平滑放行，其余未过卡点按预算催促或阻断
     */
    GateAction checkCompletionBeforeVerify(WorkflowPhaseController state, Set<String> changedFiles, String finalText) {
        if (!state.isEnabled()) {
            return GateAction.allow();
        }

        // 按当前所处阶段决定直接放行、继续催促还是硬停
        return switch (state.getPhase()) {
            case CLASSIFYING -> handleClassifyingCompletion(state, changedFiles, finalText);
            case PLAN_DECLINED -> new GateAction(GateActionType.HALT_BLOCKED, "计划未获批准，已停止实施", "");
            case PLANNING, AWAITING_PLAN_APPROVAL -> {
                // 计划卡点最多催 MAX_STAGE_NUDGES 次，再不提交审批就直接硬停，防死循环
                if (planNudges < MAX_STAGE_NUDGES) {
                    planNudges++;
                    yield WorkflowToolRules.planPendingNudge(state.getCategory());
                }
                yield new GateAction(GateActionType.HALT_BLOCKED, "编码计划未获用户确认，已停止推进", "");
            }
            case CLARIFYING -> new GateAction(GateActionType.HALT_CLARIFYING, "任务边界模糊，已向用户提出澄清问题并等待回复", "");
            default -> GateAction.allow();
        };
    }

    Optional<CompletionVerificationChecklist.Result> lastCompletionChecklist() {
        return Optional.ofNullable(lastCompletionChecklist);
    }

    /**
     * 评估交付前确定性验证清单（构建/语法清洁、测试零未决失败、UI 零报错与截图留证），未通过时返回 NUDGE
     */
    GateAction evaluateCompletionChecklist(WorkflowPhaseController state, CompletionVerificationChecklist.Input input) {
        CompletionVerificationChecklist.Result checklist = CompletionVerificationChecklist.evaluate(input);
        this.lastCompletionChecklist = checklist;
        if (!state.isEnabled() || WorkflowPhaseController.isReadOnlyPhase(state.getPhase()) || checklist.passed()) {
            return GateAction.allow();
        }
        String reason = "交付前验证清单未全部通过：" + String.join("；", checklist.blockers());
        return new GateAction(GateActionType.NUDGE, reason, checklist.formatMarkdown());
    }

    /**
     * 处理停在 CLASSIFYING 阶段就想结束的情况：纯问答顺滑放行，否则按预算催模型先做分类
     */
    private GateAction handleClassifyingCompletion(WorkflowPhaseController state, Set<String> changedFiles,
                                                   String finalText) {
        // 整轮既没尝试写也没改文件、又给出了文本答复且不像明确点名改单文件，就自动归为纯问答放行
        boolean noWrites = !writeAttemptedInTurn && (changedFiles == null || changedFiles.isEmpty());
        if (noWrites && finalText != null && !finalText.isBlank() && !state.hasEligibleSingleEditTarget()) {
            state.markAutoReadOnlyQa();
            return GateAction.allow();
        }

        // 否则按预算催促先调 classify_request，超过上限直接硬停防止空转
        if (classifyNudges < MAX_STAGE_NUDGES) {
            classifyNudges++;
            return WorkflowToolRules.classifyPendingNudge();
        }
        return new GateAction(GateActionType.HALT_BLOCKED, "连续未完成入口请求分类，已阻止未经分流直接结束", "");
    }
}
