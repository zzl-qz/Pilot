package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.RunSteered;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.util.Texts;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;

/**
 * 主循环上下文与事件支撑协作者：负责消息初始化、步前准备、用户中途插话（steering）、
 * 超长截断处理、草稿撤回、块事件顺序包装、取消退出与失败收尾总结
 */
class AgentLoopContextSupport {

    private final AgentLoopState state; // 共享循环状态容器
    private final LoopContextFitter contextFitter; // 上下文预算与裁剪器

    AgentLoopContextSupport(AgentLoopState state, LoopContextFitter contextFitter) {
        this.state = state;
        this.contextFitter = contextFitter;
    }

    /**
     * 以系统提示词为首消息拼接历史消息
     */
    List<Message> seed(List<Message> history) {
        List<Message> messages = new ArrayList<>();
        messages.add(Message.system(state.getConfig().systemPrompt()));
        if (history != null) {
            messages.addAll(history);
        }
        return messages;
    }

    /**
     * 续跑前构造一次性引导文案，避免模型重复上一轮未完成或停止摘要
     */
    String resumeContinuationGuidance(List<Message> messages) {
        if (messages.size() <= 1) {
            return "";
        }
        Message last = messages.getLast();
        if (!"assistant".equals(last.role()) || !last.toolCalls().isEmpty()) {
            return "";
        }
        return "本轮为续跑/新预算分段，之前的步数或预算上限已重置。不要重复上一条未完成、PARTIAL 或预算耗尽的停止摘要；请直接对照剩余未完成项调用工具继续推进并验证，直至任务真正完成。";
    }

    /**
     * 初始化单轮运行上下文，合并策略持久化的先验改动、先验检查记录与开场引导
     */
    LoopContext initLoopContext(List<Message> messages, Consumer<SessionEvent> events,
        Consumer<List<Message>> checkpoint) {
        // 先把跨轮持久化下来的旧改动和旧检查基线灌进来，供完成门区分“以前就改过”和“本轮新改”
        LinkedHashSet<String> changedFiles = new LinkedHashSet<>();
        ArrayList<String> checks = new ArrayList<>();
        ExecutionPolicy executionPolicy = state.getExecutionPolicy();
        if (executionPolicy != null) {
            addNonBlank(executionPolicy.priorChangedPaths(), changedFiles);
            addNonBlank(executionPolicy.priorChecks(), checks);
            state.getCompletionGate().baseline(List.copyOf(checks));
        }

        // 重置计划门禁并消费掉一次性开场引导（如续跑提示），免得下一轮重复塞
        state.getPlanGate().reset();
        state.getPlanGate().observeChangedFiles(changedFiles.size());
        RuntimeGuidance guidance = new RuntimeGuidance();
        if (LoopMessageSupport.hasText(state.getPendingInitialGuidance())) {
            guidance.add(state.getPendingInitialGuidance());
            state.setPendingInitialGuidance("");
        }
        return new LoopContext(messages, events, checkpoint, changedFiles, checks, guidance, Set.copyOf(changedFiles));
    }

    /**
     * 发模型请求前按固定顺序准备上下文：先压缩旧历史，再合并用户插话与后台异步观察，临近步数上限时提醒收尾
     */
    void prepareStep(int step, LoopContext context) {
        List<Message> messages = context.messages();
        contextFitter.applyStepBudget(messages, context.events());
        if (applySteering(messages, context.events(), state.getPendingInput().get())) {
            // 真实用户纠正优先，旧状态推导出的内部催办可能已过期
            context.runtimeGuidance().clear();
        }
        String observation = state.getPendingObservations().get();
        if (observation != null && !observation.isBlank()) {
            context.runtimeGuidance().add(observation.strip());
        }
        int maxSteps = state.getConfig().maxSteps();
        int remainingSteps = maxSteps - step + 1;
        if (maxSteps >= 4 && remainingSteps <= Math.clamp(maxSteps / 10, 2, 5)) {
            context.runtimeGuidance().add(LoopPromptCatalog.render("loop/budget-approaching", Map.of()));
        }
    }

