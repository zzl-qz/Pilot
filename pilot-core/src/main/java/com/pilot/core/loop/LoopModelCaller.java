package com.pilot.core.loop;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.model.TextToolCallProtocol;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.kit.util.Checks;

/**
 * 单次模型请求调度器：负责检查取消与预算、组装并裁剪上下文窗口、执行流式调用与复读守卫，
 * 并将异常分流、协议降级与退避重试委托给 {@link LoopModelRecovery}
 */
class LoopModelCaller {

    /**
     * 单次模型调用返回：正常响应与提前终止结果二者互斥
     */
    record ModelTurn(ModelResponse response, AgentLoop.Result stop) {
    }

    /**
     * 主循环暴露给模型调用层的最小宿主机回调集合
     */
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

    private final ModelClient client; // 模型客户端
    private final ToolRegistry tools; // 当前可用工具注册表
    private final LoopContextFitter fitter; // 上下文窗口裁剪器
    private final Host host; // 主循环回调适配器
    private final LoopModelRecovery recovery; // 异常分流、退避重试与备用切换协作者

    // 创建模型请求调度器并装配对应的异常恢复协作者
    LoopModelCaller(ModelClient client, ToolRegistry tools, LoopContextFitter fitter, Host host,
        AgentLoop.Pause retryPause) {
        this.client = client;
        this.tools = tools;
        this.fitter = fitter;
        this.host = host;
        this.recovery = new LoopModelRecovery(client, tools, fitter, host, retryPause);
    }

    /**
     * 新一轮运行前重置纯文本与文本工具协议降级开关
     */
    void beginRun() {
        recovery.beginRun();
    }

    void setRetryBudget(RetryBudget budget) {
        recovery.setRetryBudget(budget);
    }

    void setClocks(LongSupplier wallClock, LongSupplier monoClock) {
        recovery.setClocks(wallClock, monoClock);
    }

    /**
     * 发起带完整自救循环的模型调用：返回有效响应、提前停止结果或抛出不可恢复的 {@link ExecutionPolicy.Stop}
     */
    ModelTurn call(List<Message> messages, Consumer<SessionEvent> events, LoopUsageTracker usage,
        RuntimeGuidance runtimeGuidance) {
        LoopModelCallState state = new LoopModelCallState(recovery.wallNow(), recovery.monoNow());
        while (true) {
            if (host.cancelled()) return new ModelTurn(null, host.stopForCancellation(messages, events));
            ModelTurn turn = attemptCall(messages, events, usage, runtimeGuidance, state);
            if (turn != null) return turn;
        }
    }

    // 执行单次调用尝试：返回非空表示结束本步（拿到响应或停机），返回 null 表示已处理自救需再试一轮
    private ModelTurn attemptCall(List<Message> messages, Consumer<SessionEvent> events, LoopUsageTracker usage,
        RuntimeGuidance runtimeGuidance, LoopModelCallState state) {
        try {
            // 先吸收用户插话和执行策略引导，再按需剥离纯文本模型不认的图片并拼装最终请求
            if (recovery.applySteering(messages, events, runtimeGuidance, state)) return null;
            String policyGuidance = preparePolicyGuidance(messages);
            if (host.cancelled()) return new ModelTurn(null, host.stopForCancellation(messages, events));
            if (recovery.isTextOnlyModelFallback()) fitter.stripAllImagesForTextOnlyModel(messages);
            List<Message> request = prepareModelRequest(messages, events, runtimeGuidance, policyGuidance, state);
            host.blockAssembler().onBeforeModelCall(events);
            usage.start(request, fitter.admissionLimit(), tools.definitions());
            ModelResponse response = streamModelResponse(request, events, state.getTimeoutScale());
            // 请求成功后校准真实用量、推进缓存边界并清理本轮重试状态与临时引导
            usage.finish(response);
            fitter.recordObservedUsage(usage.lastEstimatedInput(), response == null ? null : response.usage());
            fitter.markObserved(messages.size());
            recovery.onCallSucceeded();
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
        } catch (LoopModelCallState.StreamRepeatException repeat) {
            usage.abort();
            recovery.handleStreamRepeat(events, runtimeGuidance, state);
            return null;
        } catch (RuntimeException e) {
            usage.abort();
            return recovery.handleException(e, messages, events, runtimeGuidance, state);
        }
    }

    // 发请求前先让执行策略过目历史并产出本步引导（如预算将尽或质量提醒）
    private String preparePolicyGuidance(List<Message> messages) {
        ExecutionPolicy policy = host.executionPolicy();
        if (policy == null) {
            return null;
        }
        policy.beforeRequest(List.copyOf(messages));
        return policy.requestGuidance();
    }

