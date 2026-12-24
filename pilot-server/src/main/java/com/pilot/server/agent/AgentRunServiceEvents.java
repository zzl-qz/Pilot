package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.RunRetrying;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.http.BoundedHttp;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.tool.agent.AskUserTool;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.provider.WireClient;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.GoalMode;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;
import com.pilot.server.usage.BudgetSettings;

import lombok.extern.slf4j.Slf4j;

/**
 * 把主循环发来的事件记到会话里，再通知界面和其他会话。
 * 暂停、取消和超支都可能打断同一个请求，这里还要根据停止原因把任务状态写对。
 */
@Slf4j
class AgentRunServiceEvents {

    private static final long[] TERMINAL_RETRY_BACKOFF_MS = {25L, 50L, 100L}; // 终态事件遇到 SQLite 锁竞争时的退避时长
    private static final Set<TaskControlStatus> PRESERVED_FAILURE_STATUSES =
        Set.of(TaskControlStatus.BLOCKED, TaskControlStatus.BUDGET_LIMITED, TaskControlStatus.WAITING,
            TaskControlStatus.NEED_INPUT, TaskControlStatus.UNVERIFIED, TaskControlStatus.NO_PROGRESS,
            TaskControlStatus.REVIEW_UNAVAILABLE, TaskControlStatus.VERIFICATION_FAILED); // 保留同名任务状态的失败码集合

    private final AgentRunServiceState state; // 发布事件时同步任务状态和检查点
    private final AgentRunServiceNotifications notifications; // 旁路通知与委派收尾派发器

    AgentRunServiceEvents(AgentRunServiceState state, AgentRunServiceNotifications notifications) {
        this.state = Checks.isNotNull(state, "state 不能为空");
        this.notifications = Checks.isNotNull(notifications, "notifications 不能为空");
    }

    /** 将运行事件转成任务状态和持久回执；临时预览事件不进入持久化链路。 */
    Consumer<SessionEvent> runEventSink(String sessionId, String runId, RunHandle handle, PlanSink planSink,
        RunUsageAccumulator runUsage, AtomicReference<RunCompleted> lastCompleted,
        AtomicReference<AgentLoop> activeLoopRef) {
        return event -> {
            // 预览片段只推给当前界面，不写会话历史，重连后不回放临时片段
            if (event.type().ephemeral()) {
                state.getSessions().preview(sessionId, runId, event);
                return;
            }
            recordRunSignals(sessionId, handle, lastCompleted, event);
            if (event instanceof RunUsageUpdated usage) {
                // 与子代理及逐请求报告共用发布顺序，防止较小的累计值迟到覆盖最终费用
                synchronized (runUsage) {
                    RunUsageUpdated merged = runUsage.main(usage);
                    if (runUsage.shouldPublish(merged)) {
                        deliverRunEvent(sessionId, runId, merged, null);
                    }
                }
                return;
            }
            SessionEvent delivered = settleTaskControlEvent(sessionId, handle, planSink, event);
            deliverRunEvent(sessionId, runId, delivered, activeLoopRef.get());
        };
    }

    /** 先把运行状态记好再通知外面，收到事件的人可能马上来查最新进度。 */
    void deliverRunEvent(String sessionId, String runId, SessionEvent delivered, AgentLoop activeLoop) {
        state.getMetrics().count("event." + delivered.type().wireName());
        if (isTerminalEvent(delivered)) {
            // 收到终止事件的客户端会立即请求本轮补丁，先保存快照完成态
            state.finishSnapshots(runId);
        }
        // 事件落库同时推进可恢复检查点，重启后能说清停在哪与下一步动作
        if (state.getRunStates() != null) {
            state.getRunStates().onEvent(sessionId, runId, delivered);
        }
        publish(sessionId, runId, delivered);
        state.getExtensions().notifyInteractionHub(sessionId, runId, delivered);
        notifications.fireNotificationHook(sessionId, runId, activeLoop, delivered);
    }