    /**
     * 将用户中途插话消息并入历史，并清空旧方向累积的防空转、连败、反例与外部阻塞状态
     */
    boolean applySteering(List<Message> messages, Consumer<SessionEvent> events, Message input) {
        if (input == null || !input.hasInput()) {
            return false;
        }
        // 新指令进场意味着方向可能已经变了，先把旧方向上的熔断器、空转计数和阻塞标记全归零
        messages.add(input);
        state.getWorkflowGuard().onSteering(input.content());
        state.getVerificationLoopTracker().reset();
        state.getFailureCircuitBreaker().reset();
        state.setIdleDedupRounds(0);
        if (state.getCompletionGate() != null) {
            state.getCompletionGate().clearExternalBlocker();
        }
        if (state.getExecutionPolicy() != null) {
            state.getExecutionPolicy().onSteering();
        }
        if (state.getHypotheses() != null) {
            state.getHypotheses().invalidateObservations(input.content());
        }

        // 清掉旧的反例和对抗复核状态，再按新插话内容刷新阶段提示并通知前端
        state.setCounterexample(null);
        state.setAdversarialNote("");
        state.setAdversarialChanges(Map.of());
        if (state.getSteeringHintProvider() != null) {
            try {
                state.getPhaseHint().refresh(state.getSteeringHintProvider().apply(input.content()), Set.of());
            } catch (RuntimeException ignored) {
                state.getPhaseHint().clear();
            }
        } else {
            state.getPhaseHint().clear();
        }
        events.accept(new RunSteered(input.content(), input.attachments(), input.imagePositions()));
        return true;
    }

    /**
     * 模型响应期间收到用户插话：作废旧工具调用并补齐跳过结果，保持历史消息配对合法后再合入新指令
     */
    void handlePostResponseSteering(String content, List<ToolCall> calls, String reasoning, Message correction,
        LoopContext context, RepeatState repeatState) {
        List<Message> messages = context.messages();
        messages.add(Message.assistant(content, calls, reasoning));
        state.getBlockAssembler().onPostResponseSteering(content, reasoning, context.events());
        ToolTurn.skipCalls(messages, calls, 0, "用户已纠正当前任务，请根据新指令重新规划。");
        applySteering(messages, context.events(), correction);
        state.safeCheckpoint(context.checkpoint(), messages);
        repeatState.reset();
    }

    /**
     * 处理模型回复达到输出长度上限（LENGTH）：跳过可能残缺的工具调用并引导拆小推进，连续 3 次截断则停机
     */
    void handleOutputLimit(String content, List<ToolCall> calls, String reasoning, int outputLimitStreak,
        LoopContext context) {
        List<Message> messages = context.messages();
        messages.add(Message.assistant(content, calls, reasoning));
        ToolTurn.skipCalls(messages, calls, 0, "模型输出在工具参数完整返回前达到长度上限，本次调用未执行。");
        Checks.isTrue(outputLimitStreak < 3,
            () -> new ExecutionPolicy.Stop(RunFailureCode.OUTPUT_LIMIT, "模型连续 3 次达到输出长度上限，已停止自动续写以避免重复消耗。"));
        // 作废被截断的中间稿，避免下一轮续写与残缺文本拼接重复
        state.getBlockAssembler().onOutputLengthContinuation(content, reasoning, context.events());
        context.runtimeGuidance().add("上一条响应因输出长度上限被截断。不要重复已经完成的内容；把剩余工作拆小，优先完成当前最小可验证步骤。若工作已完成，直接给出简洁最终答复。");
        context.events().accept(new RunContinued(outputLimitStreak, 3, "模型输出被截断，按剩余工作继续"));
        state.safeCheckpoint(context.checkpoint(), messages);
    }

    /**
     * 追加运行时任务上下文提醒到历史尾部，保持 system 前缀稳定不打碎 prefix cache
     */
    void refreshTaskContext(List<Message> messages) {
        String context = state.getTaskContext().get();
        if (!LoopMessageSupport.hasText(context)) return;
        String reminder = "<system-reminder>\n[Runtime task context]\n" + context + "\n</system-reminder>";
        String previous = messages.stream().filter(LoopMessageSupport::isRuntimeContext).map(Message::content)
            .reduce((a, b) -> b).orElse("");
        if (!reminder.equals(previous)) messages.add(Message.user(reminder));
    }