    /**
     * 拼装待发请求：补齐悬空工具调用、评估输入预算，超限时先压缩历史，仍超限则撤除临时提醒与阶段提示再试一次
     */
    private List<Message> prepareModelRequest(List<Message> messages, Consumer<SessionEvent> events,
        RuntimeGuidance runtimeGuidance, String policyGuidance, LoopModelCallState state) {
        PlanGate planGate = host.planGate();
        if (!state.isPlanRequestCounted()) {
            state.setPlanRequestCounted(true);
            planGate.observeModelRequest();
        }
        if (!host.planSnapshot().isEmpty()) {
            planGate.markPlanned();
        }
        String planReminder = planGate.takeReminder();
        if (planReminder != null) {
            runtimeGuidance.add(planReminder);
        }
        String effectivePolicy = state.getOverflowRetries() > 0 ? null : policyGuidance;
        state.setRetainedGuidance(
            RuntimeGuidance.merge(state.getRetainedGuidance(), runtimeGuidance.render(effectivePolicy)));
        RequestBudget.closeDanglingToolCalls(messages);
        host.refreshTaskContext(messages);
        List<Message> request = host.requestMessages(messages, state.getRetainedGuidance());
        RequestBudget.Assessment admission = fitter.assessBudget(request);
        if (admission.fits()) return request;
        fitter.fitHistoryToInputBudget(messages, events, state.getRetainedGuidance());
        request = host.requestMessages(messages, state.getRetainedGuidance());
        admission = fitter.assessBudget(request);
        if (admission.fits()) return request;
        // 压缩历史后仍超预算时撤除临时提示与阶段引导，优先保住用户真实对话
        if (LoopModelRecovery.hasText(state.getRetainedGuidance()) || host.hasPhaseHint()) {
            request = refitWithoutTransientGuidance(messages, events, runtimeGuidance, state);
            admission = fitter.assessBudget(request);
        }
        RequestBudget.Assessment finalAdmission = admission;
        Checks.isTrue(admission.fits(),
            () -> new ExecutionPolicy.Stop(RunFailureCode.CONTEXT_TOO_LARGE,
                "完整模型请求估算为 " + finalAdmission.estimatedInputTokens() + " token，安全输入预算为 " + finalAdmission.inputLimit()
                    + "；未发送请求。请缩小输入或拆分任务后继续。"));
        return request;
    }

    // 清掉临时提醒和阶段提示后重新压缩并重装请求，给真实对话腾地方
    private List<Message> refitWithoutTransientGuidance(List<Message> messages, Consumer<SessionEvent> events,
        RuntimeGuidance runtimeGuidance, LoopModelCallState state) {
        state.setRetainedGuidance(null);
        runtimeGuidance.clear();
        host.clearPhaseHint();
        fitter.fitHistoryToInputBudget(messages, events, null);
        return host.requestMessages(messages, null);
    }

    /**
     * 发送流式请求并实时检测正文与思考过程的逐行复读；必要时应用文本工具调用协议适配
     */
    private ModelResponse streamModelResponse(List<Message> request, Consumer<SessionEvent> events,
        double timeoutScale) {
        // 正文和思考链各自挂独立的复读守卫；端点不支持原生工具时改走文本工具调用协议适配
        StreamRepeatGuard repeatGuard = new StreamRepeatGuard();
        StreamRepeatGuard reasoningRepeatGuard = new StreamRepeatGuard();
        boolean useTextProtocol = recovery.isTextToolFallback() && !tools.definitions().isEmpty();
        List<Message> effectiveMessages =
            useTextProtocol ? TextToolCallProtocol.adaptRequest(request, tools.definitions()) : request;
        List<ToolDefinition> effectiveTools = useTextProtocol ? List.of() : tools.definitions();

        // 首次超时重试时会带 timeoutScale > 1.0 放宽单次 HTTP 超时，文本协议返回后再解析出工具调用
        Supplier<ModelResponse> call = () -> client.chat(effectiveMessages, effectiveTools,
            delta -> acceptLiveDelta(delta, repeatGuard, () -> host.blockAssembler().onTextDelta(delta, events)),
            delta -> acceptLiveDelta(delta, reasoningRepeatGuard,
                () -> host.blockAssembler().onReasoningDelta(delta, events)));
        ModelResponse raw = timeoutScale > 1.0 ? ModelRequestScope.withTimeoutScale(timeoutScale, call) : call.get();
        return useTextProtocol ? TextToolCallProtocol.parseResponse(raw, tools.definitions()) : raw;
    }

    // 处理单段流式增量：先过复读守卫（命中立刻抛中断信号停流），再安全转发给预览块装配器
    private static void acceptLiveDelta(String delta, StreamRepeatGuard guard, Runnable forward) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        Checks.isTrue(guard.accept(delta) <= 0, LoopModelCallState.StreamRepeatException::new);
        try {
            forward.run();
        } catch (RuntimeException ignored) {
            // 预览块装配异常不影响本次模型请求
        }
    }
}
