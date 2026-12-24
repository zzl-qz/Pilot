package com.pilot.core.loop;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.hook.Hooks;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.quality.TextChange;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.Texts;

import lombok.Getter;

/**
 * 交卷与完成门禁评估协作者：按成本由低到高依次执行自动复验、已还原文件剔除、工作流前置门禁、
 * 独立测试验证、通用完成门与收尾后置门（对抗复核、策略终审、收尾占位、Stop 钩子），
 * 全部通过后委托 {@link RunFinisher} 正式交付
 */
class AgentLoopCompletionEvaluator {

    /**
     * 后置完成门裁决（对抗复核 / 策略终审 / 抢占校验 / Stop 钩子共用）
     */
    @Getter
    static class PostGateDecision {

        static final PostGateDecision PASS = new PostGateDecision(false, null);
        static final PostGateDecision CONTINUE = new PostGateDecision(true, null);

        private final boolean handled; // 是否已拦截本次交卷
        private final AgentLoop.Result result; // 终止时的最终结果；继续循环或放行时为 null

        private PostGateDecision(boolean handled, AgentLoop.Result result) {
            this.handled = handled;
            this.result = result;
        }

        static PostGateDecision stop(AgentLoop.Result result) {
            return new PostGateDecision(true, result);
        }
    }

    /**
     * 工作流前置门禁裁决
     */
    @Getter
    private static class WorkflowGateOutcome {

        private static final WorkflowGateOutcome PASS = new WorkflowGateOutcome(false, null);
        private static final WorkflowGateOutcome CONTINUE = new WorkflowGateOutcome(true, null);

        private final boolean handled; // 是否已接管本次交卷
        private final AgentLoop.Result result; // 终止结果

        private WorkflowGateOutcome(boolean handled, AgentLoop.Result result) {
            this.handled = handled;
            this.result = result;
        }

        private static WorkflowGateOutcome stop(AgentLoop.Result result) {
            return new WorkflowGateOutcome(true, result);
        }
    }

    private final AgentLoopState state; // 共享循环状态容器
    private final LoopContextFitter contextFitter; // 上下文裁剪与消息切片器
    private final AgentLoopContextSupport contextSupport; // 上下文、草稿撤回与事件支撑
    private final AgentLoopOutcomeRecorder outcomeRecorder; // 复验工具结果记账器
    private final AgentLoopVerificationGate verificationGate; // 独立测试验证门禁
    private final AgentLoopAdversarialGate adversarialGate; // 异步对抗性审查门禁

    AgentLoopCompletionEvaluator(AgentLoopState state, LoopContextFitter contextFitter,
        AgentLoopContextSupport contextSupport, AgentLoopOutcomeRecorder outcomeRecorder,
        AgentLoopVerificationGate verificationGate, AgentLoopAdversarialGate adversarialGate) {
        this.state = state;
        this.contextFitter = contextFitter;
        this.contextSupport = contextSupport;
        this.outcomeRecorder = outcomeRecorder;
        this.verificationGate = verificationGate;
        this.adversarialGate = adversarialGate;
    }

