package com.pilot.core.loop;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunRetrying;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelFailureSignals;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 模型请求失败分流、协议降级、休眠唤醒补偿与备用预设切换协作者
 */
class LoopModelRecovery {

    private static final long RETRY_SLICE_MS = 250L; // 重试等待分段步长，保证取消与插话快速响应
    private static final int MAX_REPEAT_ABORTS = 2; // 同轮因流式复读中止重来的最大次数
    private static final int MAX_MALFORMED_TOOL_RETRIES = 3; // 工具参数 JSON 非法最多提示重试次数
    private static final int MAX_INVALID_IMAGE_RETRIES = 2; // 图片解码失败自动移除重试上限
    private static final long SLEEP_JUMP_THRESHOLD_MS = 15_000L; // 墙钟相对单调钟跳变阈值，用于识别系统休眠唤醒
    private static final long WAKEUP_RECONNECT_DELAY_MS = 2_000L; // 休眠刚唤醒时的网络稳定等待下限
    private static final double TIMEOUT_RETRY_SCALE = 1.5; // 首次超时重试时放宽请求的超时倍率
    private static final long NANOS_PER_MS = 1_000_000L; // 毫秒与纳秒换算常量
    private static final String REPEAT_GUIDANCE =
        "上一次回复陷入逐行重复（同一行连续出现多次），已中止。请重新组织答案：不要重复相同句子或列表项，直接推进未完成的部分。";
    private static final String MALFORMED_TOOL_GUIDANCE =
        "上一次响应的工具调用参数不是合法 JSON，本次调用未执行。请重新输出严格合法的 JSON 对象参数（注意转义双引号与换行），或将较大补丁拆小后分次提交。";

    private final ModelClient client; // 模型调用客户端
    private final ToolRegistry tools; // 工具注册表
    private final LoopContextFitter fitter; // 上下文裁剪与图片剥离器
    private final LoopModelCaller.Host host; // 主循环宿主机回调
    private final AgentLoop.Pause retryPause; // 重试等待实现（测试可注入即时返回）
    private RetryBudget retryBudget = RetryBudget.fromSystemProperties(); // 指数退避与熔断预算
    private LongSupplier wallClock = System::currentTimeMillis; // 系统墙钟
    private LongSupplier monoClock = System::nanoTime; // 单调时钟
    private int connectionFailures; // 同一端点连续连接级失败计数
    @Getter
    private boolean textOnlyModelFallback; // 模型不支持视觉输入时的纯文本降级开关
    @Getter
    private boolean textToolFallback; // 端点不支持原生工具调用时的文本协议降级开关

    // 构造恢复协作者，默认用 Thread::sleep 执行退避等待（单测可注入假停顿）
    LoopModelRecovery(ModelClient client, ToolRegistry tools, LoopContextFitter fitter, LoopModelCaller.Host host,
        AgentLoop.Pause retryPause) {
        this.client = client;
        this.tools = tools;
        this.fitter = fitter;
        this.host = host;
        this.retryPause = retryPause == null ? Thread::sleep : retryPause;
    }

    /**
     * 新一轮运行开始时清零临时协议降级开关，避免跨轮污染
     */
    void beginRun() {
        textToolFallback = false;
        textOnlyModelFallback = false;
    }

    /**
     * 单次模型调用成功后重置重试预算与连续断连计数
     */
    void onCallSucceeded() {
        retryBudget.reset();
        connectionFailures = 0;
    }

    void setRetryBudget(RetryBudget budget) {
        this.retryBudget = Checks.isNotNull(budget, "重试预算不能为空");
    }

    void setClocks(LongSupplier wallClock, LongSupplier monoClock) {
        this.wallClock = Checks.isNotNull(wallClock, "墙钟提供者不能为空");
        this.monoClock = Checks.isNotNull(monoClock, "单调钟提供者不能为空");
    }

    long wallNow() {
        return wallClock.getAsLong();
    }

