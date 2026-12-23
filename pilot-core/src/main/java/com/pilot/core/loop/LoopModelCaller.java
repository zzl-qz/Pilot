package com.pilot.core.loop;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunRetrying;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelFailureSignals;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.model.TextToolCallProtocol;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/**
 * 专门负责“把一次请求安全发给模型并拿回结果”，把重试和各种自救逻辑从 {@link AgentLoop} 拆出来。
 * <p>一次请求按顺序过四道弯：① 查取消/用户插话/超时与预算策略 → ② 整理窗口（超了就缩历史、撤临时提醒）
 * → ③ 流式收回复并实时盯紧正文和思考过程有没有逐行复读（发现立刻掐断）→ ④ 报错后按原因分流自救
 * （超长自动缩历史重发、坏图抠图或降纯文本、工具 JSON 坏了提示重吐、网络/临时错退避重试、检测休眠唤醒、切备用模型）。
 */
final class LoopModelCaller {
    /** 重试等待时每次只睡 250ms，这样用户点取消或插话时最多等这么久就能立刻停。 */
    private static final long RETRY_SLICE_MS = 250L;
    /** 同一轮最多因为模型逐行复读打断重来 2 次；第二次还复读就说明真卡死了，直接停。 */
    private static final int MAX_REPEAT_ABORTS = 2;
    /** 模型吐出的工具参数 JSON 坏了，最多提示它重来 3 次。 */
    private static final int MAX_MALFORMED_TOOL_RETRIES = 3;
    /** 接口报图片解不开（HTTP 400）时，自动抠掉坏图重发最多试 2 次。 */
    private static final int MAX_INVALID_IMAGE_RETRIES = 2;
    /** 系统墙钟比程序单调钟多跳了 15 秒以上，就判定电脑刚合盖休眠醒过来。 */
    private static final long SLEEP_JUMP_THRESHOLD_MS = 15_000L;
    /** 电脑刚睡醒时 Wi-Fi 和 DNS 往往还没连稳，先多等 2 秒再重发，省得白撞一次断网。 */
    private static final long WAKEUP_RECONNECT_DELAY_MS = 2_000L;
    /** 遇到超时失败重试时，把这次请求的超时放宽到 1.5 倍（不会超过底层总上限）。 */
    private static final double TIMEOUT_RETRY_SCALE = 1.5;
    private static final long NANOS_PER_MS = 1_000_000L;
    private static final String REPEAT_GUIDANCE = "上一次回复陷入逐行重复（同一行连续出现多次），已中止。请重新组织答案：不要重复相同句子或列表项，直接推进未完成的部分。";
    private static final String MALFORMED_TOOL_GUIDANCE =
        "上一次响应的工具调用参数不是合法 JSON，本次调用未执行。请重新输出严格合法的 JSON 对象参数（注意转义双引号与换行），或将较大补丁拆小后分次提交。";

    record ModelTurn(ModelResponse response, AgentLoop.Result stop) {
    }

    /** {@link AgentLoop} 暴露给这里的回调集合，只传需要的几个动作，避免两边直接互拿对方字段。 */
    interface Host {
        boolean cancelled();

        AgentLoop.Result stopForCancellation(List<Message> messages, Consumer<SessionEvent> events);

        boolean applySteering(List<Message> messages, Consumer<SessionEvent> events, Message input);

        Message pollPendingInput();

        ExecutionPolicy executionPolicy();

        List<PlanItem> planSnapshot();

        PlanGate planGate();

        void refreshTaskContext(List<Message> messages);

        List<Message> requestMessages(List<Message> messages, String guidance);

        boolean hasPhaseHint();

        void clearPhaseHint();

        void consumePhaseHintTurn();

        AssistantBlockAssembler blockAssembler();

        List<Message> conversation(List<Message> messages);
    }

