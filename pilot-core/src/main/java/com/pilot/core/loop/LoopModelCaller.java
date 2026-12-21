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
 * 封装单步模型调用的请求装配、流式复读熔断、超窗自救、非法工具 JSON 纠偏、备用预设故障转移、
 * 重试退避与系统休眠唤醒补偿，将底层弹性 RPC 状态机从 {@link AgentLoop} 主循环剥离。
 */
final class LoopModelCaller {
    /** 等待重试时拆成小段，取消能在这段时间内停下来。 */
    private static final long RETRY_SLICE_MS = 250L;
    /** 同一轮里允许因复读中止并重试的次数；第二次仍然复读说明不是偶发抖动。 */
    private static final int MAX_REPEAT_ABORTS = 2;
    /** 同一请求里允许模型因非法工具调用 JSON 纠偏重试的最大次数。 */
    private static final int MAX_MALFORMED_TOOL_RETRIES = 3;
    /** 同一请求里因损坏图片被模型接口 HTTP 400 拒绝后，自动剥离并重试的最大次数。 */
    private static final int MAX_INVALID_IMAGE_RETRIES = 2;
    /** 墙钟与单调钟（或预期休眠片）差值达到此阈值时判定发生系统休眠唤醒。 */
    private static final long SLEEP_JUMP_THRESHOLD_MS = 15_000L;
    /** 系统休眠唤醒后给网络接口重新关联（Wi-Fi/DHCP/DNS）的最小稳定等待。 */
    private static final long WAKEUP_RECONNECT_DELAY_MS = 2_000L;
    /** 超时重试时单次自适应放宽倍率（上限在传输层封顶至总超时）。 */
    private static final double TIMEOUT_RETRY_SCALE = 1.5;
    private static final long NANOS_PER_MS = 1_000_000L;
    private static final String REPEAT_GUIDANCE = "上一次回复陷入逐行重复（同一行连续出现多次），已中止。请重新组织答案：不要重复相同句子或列表项，直接推进未完成的部分。";
    private static final String MALFORMED_TOOL_GUIDANCE =
        "上一次响应的工具调用参数不是合法 JSON，本次调用未执行。请重新输出严格合法的 JSON 对象参数（注意转义双引号与换行），或将较大补丁拆小后分次提交。";

    record ModelTurn(ModelResponse response, AgentLoop.Result stop) {
    }

    /** 与 {@link AgentLoop} 交互的窄回调边界，避免双向字段耦合。 */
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
    /** 同一端点连续连接级失败的次数；成功一次就清零，避免跨故障累积。 */
    private int connectionFailures;
    /** 当前运行已确认所选模型不支持视觉输入时，后续轮次提前剥离图片附件并保留路径引用。 */
    private boolean textOnlyModelFallback;
    /** 当前通用模型端点已切换为文本标签工具协议降级。 */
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

    /** 重置仅作用于单次运行的降级开关，避免通用模型文本工具协议跨轮污染。 */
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

