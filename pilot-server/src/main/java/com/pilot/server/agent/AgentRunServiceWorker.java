package com.pilot.server.agent;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.slf4j.MDC;

import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.message.Attachment;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.server.agent.AgentRunServiceRecovery.RecoveryOrigin;
import com.pilot.server.agent.AgentRunServiceRecovery.RunPhase;
import com.pilot.server.agent.AgentRunServiceRecovery.WorkerOutcome;
import com.pilot.server.run.TaskControlStatus;

import lombok.extern.slf4j.Slf4j;

/**
 * 一次运行在工作线程上的完整顺序。先准备模型和工具，再执行，最后无论成败都要放开目录、处理队列。
 * 出错时要记住失败发生在哪一步，否则重试可能把用户消息发两遍。
 */
@Slf4j
class AgentRunServiceWorker {

    private final AgentRunServiceState state; // 收尾时保存结果并注销任务
    private final AgentRunServiceEvents events; // 任务结束后通知派出任务的会话
    private final AgentRunServiceExecutionBuilder executionBuilder; // 为当前会话选好模型、权限和工具
    private final AgentRunServiceExecutor executor; // 区分新输入和续跑，调用主循环
    private final AgentRunServiceRecovery recovery; // 判断这轮结束后是否还要重试
    private final AgentRunServiceQueueCoordinator queueCoordinator; // 接着处理排队消息，唤醒等待工作区的其他会话

    AgentRunServiceWorker(AgentRunServiceState state, AgentRunServiceEvents events,
        AgentRunServiceExecutionBuilder executionBuilder, AgentRunServiceExecutor executor,
        AgentRunServiceRecovery recovery, AgentRunServiceQueueCoordinator queueCoordinator) {
        this.state = Checks.isNotNull(state, "state 不能为空");
        this.events = Checks.isNotNull(events, "events 不能为空");
        this.executionBuilder = Checks.isNotNull(executionBuilder, "executionBuilder 不能为空");
        this.executor = Checks.isNotNull(executor, "executor 不能为空");
        this.recovery = Checks.isNotNull(recovery, "recovery 不能为空");
        this.queueCoordinator = Checks.isNotNull(queueCoordinator, "queueCoordinator 不能为空");
    }

    // 工作线程入口：注入 sessionId/runId 到 MDC，确保无论如何结束都注销槽位
    void runOnWorker(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, RunHandle handle, boolean continuation) {
        String previousSessionId = MDC.get("sessionId");
        String previousRunId = MDC.get("runId");
        MDC.put("sessionId", sessionId);
        MDC.put("runId", runId);
        try {
            executeOnWorker(sessionId, runId, input, attachments, imagePositions, handle, continuation);
        } finally {
            restoreMdc("sessionId", previousSessionId);
            restoreMdc("runId", previousRunId);
        }
    }

    /** 从开始准备到保存结果，记清出错时走到了哪一步，恢复时才知道能否重发原输入。 */
    private void executeOnWorker(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, RunHandle handle, boolean continuation) {
        boolean alreadyCancelled;
        // 登记线程和检查提前取消必须一起做，避免错过刚好同时到来的停止请求。
        synchronized (handle) {
            handle.workerThread = Thread.currentThread();
            alreadyCancelled = handle.cancelled.get();
        }
        if (alreadyCancelled) {
            // 若取消请求在工作线程绑定前已到达，立即置位中断标记使后续步骤零延迟退出
            Thread.currentThread().interrupt();
        }
        long startedAt = System.currentTimeMillis();
        String status = TaskControlStatus.FAILED.name();
        boolean continued = false;
        boolean resultCaptured = false;
        boolean infrastructureFailure = false;
        boolean failedByCancellation = false;
        RunPhase runPhase = RunPhase.PREPARING;
        try {
            state.getTestSeams().getPrepareHook().run();
            // 先记下开跑前的进度，触及预算时才能判断这一轮有没有往前走。
            BudgetProgress before =
                BudgetProgress.from(state.getPlans().load(sessionId), state.getTaskControls().load(sessionId));
            PreparedRunContext runContext = executionBuilder.prepareExecutionContext(sessionId, runId, input,
                attachments != null && !attachments.isEmpty(), handle, continuation);
            ExecutionRunContext execution =
                executionBuilder.configureExecutionContext(sessionId, runId, runContext, handle);
            runPhase = RunPhase.EXECUTING;
            status = executor.execute(sessionId, runId, input, attachments, imagePositions, handle, continuation,
                execution);
            // 区分执行过程中和保存结果时的故障，不能因为收尾报错就把操作重做一遍。
            runPhase = RunPhase.SETTLING;
            state.captureResult(sessionId, runId);
            resultCaptured = true;
            state.getAutoContinuePolicy().noteRunSettled(sessionId);
            continued = recovery.continueAfterRun(sessionId, runId, status, handle, before);
        } catch (Throwable e) {
            log.error("Run {} 收尾失败", runId, e);
            state.getTaskControls().status(sessionId, TaskControlStatus.FAILED);
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            events.publish(sessionId, runId,
                new RunFailed(RunFailureCode.INTERNAL_ERROR, "执行失败：" + detail, !(e instanceof Error)));
            // 仅准备/收尾阶段框架异常且非用户取消、非循环内已结算模型错误时才触发框架接手
            infrastructureFailure = runPhase != RunPhase.EXECUTING && !handle.settledModelFailure
                && !AgentRunServiceEvents.isSettledModelFailure(status);
            failedByCancellation = handle.cancelled.get();
            if (e instanceof VirtualMachineError || e instanceof ThreadDeath) {
                throw (Error)e;
            }
        } finally {
            RecoveryOrigin recoveryOrigin = infrastructureFailure && !failedByCancellation
                ? new RecoveryOrigin(runPhase, continuation, input, attachments, imagePositions) : null;
            finishWorkerLifecycle(sessionId, runId, handle,
                new WorkerOutcome(status, continued, resultCaptured, startedAt, recoveryOrigin));
        }
    }