    /**
     * 评估无工具调用的候选回复：返回 null 表示未通过门禁并已撤回草稿继续下一轮，否则返回最终结果
     */
    AgentLoop.Result completeTurn(String content, String reasoning, int step, LoopContext context) {
        List<Message> messages = context.messages();
        // 先将候选答复追加到消息尾部，便于门禁改写文案；未通过时统一走 rejectDraftForContinuation 撤回
        Message draft = Message.assistant(content, List.of(), reasoning);
        messages.add(draft);
        String summary = content.isBlank() ? "任务完成（模型未返回文本）" : content;
        PlanSummary planSummary = state.currentPlanSummary();

        // 1. 源码变化导致旧验证失效时，优先补跑策略指定的受限复验命令
        ExecutionPolicy executionPolicy = state.getExecutionPolicy();
        ToolCall reverification = executionPolicy == null ? null : executionPolicy.reverificationCall();
        if (reverification != null) {
            contextSupport.rejectDraftForContinuation(context, draft, false);
            return reverifyCandidate(reverification, context);
        }

        // 2. 剔除本轮已还原回写前快照的文件，避免误要求测试
        pruneRestoredPaths(context);

        // 3. 工作流前置门禁（澄清/计划审批/只读边界）
        WorkflowGateOutcome wfOutcome = handleWorkflowGateBeforeVerify(content, reasoning, planSummary, context, draft);
        if (wfOutcome.isHandled()) {
            return wfOutcome.getResult();
        }

        // 4. 独立测试验证门禁
        AgentLoopVerificationGate.VerifyGateOutcome verifyOutcome =
            verificationGate.handleIndependentVerification(reasoning, planSummary, context, draft);
        if (verifyOutcome.isHandled()) {
            return verifyOutcome.getResult();
        }

        // 5. 通用完成门禁（验证、lint、语法、diff 自查、计划项与独立代码审查）
        CompletionGate.Nudge nudge = evaluateCompletionNudge(content, planSummary, context);
        if (nudge != null) {
            if (!nudge.halt()) {
                state.reopenForFix("收尾门禁打回：" + nudge.reason());
            }
            return finisher(context, draft).nudge(nudge, content, reasoning, planSummary.plan(), context);
        }

        // 6. 收尾后置门（对抗复核 -> 策略终审 -> 取消/最后插话/占位校验 -> Stop 钩子）
        PostGateDecision postGate = runPostCompletionGates(content, reasoning, summary, step, context, draft);
        if (postGate.isHandled()) {
            return postGate.getResult();
        }

        // 7. 仅在全部门禁通过确认交付时附加独立验证报告与对抗复核摘要
        String finalContent = AgentLoopVerificationGate.appendVerifyReport(content, verifyOutcome);
        if (!state.getAdversarialNote().isBlank()) {
            finalContent += "\n\n> " + state.getAdversarialNote();
        }
        if (!finalContent.equals(content)) {
            messages.set(messages.size() - 1, Message.assistant(finalContent, List.of(), reasoning));
        }
        String finalSummary = finalContent.isBlank() ? "任务完成（模型未返回文本）" : finalContent;
        WorkflowGuard workflowGuard = state.getWorkflowGuard();
        boolean readOnlyDelivery = state.getCompletionGate().isReadOnlySession()
            || (workflowGuard.enabled() && workflowGuard.phase() == WorkflowGuard.Phase.READ_ONLY_ANSWER);
        AgentLoop.Result finished = finisher(context, draft).finish(finalContent, reasoning, finalSummary, planSummary,
            context, readOnlyDelivery,
            state.getCompletionGate().isVerifiedDelivery(context.changedFiles(), context.checks()));
        if (finished != null && finished.failureCode() == null) {
            workflowGuard.markDelivered();
        }
        return finished;
    }

    /**
     * 跑通用完成门检查（验证、lint、语法、diff 与独立代码审查）；上下文吃紧时降级只守硬门禁
     */
    private CompletionGate.Nudge evaluateCompletionNudge(String content, PlanSummary planSummary, LoopContext context) {
        List<Message> messages = context.messages();
        IndependentCodeReviewer reviewer = state.getIndependentCodeReviewer();
        IndependentCodeReviewer turnReviewer = reviewer == null ? null
            : reviewer.withEvidence(() -> IndependentCodeReviewer.ReviewEvidence
                .from(contextFitter.runMessagesSlice(messages), context.changedFiles(), context.checks()));
        Map<String, TextChange> changes = LoopMessageSupport.qualityChanges(context.changedFiles(),
            state.getOriginalFileText(), state.getCurrentFileText());
        state.setAdversarialChanges(state.isBoostMode() && state.getAdversarialReviewer() != null ? changes : Map.of());
        ExecutionPolicy executionPolicy = state.getExecutionPolicy();
        CompletionGate.Nudge nudge = state.getCompletionGate().evaluate(context.changedFiles(), context.checks(),
            planSummary.plan(), planSummary.openSteps(),
            executionPolicy != null && executionPolicy.independentCompletionReview(context.changedFiles()), changes,
            state.getQualityWorkspace(), turnReviewer, content);
        // 上下文接近上限时先尝试压缩历史，仍吃紧则降级为 evaluateUnderPressure 只守硬条件
        if (nudge == null || nudge.halt() || !shouldSkipNudgeUnderPressure(context)) return nudge;
        nudge = state.getCompletionGate().evaluateUnderPressure(context.changedFiles(), context.checks(),
            state.getQualityWorkspace(), reviewer);
        if (nudge == null) context.events().accept(new RunContinued(1, 1, "上下文接近上限，已跳过非阻断收尾催办"));
        return nudge;
    }