    long monoNow() {
        return monoClock.getAsLong();
    }

    // 消费待处理的用户插话并清掉过时的临时引导，返回 true 表示插话已并入历史需重装请求
    boolean applySteering(List<Message> messages, Consumer<SessionEvent> events, RuntimeGuidance runtimeGuidance,
        LoopModelCallState state) {
        if (!host.applySteering(messages, events, host.pollPendingInput())) {
            return false;
        }
        runtimeGuidance.clear();
        state.setRetainedGuidance(null);
        return true;
    }

    /**
     * 处理流式复读中止：清理中断标记、撤回预览草稿，连续复读达上限时停机，否则注入提醒重发
     */
    void handleStreamRepeat(Consumer<SessionEvent> events, RuntimeGuidance runtimeGuidance, LoopModelCallState state) {
        Thread.interrupted();
        int repeatAborts = state.incrementRepeatAborts();
        host.blockAssembler().onRetryOrAbort(events);
        Checks.isTrue(repeatAborts < MAX_REPEAT_ABORTS,
            () -> new ExecutionPolicy.Stop(RunFailureCode.MODEL_REPEATED,
                "模型连续 " + repeatAborts + " 次陷入逐行重复，已中止本轮生成；已有进度已保存。可以继续执行，或把问题拆小后重新发送。"));
        runtimeGuidance.add(REPEAT_GUIDANCE);
        events.accept(new RunContinued(1, 1, "模型输出陷入逐行重复，已中止本次生成并重试"));
    }

    /**
     * 按顺序分流模型异常：先处理超窗预算、取消与协议兼容，再处理上下文溢出、坏图与坏 JSON，最后走重试和备用切换
     */
    LoopModelCaller.ModelTurn handleException(RuntimeException error, List<Message> messages,
        Consumer<SessionEvent> events, RuntimeGuidance runtimeGuidance, LoopModelCallState state) {
        if (error instanceof RequestBudget.BudgetExceeded) {
            return new LoopModelCaller.ModelTurn(null, new AgentLoop.Result(error.getMessage(),
                RunFailureCode.CONTEXT_TOO_LARGE.name(), host.conversation(messages)));
        }
        Thread.interrupted();
        if (host.cancelled()) {
            return new LoopModelCaller.ModelTurn(null, host.stopForCancellation(messages, events));
        }
        if (client.disableRejectedNativeTools(error)) {
            events.accept(new RunContinued(1, 1, "服务端拒绝原生工具，已自动恢复 Pilot 工具继续当前任务"));
            return null;
        }
        if (supportsTextToolFallback() && !textToolFallback && !tools.definitions().isEmpty()
            && ModelFailureSignals.unsupportedToolCalling(error)) {
            textToolFallback = true;
            host.blockAssembler().onRetryOrAbort(events);
            events.accept(new RunContinued(1, 1, "当前通用模型端点不支持原生工具调用，已自动切换文本工具协议继续"));
            return null;
        }
        ModelFailureKind kind = ModelRetryPolicy.classify(error, client.profile());
        if (kind == ModelFailureKind.CONTEXT_OVERFLOW) {
            return handleContextOverflow(messages, events, runtimeGuidance, state);
        }
        if (kind == ModelFailureKind.INVALID_IMAGE) {
            return handleInvalidImage(error, messages, events, state);
        }
        if (kind == ModelFailureKind.MALFORMED_TOOL_CALL) {
            handleMalformedToolCall(error, events, runtimeGuidance, state);
            return null;
        }
        // 未收到取消信号却被中断（通常为底层连接被断开），按临时故障重试而非直接失败
        if (kind == ModelFailureKind.INTERRUPTED) {
            kind = ModelFailureKind.TRANSIENT;
        }
        return handleRetryableOrFailover(error, kind, messages, events, runtimeGuidance, state);
    }

    private boolean supportsTextToolFallback() {
        return client.profile() != null && client.profile().supportsTextToolFallback();
    }

