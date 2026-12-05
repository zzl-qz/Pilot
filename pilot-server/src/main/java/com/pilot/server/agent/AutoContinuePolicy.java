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

    private final PlanRepository plans;
    private final TaskControlService taskControls;
    private final RunStateTracker runStates;
    private final ConversationRepository conversations;
    private final AgentProperties properties;
    private final ConcurrentMap<String, Integer> autoContinueAttempts = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> autoContinueSignature = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Integer> networkReconnectAttempts = new ConcurrentHashMap<>();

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
        if (!TaskControlStatus.FAILED.is(status) || !signals.transientModelError() || signals.cancelled()
            || runStates != null && runStates.leaseLost(runId) || MAX_NETWORK_AUTO_RECONNECT <= 0
            || conversations.load(sessionId).isEmpty()) {
            return null;
        }
        int attempt = networkReconnectAttempts.merge(sessionId, 1, Integer::sum);
        if (attempt > MAX_NETWORK_AUTO_RECONNECT) {
            networkReconnectAttempts.remove(sessionId);
            return null;
        }
        String reason = "检测到网络断开或服务端波动导致运行中断，进度已保存，正在自动重连续跑第 " + attempt + "/" + MAX_NETWORK_AUTO_RECONNECT + " 次";
        return new Reconnect(attempt, MAX_NETWORK_AUTO_RECONNECT, reason);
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
        autoContinueAttempts.remove(sessionId);
        autoContinueSignature.remove(sessionId);
        networkReconnectAttempts.remove(sessionId);
    }

    /** 重连没有真正启动：网络计数与普通续跑计数一起清掉，和重连失败后继续走普通判断一致。 */
    void abandonReconnect(String sessionId) {
        networkReconnectAttempts.remove(sessionId);
        reset(sessionId);
    }

    private void reset(String sessionId) {
        autoContinueAttempts.remove(sessionId);
        autoContinueSignature.remove(sessionId);
    }
}
