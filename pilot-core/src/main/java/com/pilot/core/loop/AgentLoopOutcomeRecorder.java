package com.pilot.core.loop;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.event.RunFailureCode;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.agent.RecordHypothesisTool;
import com.pilot.core.tool.code.CodeDiagnosticsTool;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/**
 * 工具结果记账与空转观测协作者：统一在主循环线程按原始调用顺序记录完成门证据、阶段路由、
 * 源码变更失效、触碰路径、运行账本、反例/假设、待刷出图片，并拦截空页浏览器与纯去重空转
 */
class AgentLoopOutcomeRecorder {

    private static final int MAX_EMPTY_BROWSER_SNAPSHOTS = 3; // 连续无交互元素浏览器快照熔断阈值

    private final AgentLoopState state; // 共享循环状态容器

    AgentLoopOutcomeRecorder(AgentLoopState state) {
        this.state = state;
    }

    /**
     * 记账单条工具结果：更新完成门、阶段路由、改动与检查记录、账本、反例与假设追踪并追加 tool 消息
     */
    void recordToolOutcome(ToolCall call, ToolExecutor.Outcome outcome, Set<String> changedFiles, List<String> checks,
        List<Message> messages) {
        CompletionGate completionGate = state.getCompletionGate();
        WorkflowGuard workflowGuard = state.getWorkflowGuard();

        // 1. 更新完成门、阶段路由与工作流状态（被跳过未执行的调用不计入次数与证据）
        outcome = completionGate.scopeCommandResult(call, outcome);
        if (!ToolResults.isSkipped(outcome.result())) {
            recordExecutedToolEvidence(call, outcome, changedFiles, completionGate, workflowGuard);
        }

        // 2. 更新改过与读过的路径集合，并及时清退阶段尾部提示保持前缀稳定
        changedFiles.addAll(outcome.changedPaths());
        if (!workflowGuard.enabled()) {
            state.getPlanGate().observeChangedFiles(changedFiles.size());
        }
        state.recordTouchedPaths(outcome.changedPaths(), call);
        if (!outcome.changedPaths().isEmpty()) {
            state.getPhaseHint().clear();
        } else if (!ToolResults.isError(outcome.result()) && !ToolResults.isSkipped(outcome.result())) {
            state.getPhaseHint().clearIfExplored(call);
        }

        // 3. 归集构建/测试检查记录并追加事实账本条目
        boolean ranBuildOrTest = CodeDiagnosticsTool.NAME.equals(call.name());
        for (String check : outcome.checks()) {
            if (!checks.contains(check)) {
                checks.add(check);
            }
            VerificationCheck.Kind kind = VerificationCheck.classifySummary(check);
            if (kind == VerificationCheck.Kind.BUILD || kind == VerificationCheck.Kind.TEST) {
                ranBuildOrTest = true;
            }
        }
        if (ranBuildOrTest) {
            workflowGuard.recordVerificationActivity();
        }
        LoopMessageSupport.recordLedgerToolFact(state.getRunLedger(), call, outcome);

        // 4. 写回 tool 消息，同步反例/假设、空页浏览器保护、工具图片与外部监听器
        messages.add(Message.tool(call.callId(), outcome.result()));
        if (state.getCounterexample() != null) {
            state.getCounterexample().observe(call, outcome);
        }
        observeHypotheses(call, outcome);
        stopIfBrowserHasNothingToClick(outcome.result());
        if (!outcome.images().isEmpty()) {
            state.getPendingToolImages().add(new LoopMessageSupport.PendingToolImages(call, outcome.images()));
        }
        if (state.getExecutionPolicy() != null) {
            state.getExecutionPolicy().observed(call, outcome);
        }
        if (state.getOutcomeListener() != null) {
            state.getOutcomeListener().accept(call, outcome);
        }
    }

    void flushToolImages(List<Message> messages) {
        LoopMessageSupport.flushToolImages(state.getPendingToolImages(), messages);
    }

