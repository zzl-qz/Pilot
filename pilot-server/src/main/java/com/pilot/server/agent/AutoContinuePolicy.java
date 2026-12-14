package com.pilot.server.agent;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Collectors;

import com.pilot.core.event.RunFailureCode;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.util.WireEnum;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;

import lombok.extern.slf4j.Slf4j;

/**
 * 一次运行结束后是否自动续跑。
 *
 * <p>只做判断，不启动运行、不等待退避：启动与重连冷却由调用方执行，这样策略可以脱离线程与
 * 事件总线单独测试。四种结果：不续跑、普通/预算/目标续跑、网络重连续跑。
 */
@Slf4j
final class AutoContinuePolicy {
    private static final int MAX_AUTO_CONTINUE = Integer.getInteger("pilot.agent.max-auto-continue", 8);
    private static final int MAX_BUDGET_SEGMENTS = Integer.getInteger("pilot.agent.max-budget-segments", 8);
    private static final int MAX_GOAL_ROUNDS = Integer.getInteger("pilot.agent.max-goal-rounds", 32);
    private static final int MAX_NETWORK_AUTO_RECONNECT =
        Integer.getInteger("pilot.retry.network-auto-reconnect-attempts", 2);
    /** 连续这么多轮都是框架异常就不再加尝试：同一处代代码 bug 重地接手只会空转耗额度。 */
    private static final int MAX_CONSECUTIVE_INTERNAL_ERRORS =
        Integer.getInteger("pilot.agent.max-consecutive-internal-errors", 2);

    private final PlanRepository plans;
    private final TaskControlService taskControls;
    private final RunStateTracker runStates;
    private final ConversationRepository conversations;
    private final AgentProperties properties;
    private final ConcurrentMap<String, Integer> autoContinueAttempts = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> autoContinueSignature = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Integer> networkReconnectAttempts = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Integer> consecutiveInternalErrors = new ConcurrentHashMap<>();
    int maxNetworkAutoReconnect = MAX_NETWORK_AUTO_RECONNECT;
    int maxConsecutiveInternalErrors = MAX_CONSECUTIVE_INTERNAL_ERRORS;

    AutoContinuePolicy(PlanRepository plans, TaskControlService taskControls, RunStateTracker runStates,
        ConversationRepository conversations, AgentProperties properties) {
        this.plans = plans;
        this.taskControls = taskControls;
        this.runStates = runStates;
        this.conversations = conversations;
        this.properties = properties;
    }

    sealed interface Decision permits None, Continue, Reconnect {}

    record None() implements Decision {
    }

    record Continue(int attempt, int cap, String reason) implements Decision {
    }

    record Reconnect(int attempt, int cap, String reason) implements Decision {
    }

    /** 判断只依赖这两个运行信号，避免把可变的 RunHandle 传进策略。 */
    record RunSignals(boolean cancelled, boolean transientModelError) {
    }

    Decision decide(String sessionId, String runId, String status, RunSignals signals, BudgetProgress before) {
        Decision reconnect = reconnectDecision(sessionId, runId, status, signals);
        if (reconnect != null) {
            return reconnect;
        }
        if (TaskControlStatus.COMPLETED.is(status) || RunFailureCode.CANCELLED.is(status)) {
            networkReconnectAttempts.remove(sessionId);
        }
        boolean budgetLimited = RunFailureCode.BUDGET_LIMITED.is(status);
        if (!RunFailureCode.MAX_STEPS.is(status) && !budgetLimited || signals.cancelled()
            || runStates != null && runStates.leaseLost(runId)) {
            reset(sessionId);
            return new None();
        }
        boolean goalOpen = goalStillOpen(sessionId);
        List<PlanItem> items = plans.load(sessionId);
        if (!goalOpen && items.stream().noneMatch(PlanItem::open)) {
            reset(sessionId);
            return new None();
        }
        TaskControlService.TaskContract current = taskControls.load(sessionId);
        int segments = current == null || current.execution() == null ? 0 : current.execution().budgetSegments();
        String signature =
            items.stream().map(item -> item.step() + "=" + item.status()).collect(Collectors.joining("|"));
        if (!goalOpen && (budgetLimited ? !BudgetProgress.from(items, current).advancedFrom(before)
            : signature.equals(autoContinueSignature.get(sessionId)))) {
            log.info("运行 {} 没有新增进展，停止自动续跑", runId);
            reset(sessionId);
            return new None();
        }
        int cap = budgetLimited ? MAX_BUDGET_SEGMENTS : goalOpen ? MAX_GOAL_ROUNDS : MAX_AUTO_CONTINUE;
        int attempt = budgetLimited ? segments + 1 : autoContinueAttempts.merge(sessionId, 1, Integer::sum);
        if (attempt > cap) {
            reset(sessionId);
            return new None();
        }
        autoContinueSignature.put(sessionId, signature);
        String reason = budgetLimited ? "预算分段继续第 " + attempt + "/" + cap + " 段"
            : goalOpen ? "目标尚未核验，同一会话继续第 " + attempt + " 轮" : "步数触顶，按未完成计划继续";
        return new Continue(attempt, cap, reason);
    }

