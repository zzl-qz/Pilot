package com.pilot.core.loop;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.ToolOutcome;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;

import lombok.Getter;

/**
 * 独立验证门禁协作者：在交付前按项目探测或配置真实执行测试命令、处理后台轮询与取消/插话、
 * 记录账本验证事实并在失败时驱动有界修复循环
 */
class AgentLoopVerificationGate {

    /**
     * 独立验证门禁执行裁决
     */
    @Getter
    static class VerifyGateOutcome {

        private final boolean handled; // 是否已接管本次交卷（继续循环或直接终结）
        private final AgentLoop.Result result; // 终结时的运行结果；继续循环或放行时为 null
        private final String reportSummary; // 独立验证通过后待附加的摘要文本
        private final String verificationPath; // 独立验证报告路径，用于防重复追加

        private VerifyGateOutcome(boolean handled, AgentLoop.Result result, String reportSummary,
            String verificationPath) {
            this.handled = handled;
            this.result = result;
            this.reportSummary = reportSummary == null ? "" : reportSummary;
            this.verificationPath = verificationPath == null ? "" : verificationPath;
        }

        static VerifyGateOutcome pass(String reportSummary, String verificationPath) {
            return new VerifyGateOutcome(false, null, reportSummary, verificationPath);
        }

        static VerifyGateOutcome continueLoop() {
            return new VerifyGateOutcome(true, null, "", "");
        }

        static VerifyGateOutcome stop(AgentLoop.Result result) {
            return new VerifyGateOutcome(true, result, "", "");
        }
    }

    private final AgentLoopState state; // 共享循环状态容器
    private final AgentLoopContextSupport contextSupport; // 上下文与事件支撑
    private final AgentLoopOutcomeRecorder outcomeRecorder; // 验证命令结果记账器

    AgentLoopVerificationGate(AgentLoopState state, AgentLoopContextSupport contextSupport,
        AgentLoopOutcomeRecorder outcomeRecorder) {
        this.state = state;
        this.contextSupport = contextSupport;
        this.outcomeRecorder = outcomeRecorder;
    }

