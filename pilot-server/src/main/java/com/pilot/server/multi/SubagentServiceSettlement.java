package com.pilot.server.multi;

import static com.pilot.server.multi.SubagentLiveState.emit;
import static com.pilot.server.multi.SubagentPolicySupport.agentLine;
import static com.pilot.server.multi.SubagentPolicySupport.buildBackgroundCompletionNotice;
import static com.pilot.server.multi.SubagentPolicySupport.resultManifest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.JdbcSubagentStore.SubagentRecord;
import com.pilot.server.multi.SubagentLiveState.ExecutionPlan;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.multi.SubagentLiveState.RunSession;
import com.pilot.server.multi.SubagentLiveState.SubagentOutcome;
import com.pilot.server.multi.SubagentService.RecoveryInfo;
import com.pilot.server.multi.SubagentService.RunContext;
import com.pilot.server.multi.SubagentServiceHooks.StopHookSummary;
import com.pilot.server.multi.SubagentServiceWorktrees.WorktreeFinalization;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 子代理结果结算、资源清理与恢复指引协作者：统一处理正常完成、阶段交付、中止与运行异常的结算，
 * 并在退出时零泄漏回收受管服务、后代子树、并发槽位、共享写锁、蜂群任务与持久化记录。
 */
@Slf4j
class SubagentServiceSettlement {

    private static final int MAX_RECENT_PROGRESS_STEPS = 5; // 断点续跑恢复块中保留的最近工具步骤数

    private final JdbcSubagentStore store; // 子代理元数据持久化存储
    private final SubagentServiceRegistry registry; // 在途子代理、槽位与共享写锁注册表
    private final SubagentServiceWorktrees worktrees; // Worktree 后置收口协作者
    private final SubagentServiceHooks hooks; // SubagentStop 生命周期钩子协作者
    private final Supplier<SwarmBoardService> swarmBoardProvider; // 动态读取可选蜂群消息板服务

