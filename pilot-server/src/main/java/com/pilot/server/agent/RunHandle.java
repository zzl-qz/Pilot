package com.pilot.server.agent;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.pilot.server.usage.BudgetSettings.Snapshot;

/**
 * 一次运行的会话内状态：取消与暂停标记、待批/待答集合、执行模式、幂等账本归属和检查点时间。
 *
 * <p>由 {@link AgentRunService} 独占读写，所以字段保持包内可见；不要把实例交给其他包长期持有。
 */
final class RunHandle {
    final AtomicBoolean cancelled = new AtomicBoolean(false);
    final Set<String> pendingApprovals = ConcurrentHashMap.newKeySet();
    final Set<String> pendingQuestions = ConcurrentHashMap.newKeySet();
    final String sessionId;
    /** 用户显式点名的技能；仅本次 run 注入，自动继续/排队/重放不继承。 */
    final String skill;
    /** 显式只读分析/规划模式（mode="plan"）：剥离写工具并置 readOnlySession=true。 */
    final boolean planMode;
    /** 同目录协同并行模式（conflictPolicy="coordinate"）：跨自动续跑保持协同态。 */
    final boolean collaborative;
    /** 跨重启与跨分段共享的幂等账本组 ID。 */
    final String journalGroupId;
    /** 续跑前检查点的更新时间，用于 ReadGuard 安全预热（仅登记未变文件）。 */
    final Instant previousCheckpointAt;
    /** 本轮按次覆盖的推理力度（low/medium/high/max），为空时沿用全局设置。 */
    final String reasoningEffort;
    /** 本轮按次指定的模型预设 ID 或模型名（供定时任务/单轮覆写），为空时沿用全局设置。 */
    final String modelProfileId;
    /** 本轮是否显式激活 /boost 多假设深推理模式。 */
    final boolean boostMode;
    volatile boolean accepting = true;
    volatile boolean paused;
    volatile boolean sawRetryOrWakeup;
    volatile boolean transientModelError;
    volatile boolean settledModelFailure;
    /** 上一轮为规划模式且本轮携带明确批准指令切入执行模式：直接进入 IMPLEMENTING，保留原目标与计划清单。 */
    volatile boolean planApprovedFromPriorTurn;
    /** 本次运行是否为续跑（自动续跑 / PAUSED 恢复 / 重启接管）。 */
    volatile boolean continuation;
    /** 当前运行的工作流写门禁断言，供 SubagentService 实时校验派生/恢复可写子代理。 */
    final AtomicReference<BooleanSupplier> writesAllowed = new AtomicReference<>(() -> true);
    /** 非用户取消的中断原因（如服务重启）；为空表示普通取消/暂停。 */
    volatile String interruptedReason;
    /** 成本预算上限触发原因；为空表示未因预算上限中止。 */
    volatile String budgetExceededReason;
    volatile Snapshot budgetCaps;
    volatile double todayPriorUsd;
    volatile Future<?> future;
    volatile Thread workerThread;

    record ExecutionTuning(String reasoningEffort, String modelProfileId, boolean boostMode) {
        static final ExecutionTuning DEFAULT = new ExecutionTuning(null, null, false);
    }

    RunHandle(String sessionId, String skill, boolean planMode, boolean collaborative, String journalGroupId,
        Instant previousCheckpointAt) {
        this(sessionId, skill, planMode, collaborative, journalGroupId, previousCheckpointAt, ExecutionTuning.DEFAULT);
    }

    RunHandle(String sessionId, String skill, boolean planMode, boolean collaborative, String journalGroupId,
        Instant previousCheckpointAt, ExecutionTuning tuning) {
        ExecutionTuning effective = tuning == null ? ExecutionTuning.DEFAULT : tuning;
        this.sessionId = sessionId;
        this.skill = skill == null || skill.isBlank() ? null : skill.strip();
        this.planMode = planMode;
        this.collaborative = collaborative;
        this.journalGroupId = journalGroupId;
        this.previousCheckpointAt = previousCheckpointAt;
        this.reasoningEffort = effective.reasoningEffort() == null || effective.reasoningEffort().isBlank() ? null
            : effective.reasoningEffort().strip();
        this.modelProfileId = effective.modelProfileId() == null || effective.modelProfileId().isBlank() ? null
            : effective.modelProfileId().strip();
        this.boostMode = effective.boostMode();
    }
}
