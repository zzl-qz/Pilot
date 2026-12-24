package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;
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
 * 一轮结束后，根据停止原因和实际进展决定是否自动继续。
 * 这里只给出决定，等待重连和启动下一轮由 {@link AgentRunServiceRecovery} 处理。
 */
@Slf4j
class AutoContinuePolicy {

    private static final int MAX_AUTO_CONTINUE = Integer.getInteger("pilot.agent.max-auto-continue", 8);
    private static final int MAX_BUDGET_SEGMENTS = Integer.getInteger("pilot.agent.max-budget-segments", 8);
    private static final int MAX_GOAL_ROUNDS = Integer.getInteger("pilot.agent.max-goal-rounds", 32);
    static final int DEFAULT_NETWORK_AUTO_RECONNECT = AgentProperties.DEFAULT_NETWORK_AUTO_RECONNECT_ATTEMPTS; // 默认网络重连上限
    static final int HARD_MAX_NETWORK_AUTO_RECONNECT = AgentProperties.HARD_MAX_NETWORK_AUTO_RECONNECT_ATTEMPTS; // 网络重连硬上限
    private static final int MAX_CONSECUTIVE_INTERNAL_ERRORS =
        Integer.getInteger("pilot.agent.max-consecutive-internal-errors", 2);
    static final int HARD_MAX_CONSECUTIVE_INTERNAL_ERRORS = 10; // 连续框架异常自动接手硬上限
    static final int MAX_STATE_HISTORY = 12; // 滚动状态历史窗口大小
    private static final int MAX_PRIOR_STATE_VISITS = 2; // 同状态最大历史出现次数
    private static final int MAX_PRIOR_CONSECUTIVE_SAME_GAP = 2; // 连续同缺口触发阈值
    private static final int MAX_GAP_SIGNATURE_CHARS = 160; // 缺口签名直存长度上限
    static final long DEFAULT_RECONNECT_BASE_DELAY_MS = 1_000L; // 指数退避基数（1s）
    static final long DEFAULT_RECONNECT_MAX_DELAY_MS = 30_000L; // 指数退避封顶（30s）
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private final PlanRepository plans; // 计划仓储
    private final TaskControlService taskControls; // 任务契约控制服务
    private final RunStateTracker runStates; // 运行租约状态跟踪器
    private final ConversationRepository conversations; // 对话历史仓储
    private final AgentProperties properties; // Agent 配置属性
    private final ConcurrentMap<String, Integer> autoContinueAttempts = new ConcurrentHashMap<>(); // 会话普通续跑次数
    private final ConcurrentMap<String, List<ContinueState>> stateHistory = new ConcurrentHashMap<>(); // 跨轮收敛检测窗口
    private final ConcurrentMap<String, Integer> networkReconnectAttempts = new ConcurrentHashMap<>(); // 网络/异常重连计数
    private final ConcurrentMap<String, Integer> consecutiveInternalErrors = new ConcurrentHashMap<>(); // 连续框架异常计数
    int maxNetworkAutoReconnect; // 生效的网络自动重连上限（供测试覆盖）
    int maxConsecutiveInternalErrors = MAX_CONSECUTIVE_INTERNAL_ERRORS; // 生效的连续异常接手上限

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
        /** 用步骤状态、所处阶段和还差什么来比较两轮任务，忽略其他无关变化。 */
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

    /** 计算网络临时断连后的指数退避毫秒数（1s/2s/4s/8s/16s，封顶 30s），带上下界防溢出。 */
    static long recommendedReconnectDelayMs(int attempt) {
        return recommendedReconnectDelayMs(attempt, DEFAULT_RECONNECT_BASE_DELAY_MS, DEFAULT_RECONNECT_MAX_DELAY_MS);
    }

    /** 每重连一次就多等一会儿，先判断能不能翻倍，避免左移后变成负数。 */
    static long recommendedReconnectDelayMs(int attempt, long baseDelayMs, long maxDelayMs) {
        long safeBase = Math.max(100L, baseDelayMs);
        long safeMax = Math.max(safeBase, maxDelayMs);
        int shift = Math.max(0, Math.min(attempt - 1, 10));
        long candidate = safeBase <= safeMax >> shift ? safeBase << shift : safeMax;
        return Math.min(safeMax, candidate);
    }

    /** 基于有界滚动窗口检测相邻零进展、周期震荡（如 A->B->A->B）与同态/同错重复环。 */
    static StagnationKind detectStagnation(List<ContinueState> history, ContinueState next) {
        if (history == null || history.isEmpty()) {
            return StagnationKind.NONE;
        }
        // 先看刚结束的两轮有没有任何区别。
        if (history.getLast().equals(next)) {
            return StagnationKind.ADJACENT_ZERO_PROGRESS;
        }
        int total = history.size() + 1;
        List<ContinueState> seq = new ArrayList<>(total);
        seq.addAll(history);
        seq.add(next);
        // 还得防来回切换，比如连续两次从查问题到改代码又退回查问题。
        for (int period = 2; period <= total / 2; period++) {
            if (hasPeriodCycle(seq, period)) return StagnationKind.OSCILLATION_CYCLE;
        }
        // 即便没有固定周期，一直回到同一点或总差同一项也要停下来。
        long priorVisits = history.stream().filter(next::equals).count();
        if (priorVisits >= MAX_PRIOR_STATE_VISITS) {
            return StagnationKind.REPEATED_STATE_LIMIT;
        }
        if (hasConsecutiveSameGap(history, next)) {
            return StagnationKind.CONSECUTIVE_SAME_GAP;
        }
        return StagnationKind.NONE;
    }