    /**
     * 执行独立验证门禁并在失败超限时停机或回退修复
     */
    VerifyGateOutcome handleIndependentVerification(String reasoning, PlanSummary planSummary, LoopContext context,
        Message draft) {
        IndependentVerificationGate gate = state.getIndependentVerificationGate();
        if (!gate.enabled() || context.changedFiles().isEmpty()) {
            return VerifyGateOutcome.pass("", "");
        }
        WorkflowGuard workflowGuard = state.getWorkflowGuard();
        CompletionGate completionGate = state.getCompletionGate();
        workflowGuard.enterVerifying();
        List<String> currentTests = completionGate.currentPassingTests();
        ToolStartGuard startGuard = new ToolStartGuard(state.getCancellation(), state.getPendingInput());
        // 纯 Git 操作不自动触发源码测试，但仍按项目路径策略核对
        IndependentVerificationGate.Outcome outcome =
            !state.isEditedCodeDirectly() && VerificationCheck.isRoutineVcsTask(state.getActiveGoal())
                ? IndependentVerificationGate.Outcome.pass("", "", "")
                : gate.evaluate(context.changedFiles(), currentTests, !currentTests.isEmpty(),
                    workflowGuard.phase() == WorkflowGuard.Phase.SCOPED_EDIT && !state.isGoalActive(),
                    (dir, command) -> runVerificationCommand(dir, command, context, startGuard));
        if (state.getCancellation().cancelled()) {
            state.getRejectedDrafts().add(draft);
            return VerifyGateOutcome.stop(contextSupport.stopForCancellation(context.messages(), context.events()));
        }
        if (startGuard.correction() != null && startGuard.correction().hasInput()) {
            contextSupport.rejectDraftForContinuation(context, draft, false);
            workflowGuard.returnToImplementingForFix();
            contextSupport.applySteering(context.messages(), context.events(), startGuard.correction());
            return VerifyGateOutcome.continueLoop();
        }
        // 自定义 runner 不经过 runVerificationCommand，需要手动补记 checks 与完成门状态
        recordCustomRunnerCheck(gate, outcome, context, completionGate);
        outcome = gate.checkProjectPolicy(outcome, context.changedFiles(), completionGate.currentChecks(),
            workflowGuard.phase() != WorkflowGuard.Phase.SCOPED_EDIT);
        boolean verifyFailed = outcome.status() != IndependentVerificationGate.Status.PASS;
        List<String> verifyFailureSummaries =
            verifyFailed && !outcome.reason().isBlank() ? List.of(outcome.reason()) : List.of();
        state.getRunLedger()
            .appendEntry(new LedgerEntry.VerificationEntry(new ToolOutcome.VerifyOutcome("independent-verification",
                !verifyFailed, verifyFailed ? 0 : 1, verifyFailed ? 1 : 0, verifyFailureSummaries), "", Instant.now()));
        // 确认探测过且项目没有测试套件时通知完成门，避免后续继续索要不存在的测试
        if (!verifyFailed && gate.lastPassNoSuite()) completionGate.markAssessedWithoutTestSuite();
        if (outcome.status() == IndependentVerificationGate.Status.RETRY_FIX) {
            state.reopenForFix("独立验证门禁失败，交回规划模型定位根因：" + outcome.reason());
            contextSupport.rejectDraftForContinuation(context, draft, true);
            context.runtimeGuidance().add(outcome.guidance());
            int attempt = Math.max(1, outcome.attempt());
            int maxAttempts = Math.max(attempt, outcome.maxAttempts());
            context.events().accept(new RunContinued(attempt, maxAttempts, outcome.reason()));
            state.safeCheckpoint(context.checkpoint(), context.messages());
            return VerifyGateOutcome.continueLoop();
        }
        if (outcome.status() != IndependentVerificationGate.Status.HALT_FAILED) {
            return VerifyGateOutcome.pass(outcome.reportSummary(), outcome.verificationPath());
        }
        workflowGuard.markVerificationFailed();
        List<String> changed = List.copyOf(context.changedFiles());
        List<String> checksOut = List.copyOf(context.checks());
        String failedText = outcome.reportSummary().isBlank() ? outcome.reason() : outcome.reportSummary();
        context.messages().set(context.messages().size() - 1, Message.assistant(failedText, List.of(), reasoning));
        contextSupport.emitFinalTextBlock(failedText, reasoning, context.events());
        context.events()
            .accept(RunEnded.of(RunOutcome.VERIFICATION_FAILED, RunFailureCode.VERIFICATION_FAILED.name(),
                failedText, changed, checksOut, planSummary.plan(), List.of("查看验证记录并排查失败测试", "修复后重新验证")));
        return VerifyGateOutcome.stop(new AgentLoop.Result(failedText, RunFailureCode.VERIFICATION_FAILED.name(),
            state.conversation(context.messages()), changed, checksOut, planSummary.plan()));
    }

    /**
     * 补录自定义测试 runner 产出的检查行到上下文与完成门，保证跟走 run_command 的记账口径一致
     */
    private static void recordCustomRunnerCheck(IndependentVerificationGate gate,
        IndependentVerificationGate.Outcome outcome, LoopContext context, CompletionGate completionGate) {
        if (!gate.usesCustomRunner() || outcome.executedCheckLine().isBlank()) return;
        if (!context.checks().contains(outcome.executedCheckLine())) context.checks().add(outcome.executedCheckLine());
        completionGate.recordOutcome(List.of(), List.of(outcome.executedCheckLine()));
    }