    private final ModelClient client;
    private final ToolRegistry tools;
    private final LoopContextFitter fitter;
    private final Host host;
    private final AgentLoop.Pause retryPause;
    private RetryBudget retryBudget = RetryBudget.fromSystemProperties();
    private LongSupplier wallClock = System::currentTimeMillis;
    private LongSupplier monoClock = System::nanoTime;
    /** 同一地址连续连不上/断流的次数；只要成功一次就清零，免得以前的小抖动攒到后面误判。 */
    private int connectionFailures;
    /** 一旦发现当前模型压根不支持看图，本轮后续请求直接提前把图片换成路径文字，省得每步都撞 400。 */
    private boolean textOnlyModelFallback;
    /** 端点不支持原生工具调用（或连着把工具 JSON 吐坏）时，改用文本标签格式跟模型约定怎么调工具。 */
    private boolean textToolFallback;

    LoopModelCaller(ModelClient client, ToolRegistry tools, LoopContextFitter fitter, Host host,
        AgentLoop.Pause retryPause) {
        this.client = client;
        this.tools = tools;
        this.fitter = fitter;
        this.host = host;
        this.retryPause = retryPause == null ? Thread::sleep : retryPause;
    }

    private boolean supportsTextToolFallback() {
        return client.profile() != null && client.profile().supportsTextToolFallback();
    }

    /** 新开一轮前把“纯文本/文本工具”这两个临时退路开关清零，免得影响下一轮。 */
    void beginRun() {
        textToolFallback = false;
        textOnlyModelFallback = false;
    }

    void setRetryBudget(RetryBudget budget) {
        this.retryBudget = Objects.requireNonNull(budget, "retry budget must not be null");
    }

    void setClocks(LongSupplier wallClock, LongSupplier monoClock) {
        this.wallClock = Objects.requireNonNull(wallClock, "wallClock must not be null");
        this.monoClock = Objects.requireNonNull(monoClock, "monoClock must not be null");
    }

    /** 发起一次模型请求（带全套自救循环）：只有拿回有效回复、用户取消或彻底救不回来时才返回/抛异常。 */
    ModelTurn call(List<Message> messages, Consumer<SessionEvent> events, LoopUsageTracker usage,
        RuntimeGuidance runtimeGuidance) {
        CallState state = new CallState(wallClock.getAsLong(), monoClock.getAsLong());
        while (true) {
            if (host.cancelled()) {
                return new ModelTurn(null, host.stopForCancellation(messages, events));
            }
            try {
                if (applySteering(messages, events, runtimeGuidance, state)) {
                    continue;
                }
                String policyGuidance = preparePolicyGuidance(messages);
                if (host.cancelled()) {
                    return new ModelTurn(null, host.stopForCancellation(messages, events));
                }
                if (textOnlyModelFallback) {
                    fitter.stripAllImagesForTextOnlyModel(messages);
                }
                List<Message> request = prepareModelRequest(messages, events, runtimeGuidance, policyGuidance, state);
                host.blockAssembler().onBeforeModelCall(events);
                usage.start(request, fitter.admissionLimit(), tools.definitions());
                ModelResponse response = streamModelResponse(request, events, state.timeoutScale);
                // 这次请求成功拿回结果了：用真实 token 校准本地估算、前推已缓存边界，再把重试计数和临时提醒都清掉。
                usage.finish(response);
                fitter.recordObservedUsage(usage.lastEstimatedInput(), response == null ? null : response.usage());
                fitter.markObserved(messages.size());
                retryBudget.reset();
                connectionFailures = 0;
                runtimeGuidance.clear();
                host.consumePhaseHintTurn();
                return new ModelTurn(response, null);
            } catch (ExecutionPolicy.Stop stop) {
                usage.abort();
                if (RunFailureCode.CONTEXT_TOO_LARGE.is(stop.code())) {
                    return new ModelTurn(null,
                        new AgentLoop.Result(stop.getMessage(), stop.code(), host.conversation(messages)));
                }
                throw stop;
            } catch (StreamRepeatException repeat) {
                usage.abort();
                handleStreamRepeat(events, runtimeGuidance, state);
            } catch (RuntimeException e) {
                usage.abort();
                ModelTurn stop = handleModelException(e, messages, events, runtimeGuidance, state);
                if (stop != null) {
                    return stop;
                }
            }
        }
    }

    private boolean applySteering(List<Message> messages, Consumer<SessionEvent> events,
        RuntimeGuidance runtimeGuidance, CallState state) {
        if (!host.applySteering(messages, events, host.pollPendingInput())) {
            return false;
        }
        runtimeGuidance.clear();
        state.retainedGuidance = null;
        return true;
    }

