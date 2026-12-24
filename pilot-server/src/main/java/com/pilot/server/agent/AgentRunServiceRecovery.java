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
 * 一轮结束后还要继续时，在这里决定是接着原对话跑，还是把还没送进对话的输入重新提交。
 * 是否值得再试由 {@link AutoContinuePolicy} 判断。
 */
class AgentRunServiceRecovery {

    private static final long COOLDOWN_POLL_SLICE_MS = 200L; // 冷却等待单次休眠切片，确保取消请求快速生效

    private final AgentRunServiceState state; // 读取重试条件与等待时间，续跑启动失败时释放占用
    private final AgentRunServiceEvents events; // 通知会话已经开始续跑，或说明为什么启动失败
    private final AgentRunServiceQueueCoordinator queueCoordinator; // 重试前重新申请工作区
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
        // 普通续跑立刻接下一段，网络故障则先等一会儿再试。
        if (decision instanceof AutoContinuePolicy.Continue cont) {
            return startContinuationRun(sessionId, "run_" + UUID.randomUUID(), handle,
                new RunContinued(cont.attempt(), cont.cap(), cont.reason()), "自动续跑启动失败：", null);
        }
        if (!(decision instanceof AutoContinuePolicy.Reconnect reconnect)) return false;
        // 等待期间用户可能点了停止，取消这次重连也要清掉预约。
        if (!waitReconnectCooldown(handle)) {
            policy.abandonReconnect(sessionId);
            return false;
        }
        return startContinuationRun(sessionId, "run_" + UUID.randomUUID(), handle,
            new RunContinued(reconnect.attempt(), reconnect.cap(), reconnect.reason()), "网络自动续跑启动失败：",
            () -> policy.abandonReconnect(sessionId));
    }

    /** 框架层意外异常（非模型/网络错误）后的自动接手：首轮准备阶段可按原输入重放，其余阶段按落盘记忆续跑。 */
    boolean continueAfterInfrastructureFailure(String sessionId, String runId, String status, RunHandle handle,
        RecoveryOrigin origin) {
        AutoContinuePolicy policy = state.getAutoContinuePolicy();
        // 准备阶段失败时用户消息可能还没进历史，只有这种情况才重新提交原输入。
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
        // 冷却期间目录可能已被别人占用，重试前得重新申请。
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

    /** 还没正式执行就失败了，重试时把原图、位置和任务要求一起带回去。 */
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

    /** 已经进入对话的输入不用再发，继续提示只给界面显示。 */
    private boolean startContinuationRun(String sessionId, String runId, RunHandle handle, RunContinued continuedEvent,
        String failurePrefix, Runnable onFailure) {
        return startRecoveredRun(sessionId, runId, new RecoveredLaunch(new RunStarted("（继续上一次未完成的任务）"),
            continuedEvent, null, List.of(), List.of(), null, LaunchOptions.continuation(handle), failurePrefix,
            onFailure));
    }

    /** 不管是补发原输入还是接着跑，界面都要能跟到新的运行编号。 */
    private boolean startRecoveredRun(String sessionId, String runId, RecoveredLaunch spec) {
        try {
            // 先通知新一轮已经开始，再说明这次为何自动恢复。
            events.publish(sessionId, runId, spec.getStartedEvent());
            events.publish(sessionId, runId, spec.getContinuedEvent());
            AgentRunServiceState.RunLauncher activeLauncher = Checks.isNotNull(launcher, "launcher 尚未绑定");
            activeLauncher.launch(sessionId, runId, spec.getInput(), spec.getAttachments(), spec.getImagePositions(),
                spec.getRequirements(), spec.getOptions());
            return true;
        } catch (RuntimeException e) {
            // 启动失败也得释放重连名额和目录，免得下次手动继续被挡住。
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

    /** 把等待拆成短段，用户取消时不用等完全部冷却时间。 */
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
                // 把中断标记还给上层，当前这次重连就到此为止。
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