    // 处理可重试故障或切备用模型：不可重试直接切备/抛错，可重试则算退避、发事件并分段等待
    private LoopModelCaller.ModelTurn handleRetryableOrFailover(RuntimeException error, ModelFailureKind kind,
        List<Message> messages, Consumer<SessionEvent> events, RuntimeGuidance runtimeGuidance,
        LoopModelCallState state) {
        String reason = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        if (!kind.retryable()) {
            if (tryFailover(error, events)) {
                state.setAttempt(0);
                return null;
            }
            throw new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR, "模型调用失败：" + Texts.oneLine(reason, 300));
        }

        // 已经重过一次还挂就优先切备用预设；否则检测休眠跳变并向重试预算申请下一次等待时长
        if (state.getAttempt() >= 1 && tryFailover(error, events)) {
            state.setAttempt(0);
            return null;
        }
        boolean wokeFromSleep = compensateWakeupIfDetected(state.getClockMark(), -1L, events);
        RetryBudget.Decision decision;
        try {
            decision = nextRetryDecision(error, reason, wokeFromSleep);
        } catch (ExecutionPolicy.Stop stop) {
            if (tryFailover(error, events)) {
                state.setAttempt(0);
                return null;
            }
            // 网络异常在预算耗尽时标为 MODEL_NETWORK，交由外层服务在网络恢复后自动续跑
            throw kind == ModelFailureKind.NETWORK
                ? new ExecutionPolicy.Stop(RunFailureCode.MODEL_NETWORK, stop.getMessage()) : stop;
        }