    /**
     * 依次过最后四道收尾门：对抗复核 -> 执行策略终审 -> 取消与最后插话对表 -> Stop 钩子
     */
    private PostGateDecision runPostCompletionGates(String content, String reasoning, String summary, int step,
        LoopContext context, Message draft) {
        PostGateDecision adversarial = adversarialGate.runAdversarialGate(content, reasoning, step, context, draft);
        if (adversarial.isHandled()) {
            return adversarial;
        }
        PostGateDecision policy = runExecutionPolicyReview(context, draft);
        if (policy.isHandled()) {
            return policy;
        }
        if (state.getCancellation().cancelled()) {
            state.getRejectedDrafts().add(draft);
            return PostGateDecision.stop(contextSupport.stopForCancellation(context.messages(), context.events()));
        }
        // 收尾前与消息入口对表，防止最后一刻用户插话被结束流程吞掉
        if (!contextSupport.applySteering(context.messages(), context.events(), state.getPendingInput().get())
            && state.getCompletionClaim().getAsBoolean()) {
            return runStopHookGate(summary, context, draft);
        }
        state.getWorkflowGuard().returnToImplementingForFix();
        contextSupport.rejectDraftForContinuation(context, draft, false);
        state.safeCheckpoint(context.checkpoint(), context.messages());
        return PostGateDecision.CONTINUE;
    }

    /**
     * 请外挂的 ExecutionPolicy 对照目标做最终复核；发现还有漏项就撤回草稿把漏项喂回模型
     */
    private PostGateDecision runExecutionPolicyReview(LoopContext context, Message draft) {
        ExecutionPolicy executionPolicy = state.getExecutionPolicy();
        if (executionPolicy == null) {
            return PostGateDecision.PASS;
        }

        // 策略复核本身可能触发额外调用，先看期间用户有没有点取消
        String remaining =
            executionPolicy.review(List.copyOf(context.messages()), context.changedFiles(), context.checks());
        if (state.getCancellation().cancelled()) {
            state.getRejectedDrafts().add(draft);
            return PostGateDecision.stop(contextSupport.stopForCancellation(context.messages(), context.events()));
        }
        if (remaining == null) {
            return PostGateDecision.PASS;
        }

        // 还有未完成项：打回编码阶段、撤回草稿并把剩余清单塞进运行引导继续跑
        state.getWorkflowGuard().returnToImplementingForFix();
        contextSupport.rejectDraftForContinuation(context, draft, true);
        context.runtimeGuidance().add(remaining);
        context.events().accept(new RunContinued(1, 1, "核对目标后继续：" + Texts.oneLine(remaining, 120)));
        state.safeCheckpoint(context.checkpoint(), context.messages());
        return PostGateDecision.CONTINUE;
    }

