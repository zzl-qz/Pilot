package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Collectors;

import com.pilot.core.event.RunFailureCode;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.WireEnum;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.GoalMode;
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
    /** 网络临时断连默认自动重连上限与硬上限（绝不允许无限重连）。 */
    static final int DEFAULT_NETWORK_AUTO_RECONNECT = AgentProperties.DEFAULT_NETWORK_AUTO_RECONNECT_ATTEMPTS;
    static final int HARD_MAX_NETWORK_AUTO_RECONNECT = AgentProperties.HARD_MAX_NETWORK_AUTO_RECONNECT_ATTEMPTS;
    /** 连续这么多轮都是框架异常就不再加尝试：同一处代码 bug 重复接手只会空转耗额度。 */
    private static final int MAX_CONSECUTIVE_INTERNAL_ERRORS =
        Integer.getInteger("pilot.agent.max-consecutive-internal-errors", 2);
    static final int HARD_MAX_CONSECUTIVE_INTERNAL_ERRORS = 10;
    /** 有界滚动状态历史窗口大小与同状态访问次数上限。 */
    static final int MAX_STATE_HISTORY = 12;
    private static final int MAX_PRIOR_STATE_VISITS = 2;
    private static final int MAX_PRIOR_CONSECUTIVE_SAME_GAP = 2;
    private static final int MAX_GAP_SIGNATURE_CHARS = 160;
    /** 网络断连指数退避默认基数与上限（1s, 2s, 4s, 8s, 16s, 封顶 30s）。 */
    static final long DEFAULT_RECONNECT_BASE_DELAY_MS = 1_000L;
    static final long DEFAULT_RECONNECT_MAX_DELAY_MS = 30_000L;

    private final PlanRepository plans;
    private final TaskControlService taskControls;
    private final RunStateTracker runStates;
    private final ConversationRepository conversations;
    private final AgentProperties properties;
    private final ConcurrentMap<String, Integer> autoContinueAttempts = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, List<ContinueState>> stateHistory = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Integer> networkReconnectAttempts = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Integer> consecutiveInternalErrors = new ConcurrentHashMap<>();
    int maxNetworkAutoReconnect;
    int maxConsecutiveInternalErrors = MAX_CONSECUTIVE_INTERNAL_ERRORS;

    AutoContinuePolicy(PlanRepository plans, TaskControlService taskControls, RunStateTracker runStates,
        ConversationRepository conversations, AgentProperties properties) {
        this.plans = plans;
        this.taskControls = taskControls;
        this.runStates = runStates;
        this.conversations = conversations;
        this.properties = properties;
        int configuredReconnect = properties != null ? properties.networkAutoReconnectAttemptsValue()
            : Integer.getInteger("pilot.retry.network-auto-reconnect-attempts", DEFAULT_NETWORK_AUTO_RECONNECT);
        this.maxNetworkAutoReconnect = Math.max(0, Math.min(configuredReconnect, HARD_MAX_NETWORK_AUTO_RECONNECT));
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

    /** 跨轮收敛检测使用的规范化状态快照。 */
    record ContinueState(String planSignature, String phase, String gapSignature) {
        static ContinueState capture(List<PlanItem> items, TaskControlService.TaskContract current) {
            String planSig =
                items.stream().map(item -> item.step() + "=" + item.status()).collect(Collectors.joining("|"));
            TaskControlService.Execution execution = current == null ? null : current.execution();
            String phase = execution == null || execution.phase() == null ? "" : execution.phase().strip();
            String gap = execution == null || execution.gap() == null ? "" : normalizeGapSignature(execution.gap());
            return new ContinueState(planSig, phase, gap);
        }

        boolean hasGap() {
            return !gapSignature.isEmpty();
        }
    }

    enum StagnationKind {
        NONE, ADJACENT_ZERO_PROGRESS, OSCILLATION_CYCLE, REPEATED_STATE_LIMIT, CONSECUTIVE_SAME_GAP
    }

    /**
     * 计算网络临时断连后的指数退避建议值（毫秒），带上下界保护防溢出。
     * 第 1 次 1s，第 2 次 2s，第 3 次 4s，第 4 次 8s，第 5 次 16s，上限 30s。
     */
    static long recommendedReconnectDelayMs(int attempt) {
        return recommendedReconnectDelayMs(attempt, DEFAULT_RECONNECT_BASE_DELAY_MS, DEFAULT_RECONNECT_MAX_DELAY_MS);
    }

    static long recommendedReconnectDelayMs(int attempt, long baseDelayMs, long maxDelayMs) {
        long safeBase = Math.max(100L, baseDelayMs);
        long safeMax = Math.max(safeBase, maxDelayMs);
        int shift = Math.max(0, Math.min(attempt - 1, 10));
        long candidate = safeBase <= safeMax >> shift ? safeBase << shift : safeMax;
        return Math.min(safeMax, candidate);
    }

    /** 基于有界滚动窗口检测相邻零进展（S_n == S_{n-1}）、周期震荡（如 A->B->A->B）与同态/同错重复环。 */
    static StagnationKind detectStagnation(List<ContinueState> history, ContinueState next) {
        if (history == null || history.isEmpty()) {
            return StagnationKind.NONE;
        }
        if (history.getLast().equals(next)) {
            return StagnationKind.ADJACENT_ZERO_PROGRESS;
        }
        int total = history.size() + 1;
        List<ContinueState> seq = new ArrayList<>(total);
        seq.addAll(history);
        seq.add(next);
        for (int period = 2; period <= total / 2; period++) {
            boolean cycle = true;
            for (int i = 0; i < period; i++) {
                if (!seq.get(total - 2 * period + i).equals(seq.get(total - period + i))) {
                    cycle = false;
                    break;
                }
            }
            if (cycle) {
                return StagnationKind.OSCILLATION_CYCLE;
            }
        }
        long priorVisits = history.stream().filter(next::equals).count();
        if (priorVisits >= MAX_PRIOR_STATE_VISITS) {
            return StagnationKind.REPEATED_STATE_LIMIT;
        }
        if (next.hasGap() && history.size() >= MAX_PRIOR_CONSECUTIVE_SAME_GAP) {
            boolean sameGap = true;
            for (int i = 1; i <= MAX_PRIOR_CONSECUTIVE_SAME_GAP; i++) {
                if (!next.gapSignature().equals(history.get(history.size() - i).gapSignature())) {
                    sameGap = false;
                    break;
                }
            }
            if (sameGap) {
                return StagnationKind.CONSECUTIVE_SAME_GAP;
            }
        }
        return StagnationKind.NONE;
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
        ContinueState currentState = ContinueState.capture(items, current);
        boolean progressAdvanced = before != null && BudgetProgress.from(items, current).advancedFrom(before);
        List<ContinueState> history = stateHistory.getOrDefault(sessionId, List.of());
        StagnationKind stagnation = detectStagnation(history, currentState);

        if (shouldStopForStagnation(goalOpen, budgetLimited, progressAdvanced, currentState, stagnation)) {
            log.info("运行 {} 触发防死循环/震荡收敛（kind={}，goal={}，progressAdvanced={}），停止自动续跑", runId, stagnation, goalOpen,
                progressAdvanced);
            reset(sessionId);
            return new None();
        }

        int cap = budgetLimited ? MAX_BUDGET_SEGMENTS : goalOpen ? MAX_GOAL_ROUNDS : MAX_AUTO_CONTINUE;
        int attempt = budgetLimited ? segments + 1 : autoContinueAttempts.merge(sessionId, 1, Integer::sum);
        if (attempt > cap) {
            reset(sessionId);
            return new None();
        }
        if (!(goalOpen && progressAdvanced && stagnation == StagnationKind.ADJACENT_ZERO_PROGRESS
            && !currentState.hasGap())) {
            appendStateHistory(sessionId, currentState);
        }
        String reason = budgetLimited ? "预算分段继续第 " + attempt + "/" + cap + " 段"
            : goalOpen ? "目标尚未核验，同一会话继续第 " + attempt + " 轮" : "步数触顶，按未完成计划继续";
        return new Continue(attempt, cap, reason);
    }

    private static boolean shouldStopForStagnation(boolean goalOpen, boolean budgetLimited, boolean progressAdvanced,
        ContinueState currentState, StagnationKind stagnation) {
        if (stagnation == StagnationKind.OSCILLATION_CYCLE || stagnation == StagnationKind.REPEATED_STATE_LIMIT) {
            return true;
        }
        if (stagnation == StagnationKind.CONSECUTIVE_SAME_GAP && !progressAdvanced) {
            return true;
        }
        if (!goalOpen) {
            return budgetLimited ? !progressAdvanced : stagnation == StagnationKind.ADJACENT_ZERO_PROGRESS;
        }
        // Goal 模式下：若相邻两轮状态一致且没有实质进展（或同一错误缺口未变化），立即停止避免空转。
        if (stagnation == StagnationKind.ADJACENT_ZERO_PROGRESS) {
            return !progressAdvanced || currentState.hasGap();
        }
        return false;
    }

    private void appendStateHistory(String sessionId, ContinueState state) {
        stateHistory.compute(sessionId, (ignored, existing) -> {
            List<ContinueState> next = existing == null ? new ArrayList<>(1) : new ArrayList<>(existing);
            next.add(state);
            if (next.size() > MAX_STATE_HISTORY) {
                next = new ArrayList<>(next.subList(next.size() - MAX_STATE_HISTORY, next.size()));
            }
            return List.copyOf(next);
        });
    }

    List<ContinueState> stateHistory(String sessionId) {
        return stateHistory.getOrDefault(sessionId, List.of());
    }

    private int effectiveMaxNetworkAutoReconnect() {
        return Math.min(maxNetworkAutoReconnect, HARD_MAX_NETWORK_AUTO_RECONNECT);
    }

    private int effectiveMaxConsecutiveInternalErrors() {
        return Math.min(maxConsecutiveInternalErrors, HARD_MAX_CONSECUTIVE_INTERNAL_ERRORS);
    }

    /** 网络重连只能基于已落盘的记忆继续；否则重连一个没有历史的会话没有意义。 */
    private Decision reconnectDecision(String sessionId, String runId, String status, RunSignals signals) {
        if (!TaskControlStatus.FAILED.is(status) || signals.cancelled()
            || runStates != null && runStates.leaseLost(runId) || effectiveMaxNetworkAutoReconnect() <= 0
            || conversations.load(sessionId).isEmpty()) {
            return null;
        }
        return reconnectAttempt(sessionId, signals.transientModelError(), "检测到网络断开或服务端波动导致运行中断，进度已保存，正在自动重连续跑第 ");
    }

    /** 共用同一个有界计数；超出上限或无需重连时返回 null。 */
    private Decision reconnectAttempt(String sessionId, boolean trigger, String reasonPrefix) {
        int cap = effectiveMaxNetworkAutoReconnect();
        if (!trigger || cap <= 0) {
            return null;
        }
        int attempt = networkReconnectAttempts.merge(sessionId, 1, Integer::sum);
        if (attempt > cap) {
            networkReconnectAttempts.remove(sessionId);
            return null;
        }
        return new Reconnect(attempt, cap, reasonPrefix + attempt + "/" + cap + " 次");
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
        int reconnectCap = effectiveMaxNetworkAutoReconnect();
        int consecutiveCap = effectiveMaxConsecutiveInternalErrors();
        if (!TaskControlStatus.FAILED.is(status) || runStates != null && runStates.leaseLost(runId) || reconnectCap <= 0
            || consecutiveCap <= 0 || (!canReplayInput && conversations.load(sessionId).isEmpty())) {
            return null;
        }
        // 同一处代码 bug 会让每一轮在同一位置抛异常，连续到上限就停下来，把现场交给用户
        int consecutive = consecutiveInternalErrors.merge(sessionId, 1, Integer::sum);
        if (consecutive > consecutiveCap) {
            log.warn("会话 {} 连续 {} 轮在框架层抛异常，停止自动接手", sessionId, consecutive);
            clearReconnectCounters(sessionId);
            return null;
        }
        int attempt = networkReconnectAttempts.merge(sessionId, 1, Integer::sum);
        if (attempt > reconnectCap) {
            log.warn("会话 {} 意外异常自动接手次数 {}/{} 已耗尽，停止继续接手", sessionId, attempt, reconnectCap);
            clearReconnectCounters(sessionId);
            return null;
        }
        return new Reconnect(attempt, reconnectCap,
            "检测到运行框架意外异常（非用户取消），进度已保存，正在自动重新接手第 " + attempt + "/" + reconnectCap + " 次");
    }

    /** 目标模式且还没核验通过、也不是在等用户时，步数用完不应结束整个任务（显式 /goal 同样适用）。 */
    private boolean goalStillOpen(String sessionId) {
        TaskControlService.TaskContract task = taskControls.load(sessionId);
        if (task == null || task.execution() == null || !ExecutionMode.GOAL.is(task.execution().mode())) {
            return false;
        }
        boolean autoGoalEnabled = properties != null && properties.goalModeEnabledValue();
        boolean explicitOrAutomatedGoal = task.automation() != null || GoalMode.parse(task.originalGoal()).active();
        if (!autoGoalEnabled && !explicitOrAutomatedGoal) {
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
        stateHistory.remove(sessionId);
    }

    private static String normalizeGapSignature(String gap) {
        String collapsed = Objects.toString(gap, "").strip().replaceAll("\\s+", " ");
        if (collapsed.isEmpty()) {
            return "";
        }
        return collapsed.length() <= MAX_GAP_SIGNATURE_CHARS ? collapsed : "sha256:" + Sha256.hex(collapsed);
    }
}