    private String preparePolicyGuidance(List<Message> messages) {
        ExecutionPolicy policy = host.executionPolicy();
        if (policy == null) {
            return null;
        }
        policy.beforeRequest(List.copyOf(messages));
        return policy.requestGuidance();
    }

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
        state.retainedGuidance = RuntimeGuidance.merge(state.retainedGuidance, runtimeGuidance.render(policyGuidance));
        RequestBudget.closeDanglingToolCalls(messages);
        host.refreshTaskContext(messages);
        List<Message> request = host.requestMessages(messages, state.retainedGuidance);
        RequestBudget.Assessment admission = fitter.assessBudget(request);
        if (!admission.fits()) {
            fitter.fitHistoryToInputBudget(messages, events, state.retainedGuidance);
            request = host.requestMessages(messages, state.retainedGuidance);
            admission = fitter.assessBudget(request);
        }
        if (!admission.fits() && (hasText(state.retainedGuidance) || host.hasPhaseHint())) {
            state.retainedGuidance = null;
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

    private ModelResponse streamModelResponse(List<Message> request, Consumer<SessionEvent> events,
        double timeoutScale) {
        StreamRepeatGuard repeatGuard = new StreamRepeatGuard();
        StreamRepeatGuard reasoningRepeatGuard = new StreamRepeatGuard();
        boolean useTextProtocol = textToolFallback && !tools.definitions().isEmpty();
        List<Message> effectiveMessages =
            useTextProtocol ? TextToolCallProtocol.adaptRequest(request, tools.definitions()) : request;
        List<ToolDefinition> effectiveTools = useTextProtocol ? List.of() : tools.definitions();
        Supplier<ModelResponse> call = () -> client.chat(effectiveMessages, effectiveTools, delta -> {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            int repeated = repeatGuard.accept(delta);
            Checks.isTrue(repeated <= 0, StreamRepeatException::new);
            forwardLiveText(delta, events);
        }, delta -> {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            int repeated = reasoningRepeatGuard.accept(delta);
            Checks.isTrue(repeated <= 0, StreamRepeatException::new);
            forwardLiveReasoning(delta, events);
        });
        ModelResponse raw = timeoutScale > 1.0 ? ModelRequestScope.withTimeoutScale(timeoutScale, call) : call.get();
        if (useTextProtocol) {
            return TextToolCallProtocol.parseResponse(raw, tools.definitions());
        }
        return raw;
    }

    private void forwardLiveText(String delta, Consumer<SessionEvent> events) {
        try {
            host.blockAssembler().onTextDelta(delta, events);
        } catch (RuntimeException ignored) {
            // 块预览失败不影响这一次模型请求
        }
    }

    private void forwardLiveReasoning(String delta, Consumer<SessionEvent> events) {
        try {
            host.blockAssembler().onReasoningDelta(delta, events);
        } catch (RuntimeException ignored) {
            // 推理块预览失败不影响这一次模型请求
        }
    }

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
            return handleContextOverflow(messages, events, state);
        }
        if (kind == ModelFailureKind.INVALID_IMAGE) {
            return handleInvalidImage(e, messages, events, state);
        }
        if (kind == ModelFailureKind.MALFORMED_TOOL_CALL) {
            handleMalformedToolCall(e, events, runtimeGuidance, state);
            return null;
        }
        if (kind == ModelFailureKind.INTERRUPTED) {
            kind = ModelFailureKind.TRANSIENT;
        }
        return handleRetryableOrFailover(e, kind, messages, events, runtimeGuidance, state);
    }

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
            // 网络类失败重试到熔断也不是永久错误：记 MODEL_NETWORK，服务层会按「可重连续跑」接手，
            // 而不是让用户看到一条失败后只能手动点继续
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

    private ModelTurn handleContextOverflow(List<Message> messages, Consumer<SessionEvent> events, CallState state) {
        state.overflowRetries++;
        state.retainedGuidance = null;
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
        if (!shrunk) {
            return new ModelTurn(null, new AgentLoop.Result("模型服务端拒绝了超长输入，但历史已没有可以再收缩的记录。请缩小输入或拆分任务后继续。",
                RunFailureCode.CONTEXT_TOO_LARGE.name(), host.conversation(messages)));
        }
        events.accept(new RunContinued(state.overflowRetries, 2, "模型服务端提示上下文超限，已收缩历史并自动重试"));
        return null;
    }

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

    private boolean pause(long delayMs, long[] clockMark, Consumer<SessionEvent> events, boolean cooldown,
        BooleanSupplier steering) {
        long waited = 0;
        long started = clockMark[0];
        while (waited < delayMs) {
            if (host.cancelled()) {
                return false;
            }
            // 收到纠偏立即更新任务。服务端仍在冷却时先保留输入，避免抢在允许时间前发下一次请求。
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