    /**
     * 连续多轮全量命中「未变化/已去重」缓存时先温和提醒，触及高安全阈值后熔断
     */
    void stopIfObservationWentIdle(List<ToolExecutor.Outcome> outcomes, LoopContext context) {
        if (outcomes.isEmpty()) {
            return;
        }
        boolean idle = outcomes.stream().allMatch(outcome -> {
            String result = outcome.result();
            return result != null && (result.startsWith("文件未变化") || result.startsWith("与上次相同，未再执行"));
        });
        if (!idle) {
            state.setIdleDedupRounds(0);
            return;
        }
        int idleRounds = state.incrementIdleDedupRounds();
        Checks.isTrue(idleRounds < AgentLoop.IDLE_OBSERVATION_ABORT_AT,
            () -> new ExecutionPolicy.Stop(RunFailureCode.NO_PROGRESS,
                "连续 " + idleRounds + " 轮没有新观察，验收停在这里。请直接根据已有信息收尾，或改一个还没试过的做法。"));
        if (state.getExecutionPolicy() == null && idleRounds == AgentLoop.IDLE_OBSERVATION_REMIND_AT) {
            context.runtimeGuidance()
                .add("最近连续 " + idleRounds + " 轮只读查询均命中未变化缓存，没有获取新信息。请改查新的文件/行区间，或基于已有上下文直接推进修改、运行验证或给出明确答复。");
        }
    }

    private void recordExecutedToolEvidence(ToolCall call, ToolExecutor.Outcome outcome, Set<String> changedFiles,
        CompletionGate completionGate, WorkflowGuard workflowGuard) {
        completionGate.recordTarget(call);
        completionGate.countToolCall();
        if (RuntimeGuidance.isExternalBlocker(outcome)) {
            completionGate.recordExternalBlocker();
        }
        String rawResult = outcome.result();
        // 嵌套沙箱拒绝或纯运行环境缺失导致整套测试失败时归为环境问题，不计入代码验证连败
        boolean envBlockedFailure = ToolResults.isNestedSandboxFailure(rawResult) || (!outcome.checks().isEmpty()
            && outcome.checks().stream().allMatch(VerificationCheck::isFailing)
            && outcome.checks().stream().allMatch(c -> VerificationCheck.isBroadEnvOnlySuiteFailure(c, rawResult)));
        completionGate.recordOutcome(outcome.changedPaths(), outcome.checks(), envBlockedFailure);
        if (AgentLoopDiffDetector.isSuccessfulDiffInspection(call, outcome)) {
            completionGate.markDiffInspected(AgentLoopDiffDetector.isWideOrFullDiffInspection(call, changedFiles));
        }
        if (!envBlockedFailure && !outcome.failureDigest().isBlank()) {
            completionGate.recordVerificationFailure(outcome.failureDigest(), outcome.failureSignature());
        }
        if (ToolNames.RUN_E2E_SPEC.equals(call.name())) {
            recordE2eSpecGateOutcome(outcome, completionGate);
        }
        notifyPhaseRouter(call, outcome, workflowGuard);
        if (!outcome.changedPaths().isEmpty() && !ToolResults.isError(outcome.result())
            && ToolNames.FILE_EDITS.contains(call.name())) {
            completionGate.recordFileEditDiagnostics(outcome.changedPaths(), outcome.result(),
                state.getQualityWorkspace());
        }
        // 只要改动可验证源码，立刻让工作流与独立验证门禁中的旧测试结果失效
        invalidateVerificationOnCodeEdit(call, outcome, completionGate, workflowGuard);
        syncPlanProgress(call, outcome, workflowGuard);
    }

    private void notifyPhaseRouter(ToolCall call, ToolExecutor.Outcome outcome, WorkflowGuard workflowGuard) {
        if (state.getPhaseRouter() == null) return;
        state.getPhaseRouter().onToolOutcome(call.name(), ToolResults.isError(outcome.result()),
            !outcome.changedPaths().isEmpty(), !outcome.failureDigest().isBlank());
        if (ToolNames.REQUEST_PLAN_APPROVAL.equals(call.name())
            && workflowGuard.phase() == WorkflowGuard.Phase.IMPLEMENTING) {
            state.getPhaseRouter().switchToExecution("编码计划已获用户批准，切换至执行模型");
        }
    }

    private void invalidateVerificationOnCodeEdit(ToolCall call, ToolExecutor.Outcome outcome,
        CompletionGate completionGate, WorkflowGuard workflowGuard) {
        if (outcome.changedPaths().isEmpty() || !VerificationCheck.touchesVerifiableCode(outcome.changedPaths())) {
            return;
        }
        if (ToolNames.FILE_EDITS.contains(call.name())) {
            state.setEditedCodeDirectly(true);
            completionGate.markDirectCodeEdit();
        }
        workflowGuard.recordCodeEdit(outcome.changedPaths());
        state.getIndependentVerificationGate().onCodeChanged();
    }