    SubagentServiceSettlement(JdbcSubagentStore store, SubagentServiceRegistry registry,
        SubagentServiceWorktrees worktrees, SubagentServiceHooks hooks,
        Supplier<SwarmBoardService> swarmBoardProvider) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.registry = Checks.isNotNull(registry, "registry 不能为空");
        this.worktrees = Checks.isNotNull(worktrees, "worktrees 不能为空");
        this.hooks = Checks.isNotNull(hooks, "hooks 不能为空");
        this.swarmBoardProvider = Checks.isNotNull(swarmBoardProvider, "swarmBoardProvider 不能为空");
    }

    void settleLoopResult(RunContext ctx, RunSession runSession, ExecutionPlan plan, ExecutionState state,
        BooleanSupplier childCancelled, AgentLoop.Result result) {
        // 先回收后代与受管本地服务，再收口 Worktree，防止仍在运行的子进程阻塞目录清理
        registry.cancelDescendants(plan.childSessionId());
        stopManagedServices(state);
        WorktreeFinalization wtFinal = worktrees.finalizeAfterRun(ctx, runSession, plan, state.getArtifacts().changedPaths());
        state.applyWorktree(ctx, wtFinal);
        state.setFinalChecks(state.getArtifacts().checks());

        // 独立 Worktree 中的改动尚未合入主工作区，不能上报为父工作区已改文件，避免误触发父循环校验门禁
        boolean isolatedWorktree = plan.worktreePath() != null;
        List<String> parentChanged = isolatedWorktree ? List.of() : state.getFinalChanged();
        String manifest = resultManifest(plan, ctx.nesting().depth() + 1, state.getFinalChanged(),
            state.getFinalChecks(), state.getCompletion().get());
        String closing = SubagentSupport.truncateSummary(result == null ? "" : result.finalText());
        boolean cancelled = childCancelled.getAsBoolean() || Thread.currentThread().isInterrupted();
        if (cancelled || (result != null && result.failed())) {
            String code = cancelled ? RunFailureCode.CANCELLED.name()
                : (result.failureCode() == null ? "UNKNOWN" : result.failureCode().toString());
            settleFailedOrCancelled(ctx, runSession, plan, state,
                new SettlementContext(code, closing, manifest, wtFinal.getNote(), parentChanged, cancelled));
            return;
        }
        settleCompleted(ctx, runSession, plan, state,
            new SettlementContext("COMPLETED", closing, manifest, wtFinal.getNote(), parentChanged, isolatedWorktree));
    }

    void handleCancelledExecution(RunContext ctx, RunSession runSession, ExecutionPlan plan, ExecutionState state,
        String stopReason, String summary) {
        state.setFinalStatus("stopped");
        state.setFinalStopReason(stopReason);
        state.setFinalSummary(summary);
        String report = "ERROR: " + summary;
        emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(report, false, stopReason, false));
        state.setToolResult(ToolResult.text(report));
    }

    void handleRuntimeFailure(RunContext ctx, RunSession runSession, ExecutionPlan plan, ExecutionState state,
        RuntimeException e) {
        log.warn("子代理 {} 执行异常", plan.agentId(), e);
        state.setFinalStatus("failed");
        state.setFinalStopReason("RUNTIME_ERROR");
        String reason = "子代理异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        state.setFinalSummary(reason);
        state.setFinalChanged(state.getArtifacts().changedPaths());
        state.setFinalChecks(state.getArtifacts().checks());
        String worktreeNote = finalizeWorktreeOnFailure(ctx, runSession, plan, state);
        boolean isolatedWorktree = plan.worktreePath() != null;
        List<String> parentChanged = isolatedWorktree ? List.of() : state.getFinalChanged();
        String report = "ERROR: " + reason
            + resultManifest(plan, ctx.nesting().depth() + 1, state.getFinalChanged(), state.getFinalChecks(),
                state.getCompletion().get())
            + buildRecovery(plan, state, "RUNTIME_ERROR") + worktreeNote + agentLine(plan);
        emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(report, false, "RUNTIME_ERROR", false));
        state.setToolResult(new ToolResult(report, parentChanged, List.of()));
    }

    void cleanupExecution(RunContext ctx, RunSession runSession, ExecutionPlan plan, LiveAgent live,
        ExecutionState state, Semaphore depthSlots) {
        // 首位强制回收该子代理拉起的全部受管本地服务，避免泄漏端口与子进程
        stopManagedServices(state);
        // 退出前先收掉整棵后代树，防止嵌套后台子代理在父锁释放后继续写工作区
        registry.cancelDescendants(plan.childSessionId());
        if (state.getChildTools() != null) {
            state.getChildTools().close();
        }
        if (state.isSlotHeld()) {
            depthSlots.release();
        }
        String rootSessionId = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
        if (plan.sharedWriterAcquired()) {
            registry.releaseSharedWriter(rootSessionId, plan.agentId());
        }
        SwarmBoardService swarmBoard = swarmBoardProvider.get();
        if (swarmBoard != null && ("failed".equals(state.getFinalStatus()) || "stopped".equals(state.getFinalStatus())
            || "partial".equals(state.getFinalStatus()))) {
            swarmBoard.releaseOwnedTasks(rootSessionId, plan.agentId(), "子代理 " + plan.agentId() + " 已以 "
                + state.getFinalStatus() + " 退出（" + state.getFinalStopReason() + "），任务已自动释放回 open");
        }
        live.clearPendingApprovals("子代理已结束");
        live.currentStep = "";
        SubagentRecord current = store.find(plan.agentId()).orElse(plan.initialRecord());
        store.save(current.withFinished(state.getFinalStatus(), state.getFinalStopReason(), state.getFinalSummary(),
            state.getFinalChanged(), state.getFinalChecks(), state.getFinalWorkspace(), state.getFinalWorktreePath(),
            state.getFinalWorktreeBranch()));
        hooks.fireStopHook(ctx, runSession, plan, live, state.toStopHookSummary());
        live.completion.complete(state.toOutcome());
        registry.removeLive(plan.agentId(), live);
        if (!plan.background() || ctx.nesting().parentNotifier() == null) return;
        try {
            ctx.nesting().parentNotifier()
                .accept(buildBackgroundCompletionNotice(plan, ctx.nesting().depth() + 1, state.getFinalStatus(),
                    state.getFinalSummary(), state.getFinalChanged(), state.getFinalChecks(),
                    state.getFinalWorktreeBranch()));
        } catch (RuntimeException notifyError) {
            log.debug("后台子代理 {} 完成通知父代理跳过: {}", plan.agentId(), notifyError.getMessage());
        }
    }

    private String finalizeWorktreeOnFailure(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        ExecutionState state) {
        if (plan.worktreePath() == null) return "";
        registry.cancelDescendants(plan.childSessionId());
        stopManagedServices(state);
        try {
            WorktreeFinalization wtFinal = worktrees.finalizeAfterRun(ctx, runSession, plan, state.getFinalChanged());
            state.applyWorktree(ctx, wtFinal);
            return wtFinal.getNote();
        } catch (RuntimeException cleanupError) {
            log.debug("异常退出后收口 Worktree 失败 {}", plan.worktreePath(), cleanupError);
            return "";
        }
    }

    static void recordToolStep(List<String> recentSteps, AtomicInteger counter, SessionEvent event) {
        if (!(event instanceof ToolStarted started)) {
            return;
        }
        counter.incrementAndGet();
        String step = SubagentSupport.stepSummary(started);
        if (step.isBlank()) {
            return;
        }
        if (recentSteps.size() >= MAX_RECENT_PROGRESS_STEPS) {
            recentSteps.removeFirst();
        }
        recentSteps.add(step);
    }

    static String formatCompletedProgress(List<String> recentSteps, int totalSteps, List<String> changedFiles,
        List<String> checks) {
        int changedCount = changedFiles == null ? 0 : changedFiles.size();
        int checkCount = checks == null ? 0 : checks.size();
        if (totalSteps > 0) {
            StringBuilder out = new StringBuilder("已执行 ").append(totalSteps).append(" 步工具调用");
            if (changedCount > 0 || checkCount > 0) {
                out.append("（改动 ").append(changedCount).append(" 文件、完成 ").append(checkCount).append(" 项检查）");
            }
            if (recentSteps != null && !recentSteps.isEmpty()) {
                out.append("；最近步骤：").append(String.join("；", recentSteps));
            }
            return out.toString();
        }
        if (changedCount > 0 || checkCount > 0) {
            return "已产生 " + changedCount + " 个文件改动、" + checkCount + " 项检查";
        }
        return "尚无已完成工具步骤，可沿用上下文直接续跑";
    }

    static String recoveryBlock(RecoveryInfo info, String worktreeBranch, String nextAction) {
        StringBuilder out = new StringBuilder("\n\n<subagent_recovery>\n");
        out.append("resumeAgentId: ").append(info.agentId()).append('\n');
        out.append("status: ").append(info.status()).append('\n');
        out.append("stop_reason: ").append(info.stopReason()).append('\n');
        out.append("changed_files: ").append(info.changedFiles() == null ? List.of() : info.changedFiles())
            .append('\n');
        out.append("checks: ").append(info.checks() == null ? List.of() : info.checks()).append('\n');
        out.append("completed_progress: ").append(info.completedProgress()).append('\n');
        if (worktreeBranch != null && !worktreeBranch.isBlank()) {
            out.append("worktree_branch: ").append(worktreeBranch).append('\n');
        }
        out.append("next_action: ").append(nextAction).append('\n');
        return out.append("</subagent_recovery>").toString();
    }

    static String runtimeResumeHint(String agentId) {
        return "可调用 spawn_agent(resumeAgentId=\"" + agentId + "\", task=\"继续未完成部分\") 或 send_agent_message(agent_id=\""
            + agentId + "\", message=\"...\") 断点续跑，无需从头重来。";
    }

    private void settleFailedOrCancelled(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        ExecutionState state, SettlementContext settlement) {
        String code = settlement.getCode();
        state.setFinalStopReason(code);
        if (RunFailureCode.CANCELLED.is(code)) {
            state.setFinalStatus("stopped");
            state.setFinalSummary(settlement.isFlag() || settlement.getClosing().isBlank()
                ? "子代理已中止，遗留改动需重新核实。" : settlement.getClosing());
            String text = "[子代理已中止]\n" + state.getFinalSummary() + settlement.getManifest()
                + buildRecovery(plan, state, code) + settlement.getWorktreeNote() + agentLine(plan);
            emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(state.getFinalSummary(), false, code, false));
            state.setToolResult(new ToolResult(text, settlement.getParentChanged(), List.of()));
            return;
        }
        if (SubagentSupport.hasAuthoredConclusion(settlement.getClosing(), code)) {
            state.setFinalStatus("partial");
            String header = "[子代理阶段结算：" + SubagentSupport.settlementNote(code) + "]";
            state.setFinalSummary(header + "\n\n" + settlement.getClosing());
            String report = state.getFinalSummary() + settlement.getManifest() + buildRecovery(plan, state, code)
                + settlement.getWorktreeNote() + agentLine(plan);
            emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(report, false, code, true));
            state.setToolResult(new ToolResult(report, settlement.getParentChanged(), List.of()));
            return;
        }
        state.setFinalStatus("failed");
        state.setFinalSummary("子代理未完成：" + code);
        String report = "ERROR: " + state.getFinalSummary() + settlement.getManifest() + buildRecovery(plan, state, code)
            + settlement.getWorktreeNote() + agentLine(plan);
        emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(report, false, code, false));
        state.setToolResult(new ToolResult(report, settlement.getParentChanged(), List.of()));
    }

    private void settleCompleted(RunContext ctx, RunSession runSession, ExecutionPlan plan, ExecutionState state,
        SettlementContext settlement) {
        state.setFinalStatus("done");
        state.setFinalStopReason("COMPLETED");
        state.setFinalSummary(settlement.getClosing().isBlank() ? "子代理完成，但没有返回文本结论。" : settlement.getClosing());
        if (settlement.isFlag() && state.getFinalChanged().isEmpty()) {
            state.setFinalSummary("[无可合入改动] 本轮仅有核查结论，若任务要求修改文件，仍需补做。\n" + state.getFinalSummary());
        }
        String report = state.getFinalSummary() + settlement.getManifest();
        emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(report, true, "COMPLETED", false));
        state.setToolResult(new ToolResult(report + settlement.getWorktreeNote() + agentLine(plan),
            settlement.getParentChanged(), settlement.isFlag() ? List.of() : state.getFinalChecks()));
    }

    private void emitFinishedOnce(RunContext ctx, RunSession runSession, ExecutionPlan plan, ExecutionState state,
        FinishedReport report) {
        if (state.isFinishedSent()) {
            return;
        }
        emit(runSession, ctx.events(),
            new SubagentFinished(plan.agentId(), report.getText(), report.isOk(), report.getStopReason(),
                report.isPartial(), plan.childSessionId(), state.getFinalWorktreePath(), state.getFinalWorktreeBranch(),
                state.getFinalChanged()));
        state.setFinishedSent(true);
    }

    private static void stopManagedServices(ExecutionState state) {
        if (state == null) {
            return;
        }
        SubagentE2eSupport.stopManagedServices(state.getActiveServiceHarness(), state.getServiceSessionId(),
            state.getSubagentRunId());
    }

    private static String buildRecovery(ExecutionPlan plan, ExecutionState state, String code) {
        return recoveryBlock(new RecoveryInfo(plan.agentId(), state.getFinalStatus(), code, state.getFinalChanged(),
            state.getFinalChecks(), state.progressSummary()), state.getFinalWorktreeBranch(),
            runtimeResumeHint(plan.agentId()));
    }

    @Getter
    @Setter
    static class ExecutionState {

        private final long startedAtNanos = System.nanoTime(); // 执行起始纳秒时间戳
        private final SubagentSupport.ArtifactCollector artifacts = new SubagentSupport.ArtifactCollector(); // 工件收集器
        private final AtomicReference<RunCompleted> completion = new AtomicReference<>(); // 子循环完成事件快照
        private final AtomicInteger completedToolSteps = new AtomicInteger(); // 已完成工具步骤计数
        private final List<String> recentSteps = new ArrayList<>(); // 最近若干条工具步骤摘要
        private boolean slotHeld; // 是否持有并发深度槽位
        private boolean finishedSent; // 是否已发送 SubagentFinished 事件
        private String finalStatus = "failed"; // 最终状态
        private String finalStopReason = "UNKNOWN"; // 最终停止原因码
        private String finalSummary = ""; // 最终结算摘要
        private List<String> finalChanged = List.of(); // 最终改动文件列表
        private List<String> finalChecks = List.of(); // 最终检查项列表
        private String finalWorktreePath; // 最终保留的 Worktree 路径
        private String finalWorktreeBranch; // 最终保留的 Worktree 分支
        private String finalWorkspace; // 最终工作区目录
        private ToolResult toolResult = ToolResult.text("ERROR: 子代理执行中断"); // 返回给父代理的工具结果
        private ToolRegistry childTools; // 子代理本地工具表（退出时关闭释放资源）
        private ServiceHarness activeServiceHarness; // 当前子代理使用的受管服务引擎
        private String serviceSessionId = ""; // 受管服务绑定的会话 ID
        private String subagentRunId = ""; // 受管服务绑定的子代理运行作用域

        ExecutionState(RunContext ctx, ExecutionPlan plan) {
            this.finalWorktreePath = plan.worktreePath() == null ? "" : plan.worktreePath().toString();
            this.finalWorktreeBranch = plan.worktreeBranch();
            this.finalWorkspace = plan.worktreePath() != null ? plan.worktreePath().toString() : ctx.workspace();
        }

        void applyWorktree(RunContext ctx, WorktreeFinalization wtFinal) {
            this.finalWorktreePath = wtFinal.getWorktreePath();
            this.finalWorktreeBranch = wtFinal.getWorktreeBranch();
            this.finalWorkspace = wtFinal.getWorktreePath().isEmpty() ? ctx.workspace() : wtFinal.getWorktreePath();
            this.finalChanged = wtFinal.getChangedFiles();
        }

        synchronized void recordToolStep(String step) {
            completedToolSteps.incrementAndGet();
            if (step == null || step.isBlank()) {
                return;
            }
            if (recentSteps.size() >= MAX_RECENT_PROGRESS_STEPS) {
                recentSteps.removeFirst();
            }
            recentSteps.add(step);
        }

        synchronized String progressSummary() {
            return formatCompletedProgress(List.copyOf(recentSteps), completedToolSteps.get(), finalChanged,
                finalChecks);
        }

        SubagentOutcome toOutcome() {
            return new SubagentOutcome(finalStatus, finalChanged, finalChecks, toolResult);
        }

        StopHookSummary toStopHookSummary() {
            long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos));
            return new StopHookSummary(finalStatus, finalStopReason, finalSummary, finalChanged, finalChecks,
                finalWorkspace, durationMs);
        }
    }

    @Getter
    private static class SettlementContext {

        private final String code; // 结算码
        private final String closing; // 截断后的模型结论文本
        private final String manifest; // 结构化结果清单块
        private final String worktreeNote; // Worktree 报告或降级说明
        private final List<String> parentChanged; // 上报给父循环的主工作区改动文件
        private final boolean flag; // 失败路径表示是否被取消；完成路径表示是否为独立 Worktree

        private SettlementContext(String code, String closing, String manifest, String worktreeNote,
            List<String> parentChanged, boolean flag) {
            this.code = code;
            this.closing = closing;
            this.manifest = manifest;
            this.worktreeNote = worktreeNote;
            this.parentChanged = parentChanged;
            this.flag = flag;
        }
    }

    @Getter
    private static class FinishedReport {

        private final String text; // 结算汇报正文
        private final boolean ok; // 是否正常完成
        private final String stopReason; // 停止原因码
        private final boolean partial; // 是否为阶段交付

        private FinishedReport(String text, boolean ok, String stopReason, boolean partial) {
            this.text = text;
            this.ok = ok;
            this.stopReason = stopReason;
            this.partial = partial;
        }
    }
}
