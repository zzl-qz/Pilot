package com.pilot.server.agent;

import java.util.List;
import java.util.UUID;

import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Attachment;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.agent.AgentRunService.LaunchOptions;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;

import lombok.Getter;

/**
 * 自动续跑与框架故障恢复协作者：负责常规分段续跑、网络断线冷却重连以及准备/收尾阶段意外异常后的自动接手。
 */
class AgentRunServiceRecovery {

    private static final long COOLDOWN_POLL_SLICE_MS = 200L; // 冷却等待单次休眠切片，确保取消请求快速生效

    private final AgentRunServiceState state; // 共享运行态与依赖容器
    private final AgentRunServiceEvents events; // 运行事件发布协作者
    private final AgentRunServiceQueueCoordinator queueCoordinator; // 运行占位协调器
    private AgentRunServiceState.RunLauncher launcher; // 启动恢复运行的回调

    AgentRunServiceRecovery(AgentRunServiceState state, AgentRunServiceEvents events,
        AgentRunServiceQueueCoordinator queueCoordinator) {
        this.state = Checks.isNotNull(state, "state 不能为空");
        this.events = Checks.isNotNull(events, "events 不能为空");
        this.queueCoordinator = Checks.isNotNull(queueCoordinator, "queueCoordinator 不能为空");
    }

    void bindLauncher(AgentRunServiceState.RunLauncher launcher) {
        this.launcher = Checks.isNotNull(launcher, "launcher 不能为空");
    }

    /** 执行自动续跑决策：普通续跑直接启动，网络重连先做有界冷却。 */
    boolean continueAfterRun(String sessionId, String runId, String status, RunHandle handle, BudgetProgress before) {
        AutoContinuePolicy policy = state.getAutoContinuePolicy();
        AutoContinuePolicy.Decision decision = policy.decide(sessionId, runId, status,
            new AutoContinuePolicy.RunSignals(handle.cancelled.get(), handle.transientModelError), before);
        if (decision instanceof AutoContinuePolicy.Continue cont) {
            return startContinuationRun(sessionId, "run_" + UUID.randomUUID(), handle,
                new RunContinued(cont.attempt(), cont.cap(), cont.reason()), "自动续跑启动失败：", null);
        }
        if (decision instanceof AutoContinuePolicy.Reconnect reconnect) {
            if (!waitReconnectCooldown(handle)) {
                policy.abandonReconnect(sessionId);
                return false;
            }
            return startContinuationRun(sessionId, "run_" + UUID.randomUUID(), handle,
                new RunContinued(reconnect.attempt(), reconnect.cap(), reconnect.reason()), "网络自动续跑启动失败：",
                () -> policy.abandonReconnect(sessionId));
        }
        return false;
    }

    /** 框架层意外异常（非模型/网络错误）后的自动接手：首轮准备阶段可按原输入重放，其余阶段按落盘记忆续跑。 */
    boolean continueAfterInfrastructureFailure(String sessionId, String runId, String status, RunHandle handle,
        RecoveryOrigin origin) {
        AutoContinuePolicy policy = state.getAutoContinuePolicy();
        boolean replayPreparingInput = origin.getPhase() == RunPhase.PREPARING && !origin.isContinuation()
            && origin.getInput() != null && !origin.getInput().isBlank();
        AutoContinuePolicy.Decision decision =
            policy.decideAfterInfrastructureFailure(sessionId, runId, status, replayPreparingInput);
        if (!(decision instanceof AutoContinuePolicy.Reconnect reconnect)) {
            return false;
        }
        long delayMs = state.getTestSeams().getInfrastructureRecoveryDelayMs().getAsLong();
        if (!waitCooldown(handle, delayMs)) {
            policy.abandonReconnect(sessionId);
            return false;
        }
        String nextRunId =
            queueCoordinator.claimRun(sessionId, handle.planMode ? "plan" : "act", handle.collaborative).orElse(null);
        if (nextRunId == null) {
            policy.abandonReconnect(sessionId);
            return false;
        }
        RunContinued continuedEvent = new RunContinued(reconnect.attempt(), reconnect.cap(), reconnect.reason());
        if (replayPreparingInput) {
            return startPreparedReplayRun(sessionId, nextRunId, handle, origin, continuedEvent);
        }
        return startContinuationRun(sessionId, nextRunId, handle, continuedEvent, "意外异常后自动续跑启动失败：",
            () -> policy.abandonReconnect(sessionId));
    }

    private boolean startPreparedReplayRun(String sessionId, String runId, RunHandle handle, RecoveryOrigin origin,
        RunContinued continuedEvent) {
        List<Attachment> safeAttachments = Copies.list(origin.getAttachments());
        List<Integer> safePositions = Copies.list(origin.getImagePositions());
        TaskControlService.TaskContract previous = state.getTaskControls().load(sessionId);
        TaskControlService.Requirements requirements = previous == null ? null
            : new TaskControlService.Requirements(previous.constraints(), previous.acceptance(), previous.automation());
        LaunchOptions options =
            LaunchOptions.begin().skill(handle.skill).planMode(handle.planMode).collaborative(handle.collaborative)
                .reasoningEffort(handle.reasoningEffort).modelProfileId(handle.modelProfileId).boost(handle.boostMode);
        return startRecoveredRun(sessionId, runId,
            new RecoveredLaunch(new RunStarted(origin.getInput(), safeAttachments, safePositions), continuedEvent,
                origin.getInput(), safeAttachments, safePositions, requirements, options, "意外异常后自动重新接手启动失败：",
                () -> state.getAutoContinuePolicy().abandonReconnect(sessionId)));
    }