    private void syncPlanProgress(ToolCall call, ToolExecutor.Outcome outcome, WorkflowGuard workflowGuard) {
        if (!ToolNames.UPDATE_PLAN.equals(call.name()) || ToolResults.isError(outcome.result())) return;
        List<PlanItem> latestPlan = state.planSnapshot();
        int completedNow = (int)latestPlan.stream().filter(PlanItem::done).count();
        if (completedNow > state.getLastCompletedPlanSteps()) workflowGuard.onPlanStepCompleted();
        state.setLastCompletedPlanSteps(completedNow);
        workflowGuard.syncPlanProgress(latestPlan);
    }

    private void observeHypotheses(ToolCall call, ToolExecutor.Outcome outcome) {
        RecordHypothesisTool hypotheses = state.getHypotheses();
        if (hypotheses == null) {
            return;
        }
        if (!outcome.changedPaths().isEmpty() || ToolResults.isChangeTrackingIncomplete(outcome.result())) {
            hypotheses.invalidateObservations(null);
            return;
        }
        // 真实退出输出可作为证伪证据，拒绝、取消、超时与启动错误不构成执行证据
        boolean running = outcome.status() == ToolExecutor.OutcomeStatus.RUNNING;
        boolean exited = (ToolNames.RUN_COMMAND.equals(call.name()) || ToolNames.COMMAND_STATUS.equals(call.name()))
            && outcome.status() == ToolExecutor.OutcomeStatus.PERMANENT_FAILURE && outcome.check() != null
            && (outcome.check().contains(" → exit ") || VerificationCheck.isFailing(outcome.check()));
        if (outcome.usableEvidence() || running || exited) {
            hypotheses.observe(call, outcome.result(), running);
        }
    }

    private void recordE2eSpecGateOutcome(ToolExecutor.Outcome outcome, CompletionGate completionGate) {
        boolean passed = outcome.checks().stream()
            .anyMatch(check -> VerificationCheck.passingKind(check) == VerificationCheck.Kind.TEST);
        boolean failed =
            outcome.checks().stream().anyMatch(VerificationCheck::isFailing) || ToolResults.isError(outcome.result());
        if (passed && !failed) {
            completionGate.recordE2eOutcome(true, "", "");
            return;
        }
        if (!failed) return;
        String raw = outcome.result() == null ? "" : outcome.result().strip();
        String digest = !outcome.failureDigest().isBlank() ? outcome.failureDigest() : Texts.oneLine(raw, 400);
        String sig =
            !outcome.failureSignature().isBlank() ? outcome.failureSignature() : deriveE2eFailureSignature(raw);
        completionGate.recordE2eOutcome(false, digest, sig);
    }

    private static String deriveE2eFailureSignature(String raw) {
        if (raw == null || raw.isBlank()) {
            return "e2e:failed";
        }
        String failedLines = raw.lines().map(String::strip)
            .filter(line -> line.startsWith("- [FAIL]") || line.startsWith("E2E 验收结果 [") || line.startsWith("ERROR:"))
            .map(line -> line.replaceAll(",\\s*\\d+ms\\)", ")").replaceAll("耗时\\s*\\d+ms", "耗时"))
            .collect(Collectors.joining("\n"));
        String basis = failedLines.isBlank() ? Texts.oneLine(raw, 240) : failedLines;
        return "e2e:" + Sha256.hex(basis).substring(0, 12);
    }

    private void stopIfBrowserHasNothingToClick(String result) {
        if (result == null || !result.contains("可交互元素:")) {
            return;
        }
        if (result.contains("可交互元素: 0")) {
            int emptyCount = state.incrementEmptyBrowserSnapshots();
            Checks.isTrue(emptyCount < MAX_EMPTY_BROWSER_SNAPSHOTS,
                () -> new ExecutionPolicy.Stop(RunFailureCode.NO_PROGRESS,
                    "浏览器连续 " + emptyCount + " 次打开的页面都没有可点击元素，验收停在这里。不要重复打开同一地址。"));
            return;
        }
        state.resetEmptyBrowserSnapshots();
    }
}