        // 首次超时重试顺手把单次超时倍率放宽到 1.5x，随后发重试事件、清草稿并分段等待冷却
        state.setAttempt(decision.attempt());
        if (!state.isTimeoutRelaxed() && isTimeoutFailure(error)) {
            state.setTimeoutRelaxed(true);
            state.setTimeoutScale(TIMEOUT_RETRY_SCALE);
        }
        events.accept(new RunRetrying(state.getAttempt(), decision.delayMs(), Texts.oneLine(reason, 300),
            decision.elapsedMs(), decision.remainingMs(), retryBudget.maxAttempts()));
        host.blockAssembler().onRetryOrAbort(events);
        boolean cooldown = wokeFromSleep || ModelRetryPolicy.retryAfterMs(error) > 0
            || ModelRetryPolicy.tierOf(error) == RetryBudget.Tier.RATE_LIMIT;
        if (!pause(decision.delayMs(), state.getClockMark(), events, cooldown,
            () -> applySteering(messages, events, runtimeGuidance, state))) {
            return new LoopModelCaller.ModelTurn(null, host.stopForCancellation(messages, events));
        }
        return null;
    }

    // 服务端报上下文超窗时的两轮自救：先清临时引导，再依次常规瘦身与 70% 强压，彻底压不动才停机
    private LoopModelCaller.ModelTurn handleContextOverflow(List<Message> messages, Consumer<SessionEvent> events,
        RuntimeGuidance runtimeGuidance, LoopModelCallState state) {
        // 先撤掉所有临时提醒和阶段提示，最多允许连续收缩重试 2 次
        int overflowRetries = state.incrementOverflowRetries();
        boolean droppedGuidance =
            hasText(state.getRetainedGuidance()) || hasText(runtimeGuidance.render(null)) || host.hasPhaseHint();
        state.setRetainedGuidance(null);
        runtimeGuidance.clear();
        host.clearPhaseHint();
        if (overflowRetries > 2) {
            return new LoopModelCaller.ModelTurn(null,
                new AgentLoop.Result("模型服务端连续拒绝了超长输入。已多次收缩历史，仍然放不下。请缩小输入或拆分任务后继续。",
                    RunFailureCode.CONTEXT_TOO_LARGE.name(), host.conversation(messages)));
        }

        // 先试常规预算适配，没缩下去就触发服务端超窗 70% 强压；既没删引导也没缩历史说明压无可压
        int beforeChars = ContextCompactor.totalChars(messages);
        fitter.fitHistoryToInputBudget(messages, events, null);
        boolean shrunk = ContextCompactor.totalChars(messages) < beforeChars;
        if (!shrunk) {
            shrunk = fitter.forceShrinkForServerOverflow(messages, events);
        }
        if (!shrunk && !droppedGuidance) {
            return new LoopModelCaller.ModelTurn(null,
                new AgentLoop.Result("模型服务端拒绝了超长输入，但历史已没有可以再收缩的记录。请缩小输入或拆分任务后继续。",
                    RunFailureCode.CONTEXT_TOO_LARGE.name(), host.conversation(messages)));
        }
        events.accept(new RunContinued(overflowRetries, 2, "模型服务端提示上下文超限，已收缩历史并自动重试"));
        return null;
    }

    // 服务端拒收图片时的自救：不支持视觉输入直接切纯文本模式，坏图则首轮精准删单图、次轮清全部图
    private LoopModelCaller.ModelTurn handleInvalidImage(RuntimeException error, List<Message> messages,
        Consumer<SessionEvent> events, LoopModelCallState state) {
        int invalidImageRetries = state.incrementInvalidImageRetries();
        String reason = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();

        // 明确报不支持图片输入时直接打开纯文本降级开关并剥离所有图片
        if (ModelFailureSignals.unsupportedImageInput(400, reason)) {
            textOnlyModelFallback = true;
            if (invalidImageRetries > MAX_INVALID_IMAGE_RETRIES || !fitter.stripAllImagesForTextOnlyModel(messages)) {
                throw new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR, "模型调用失败：" + Texts.oneLine(reason, 300));
            }
            host.blockAssembler().onRetryOrAbort(events);
            events.accept(
                new RunContinued(invalidImageRetries, MAX_INVALID_IMAGE_RETRIES, "当前模型不支持图片输入，已自动降级为纯文本模式并继续"));
            return null;
        }

        // 否则按单张坏图解码失败处理：第 1 次按报错下标精准剔除，第 2 次直接剥全图兜底
        boolean stripAll = invalidImageRetries >= MAX_INVALID_IMAGE_RETRIES;
        if (invalidImageRetries > MAX_INVALID_IMAGE_RETRIES
            || !fitter.stripRejectedImagesForServerError(messages, reason, stripAll)) {
            throw new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR, "模型调用失败：" + Texts.oneLine(reason, 300));
        }
        host.blockAssembler().onRetryOrAbort(events);
        events.accept(new RunContinued(invalidImageRetries, MAX_INVALID_IMAGE_RETRIES, "模型接口无法解码请求中的图片，已自动移除损坏图片并继续"));
        return null;
    }

    // 工具参数 JSON 非法时的纠偏：通用模型连错两次改走文本工具协议，否则附带报错摘要提醒模型重发
    private void handleMalformedToolCall(RuntimeException error, Consumer<SessionEvent> events,
        RuntimeGuidance runtimeGuidance, LoopModelCallState state) {
        int malformedRetries = state.incrementMalformedToolRetries();
        host.blockAssembler().onRetryOrAbort(events);

        // 支持文本降级的端点连续 2 次吐坏 JSON，直接切文本工具协议绕开原生函数调用 bug
        if (supportsTextToolFallback() && !textToolFallback && malformedRetries >= 2
            && !tools.definitions().isEmpty()) {
            textToolFallback = true;
            events.accept(new RunContinued(malformedRetries, MAX_MALFORMED_TOOL_RETRIES, "通用模型连续工具调用格式异常，已切换文本工具协议重试"));
            return;
        }
        Checks.isTrue(malformedRetries <= MAX_MALFORMED_TOOL_RETRIES,
            () -> new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR,
                "模型连续 " + malformedRetries + " 次返回非法工具调用参数 JSON，已停止重试；进度和对话已保存，可继续执行。"));
        String detail = error == null || error.getMessage() == null ? "" : Texts.oneLine(error.getMessage(), 180);
        runtimeGuidance.add(detail.isBlank() ? MALFORMED_TOOL_GUIDANCE : MALFORMED_TOOL_GUIDANCE + " 错误摘要：" + detail);
        events.accept(new RunContinued(malformedRetries, MAX_MALFORMED_TOOL_RETRIES, "工具调用参数 JSON 非法，已提示模型重发"));
    }

    // 尝试切换到备用模型预设；切换成功后清零重试预算、断连计数和旧端点的协议降级开关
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

    // 向重试预算申请下一次等待决策：先过连续断连快熔断检查，休眠刚醒时至少留 2 秒给网卡重连
    private RetryBudget.Decision nextRetryDecision(RuntimeException error, String reason, boolean wokeFromSleep) {
        // 正常网络下连续断连达标立刻熔断；休眠刚唤醒导致的旧连接断开不计入断连熔断
        if (!wokeFromSleep) {
            connectionFailures = ModelRetryPolicy.connectionLost(reason) ? connectionFailures + 1 : 0;
            Checks.isTrue(connectionFailures < ModelRetryPolicy.CONNECTION_BREAKER_FAILURES,
                () -> new ExecutionPolicy.Stop(RunFailureCode.MODEL_ERROR, "同一端点连续 " + connectionFailures
                    + " 次连接级失败（handshake / EOF / connection reset），已停止重试；进度和对话已保存，可继续执行。"));
        }

        // 查出退避档位和服务端 Retry-After，休眠唤醒保底等 2 秒避免网卡刚起就撞墙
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

    // 对比墙钟与单调钟增量（或与预期 sleep 时长的偏差），超过 15 秒即判定机器刚从休眠唤醒
    private long detectSleepWakeup(long[] clockMark, long expectedMs) {
        long nowWall = wallClock.getAsLong();
        long nowMono = monoClock.getAsLong();
        long wallDelta = Math.max(0L, nowWall - clockMark[0]);
        long monoDelta = Math.max(0L, (nowMono - clockMark[1]) / NANOS_PER_MS);
        clockMark[0] = nowWall;
        clockMark[1] = nowMono;

        // 优先用墙钟减单调钟抓系统挂起；部分平台单调钟休眠期间也走表，再用 expectedMs 兜底
        long clockSkew = wallDelta - monoDelta;
        if (clockSkew >= SLEEP_JUMP_THRESHOLD_MS) {
            return clockSkew;
        }
        if (expectedMs >= 0L && wallDelta - expectedMs >= SLEEP_JUMP_THRESHOLD_MS) {
            return wallDelta - expectedMs;
        }
        return 0L;
    }

    // 若检测到休眠唤醒，顺延重试预算起算时间并清零断连计数，防合盖一觉睡醒直接判定超时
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

    // 按 250ms 分片执行退避等待，期间随时响应取消、用户插话和休眠唤醒
    private boolean pause(long delayMs, long[] clockMark, Consumer<SessionEvent> events, boolean cooldown,
        BooleanSupplier steering) {
        long waited = 0;
        long started = clockMark[0];
        while (waited < delayMs) {
            if (host.cancelled()) {
                return false;
            }
            // 用户插话后优先把新指令并入历史；处于服务端冷却期或休眠刚唤醒时仍需等足冷却时间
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
            if (!compensateWakeupIfDetected(clockMark, slice, events)) continue;
            if (!cooldown) return !host.cancelled();
            waited = Math.max(waited, clockMark[0] - started);
        }
        return !host.cancelled();
    }

    // 沿异常链检查是否属于 HTTP/Socket 超时或包含超时关键字
    private static boolean isTimeoutFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) return true;
            String msg = cause.getMessage();
            if (msg == null) continue;
            String lower = msg.toLowerCase(Locale.ROOT);
            if (lower.contains("超时") || lower.contains("timeout") || lower.contains("timed out")) return true;
        }
        return false;
    }

    static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