    /** 问一下执行策略：耗时和有效 token 预算还够不够（超了会直接抛 Stop 停掉），顺便拿回策略想提醒模型的话。 */
    private String preparePolicyGuidance(List<Message> messages) {
        ExecutionPolicy policy = host.executionPolicy();
        if (policy == null) {
            return null;
        }
        policy.beforeRequest(List.copyOf(messages));
        return policy.requestGuidance();
    }

    /** 真正拼出要发给模型的消息列表：顺手补齐悬空工具调用、算总大小，超了就先缩历史，还超就撤掉临时提醒再缩一次。 */
    private List<Message> prepareModelRequest(List<Message> messages, Consumer<SessionEvent> events,
        RuntimeGuidance runtimeGuidance, String policyGuidance, CallState state) {
        PlanGate planGate = host.planGate();
        if (!state.planRequestCounted) {
            state.planRequestCounted = true;
            planGate.observeModelRequest();
        }
        if (!host.planSnapshot().isEmpty()) {
            planGate.markPlanned();
        }
        String planReminder = planGate.takeReminder();
        if (planReminder != null) {
            runtimeGuidance.add(planReminder);
        }
        String effectivePolicy = state.overflowRetries > 0 ? null : policyGuidance;
        state.retainedGuidance = RuntimeGuidance.merge(state.retainedGuidance, runtimeGuidance.render(effectivePolicy));
        RequestBudget.closeDanglingToolCalls(messages);
        host.refreshTaskContext(messages);
        List<Message> request = host.requestMessages(messages, state.retainedGuidance);
        RequestBudget.Assessment admission = fitter.assessBudget(request);
        if (!admission.fits()) {
            fitter.fitHistoryToInputBudget(messages, events, state.retainedGuidance);
            request = host.requestMessages(messages, state.retainedGuidance);
            admission = fitter.assessBudget(request);
        }
        // 历史压完还是塞不下，就先把非必需的临时提醒和阶段提示撤掉再压一次，尽量保住用户的真实对话。
        if (!admission.fits() && (hasText(state.retainedGuidance) || host.hasPhaseHint())) {
            state.retainedGuidance = null;
            runtimeGuidance.clear();
            host.clearPhaseHint();
            fitter.fitHistoryToInputBudget(messages, events, null);
            request = host.requestMessages(messages, null);
            admission = fitter.assessBudget(request);
        }
        var finalAdmission = admission;
        Checks.isTrue(admission.fits(),
            () -> new ExecutionPolicy.Stop(RunFailureCode.CONTEXT_TOO_LARGE,
                "完整模型请求估算为 " + finalAdmission.estimatedInputTokens() + " token，安全输入预算为 " + finalAdmission.inputLimit()
                    + "；未发送请求。请缩小输入或拆分任务后继续。"));
        return request;
    }

    /** 真正发流式请求：必要时把工具塞进文本标签格式，同时边收正文和思考过程边查有没有逐行复读，一发现马上抛异常掐断。 */
    private ModelResponse streamModelResponse(List<Message> request, Consumer<SessionEvent> events,
        double timeoutScale) {
        StreamRepeatGuard repeatGuard = new StreamRepeatGuard();
        StreamRepeatGuard reasoningRepeatGuard = new StreamRepeatGuard();
        boolean useTextProtocol = textToolFallback && !tools.definitions().isEmpty();
        List<Message> effectiveMessages =
            useTextProtocol ? TextToolCallProtocol.adaptRequest(request, tools.definitions()) : request;
        List<ToolDefinition> effectiveTools = useTextProtocol ? List.of() : tools.definitions();
        Supplier<ModelResponse> call = () -> client.chat(effectiveMessages, effectiveTools,
            delta -> acceptLiveDelta(delta, repeatGuard, () -> host.blockAssembler().onTextDelta(delta, events)),
            delta -> acceptLiveDelta(delta, reasoningRepeatGuard,
                () -> host.blockAssembler().onReasoningDelta(delta, events)));
        ModelResponse raw = timeoutScale > 1.0 ? ModelRequestScope.withTimeoutScale(timeoutScale, call) : call.get();
        return useTextProtocol ? TextToolCallProtocol.parseResponse(raw, tools.definitions()) : raw;
    }