    /**
     * 包装事件消费者，保证工具事件先发原始事件再更新消息块，终态事件先结算文本块再发出结束事件
     */
    Consumer<SessionEvent> wrapBlockEvents(Consumer<SessionEvent> raw) {
        return event -> {
            // 工具与审批事件必须先发原始事件，前端才拿得到工具卡片再去挂块更新
            if (event instanceof ToolStarted || event instanceof ApprovalRequired || event instanceof ApprovalResolved
                || event instanceof ToolCompleted) {
                raw.accept(event);
                state.getBlockAssembler().onSessionEvent(event, raw);
                return;
            }
            // 终态事件反过来：必须先把最后一块文字结算出去，再发 RunCompleted/RunFailed，不然末端文本会丢
            if (event instanceof RunCompleted || event instanceof RunEnded || event instanceof RunFailed
                || event instanceof RunCancelled) {
                state.getBlockAssembler().onSessionEvent(event, raw);
                raw.accept(event);
                return;
            }
            raw.accept(event);
        };
    }

    void emitIntermediateResponse(String content, String reasoning, Consumer<SessionEvent> events) {
        state.getBlockAssembler().onIntermediateResponse(content, reasoning, events);
    }

    void emitFinalTextBlock(String finalText, String reasoning, Consumer<SessionEvent> events) {
        state.getBlockAssembler().settleFinalText(finalText, reasoning, events);
    }

    /**
     * 撤回未通过检查的候选纯文本草稿并通知前端撤掉预览；
     * keepInLiveContext=true 时保留在活跃上下文中供模型对照修改，但从落盘与最终对话中过滤
     */
    void rejectDraftForContinuation(LoopContext context, Message draft, boolean keepInLiveContext) {
        state.getBlockAssembler().onTurnRejectedForContinuation(context.events());
        if (draft == null) {
            return;
        }
        state.getRejectedDrafts().add(draft);
        if (!keepInLiveContext) {
            LoopMessageSupport.removeMessageByIdentity(context.messages(), draft);
            return;
        }
        if (draft.content() != null && !draft.content().isBlank()) {
            context.runtimeGuidance().add(AgentLoop.WITHDRAWN_DRAFT_GUIDANCE);
        }
    }

    /**
     * 统一处理取消与预算看门狗停机：按取消原因前缀区分 BUDGET_EXHAUSTED 与用户 CANCELLED
     */
    AgentLoop.Result stopForCancellation(List<Message> messages, Consumer<SessionEvent> events) {
        // 先把当前活跃上下文里的改动、检查和计划拍个快照，停机也要完整交账
        LoopContext ctx = state.getActiveContext();
        List<String> changed = ctx == null ? List.of() : List.copyOf(ctx.changedFiles());
        List<String> checksOut = ctx == null ? List.of() : List.copyOf(ctx.checks());
        List<PlanItem> plan = state.planSnapshot();

        // 预算看门狗也是通过取消令牌刹车的，这里靠 reason 前缀拆分成预算耗尽和用户主动取消两种终态
        String reason = state.getCancellation().reason();
        if (reason != null && reason.startsWith(RunFailureCode.BUDGET_EXHAUSTED.name())) {
            events.accept(new RunFailed(RunFailureCode.BUDGET_EXHAUSTED, reason, false));
            return new AgentLoop.Result(null, RunFailureCode.BUDGET_EXHAUSTED.name(), state.conversation(messages),
                changed, checksOut, plan);
        }
        events.accept(new RunCancelled("运行已被用户取消。"));
        return new AgentLoop.Result(null, RunFailureCode.CANCELLED.name(), state.conversation(messages), changed,
            checksOut, plan);
    }