    private boolean startContinuationRun(String sessionId, String runId, RunHandle handle, RunContinued continuedEvent,
        String failurePrefix, Runnable onFailure) {
        return startRecoveredRun(sessionId, runId, new RecoveredLaunch(new RunStarted("（继续上一次未完成的任务）"),
            continuedEvent, null, List.of(), List.of(), null, LaunchOptions.continuation(handle), failurePrefix,
            onFailure));
    }

    private boolean startRecoveredRun(String sessionId, String runId, RecoveredLaunch spec) {
        try {
            events.publish(sessionId, runId, spec.getStartedEvent());
            events.publish(sessionId, runId, spec.getContinuedEvent());
            AgentRunServiceState.RunLauncher activeLauncher = Checks.isNotNull(launcher, "launcher 尚未绑定");
            activeLauncher.launch(sessionId, runId, spec.getInput(), spec.getAttachments(), spec.getImagePositions(),
                spec.getRequirements(), spec.getOptions());
            return true;
        } catch (RuntimeException e) {
            if (spec.getOnFailure() != null) {
                spec.getOnFailure().run();
            }
            state.getTaskControls().status(sessionId, TaskControlStatus.FAILED);
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            events.publish(sessionId, runId,
                new RunFailed(RunFailureCode.INTERNAL_ERROR, spec.getFailurePrefix() + detail, true));
            state.getRegistry().unregister(runId);
            if (state.getRunStates() != null) {
                state.getRunStates().finish(sessionId, runId, TaskControlStatus.FAILED.name());
            }
            return false;
        }
    }

    private boolean waitReconnectCooldown(RunHandle handle) {
        return waitCooldown(handle, state.getTestSeams().getNetworkReconnectDelayMs().getAsLong());
    }

    private boolean waitCooldown(RunHandle handle, long delayMs) {
        long remaining = delayMs;
        while (remaining > 0L) {
            if (handle.cancelled.get()) {
                return false;
            }
            long slice = Math.min(COOLDOWN_POLL_SLICE_MS, remaining);
            try {
                Thread.sleep(slice);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            remaining -= slice;
        }
        return !handle.cancelled.get();
    }

    /** 标识一轮运行的当前执行阶段，用于区分准备/收尾框架故障与主循环内已结算的模型失败。 */
    enum RunPhase {
        PREPARING, EXECUTING, SETTLING
    }

    /** 框架故障自动重放/续跑所需的现场快照。 */
    @Getter
    static class RecoveryOrigin {

        private final RunPhase phase; // 发生异常的阶段
        private final boolean continuation; // 原运行是否属于续跑
        private final String input; // 原始用户输入
        private final List<Attachment> attachments; // 原始附件列表
        private final List<Integer> imagePositions; // 原始图片占位位置

        RecoveryOrigin(RunPhase phase, boolean continuation, String input, List<Attachment> attachments,
            List<Integer> imagePositions) {
            this.phase = phase;
            this.continuation = continuation;
            this.input = input;
            this.attachments = attachments;
            this.imagePositions = imagePositions;
        }
    }

    /** 工作线程单轮执行收尾结果快照。 */
    @Getter
    static class WorkerOutcome {

        private final String status; // 最终状态码
        private final boolean continued; // 是否已衔接启动自动续跑
        private final boolean resultCaptured; // 是否已抓取结果快照
        private final long startedAt; // 工作线程开始时间戳（毫秒）
        private final RecoveryOrigin recoveryOrigin; // 需要框架层重放/接手时的故障现场

        WorkerOutcome(String status, boolean continued, boolean resultCaptured, long startedAt,
            RecoveryOrigin recoveryOrigin) {
            this.status = status;
            this.continued = continued;
            this.resultCaptured = resultCaptured;
            this.startedAt = startedAt;
            this.recoveryOrigin = recoveryOrigin;
        }
    }

    @Getter
    private static class RecoveredLaunch {

        private final RunStarted startedEvent; // 恢复轮启动事件
        private final RunContinued continuedEvent; // 恢复轮续跑说明事件
        private final String input; // 恢复轮用户输入（续跑为空）
        private final List<Attachment> attachments; // 恢复轮附件
        private final List<Integer> imagePositions; // 恢复轮图片位置
        private final TaskControlService.Requirements requirements; // 恢复轮任务要求
        private final LaunchOptions options; // 恢复轮启动选项
        private final String failurePrefix; // 启动失败时的错误前缀
        private final Runnable onFailure; // 启动失败时的清理回调

        RecoveredLaunch(RunStarted startedEvent, RunContinued continuedEvent, String input, List<Attachment> attachments,
            List<Integer> imagePositions, TaskControlService.Requirements requirements, LaunchOptions options,
            String failurePrefix, Runnable onFailure) {
            this.startedEvent = startedEvent;
            this.continuedEvent = continuedEvent;
            this.input = input;
            this.attachments = attachments;
            this.imagePositions = imagePositions;
            this.requirements = requirements;
            this.options = options;
            this.failurePrefix = failurePrefix;
            this.onFailure = onFailure;
        }
    }
}