    /** 结束这一轮，决定把会话留给续跑、交给排队消息，还是通知其他会话接手。 */
    private void finishWorkerLifecycle(String sessionId, String runId, RunHandle handle, WorkerOutcome outcome) {
        String status = outcome.getStatus();
        boolean continued = outcome.isContinued();
        synchronized (handle) {
            handle.workerThread = null;
            handle.accepting = false;
        }
        state.getRuns().remove(runId, handle);
        state.releaseWaiters(handle, null);
        releaseBrowserControlQuietly(sessionId, continued);
        // 部分交付不是失败：runs 表记为 INTERRUPTED，与检查点可恢复语义一致
        // 部分完成还能继续，运行记录里要留成可恢复的状态。
        String recordedStatus = RunFailureCode.TASK_INCOMPLETE.is(status) ? "INTERRUPTED" : status;
        try {
            state.getRunRepository().finished(runId, recordedStatus, Instant.now());
        } catch (RuntimeException e) {
            log.warn("记录 run {} 结束状态失败", runId, e);
        }
        if (state.getRunStates() != null) {
            state.getRunStates().finish(sessionId, runId, recordedStatus);
        }
        if (!outcome.isResultCaptured()) {
            state.captureResult(sessionId, runId);
        }
        state.getExtensions().cancelSubagents(runId);
        try {
            // 先记住要释放的目录，再注销运行，否则后面不知道要叫醒谁。
            List<Path> releasedWorkspaces = state.getSessionQueue().withQueue(sessionId, queue -> {
                List<Path> released = state.getRegistry().lockOfSession(sessionId)
                    .map(lock -> lock.workspaces().stream().map(Path::of).toList()).orElse(List.of());
                // 释放槽位与拉起排队消息必须保持原子衔接，防止 HTTP 新请求抢进交接窗口
                state.getRegistry().unregister(runId);
                if (!continued && TaskControlStatus.COMPLETED.is(status) && !handle.cancelled.get()) {
                    queueCoordinator.drainQueue(sessionId, queue);
                }
                return released;
            });
            if (!continued) {
                releaseSessionClaimsAndNotifyPeers(sessionId);
                queueCoordinator.wakeWaitingWorkspaceSessions(sessionId, releasedWorkspaces);
                events.notifyDelegationSettledAsync(sessionId);
            }
        } catch (RuntimeException e) {
            log.error("会话 {} 的排队消息交接失败，保留队列等待重试", sessionId, e);
        } finally {
            state.getMetrics().recordRun(status, System.currentTimeMillis() - outcome.getStartedAt());
        }
        // 发生意外时要等旧运行释放目录后再重试，否则会和自己争用工作区。
        if (outcome.getRecoveryOrigin() != null && !continued) {
            recovery.continueAfterInfrastructureFailure(sessionId, runId, status, handle, outcome.getRecoveryOrigin());
        }
    }

    /** 只是切到下一段时保留浏览器控制权，免得续跑一开始就丢掉当前页面。 */
    private void releaseBrowserControlQuietly(String sessionId, boolean continued) {
        if (continued || state.getPreparation() == null) return;
        try {
            state.getPreparation().releaseBrowserControl(sessionId);
        } catch (RuntimeException e) {
            log.warn("清理会话 {} 浏览器控制态失败", sessionId, e);
        }
    }

    private void releaseSessionClaimsAndNotifyPeers(String sessionId) {
        Optional<String> title = state.getSessions().find(sessionId).map(Session::title);
        state.getExtensions().releaseClaimsAndNotifyPeers(sessionId, title,
            notice -> queueCoordinator.steer(notice.peerSessionId(), notice.message()));
    }

    /** 恢复进入工作线程之前的日志标记，别让下一项任务沿用这轮的编号。 */
    private static void restoreMdc(String key, String previous) {
        if (previous == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previous);
        }
    }
}
