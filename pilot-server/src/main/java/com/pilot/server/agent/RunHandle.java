package com.pilot.server.agent;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.pilot.server.usage.BudgetSettings.Snapshot;

import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * 工作线程和暂停、停止按钮共用这一份记录。除了取消标记，还要记下有哪些审批和提问正在等用户。
 */
class RunHandle {

    final AtomicBoolean cancelled = new AtomicBoolean(false); // 取消标记
    final Set<String> pendingApprovals = ConcurrentHashMap.newKeySet(); // 挂起中的审批调用 ID
    final Set<String> pendingQuestions = ConcurrentHashMap.newKeySet(); // 挂起中的提问调用 ID
    final String sessionId; // 所属会话 ID
    final String skill; // 本轮使用的技能，续跑时可从先前的运行记录恢复
    final boolean planMode; // 是否处于只读规划模式
    final boolean collaborative; // 是否处于同目录协同并行模式
    final String journalGroupId; // 跨重启与分段续跑共享的幂等账本组 ID
    final Instant previousCheckpointAt; // 续跑前检查点时间，用于 ReadGuard 安全预热
    final String reasoningEffort; // 按轮覆盖的推理力度（为空时沿用全局配置）
    final String modelProfileId; // 按轮指定的模型预设或模型名
    final boolean boostMode; // 是否启用 /boost 多假设深推理模式
    volatile boolean accepting = true; // 是否仍接收实时纠偏与暂停指令
    volatile boolean paused; // 是否由用户主动暂停
    volatile boolean sawRetryOrWakeup; // 本轮是否经历过重试或休眠唤醒
    volatile boolean transientModelError; // 本轮是否出现可自动重连续跑的瞬态模型错误
    volatile boolean settledModelFailure; // 循环内是否已结算模型类失败
    volatile boolean planApprovedFromPriorTurn; // 上一轮为规划模式且本轮收到明确批准，直接切入实施阶段
    volatile boolean continuation; // 本轮是否为自动续跑/恢复/重启接管
    final AtomicReference<BooleanSupplier> writesAllowed = new AtomicReference<>(() -> true); // 当前工作流写门禁断言
    volatile String interruptedReason; // 非用户取消的中断说明（如服务重启）
    volatile String budgetExceededReason; // 触发成本预算上限时的中止原因
    volatile Snapshot budgetCaps; // 本轮生效的成本预算快照
    volatile double todayPriorUsd; // 本轮开始前当日已消耗费用（美元）
    volatile Future<?> future; // 工作线程提交句柄
    volatile Thread workerThread; // 当前执行工作线程

    /** 按轮覆盖的推理与模型调优参数。 */
    @Getter
    @EqualsAndHashCode
    static class ExecutionTuning {

        static final ExecutionTuning DEFAULT = new ExecutionTuning(null, null, false);

        private final String reasoningEffort; // 推理力度覆写
        private final String modelProfileId; // 模型预设覆写
        private final boolean boostMode; // 是否启用 /boost

        ExecutionTuning(String reasoningEffort, String modelProfileId, boolean boostMode) {
            this.reasoningEffort = reasoningEffort;
            this.modelProfileId = modelProfileId;
            this.boostMode = boostMode;
        }
    }

    RunHandle(String sessionId, String skill, boolean planMode, boolean collaborative, String journalGroupId,
        Instant previousCheckpointAt) {
        this(sessionId, skill, planMode, collaborative, journalGroupId, previousCheckpointAt, ExecutionTuning.DEFAULT);
    }

    /** 空白技能名、模型名和推理强度都按没指定处理，避免覆盖会话默认选择。 */
    RunHandle(String sessionId, String skill, boolean planMode, boolean collaborative, String journalGroupId,
        Instant previousCheckpointAt, ExecutionTuning tuning) {
        ExecutionTuning effective = tuning == null ? ExecutionTuning.DEFAULT : tuning;
        this.sessionId = sessionId;
        this.skill = normalizeBlank(skill);
        this.planMode = planMode;
        this.collaborative = collaborative;
        this.journalGroupId = journalGroupId;
        this.previousCheckpointAt = previousCheckpointAt;
        this.reasoningEffort = normalizeBlank(effective.getReasoningEffort());
        this.modelProfileId = normalizeBlank(effective.getModelProfileId());
        this.boostMode = effective.isBoostMode();
    }

    private static String normalizeBlank(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
