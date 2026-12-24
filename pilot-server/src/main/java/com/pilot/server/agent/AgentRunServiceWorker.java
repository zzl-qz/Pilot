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
 * 工作线程执行与收尾结算协作者：维护 MDC 追踪上下文、驱动单轮准备/执行/收尾流程，并在退出时原子释放槽位与衔接排队消息。
 */
@Slf4j
class AgentRunServiceWorker {

    private final AgentRunServiceState state; // 共享运行态与依赖容器
    private final AgentRunServiceEvents events; // 运行事件发布协作者
    private final AgentRunServiceExecutionBuilder executionBuilder; // 运行上下文装配器
    private final AgentRunServiceExecutor executor; // 代理循环执行引擎
    private final AgentRunServiceRecovery recovery; // 自动续跑与故障恢复协作者
    private final AgentRunServiceQueueCoordinator queueCoordinator; // 队列与工作区占用协调器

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

    private void executeOnWorker(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, RunHandle handle, boolean continuation) {
        boolean alreadyCancelled;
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
            BudgetProgress before =
                BudgetProgress.from(state.getPlans().load(sessionId), state.getTaskControls().load(sessionId));
            PreparedRunContext runContext = executionBuilder.prepareExecutionContext(sessionId, runId, input,
                attachments != null && !attachments.isEmpty(), handle, continuation);
            ExecutionRunContext execution =
                executionBuilder.configureExecutionContext(sessionId, runId, runContext, handle);
            runPhase = RunPhase.EXECUTING;
            status = executor.execute(sessionId, runId, input, attachments, imagePositions, handle, continuation,
                execution);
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
        if (outcome.getRecoveryOrigin() != null && !continued) {
            recovery.continueAfterInfrastructureFailure(sessionId, runId, status, handle, outcome.getRecoveryOrigin());
        }
    }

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

    private static void restoreMdc(String key, String previous) {
        if (previous == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previous);
        }
    }
}