    /**
     * 处理 {@link LoopModelCaller} 返回的提前停止结果
     */
    AgentLoop.Result handleModelStop(AgentLoop.Result stop, LoopContext context, LoopUsageTracker usage) {
        if (RunFailureCode.CANCELLED.is(stop.failureCode()) || RunFailureCode.BUDGET_EXHAUSTED.is(stop.failureCode())) {
            return stop;
        }
        if (!RunFailureCode.CONTEXT_TOO_LARGE.is(stop.failureCode())) {
            return finalizeFailure(context, usage, stop.failureCode(), "模型请求未能完成；已有进度保留。", false);
        }
        List<Message> messages = context.messages();
        messages.add(Message.assistant(stop.finalText(), List.of()));
        emitFinalTextBlock(stop.finalText(), "", context.events());
        context.events().accept(new RunFailed(RunFailureCode.CONTEXT_TOO_LARGE, stop.finalText(), true));
        return new AgentLoop.Result(stop.finalText(), stop.failureCode(), state.conversation(messages),
            List.copyOf(context.changedFiles()), List.copyOf(context.checks()), state.planSnapshot());
    }

    // 失败收尾阶段由模型生成的正文与思考摘要
    private static class FinalSummary {

        private final String text; // 阶段交付正文
        private final String reasoning; // 模型思考内容

        private FinalSummary(String text, String reasoning) {
            this.text = text;
            this.reasoning = reasoning;
        }
    }

    /**
     * 失败或超限收尾：在模型与上下文仍可用时请求一次无工具阶段交付总结，否则回落到本地拼接说明
     */
    AgentLoop.Result finalizeFailure(LoopContext context, LoopUsageTracker usage, String code, String reason,
        boolean emitFailure) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        // 先备好兜底文案，再用模型尝试生成人话阶段总结，模型不可用就退回兜底
        String fallbackText = "本轮未能完整结束（" + code + "）：" + Texts.oneLine(reason, 500) + (RunFailureCode.NO_PROGRESS.is(code)
            ? "\n\n已有进度已保存。可以先继续一次推进未完成步骤，或直接补充要执行的命令与资料后重新发送。" : "\n\n已有进度已保存。请根据上面的原因补充条件或选择继续执行。");
        FinalSummary summary = requestFailureSummary(messages, usage, code, reason);
        String finalText = summary != null ? summary.text : fallbackText;
        String finalReasoning = summary != null ? summary.reasoning : "";