    /** 网络重连只能基于已落盘的记忆继续；否则重连一个没有历史的会话没有意义。 */
    private Decision reconnectDecision(String sessionId, String runId, String status, RunSignals signals) {
        if (!TaskControlStatus.FAILED.is(status) || signals.cancelled()
            || runStates != null && runStates.leaseLost(runId) || maxNetworkAutoReconnect <= 0
            || conversations.load(sessionId).isEmpty()) {
            return null;
        }
        return reconnectAttempt(sessionId, signals.transientModelError(),
            "检测到网络断开或服务端波动导致运行中断，进度已保存，正在自动重连续跑第 ");
    }

    /** 共用同一个有界计数；超出上限或无需重连时返回 null。 */
    private Decision reconnectAttempt(String sessionId, boolean trigger, String reasonPrefix) {
        if (!trigger) {
            return null;
        }
        int attempt = networkReconnectAttempts.merge(sessionId, 1, Integer::sum);
        if (attempt > maxNetworkAutoReconnect) {
            networkReconnectAttempts.remove(sessionId);
            return null;
        }
        return new Reconnect(attempt, maxNetworkAutoReconnect,
            reasonPrefix + attempt + "/" + maxNetworkAutoReconnect + " 次");
    }

    /** 一轮正常跑完（无论成功、失败还是用户取消）就清掉连续异常计数。 */
    void noteRunSettled(String sessionId) {
        consecutiveInternalErrors.remove(sessionId);
    }

    /**
     * 本轮以框架异常收尾后的接手判断；返回 {@code null} 表示不继续。
     *
     * <p>不看 {@code failed.retryable} 标记，也不要求 {@link RunSignals#transientModelError()}：
     * 那个标记是给模型错误用的，普通意外异常根本走不到它。
     *
     * <p>首轮准备阶段在历史尚未落盘前失败时允许以原输入重放一次；若是续跑或收尾阶段异常，
     * 仍要求已有持久化历史记忆可续。连续异常或接手总次数任意一个触顶即停，把现场交给用户。
     */
    Decision decideAfterInfrastructureFailure(String sessionId, String runId, String status) {
        return decideAfterInfrastructureFailure(sessionId, runId, status, false);
    }

    Decision decideAfterInfrastructureFailure(String sessionId, String runId, String status, boolean canReplayInput) {
        if (!TaskControlStatus.FAILED.is(status) || runStates != null && runStates.leaseLost(runId)
            || maxNetworkAutoReconnect <= 0 || maxConsecutiveInternalErrors <= 0
            || (!canReplayInput && conversations.load(sessionId).isEmpty())) {
            return null;
        }
        // 同一处代码 bug 会让每一轮在同一位置抛异常，连续到上限就停下来，把现场交给用户
        int consecutive = consecutiveInternalErrors.merge(sessionId, 1, Integer::sum);
        if (consecutive > maxConsecutiveInternalErrors) {
            log.warn("会话 {} 连续 {} 轮在框架层抛异常，停止自动接手", sessionId, consecutive);
            clearReconnectCounters(sessionId);
            return null;
        }
        int attempt = networkReconnectAttempts.merge(sessionId, 1, Integer::sum);
        if (attempt > maxNetworkAutoReconnect) {
            log.warn("会话 {} 意外异常自动接手次数 {}/{} 已耗尽，停止继续接手", sessionId, attempt, maxNetworkAutoReconnect);
            clearReconnectCounters(sessionId);
            return null;
        }
        return new Reconnect(attempt, maxNetworkAutoReconnect,
            "检测到运行框架意外异常（非用户取消），进度已保存，正在自动重新接手第 " + attempt + "/" + maxNetworkAutoReconnect + " 次");
    }

    /** 目标模式且还没核验通过、也不是在等用户时，步数用完不应结束整个任务。 */
    private boolean goalStillOpen(String sessionId) {
        if (!properties.goalModeEnabledValue()) {
            return false;
        }
        TaskControlService.TaskContract task = taskControls.load(sessionId);
        if (task == null || task.execution() == null || !ExecutionMode.GOAL.is(task.execution().mode())) {
            return false;
        }
        if (ExecutionPhase.VERIFIED.is(task.execution().phase())
            || WireEnum.in(task.execution().phase(), ExecutionPhase.NEED_INPUT, ExecutionPhase.WAIT,
                ExecutionPhase.BLOCKED, ExecutionPhase.IMPOSSIBLE, ExecutionPhase.NO_PROGRESS)) {
            return false;
        }
        return !WireEnum.in(task.status(), TaskControlStatus.COMPLETED, TaskControlStatus.NEED_INPUT,
            TaskControlStatus.WAITING, TaskControlStatus.BLOCKED);
    }

    void forget(String sessionId) {
        reset(sessionId);
        clearReconnectCounters(sessionId);
    }

    /** 重连没有真正启动：网络计数、连续异常计数与普通续跑计数一起清掉，避免残留状态。 */
    void abandonReconnect(String sessionId) {
        clearReconnectCounters(sessionId);
        reset(sessionId);
    }

    private void clearReconnectCounters(String sessionId) {
        networkReconnectAttempts.remove(sessionId);
        consecutiveInternalErrors.remove(sessionId);
    }

    private void reset(String sessionId) {
        autoContinueAttempts.remove(sessionId);
        autoContinueSignature.remove(sessionId);
    }
}