    /**
     * 触发用户配置的 STOP 生命周期钩子；最多允许打回 2 次，避免坏钩子把循环无限卡死
     */
    private PostGateDecision runStopHookGate(String summary, LoopContext context, Message draft) {
        if (!state.getHooks().hasHooks(Hooks.Event.STOP) || state.getStopHookBlocks() >= 2) {
            return PostGateDecision.PASS;
        }

        // 跑 STOP 钩子并把本轮摘要与改动文件传过去，没拦截就放行
        Hooks.Result stopHook = state.fireLifecycleHook(Hooks.Event.STOP, "stop",
            Map.of("summary", summary, "changed_files", List.copyOf(context.changedFiles())), context.events(), false);
        if (!stopHook.blocked()) {
            return PostGateDecision.PASS;
        }

        // 钩子要求补做收尾：计数加一、撤回草稿，把钩子输出原样转给模型处理
        state.getWorkflowGuard().returnToImplementingForFix();
        contextSupport.rejectDraftForContinuation(context, draft, true);
        state.incrementStopHookBlocks();
        String feedback = stopHook.output().isBlank() ? "Stop 钩子要求在结束前补充验证或收尾工作。" : stopHook.output();
        context.runtimeGuidance().add("[Stop 钩子要求继续]\n" + feedback);
        context.events().accept(new RunContinued(1, 1, "Stop 钩子要求继续：" + Texts.oneLine(feedback, 120)));
        state.safeCheckpoint(context.checkpoint(), context.messages());
        return PostGateDecision.CONTINUE;
    }

    /**
     * 验证前先过工作流阶段门禁：还在澄清或计划未批准时不能直接当已完成交卷
     */
    private WorkflowGateOutcome handleWorkflowGateBeforeVerify(String content, String reasoning,
        PlanSummary planSummary, LoopContext context, Message draft) {
        WorkflowGuard workflowGuard = state.getWorkflowGuard();
        if (!workflowGuard.enabled()) {
            return WorkflowGateOutcome.PASS;
        }

        // 询问工作流当前阶段是否允许交卷：放行则往下走，催办则撤回草稿继续下一轮
        WorkflowGuard.GateAction action =
            workflowGuard.checkCompletionBeforeVerify(context.changedFiles(), planSummary.plan(), content);
        if (action.type() == WorkflowGuard.GateActionType.ALLOW) {
            return WorkflowGateOutcome.PASS;
        }
        if (action.type() == WorkflowGuard.GateActionType.NUDGE) {
            contextSupport.rejectDraftForContinuation(context, draft, true);
            context.runtimeGuidance().add(action.guidance());
            context.events().accept(new RunContinued(1, 2, action.reason()));
            state.safeCheckpoint(context.checkpoint(), context.messages());
            return WorkflowGateOutcome.CONTINUE;
        }

        // 澄清态直接以 NEED_INPUT 停下来等用户答复，不往正文里塞警告
        List<String> changed = List.copyOf(context.changedFiles());
        List<String> checksOut = List.copyOf(context.checks());
        if (action.type() == WorkflowGuard.GateActionType.HALT_CLARIFYING) {
            contextSupport.emitFinalTextBlock(content, reasoning, context.events());
            context.events().accept(RunEnded.of(RunOutcome.NEED_INPUT, RunFailureCode.NEED_INPUT.name(), content,
                changed, checksOut, planSummary.plan(), List.of("补充澄清信息后继续")));
            return WorkflowGateOutcome.stop(new AgentLoop.Result(content, RunFailureCode.NEED_INPUT.name(),
                state.conversation(context.messages()), changed, checksOut, planSummary.plan()));
        }

        // 其他阻断态（例如跳过计划审批强行结束）把阻断原因拼到正文末尾后以 BLOCKED 停机
        String blockedText = content.isBlank() ? action.reason() : content + "\n\n> [!WARNING]\n> " + action.reason();
        context.messages().set(context.messages().size() - 1, Message.assistant(blockedText, List.of(), reasoning));
        contextSupport.emitFinalTextBlock(blockedText, reasoning, context.events());
        context.events().accept(RunEnded.of(RunOutcome.BLOCKED, RunFailureCode.BLOCKED.name(), blockedText, changed,
            checksOut, planSummary.plan(), List.of("确认计划或重新发起请求")));
        return WorkflowGateOutcome.stop(new AgentLoop.Result(blockedText, RunFailureCode.BLOCKED.name(),
            state.conversation(context.messages()), changed, checksOut, planSummary.plan()));
    }

