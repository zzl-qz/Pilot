package com.pilot.core.loop;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.hook.Hooks;
import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.RequestBudget;
import com.pilot.kit.util.Checks;

/**
 * 主循环执行引擎：编排 {@code run}/{@code resume} 初始化、入口生命周期钩子、步进主循环与异常/终态保底收尾
 */
class AgentLoopRunner {

    private final AgentLoopState state; // 共享循环状态容器
    private final LoopContextFitter contextFitter; // 上下文预算与裁剪器
    private final LoopModelCaller modelCaller; // 单步模型请求与自救调度器
    private final AgentLoopContextSupport contextSupport; // 上下文、插话与失败收尾支撑
    private final AgentLoopToolCoordinator toolCoordinator; // 工具批调度与防空转检查器
    private final AgentLoopCompletionEvaluator completionEvaluator; // 交卷与完成门禁评估器

    AgentLoopRunner(AgentLoopState state, LoopContextFitter contextFitter, LoopModelCaller modelCaller,
        AgentLoopContextSupport contextSupport, AgentLoopToolCoordinator toolCoordinator,
        AgentLoopCompletionEvaluator completionEvaluator) {
        this.state = state;
        this.contextFitter = contextFitter;
        this.modelCaller = modelCaller;
        this.contextSupport = contextSupport;
        this.toolCoordinator = toolCoordinator;
        this.completionEvaluator = completionEvaluator;
    }

    /**
     * 启动新一轮对话执行：校验输入、初始化上下文边界与 lint 基线并进入主循环
     */
    AgentLoop.Result run(String userInput, List<Attachment> attachments, List<Integer> imagePositions,
        List<Message> history, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint) {
        Checks.isNotNull(events, "事件回调不能为空");
        Checks.isNotNull(checkpoint, "检查点回调不能为空");
        String goal = Checks.isNotBlank(userInput, "用户输入不能为空");

        state.getRejectedDrafts().clear();
        state.setPendingInitialGuidance("");
        List<Message> messages = contextSupport.seed(history);
        // 先基于旧历史初始化上下文边界并锁定本轮起点，再追加本轮用户消息
        contextFitter.seedObserved(messages, false);
        state.setActiveGoal(goal);
        if (!goal.isBlank()) {
            state.getRunLedger().appendEntry(new LedgerEntry.UserGoalEntry(goal, List.of(), Instant.now()));
        }
        state.setCompletionGate(state.createCompletionGate(goal));
        // 在任何工具修改文件前锁定存量 lint 基线，收尾只拦截本轮新引入的问题
        state.getLintGate().lock(state.getQualityWorkspace());
        contextFitter.setRunStartIndex(messages.size());
        modelCaller.beginRun();
        messages.add(Message.user(goal, attachments == null ? List.of() : attachments,
            imagePositions == null ? List.of() : imagePositions));
        return loop(messages, events, checkpoint);
    }

    /**
     * 基于已有对话历史续跑：补齐上次崩溃残留的悬空工具调用、还原完成门状态并注入续跑提示
     */
    AgentLoop.Result resume(List<Message> history, Consumer<SessionEvent> events, Consumer<List<Message>> checkpoint,
        String goal) {
        Checks.isNotNull(events, "事件回调不能为空");
        Checks.isNotNull(checkpoint, "检查点回调不能为空");

        state.getRejectedDrafts().clear();
        List<Message> messages = contextSupport.seed(history);
        // 先按恢复模式标记边界，再补齐崩溃留下的悬空 tool_calls 避免上游 400
        contextFitter.seedObserved(messages, true);
        RequestBudget.closeDanglingToolCalls(messages);
        Checks.isTrue(messages.size() > 1, "历史对话为空，无法续跑");

        String normalizedGoal = goal == null ? "" : goal;
        state.setActiveGoal(normalizedGoal);
        if (!normalizedGoal.isBlank()) {
            state.getRunLedger().appendEntry(new LedgerEntry.UserGoalEntry(normalizedGoal, List.of(), Instant.now()));
        }
        CompletionGate gate = state.createCompletionGate(goal);
        state.setCompletionGate(gate);
        state.getLintGate().lock(state.getQualityWorkspace());
        contextFitter.setRunStartIndex(LoopContextFitter.locateResumeStartIndex(messages, goal));
        gate.restoreFrom(history);
        modelCaller.beginRun();
        state.setPendingInitialGuidance(contextSupport.resumeContinuationGuidance(messages));
        return loop(messages, events, checkpoint);
    }