    /** 从末尾往回比两组等长记录，判断最近这几步是不是又走了一遍。 */
    private static boolean hasPeriodCycle(List<ContinueState> seq, int period) {
        int total = seq.size();
        for (int i = 0; i < period; i++) {
            if (!seq.get(total - 2 * period + i).equals(seq.get(total - period + i))) return false;
        }
        return true;
    }

    /** 计划写法可能在变，连续几轮仍差同一项也算卡住。 */
    private static boolean hasConsecutiveSameGap(List<ContinueState> history, ContinueState next) {
        if (!next.hasGap() || history.size() < MAX_PRIOR_CONSECUTIVE_SAME_GAP) return false;
        for (int i = 1; i <= MAX_PRIOR_CONSECUTIVE_SAME_GAP; i++) {
            if (!next.gapSignature().equals(history.get(history.size() - i).gapSignature())) return false;
        }
        return true;
    }

    /** 看这轮为何结束、实际做了多少事，再决定重连、接着跑还是停下。 */
    Decision decide(String sessionId, String runId, String status, RunSignals signals, BudgetProgress before) {
        // 网络中断单独计次，不跟正常用完步数混在一起。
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
        // 没有待核验的目标也没有未完成的步骤，就不用再开一轮。
        boolean goalOpen = goalStillOpen(sessionId);
        List<PlanItem> items = plans.load(sessionId);
        if (!goalOpen && items.stream().noneMatch(PlanItem::open)) {
            reset(sessionId);
            return new None();
        }
        // 比对前后进度，也检查最近几轮是不是在重复同样的动作。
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

        // 预算分段次数从任务记录取，其他自动续跑在当前会话内计数。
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

    /** 目标阶段可能没变，但文件或检查已有进展，不能只凭阶段相同就停。 */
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
        // Goal 模式下若相邻两轮状态一致且没有实质进展（或同一错误缺口未变化），立即停止避免空转
        if (stagnation == StagnationKind.ADJACENT_ZERO_PROGRESS) {
            return !progressAdvanced || currentState.hasGap();
        }
        return false;
    }

    /** 只留最近几轮用来判断重复，避免长任务的历史一直增长。 */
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

    // 网络重连只能基于已落盘的记忆继续，没有历史时不盲目重连
    private Decision reconnectDecision(String sessionId, String runId, String status, RunSignals signals) {
        if (!TaskControlStatus.FAILED.is(status) || signals.cancelled()
            || runStates != null && runStates.leaseLost(runId) || effectiveMaxNetworkAutoReconnect() <= 0
            || conversations.load(sessionId).isEmpty()) {
            return null;
        }
        return reconnectAttempt(sessionId, signals.transientModelError(), "检测到网络断开或服务端波动导致运行中断，进度已保存，正在自动重连续跑第 ");
    }

    /** 同一会话的重连共用次数，超过上限就把机会留给用户手动重试。 */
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

    /** 一轮正常跑完（无论成功、失败还是用户取消）时清掉连续框架异常计数。 */
    void noteRunSettled(String sessionId) {
        consecutiveInternalErrors.remove(sessionId);
    }

    /** 框架层意外异常收尾后的自动接手判断；返回 {@code null} 表示不继续。 */
    Decision decideAfterInfrastructureFailure(String sessionId, String runId, String status) {
        return decideAfterInfrastructureFailure(sessionId, runId, status, false);
    }

    /** 准备或收尾出错时，同时限制连续异常次数和整个会话的重连次数。 */
    Decision decideAfterInfrastructureFailure(String sessionId, String runId, String status, boolean canReplayInput) {
        int reconnectCap = effectiveMaxNetworkAutoReconnect();
        int consecutiveCap = effectiveMaxConsecutiveInternalErrors();
        if (!TaskControlStatus.FAILED.is(status) || runStates != null && runStates.leaseLost(runId) || reconnectCap <= 0
            || consecutiveCap <= 0 || (!canReplayInput && conversations.load(sessionId).isEmpty())) {
            return null;
        }
        // 同一处代码 bug 会让每一轮在同一位置抛异常，连续触顶即停止接手并交还用户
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

    // 目标模式且还没核验通过、也不是在等用户时，步数用完不应结束整个任务
    private boolean goalStillOpen(String sessionId) {
        TaskControlService.TaskContract task = taskControls.load(sessionId);
        if (task == null || task.execution() == null || !ExecutionMode.GOAL.is(task.execution().mode())) {
            return false;
        }
        // 全局没开自动目标模式，用户点名的 /goal 和自动任务仍可继续。
        boolean autoGoalEnabled = properties != null && properties.goalModeEnabledValue();
        boolean explicitOrAutomatedGoal = task.automation() != null || GoalMode.parse(task.originalGoal()).active();
        if (!autoGoalEnabled && !explicitOrAutomatedGoal) {
            return false;
        }
        // 等用户回应、已经核验或明确做不下去时，继续空跑都无济于事。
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

    /** 重连未真正启动时清空网络计数、连续异常计数与普通续跑计数，避免残留状态。 */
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

    /** 抹平空白差异，太长的缺项说明只保留摘要用于比较。 */
    private static String normalizeGapSignature(String gap) {
        String collapsed = WHITESPACE.matcher(Objects.toString(gap, "").strip()).replaceAll(" ");
        if (collapsed.isEmpty()) {
            return "";
        }
        return collapsed.length() <= MAX_GAP_SIGNATURE_CHARS ? collapsed : "sha256:" + Sha256.hex(collapsed);
    }
}