    /**
     * 复用与手动命令一致的权限、沙箱、钩子和变更追踪运行验证命令；转后台后只轮询原任务
     */
    IndependentVerificationGate.CommandExecution runVerificationCommand(Path directory, String command,
        LoopContext context, ToolStartGuard guard) {
        String workdir = directory.toString();
        Path workspace = state.getQualityWorkspace();
        if (workspace != null && directory.startsWith(workspace.toAbsolutePath().normalize())) {
            workdir = workspace.toAbsolutePath().normalize().relativize(directory).toString().replace('\\', '/');
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("command", command);
        if (!workdir.isBlank()) {
            args.put("workdir", workdir);
        }
        int timeoutSeconds = verificationTimeoutSeconds(command);
        int maxWaits = verificationMaxWaits(timeoutSeconds);
        args.put("timeoutSeconds", timeoutSeconds);
        ToolCall call = new ToolCall("verify_" + UUID.randomUUID(), ToolNames.RUN_COMMAND, args);
        List<Message> messages = context.messages();
        // 临时移出末尾的纯文本 draft，避免自动验证插入 assistant(tool_calls) 时出现相邻两条 assistant 消息
        Message draft = messages.removeLast();
        try {
            return pollVerificationCommand(call, maxWaits, context, guard);
        } finally {
            messages.add(draft);
        }
    }

    /**
     * 执行单条验证命令；若转入后台运行，则改用 command_status 按 30 秒片轮询原 taskId 直到结束或超限
     */
    private IndependentVerificationGate.CommandExecution pollVerificationCommand(ToolCall initialCall, int maxWaits,
        LoopContext context, ToolStartGuard guard) {
        List<Message> messages = context.messages();
        ExecutionPolicy executionPolicy = state.getExecutionPolicy();
        ToolCall call = initialCall;
        for (int waits = 0;; waits++) {
            // 先过执行策略检查，再伪装一条 assistant 工具调用写进历史并实际执行
            if (executionPolicy != null && !executionPolicy.permits(call)) {
                return new IndependentVerificationGate.CommandExecution(-1, executionPolicy.denialReason(call), "");
            }
            if (executionPolicy != null) executionPolicy.beforeTool(call);
            messages.add(Message.assistant("核对本次修改的测试结果。", List.of(call)));
            ToolExecutor.Outcome result = state.getToolExecutor().execute(call, context.events(), guard, true);
            outcomeRecorder.recordToolOutcome(call, result, context.changedFiles(), context.checks(), messages);

            // 命令已结束、用户取消/插话，或轮询次数触顶就收手交账
            if (result.status() != ToolExecutor.OutcomeStatus.RUNNING || state.getCancellation().cancelled()
                || guard.correction() != null || waits >= maxWaits) {
                return IndependentVerificationGate.CommandExecution.fromTool(result);
            }

            // 仍在跑：抽出 taskId 切到 command_status 接着等，避免重复把测试命令再启动一遍
            String id = ToolResults.commandTaskId(result.result());
            if (id.isEmpty()) return IndependentVerificationGate.CommandExecution.fromTool(result);
            call = new ToolCall("verify_" + UUID.randomUUID(), ToolNames.COMMAND_STATUS,
                Map.of("taskId", id, "waitSeconds", 30));
        }
    }

    /**
     * 把独立验证报告摘要贴到最终正文末尾；如果正文已经带过这份报告路径就不重复贴
     */
    static String appendVerifyReport(String content, VerifyGateOutcome verifyOutcome) {
        if (verifyOutcome == null || verifyOutcome.getReportSummary().isBlank()) {
            return content;
        }
        if (!verifyOutcome.getVerificationPath().isBlank() && content.contains(verifyOutcome.getVerificationPath())) {
            return content;
        }
        return (content.isBlank() ? "" : content + "\n\n") + verifyOutcome.getReportSummary();
    }

    /**
     * 按构建工具类型选验证命令超时：Maven/Gradle/Cargo 给 600 秒，其余默认 300 秒
     */
    static int verificationTimeoutSeconds(String command) {
        if (command == null || command.isBlank()) {
            return 300;
        }
        String lower = command.toLowerCase(Locale.ROOT);
        // 多模块 JVM/Rust 全量测试耗时较长，给予 600 秒避免误判超时
        if (lower.contains("mvnw") || lower.contains("mvn ") || lower.contains("gradle")
            || lower.contains("cargo test")) {
            return 600;
        }
        return 300;
    }

    /**
     * 按总超时换算 30 秒轮询的最大等待次数（至少给 7 次，再加 2 次余量）
     */
    static int verificationMaxWaits(int timeoutSeconds) {
        return Math.max(7, (Math.max(0, timeoutSeconds) / 30) + 2);
    }
}