    private AgentLoop.Result loop(List<Message> messages, Consumer<SessionEvent> events,
        Consumer<List<Message>> checkpoint) {
        // 先包装事件消费者，保证工具与结束事件按消息块装配顺序发出
        Consumer<SessionEvent> wrappedEvents = contextSupport.wrapBlockEvents(events);
        RepeatState repeatState = new RepeatState();
        int outputLimitStreak = 0;
        LoopUsageTracker usage =
            new LoopUsageTracker(wrappedEvents, state::noteUsage, state.getClient()::capacity);
        AgentLoop.Config config = state.getConfig();
        DynamicPollTracker dynamicPolls = new DynamicPollTracker(config.repeatRemindAt(), config.repeatAbortAt());
        LoopContext context = contextSupport.initLoopContext(messages, wrappedEvents, checkpoint);
        state.setActiveContext(context);
        state.resetRunState();

        AgentLoop.Result loopOutcome = null;
        try {
            AgentLoop.Result hookBlocked = fireEntryHooks(messages, context, usage);
            if (hookBlocked != null) {
                loopOutcome = hookBlocked;
                return loopOutcome;
            }

            // 步进主循环：整理上下文 -> 调模型 -> 执行工具或走交卷门禁 -> 存盘
            for (int step = 1; step <= config.maxSteps(); step++) {
                if (state.getCancellation().cancelled()) {
                    loopOutcome = contextSupport.stopForCancellation(messages, wrappedEvents);
                    return loopOutcome;
                }
                contextSupport.prepareStep(step, context);

                LoopModelCaller.ModelTurn turn =
                    modelCaller.call(messages, wrappedEvents, usage, context.runtimeGuidance());
                if (turn.stop() != null) {
                    loopOutcome = contextSupport.handleModelStop(turn.stop(), context, usage);
                    return loopOutcome;
                }
                ModelResponse response = turn.response();
                if (state.getCancellation().cancelled()) {
                    loopOutcome = contextSupport.stopForCancellation(messages, wrappedEvents);
                    return loopOutcome;
                }
                requireValidFinishReason(response);

                String content = response.content() == null ? "" : response.content();
                String reasoning = response.reasoningContent() == null ? "" : response.reasoningContent();
                List<ToolCall> calls = response.toolCalls() == null ? List.of() : response.toolCalls();

                // 模型回复期间用户插话优先拦截，作废旧工具并按新要求重来
                Message correction = state.getPendingInput().get();
                if (correction != null && correction.hasInput()) {
                    contextSupport.handlePostResponseSteering(content, calls, reasoning, correction, context,
                        repeatState);
                    continue;
                }
                if (response.finishReason() == ModelResponse.FinishReason.LENGTH) {
                    contextSupport.handleOutputLimit(content, calls, reasoning, ++outputLimitStreak, context);
                    continue;
                }
                outputLimitStreak = 0;

                // 未调用工具表示模型准备交卷，进入完整交卷门禁流水线
                if (calls.isEmpty()) {
                    AgentLoop.Result completed = completionEvaluator.completeTurn(content, reasoning, step, context);
                    if (completed != null) {
                        loopOutcome = completed;
                        return completed;
                    }
                    continue;
                }

                // 调用工具：记录中间发言并执行本批工具与空转巡检
                messages.add(Message.assistant(content, calls, reasoning));
                contextSupport.emitIntermediateResponse(content, reasoning, wrappedEvents);
                AgentLoop.Result cancelled = toolCoordinator.handleToolCalls(calls, context, repeatState, dynamicPolls);
                if (cancelled != null) {
                    loopOutcome = cancelled;
                    return cancelled;
                }
                state.safeCheckpoint(checkpoint, messages);
                if (state.getCancellation().cancelled()) {
                    loopOutcome = contextSupport.stopForCancellation(messages, wrappedEvents);
                    return loopOutcome;
                }
            }

            // 步数耗尽仍未通过交付门禁，保留完整历史并生成阶段总结
            loopOutcome = contextSupport.finalizeFailure(context, usage, RunFailureCode.MAX_STEPS.name(),
                "已达到本轮步数上限 " + config.maxSteps() + "，历史已保留，可以继续执行。", true);
            return loopOutcome;
        } catch (ExecutionPolicy.Stop stop) {
            if (state.getCancellation().cancelled()) {
                loopOutcome = contextSupport.stopForCancellation(messages, wrappedEvents);
                return loopOutcome;
            }
            loopOutcome = contextSupport.finalizeFailure(context, usage, stop.code(), stop.getMessage(), true);
            return loopOutcome;
        } finally {
            // 退出前保底落盘、触发 SessionEnd 生命周期钩子并清理活跃上下文引用
            state.safeCheckpoint(checkpoint, messages);
            try {
                state.fireSessionEndHook(context, loopOutcome);
            } finally {
                state.setActiveContext(null);
            }
        }
    }