    /** 最后一条消息丢了，界面可能一直显示运行中，所以只对结束事件额外重试。 */
    void publish(String sessionId, String runId, SessionEvent event) {
        int maxAttempts = isTerminalEvent(event) ? TERMINAL_RETRY_BACKOFF_MS.length + 1 : 1;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (tryPublishOnce(sessionId, runId, event, attempt, maxAttempts)) break;
        }
        state.getExtensions().relayCoordinationEvent(sessionId, runId, event);
        if (event instanceof ApprovalRequired) {
            notifications.notifyDelegationSettledAsync(sessionId);
        }
    }

    /** 返回 false 才需要下一次尝试。非锁冲突的异常反复重试也没用。 */
    private boolean tryPublishOnce(String sessionId, String runId, SessionEvent event, int attempt, int maxAttempts) {
        try {
            state.getSessions().publish(sessionId, runId, event);
            return true;
        } catch (RuntimeException e) {
            if (attempt + 1 < maxAttempts && isSqliteBusy(e)) {
                sleepRetryBackoff(TERMINAL_RETRY_BACKOFF_MS[attempt]);
                return false;
            }
            log.warn("Dropped event {} for session {}", event.type().wireName(), sessionId, e);
            return true;
        }
    }

    void notifyDelegationSettledAsync(String sessionId) {
        notifications.notifyDelegationSettledAsync(sessionId);
    }

    void fireNotificationHook(String sessionId, String runId, AgentLoop loop, SessionEvent event) {
        notifications.fireNotificationHook(sessionId, runId, loop, event);
    }

    /** 子任务用掉的额度既要从目标预算里扣，也要计入界面显示的总用量。 */
    SpawnAgentTool.UsageSink childUsageSink(GoalExecutionPolicy goalPolicy, RunUsageAccumulator runUsage,
        String sessionId, String runId) {
        SpawnAgentTool.UsageSink taskChildUsage =
            goalPolicy == null ? SpawnAgentTool.UsageSink.none() : goalPolicy.subagentUsageSink();
        return new SpawnAgentTool.UsageSink() {
            @Override
            public void beforeRequest() {
                taskChildUsage.beforeRequest();
            }

            @Override
            public void afterRequest(long activeMillis, ModelUsage usage) {
                try {
                    taskChildUsage.afterRequest(activeMillis, usage);
                } finally {
                    // 即使预算检查抛错，请求已经发生。多个子任务也可能同时回来记账。
                    synchronized (runUsage) {
                        RunUsageUpdated merged = runUsage.child(usage);
                        if (runUsage.shouldPublish(merged)) {
                            state.getMetrics().count("event." + merged.type().wireName());
                            publish(sessionId, runId, merged);
                        }
                    }
                }
            }
        };
    }

    /** 同时检查本轮和当天的费用，超出任意一项就停下本轮。 */
    void enforceBudgetCap(String runId, RunHandle handle, RunUsageAccumulator runUsage, BudgetSettings.Snapshot caps,
        double todayPriorUsd) {
        if (handle.budgetExceededReason != null || caps == null
            || (caps.runCostCapUsd() <= 0.0 && caps.dailyCostCapUsd() <= 0.0)) {
            return;
        }
        // 今日总额要加上开跑之前的费用，单次限额则只看这轮。
        double runUsd = runUsage.usdCost();
        String reason = null;
        if (caps.runCostCapUsd() > 0.0 && runUsd > caps.runCostCapUsd()) {
            reason = String.format(Locale.ROOT, "单次运行费用 $%.4f 已超过上限 $%.4f，本次运行已中止。", runUsd, caps.runCostCapUsd());
        } else if (caps.dailyCostCapUsd() > 0.0 && (todayPriorUsd + runUsd) > caps.dailyCostCapUsd()) {
            reason = String.format(Locale.ROOT, "今日累计费用 $%.4f 已超过每日上限 $%.4f，本次运行已中止。", todayPriorUsd + runUsd,
                caps.dailyCostCapUsd());
        }
        if (reason == null) {
            return;
        }
        // 先记下停下来的原因，收到取消事件时才能区分超支和用户主动停止。
        handle.budgetExceededReason = reason;
        log.warn("Run {} triggered cost budget cap: {}", runId, reason);
        boolean firstCancel;
        Thread worker;
        synchronized (handle) {
            handle.accepting = false;
            firstCancel = !handle.cancelled.getAndSet(true);
            worker = handle.workerThread;
        }
        // 请求可能还卡在网络读取上。只打断其他线程，留当前线程做完收尾。
        if (worker != null && worker != Thread.currentThread()) {
            worker.interrupt();
            BoundedHttp.abortThread(worker);
            WireClient.abortThread(worker);
        }
        if (firstCancel) {
            state.releaseWaiters(handle, reason);
        }
    }

    // 循环已经把模型错误写进运行结果时，异常只是同一个错误的余波，不再当成框架故障重跑
    static boolean isSettledModelFailure(String status) {
        return RunFailureCode.MODEL_ERROR.is(status) || RunFailureCode.MODEL_NETWORK.is(status)
            || RunFailureCode.MODEL_INCOMPLETE.is(status) || RunFailureCode.MODEL_REPEATED.is(status);
    }

    static boolean preservedAsTaskStatus(String code) {
        return WireEnum.parse(TaskControlStatus.class, code).filter(PRESERVED_FAILURE_STATUSES::contains).isPresent();
    }

    /** 记下重试、审批和提问情况，取消时才知道还要唤醒谁。 */
    private void recordRunSignals(String sessionId, RunHandle handle, AtomicReference<RunCompleted> lastCompleted,
        SessionEvent event) {
        if (event instanceof RunRetrying) {
            handle.sawRetryOrWakeup = true;
        } else if (event instanceof RunContinued continued && continued.reason().contains("休眠唤醒")) {
            handle.sawRetryOrWakeup = true;
        }
        if (event instanceof RunCompleted completed) {
            lastCompleted.set(completed);
        }
        // 先登记再看取消标记，避免刚好在取消之后又挂上一条没人处理的审批。
        if (event instanceof ApprovalRequired approval) {
            handle.pendingApprovals.add(approval.callId());
            if (handle.cancelled.get() || state.getSessionQueue().hasSteering(sessionId)) {
                state.getApprovals().resolve(approval.callId(), false);
            }
        } else if (event instanceof ApprovalResolved approval) {
            handle.pendingApprovals.remove(approval.callId());
        } else if (event instanceof ToolStarted started && AskUserTool.NAME.equals(started.name())) {
            handle.pendingQuestions.add(started.callId());
            if (handle.cancelled.get() || state.getSessionQueue().hasSteering(sessionId)) {
                state.cancelQuestion(started.callId());
            }
        } else if (event instanceof ToolCompleted completed) {
            handle.pendingQuestions.remove(completed.callId());
        }
    }

    /** 同一个取消事件可能来自用户、暂停按钮或费用上限，要向界面说明真实原因。 */
    private SessionEvent settleTaskControlEvent(String sessionId, RunHandle handle, PlanSink planSink,
        SessionEvent event) {
        TaskControlService taskControls = state.getTaskControls();
        if (event instanceof RunCancelled) {
            var stoppedTask = taskControls.load(sessionId);
            boolean budgetLimited = handle.budgetExceededReason != null;
            TaskControlStatus stopStatus = budgetLimited ? TaskControlStatus.BUDGET_LIMITED
                : (handle.paused
                    || (handle.interruptedReason == null && stoppedTask != null && stoppedTask.automation() != null)
                        ? TaskControlStatus.PAUSED : TaskControlStatus.INTERRUPTED);
            taskControls.status(sessionId, stopStatus);
            taskControls.settleDirectRun(sessionId,
                budgetLimited ? RunOutcome.BUDGET_LIMITED
                    : (handle.paused ? RunOutcome.PAUSED : RunOutcome.CANCELLED),
                budgetLimited ? handle.budgetExceededReason
                    : (handle.interruptedReason == null ? "运行已停止" : handle.interruptedReason));
            // 任务状态写好以后，再把底层的取消转换成用户能区分的结果。
            if (budgetLimited) {
                return new RunFailed(RunFailureCode.BUDGET_LIMITED, handle.budgetExceededReason, true);
            }
            if (handle.paused) {
                return new RunFailed(RunFailureCode.PAUSED, "任务已暂停，目标、约束、验收条件和排队消息已保留。", true);
            }
            if (handle.interruptedReason != null) {
                return new RunFailed(RunFailureCode.INTERRUPTED, handle.interruptedReason, true);
            }
            return event;
        }
        // 模型报错要记下是否有机会恢复，外层会据此决定能否续跑。
        if (event instanceof RunFailed failed) {
            if (isSettledModelFailure(failed.code())) {
                handle.settledModelFailure = true;
            }
            // 网络类失败自然属于可重连续跑，不必先观察到重试事件：连接被直接切断时没有重试窗口
            if ((RunFailureCode.MODEL_ERROR.is(failed.code()) && failed.retryable() && handle.sawRetryOrWakeup)
                || RunFailureCode.MODEL_NETWORK.is(failed.code())) {
                handle.transientModelError = true;
            }
            taskControls.status(sessionId, failureTaskStatus(sessionId, failed.code()));
            taskControls.settleDirectRun(sessionId, RunOutcome.fromCode(failed.code()), failed.message());
            return event;
        }
        if (event instanceof RunEnded ended) {
            // 部分交付/阻塞/等用户：任务状态由 outcome 派生，不再走 FAILED
            taskControls.status(sessionId, ended.outcome().taskStatus());
            taskControls.settleDirectRun(sessionId, ended.outcome(), ended.summary());
            return event;
        }
        if (event instanceof RunCompleted completed) {
            return completedEvent(sessionId, planSink, completed);
        }
        return event;
    }

    /** 达到步数上限和还没通过验收都能继续处理，给它们保留各自的状态。 */
    private String failureTaskStatus(String sessionId, String code) {
        if (RunFailureCode.MAX_STEPS.is(code) && isGoalBudgetManaged(sessionId)) {
            return TaskControlStatus.BUDGET_LIMITED.name();
        }
        if (RunFailureCode.TASK_INCOMPLETE.is(code)) {
            return TaskControlStatus.AWAITING_REVIEW.name();
        }
        return preservedAsTaskStatus(code) ? code : TaskControlStatus.INTERRUPTED.name();
    }

    /** 重启后即使看不到 /goal 指令，也能从已保存的执行模式判断预算怎么算。 */
    private boolean isGoalBudgetManaged(String sessionId) {
        if (state.getProperties().goalModeEnabledValue()) {
            return true;
        }
        TaskControlService.TaskContract task = state.getTaskControls().load(sessionId);
        if (task == null) {
            return false;
        }
        return task.automation() != null || GoalMode.parse(task.originalGoal()).active()
            || (task.execution() != null && ExecutionMode.GOAL.is(task.execution().mode()));
    }

    /** 模型说做完了，还要把用户没验收的项目列出来。 */
    private RunCompleted completedEvent(String sessionId, PlanSink planSink, RunCompleted completed) {
        TaskControlService taskControls = state.getTaskControls();
        RunCompleted effective = clearPlanIfGoalVerified(sessionId, planSink, completed);
        // 显式未完成的计划保留为待复核；当完成门已判定只读或已验证交付时，RunCompleted.openSteps() 已清空，这里以它为单一真源
        TaskControlService.TaskContract task = effective.openSteps().isEmpty() ? taskControls.finish(sessionId)
            : taskControls.status(sessionId, TaskControlStatus.AWAITING_REVIEW);
        if (task == null || !TaskControlStatus.AWAITING_REVIEW.is(task.status())) return effective;
        ArrayList<String> open = new ArrayList<>(effective.openSteps());
        task.acceptance().stream().filter(item -> !item.checked()).forEach(item -> open.add("待验收：" + item.text()));
        return new RunCompleted(effective.summary(), effective.changedFiles(), effective.checks(),
            effective.planDone() + (int)task.acceptance().stream().filter(item -> item.checked()).count(),
            effective.planTotal() + task.acceptance().size(), open);
    }

    /** 目标已经核验通过，旧计划就不该再让界面显示还有未完成的步骤。 */
    private RunCompleted clearPlanIfGoalVerified(String sessionId, PlanSink planSink, RunCompleted completed) {
        TaskControlService.TaskContract verified = state.getTaskControls().load(sessionId);
        boolean goalVerified =
            verified != null && verified.execution() != null && ExecutionMode.GOAL.is(verified.execution().mode())
                && ExecutionPhase.VERIFIED.is(verified.execution().phase());
        if (!goalVerified) return completed;
        planSink.update(List.of(), "目标已核验完成，清理执行计划");
        if (completed.openSteps().isEmpty()) return completed;
        return new RunCompleted(completed.summary(), completed.changedFiles(), completed.checks(),
            completed.planTotal(), completed.planTotal(), List.of());
    }

    private static boolean isTerminalEvent(SessionEvent event) {
        return event instanceof RunCompleted || event instanceof RunFailed || event instanceof RunCancelled
            || event instanceof RunEnded;
    }

    /** 数据库的锁异常可能包了好几层，要一直找到原始原因。 */
    private static boolean isSqliteBusy(Throwable error) {
        for (Throwable cursor = error; cursor != null; cursor = cursor.getCause()) {
            String message = cursor.getMessage();
            if (message != null && (message.contains("SQLITE_BUSY") || message.contains("SQLITE_LOCKED")
                || message.contains("database is locked") || message.contains("database table is locked"))) {
                return true;
            }
        }
        return false;
    }

    private static void sleepRetryBackoff(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