    /**
     * 把本轮改过又还原回原样的路径从 changedFiles 里踢出去，免得后面白跑一圈测试
     */
    private void pruneRestoredPaths(LoopContext context) {
        // 仅依据写前快照剔除本轮确认已还原的路径；续跑继承修改无法由本轮基线证伪，保守保留
        try {
            Set<String> restored = state.getRestoredPaths().get();
            if (restored != null) {
                context.changedFiles()
                    .removeIf(path -> restored.contains(path) && !context.inheritedPaths().contains(path));
                state.getPlanGate().observeChangedFiles(context.changedFiles().size());
            }
        } catch (RuntimeException ignored) {
            // 快照读取异常时保守保留改动
        }
    }

    /**
     * 判断上下文是否已经撑爆：先做一次裁剪压缩再复查，仍爆才允许跳过非阻断催办
     */
    private boolean shouldSkipNudgeUnderPressure(LoopContext context) {
        List<Message> messages = context.messages();
        if (!CompletionPressure.tooFull(messages, state.getTools().definitions(), contextFitter.contextLimit(),
            state.getClient().capacity())) {
            return false;
        }
        contextFitter.fitHistoryToInputBudget(messages, context.events(), null);
        return CompletionPressure.tooFull(messages, state.getTools().definitions(), contextFitter.contextLimit(),
            state.getClient().capacity());
    }

    /**
     * 源码改动让旧验证失效时，代模型自动补跑一次策略指定的定向复验命令再交回下一轮
     */
    private AgentLoop.Result reverifyCandidate(ToolCall reverification, LoopContext context) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        Consumer<List<Message>> checkpoint = context.checkpoint();
        Set<String> changedFiles = context.changedFiles();
        List<String> checks = context.checks();
        ExecutionPolicy executionPolicy = state.getExecutionPolicy();

        // 往历史里补一条带 tool_calls 的合成助手消息，保证后面追加 tool 结果时消息配对合法
        messages.add(Message.assistant("当前源码变化使先前验证失效，自动复跑定向检查。", List.of(reverification)));
        events.accept(new RunContinued(1, 1, "当前源码变化，自动复跑先前成功的定向检查"));

        // 走执行策略放行检查后实际跑命令，被策略拒绝就记为 skipped
        ToolStartGuard startGuard = new ToolStartGuard(state.getCancellation(), state.getPendingInput());
        ToolExecutor.Outcome outcome;
        if (!executionPolicy.permits(reverification)) {
            outcome = new ToolExecutor.Outcome(reverification.name(),
                ToolResults.skipped(executionPolicy.denialReason(reverification)), null, null);
        } else {
            executionPolicy.beforeTool(reverification);
            outcome = state.getToolExecutor().execute(reverification, events, startGuard);
        }

        // 记账、刷出工具图片、合并期间用户插话并落盘；如果被取消就立刻停机
        outcomeRecorder.recordToolOutcome(reverification, outcome, changedFiles, checks, messages);
        outcomeRecorder.flushToolImages(messages);
        if (startGuard.correction() != null && startGuard.correction().hasInput()) {
            contextSupport.applySteering(messages, events, startGuard.correction());
        }
        state.safeCheckpoint(checkpoint, messages);
        if (state.getCancellation().cancelled()) {
            return contextSupport.stopForCancellation(messages, events);
        }
        return null;
    }

    /**
     * 组装本轮草稿对应的 RunFinisher 收尾器，把撤回回调和落盘回调绑定好
     */
    private RunFinisher finisher(LoopContext context, Message draft) {
        RunFinisher.Policy policy = new RunFinisher.Policy(state.getLintGate()::releaseSummary,
            state.getLintGate()::stopsOnFailure, state.getConfig()::completionChecks, state::isGoalActive);
        return new RunFinisher(policy, contextSupport::emitFinalTextBlock, state::conversation,
            events -> contextSupport.rejectDraftForContinuation(context, draft, true),
            messages -> state.safeCheckpoint(context.checkpoint(), messages));
    }
}