    /**
     * 触发入口生命周期钩子：新会话首轮触发 SessionStart，每轮提交触发 UserPromptSubmit
     */
    private AgentLoop.Result fireEntryHooks(List<Message> messages, LoopContext context, LoopUsageTracker usage) {
        Hooks hooks = state.getHooks();
        Consumer<SessionEvent> events = context.events();
        if (hooks.hasHooks(Hooks.Event.SESSION_START) && messages.size() <= 3) {
            Hooks.Result startHook = state.fireLifecycleHook(Hooks.Event.SESSION_START, "session",
                Map.of("message_count", messages.size()), events, false);
            String startContext =
                !startHook.additionalContext().isBlank() ? startHook.additionalContext() : startHook.output();
            if (!startContext.isBlank()) {
                context.runtimeGuidance().add("[SessionStart]\n" + startContext);
            }
        }
        if (hooks.hasHooks(Hooks.Event.USER_PROMPT_SUBMIT)) {
            int lastUserIdx = Message.lastRealUserTurnIndex(messages);
            String promptText = lastUserIdx >= 0 ? messages.get(lastUserIdx).content() : "";
            Hooks.Result submitHook = state.fireLifecycleHook(Hooks.Event.USER_PROMPT_SUBMIT, "prompt",
                Map.of("prompt", promptText), events, false);
            if (submitHook.blocked()) {
                return contextSupport.finalizeFailure(context, usage, RunFailureCode.HOOK_BLOCKED.name(),
                    "UserPromptSubmit 钩子阻止了本次运行：" + submitHook.output(), true);
            }
            if (!submitHook.additionalContext().isBlank()) {
                context.runtimeGuidance().add("[UserPromptSubmit]\n" + submitHook.additionalContext());
            } else if (!submitHook.output().isBlank()) {
                context.runtimeGuidance().add("[UserPromptSubmit]\n" + submitHook.output());
            }
        }
        return null;
    }

    private static void requireValidFinishReason(ModelResponse response) {
        ModelResponse.FinishReason reason = response.finishReason();
        Checks.isTrue(
            reason != ModelResponse.FinishReason.CONTENT_FILTER && reason != ModelResponse.FinishReason.ERROR
                && reason != ModelResponse.FinishReason.UNKNOWN,
            () -> new ExecutionPolicy.Stop(RunFailureCode.MODEL_INCOMPLETE, "模型未正常结束（" + reason + "），现有进度已保留。"));
    }
}