        // 把收尾答复写入历史并刷出最终文本块，再按错误类型发终态事件
        messages.add(Message.assistant(finalText, List.of(), finalReasoning));
        emitFinalTextBlock(finalText, finalReasoning, events);
        List<PlanItem> plan = state.planSnapshot();
        List<String> changed = List.copyOf(context.changedFiles());
        List<String> checksOut = List.copyOf(context.checks());
        emitFailureTerminalEvent(events, emitFailure, RunOutcome.fromCode(code), code, reason, finalText, changed,
            checksOut, plan);
        return new AgentLoop.Result(finalText, code, state.conversation(messages), changed, checksOut, plan);
    }

    // 尝试调一次无工具模型生成阶段交付说明；模型本身挂了、网络断了或上下文塞不下时直接放弃走本地兜底
    private FinalSummary requestFailureSummary(List<Message> messages, LoopUsageTracker usage, String code,
        String reason) {
        if (state.getCancellation().cancelled() || WireEnum.in(code, RunFailureCode.NO_PROGRESS,
            RunFailureCode.MODEL_ERROR, RunFailureCode.MODEL_NETWORK, RunFailureCode.MODEL_INCOMPLETE,
            RunFailureCode.HOOK_BLOCKED)) {
            return null;
        }
        try {
            if (state.getExecutionPolicy() != null) state.getExecutionPolicy().beginFinalization();
            refreshTaskContext(messages);
            ArrayList<Message> request = new ArrayList<>(messages);
            request.add(
                Message.user("[系统收尾要求] 本轮必须现在结束，禁止调用工具，也不要假装任务已经完成。请基于已有对话和证据给用户一份可直接阅读的阶段交付："
                    + "先说明实际完成了什么和证据，再说明未完成项；最后写明停止原因与恢复所需条件。停止代码：" + code + "；停止原因：" + reason));
            Checks.isTrue(RequestBudget
                .assessRequest(request, List.of(), contextFitter.contextLimit(), state.getClient().capacity())
                .fits(), () -> new IllegalStateException("收尾请求超出安全上下文预算"));
            usage.start(request, contextFitter.contextLimit());
            ModelResponse response = state.getClient().chat(List.copyOf(request), List.of());
            usage.finish(response);
            if (response.finishReason() != ModelResponse.FinishReason.STOP
                || (response.toolCalls() != null && !response.toolCalls().isEmpty())
                || !LoopMessageSupport.hasText(response.content())) {
                return null;
            }
            return new FinalSummary(response.content(),
                response.reasoningContent() == null ? "" : response.reasoningContent());
        } catch (RuntimeException ignored) {
            usage.abort();
            // 收尾请求失败时同样清理线程中断标记，避免池化线程受影响
            Thread.interrupted();
            return null;
        }
    }

    // 按终态性质分发事件：真失败发 RunFailed，可恢复的非完成态（如部分完成/阻断）发 RunEnded
    private static void emitFailureTerminalEvent(Consumer<SessionEvent> events, boolean emitFailure, RunOutcome outcome,
        String code, String reason, String finalText, List<String> changed, List<String> checksOut,
        List<PlanItem> plan) {
        if (!emitFailure) return;
        if (outcome.failure()) {
            events.accept(new RunFailed(code, reason, true));
            return;
        }
        events.accept(RunEnded.of(outcome, code, finalText, changed, checksOut, plan, List.of("根据停止原因处理后继续")));
    }

    /**
     * 构造暴露给 {@link LoopModelCaller} 的宿主机回调视图
     */
    LoopModelCaller.Host createModelCallerHost() {
        // 模型请求期间仍要能停下来处理取消或用户补充的指令，这些操作沿用主循环的处理方式
        return new LoopModelCaller.Host() {
            @Override
            public boolean cancelled() {
                return state.getCancellation().cancelled();
            }

            @Override
            public AgentLoop.Result stopForCancellation(List<Message> messages, Consumer<SessionEvent> events) {
                return AgentLoopContextSupport.this.stopForCancellation(messages, events);
            }

            @Override
            public boolean applySteering(List<Message> messages, Consumer<SessionEvent> events, Message input) {
                return AgentLoopContextSupport.this.applySteering(messages, events, input);
            }

            @Override
            public Message pollPendingInput() {
                return state.getPendingInput().get();
            }

            // 计划可能刚被用户改过，调用时再取当前状态
            @Override
            public ExecutionPolicy executionPolicy() {
                return state.getExecutionPolicy();
            }

            @Override
            public List<PlanItem> planSnapshot() {
                return state.planSnapshot();
            }

            @Override
            public PlanGate planGate() {
                return state.getPlanGate();
            }

            @Override
            public void refreshTaskContext(List<Message> messages) {
                AgentLoopContextSupport.this.refreshTaskContext(messages);
            }

            @Override
            public List<Message> requestMessages(List<Message> messages, String guidance) {
                return state.requestMessages(messages, guidance);
            }

            // 阶段提示可能只对这一轮有用，读、清除和扣减轮次都操作同一份记录
            @Override
            public boolean hasPhaseHint() {
                return state.getPhaseHint().hasHint();
            }

            @Override
            public void clearPhaseHint() {
                state.getPhaseHint().clear();
            }

            @Override
            public void consumePhaseHintTurn() {
                state.getPhaseHint().consumeTurn();
            }

            @Override
            public AssistantBlockAssembler blockAssembler() {
                return state.getBlockAssembler();
            }

            @Override
            public List<Message> conversation(List<Message> messages) {
                return state.conversation(messages);
            }
        };
    }

    // 把非空、去首尾空白后的字符串并入目标集合
    private static void addNonBlank(Collection<String> source, Collection<String> target) {
        if (source == null) {
            return;
        }
        source.stream().filter(Objects::nonNull).map(String::strip).filter(item -> !item.isBlank())
            .forEach(target::add);
    }
}