    private static void acceptLiveDelta(String delta, StreamRepeatGuard guard, Runnable forward) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        Checks.isTrue(guard.accept(delta) <= 0, StreamRepeatException::new);
        try {
            forward.run();
        } catch (RuntimeException ignored) {
            // 块/推理预览失败不影响这一次模型请求
        }
    }

    /** 模型复读被掐断后的处理：先清中断标记、通知前端丢掉刚才半截草稿，连着复读 2 次就直接停，否则加句提醒重来。 */
    private void handleStreamRepeat(Consumer<SessionEvent> events, RuntimeGuidance runtimeGuidance, CallState state) {
        Thread.interrupted();
        state.repeatAborts++;
        host.blockAssembler().onRetryOrAbort(events);
        Checks.isTrue(state.repeatAborts < MAX_REPEAT_ABORTS,
            () -> new ExecutionPolicy.Stop(RunFailureCode.MODEL_REPEATED,
                "模型连续 " + state.repeatAborts + " 次陷入逐行重复，已中止本轮生成；已有进度已保存。可以继续执行，或把问题拆小后重新发送。"));
        runtimeGuidance.add(REPEAT_GUIDANCE);
        events.accept(new RunContinued(1, 1, "模型输出陷入逐行重复，已中止本次生成并重试"));
    }

    /** 所有模型调用异常都在这里分流：按先处理取消/协议兼容、再处理超长/坏图/坏 JSON、最后走重试和切备用模型的顺序来。 */
    private ModelTurn handleModelException(RuntimeException e, List<Message> messages, Consumer<SessionEvent> events,
        RuntimeGuidance runtimeGuidance, CallState state) {
        if (e instanceof RequestBudget.BudgetExceeded) {
            return new ModelTurn(null, new AgentLoop.Result(e.getMessage(), RunFailureCode.CONTEXT_TOO_LARGE.name(),
                host.conversation(messages)));
        }
        Thread.interrupted();
        if (host.cancelled()) {
            return new ModelTurn(null, host.stopForCancellation(messages, events));
        }
        if (client.disableRejectedNativeTools(e)) {
            events.accept(new RunContinued(1, 1, "服务端拒绝原生工具，已自动恢复 Pilot 工具继续当前任务"));
            return null;
        }
        if (supportsTextToolFallback() && !textToolFallback && !tools.definitions().isEmpty()
            && ModelFailureSignals.unsupportedToolCalling(e)) {
            textToolFallback = true;
            host.blockAssembler().onRetryOrAbort(events);
            events.accept(new RunContinued(1, 1, "当前通用模型端点不支持原生工具调用，已自动切换文本工具协议继续"));
            return null;
        }
        ModelFailureKind kind = ModelRetryPolicy.classify(e, client.profile());
        if (kind == ModelFailureKind.CONTEXT_OVERFLOW) {
            return handleContextOverflow(messages, events, runtimeGuidance, state);
        }
        if (kind == ModelFailureKind.INVALID_IMAGE) {
            return handleInvalidImage(e, messages, events, state);
        }
        if (kind == ModelFailureKind.MALFORMED_TOOL_CALL) {
            handleMalformedToolCall(e, events, runtimeGuidance, state);
            return null;
        }
        // 没点取消却收到中断（比如底层连接被掐），当作临时错误走重试，别直接判死刑。
        if (kind == ModelFailureKind.INTERRUPTED) {
            kind = ModelFailureKind.TRANSIENT;
        }
        return handleRetryableOrFailover(e, kind, messages, events, runtimeGuidance, state);
    }

    /** 决定是直接切备用模型、等一会儿重试还是彻底报错；主模型重连一次还失败就会提前尝试切备用模型，超时失败则把超时放宽 1.5 倍。 */
    private ModelTurn handleRetryableOrFailover(RuntimeException e, ModelFailureKind kind, List<Message> messages,
        Consumer<SessionEvent> events, RuntimeGuidance runtimeGuidance, CallState state) {
        String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (!kind.retryable()) {
            if (tryFailover(e, events)) {
                state.attempt = 0;
                return null;
            }
            throw new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR, "模型调用失败：" + Texts.oneLine(reason, 300));
        }
        if (state.attempt >= 1 && tryFailover(e, events)) {
            state.attempt = 0;
            return null;
        }
        boolean wokeFromSleep = compensateWakeupIfDetected(state.clockMark, -1L, events);
        RetryBudget.Decision decision;
        try {
            decision = nextRetryDecision(e, reason, wokeFromSleep);
        } catch (ExecutionPolicy.Stop stop) {
            if (tryFailover(e, events)) {
                state.attempt = 0;
                return null;
            }
            // 网络出错就算重试次数用完也不算永久失败：标成 MODEL_NETWORK，外层服务看到后会按“网络恢复自动续跑”接手。
            throw kind == ModelFailureKind.NETWORK
                ? new ExecutionPolicy.Stop(RunFailureCode.MODEL_NETWORK, stop.getMessage()) : stop;
        }
        state.attempt = decision.attempt();
        if (!state.timeoutRelaxed && isTimeoutFailure(e)) {
            state.timeoutRelaxed = true;
            state.timeoutScale = TIMEOUT_RETRY_SCALE;
        }
        events.accept(new RunRetrying(state.attempt, decision.delayMs(), Texts.oneLine(reason, 300),
            decision.elapsedMs(), decision.remainingMs(), retryBudget.maxAttempts()));
        host.blockAssembler().onRetryOrAbort(events);
        boolean cooldown = wokeFromSleep || ModelRetryPolicy.retryAfterMs(e) > 0
            || ModelRetryPolicy.tierOf(e) == RetryBudget.Tier.RATE_LIMIT;
        if (!pause(decision.delayMs(), state.clockMark, events, cooldown,
            () -> applySteering(messages, events, runtimeGuidance, state))) {
            return new ModelTurn(null, host.stopForCancellation(messages, events));
        }
        return null;
    }

    /** 服务端嫌上下文太长：清掉非必要临时提醒与阶段提示，先按常规预算缩，缩不动再强压到 70%，最多救 2 次；还是塞不下就告诉用户缩输入。 */
    private ModelTurn handleContextOverflow(List<Message> messages, Consumer<SessionEvent> events,
        RuntimeGuidance runtimeGuidance, CallState state) {
        state.overflowRetries++;
        boolean droppedGuidance =
            hasText(state.retainedGuidance) || hasText(runtimeGuidance.render(null)) || host.hasPhaseHint();
        state.retainedGuidance = null;
        runtimeGuidance.clear();
        host.clearPhaseHint();
        if (state.overflowRetries > 2) {
            return new ModelTurn(null, new AgentLoop.Result("模型服务端连续拒绝了超长输入。已多次收缩历史，仍然放不下。请缩小输入或拆分任务后继续。",
                RunFailureCode.CONTEXT_TOO_LARGE.name(), host.conversation(messages)));
        }
        int beforeChars = ContextCompactor.totalChars(messages);
        fitter.fitHistoryToInputBudget(messages, events, null);
        boolean shrunk = ContextCompactor.totalChars(messages) < beforeChars;
        if (!shrunk) {
            shrunk = fitter.forceShrinkForServerOverflow(messages, events);
        }
        if (!shrunk && !droppedGuidance) {
            return new ModelTurn(null, new AgentLoop.Result("模型服务端拒绝了超长输入，但历史已没有可以再收缩的记录。请缩小输入或拆分任务后继续。",
                RunFailureCode.CONTEXT_TOO_LARGE.name(), host.conversation(messages)));
        }
        events.accept(new RunContinued(state.overflowRetries, 2, "模型服务端提示上下文超限，已收缩历史并自动重试"));
        return null;
    }

    /** 接口拒收图片：如果是纯文本模型压根不认图，就把所有图换成路径文字；如果是单张图坏了，第一次精准抠坏图，第二次全清。 */
    private ModelTurn handleInvalidImage(RuntimeException e, List<Message> messages, Consumer<SessionEvent> events,
        CallState state) {
        state.invalidImageRetries++;
        String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (ModelFailureSignals.unsupportedImageInput(400, reason)) {
            textOnlyModelFallback = true;
            if (state.invalidImageRetries > MAX_INVALID_IMAGE_RETRIES
                || !fitter.stripAllImagesForTextOnlyModel(messages)) {
                throw new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR, "模型调用失败：" + Texts.oneLine(reason, 300));
            }
            host.blockAssembler().onRetryOrAbort(events);
            events.accept(
                new RunContinued(state.invalidImageRetries, MAX_INVALID_IMAGE_RETRIES, "当前模型不支持图片输入，已自动降级为纯文本模式并继续"));
            return null;
        }
        boolean stripAll = state.invalidImageRetries >= MAX_INVALID_IMAGE_RETRIES;
        if (state.invalidImageRetries > MAX_INVALID_IMAGE_RETRIES
            || !fitter.stripRejectedImagesForServerError(messages, reason, stripAll)) {
            throw new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR, "模型调用失败：" + Texts.oneLine(reason, 300));
        }
        host.blockAssembler().onRetryOrAbort(events);
        events.accept(
            new RunContinued(state.invalidImageRetries, MAX_INVALID_IMAGE_RETRIES, "模型接口无法解码请求中的图片，已自动移除损坏图片并继续"));
        return null;
    }

    /** 模型吐的工具参数 JSON 坏了：记下错误摘要让它重写合法 JSON；通用模型连坏 2 次直接切文本工具格式试试。 */
    private void handleMalformedToolCall(RuntimeException error, Consumer<SessionEvent> events,
        RuntimeGuidance runtimeGuidance, CallState state) {
        state.malformedToolRetries++;
        host.blockAssembler().onRetryOrAbort(events);
        if (supportsTextToolFallback() && !textToolFallback && state.malformedToolRetries >= 2
            && !tools.definitions().isEmpty()) {
            textToolFallback = true;
            events.accept(
                new RunContinued(state.malformedToolRetries, MAX_MALFORMED_TOOL_RETRIES, "通用模型连续工具调用格式异常，已切换文本工具协议重试"));
            return;
        }
        Checks.isTrue(state.malformedToolRetries <= MAX_MALFORMED_TOOL_RETRIES,
            () -> new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR,
                "模型连续 " + state.malformedToolRetries + " 次返回非法工具调用参数 JSON，已停止重试；进度和对话已保存，可继续执行。"));
        String detail = error == null || error.getMessage() == null ? "" : Texts.oneLine(error.getMessage(), 180);
        runtimeGuidance.add(detail.isBlank() ? MALFORMED_TOOL_GUIDANCE : MALFORMED_TOOL_GUIDANCE + " 错误摘要：" + detail);
        events
            .accept(new RunContinued(state.malformedToolRetries, MAX_MALFORMED_TOOL_RETRIES, "工具调用参数 JSON 非法，已提示模型重发"));
    }

    /** 尝试切到下一个备用模型预设；切成功后重置重试计时、断连次数和兼容退路，给新模型一次全新机会。 */
    private boolean tryFailover(Throwable failure, Consumer<SessionEvent> events) {
        String switched = client.failover(failure);
        if (!hasText(switched)) {
            return false;
        }
        retryBudget.reset();
        connectionFailures = 0;
        textOnlyModelFallback = false;
        textToolFallback = false;
        host.blockAssembler().onRetryOrAbort(events);
        events.accept(new RunContinued(1, 1, "主模型不可用，已自动切换备用预设：" + switched));
        return true;
    }

    /** 算下次重试等多久，顺便拦住连续断连（3 次连不上就不硬耗等待时间）；刚从休眠醒来时至少等 2 秒让网络连稳。 */
    private RetryBudget.Decision nextRetryDecision(RuntimeException error, String reason, boolean wokeFromSleep) {
        if (!wokeFromSleep) {
            connectionFailures = ModelRetryPolicy.connectionLost(reason) ? connectionFailures + 1 : 0;
            Checks.isTrue(connectionFailures < ModelRetryPolicy.CONNECTION_BREAKER_FAILURES,
                () -> new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR, "同一端点连续 " + connectionFailures
                    + " 次连接级失败（handshake / EOF / connection reset），已停止重试；进度和对话已保存，可继续执行。"));
        }
        RetryBudget.Tier tier = ModelRetryPolicy.tierOf(error);
        long hintMs = ModelRetryPolicy.retryAfterMs(error);
        if (wokeFromSleep) {
            hintMs = Math.max(hintMs, WAKEUP_RECONNECT_DELAY_MS);
        }
        RetryBudget.Decision decision = retryBudget.afterFailure(reason, tier, hintMs);
        Checks.isTrue(decision.retry(), () -> new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR, "模型调用重试已停止："
            + decision.reason() + "。已等待 " + Math.max(0, decision.elapsedMs() / 1000) + " 秒，进度与对话已保存；确认模型服务恢复后可继续执行。"));
        return decision;
    }

    private long detectSleepWakeup(long[] clockMark, long expectedMs) {
        long nowWall = wallClock.getAsLong();
        long nowMono = monoClock.getAsLong();
        long wallDelta = Math.max(0L, nowWall - clockMark[0]);
        long monoDelta = Math.max(0L, (nowMono - clockMark[1]) / NANOS_PER_MS);
        clockMark[0] = nowWall;
        clockMark[1] = nowMono;
        long clockSkew = wallDelta - monoDelta;
        if (clockSkew >= SLEEP_JUMP_THRESHOLD_MS) {
            return clockSkew;
        }
        if (expectedMs >= 0L && wallDelta - expectedMs >= SLEEP_JUMP_THRESHOLD_MS) {
            return wallDelta - expectedMs;
        }
        return 0L;
    }

    /** 对比系统墙钟和程序单调钟发现电脑刚从休眠醒来时，把休眠时间从重试超时里扣掉并清零断连计数，防开盖就误判超时。 */
    private boolean compensateWakeupIfDetected(long[] clockMark, long expectedMs, Consumer<SessionEvent> events) {
        long sleptMs = detectSleepWakeup(clockMark, expectedMs);
        if (sleptMs <= 0L) {
            return false;
        }
        retryBudget.compensateSleep(sleptMs);
        connectionFailures = 0;
        events.accept(new RunContinued(1, 1, "检测到系统休眠唤醒（约 " + Math.max(1L, sleptMs / 1_000L) + " 秒），已重置重试计时并自动重连续跑"));
        return true;
    }

    /** 分段睡完重试等待时间：没在服务端强制冷却期时，收到用户插话或刚睡醒都可以提前结束等待立刻重发。 */
    private boolean pause(long delayMs, long[] clockMark, Consumer<SessionEvent> events, boolean cooldown,
        BooleanSupplier steering) {
        long waited = 0;
        long started = clockMark[0];
        while (waited < delayMs) {
            if (host.cancelled()) {
                return false;
            }
            // 用户插话了就先把新要求塞进历史；如果服务端还在限流冷却或刚睡醒，先忍着别抢跑，等够时间再发。
            if (steering.getAsBoolean() && !cooldown) {
                return !host.cancelled();
            }
            long slice = Math.min(RETRY_SLICE_MS, delayMs - waited);
            try {
                retryPause.await(slice);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            waited += slice;
            if (compensateWakeupIfDetected(clockMark, slice, events)) {
                if (!cooldown) {
                    return !host.cancelled();
                }
                waited = Math.max(waited, clockMark[0] - started);
            }
        }
        return !host.cancelled();
    }

    private static boolean isTimeoutFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
                return true;
            }
            String msg = cause.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("超时") || lower.contains("timeout") || lower.contains("timed out")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static final class StreamRepeatException extends RuntimeException {
        StreamRepeatException() {
            super("模型输出逐行重复", null, false, false);
        }
    }

    private static final class CallState {
        private int attempt;
        private int repeatAborts;
        private int overflowRetries;
        private int invalidImageRetries;
        private int malformedToolRetries;
        private boolean planRequestCounted;
        private boolean timeoutRelaxed;
        private double timeoutScale = 1.0;
        private String retainedGuidance;
        private final long[] clockMark;

        private CallState(long wallMs, long monoNanos) {
            this.clockMark = new long[] {wallMs, monoNanos};
        }
    }
}
