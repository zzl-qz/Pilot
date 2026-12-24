package com.pilot.server.agent;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import com.pilot.core.event.RunStarted;
import com.pilot.core.flow.WorkflowRecordStore;
import com.pilot.core.http.BoundedHttp;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.model.Session;
import com.pilot.kit.provider.WireClient;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.agent.AgentRunService.LaunchOptions;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.run.BoostMode;
import com.pilot.server.run.GrillMode;
import com.pilot.server.run.PlanSlashMode;
import com.pilot.server.run.ReviewMode;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;
import com.pilot.server.workspace.RunSnapshotService;

import lombok.extern.slf4j.Slf4j;

/**
 * 运行生命周期编排器：负责启动登记、任务契约切换、续跑、重新生成、暂停/取消、会话清理与服务停机收尾。
 */
@Slf4j
class AgentRunServiceLifecycle {

    private static final String SHUTDOWN_INTERRUPT_REASON = "Pilot 服务正在重启或关闭，本轮已中断；进度已保存，恢复后可继续执行。"; // 服务停机中断提示

    private final AgentRunServiceState state; // 共享运行态与依赖容器
    private final AgentRunServiceWorker worker; // 工作线程执行与收尾结算协作者
    private final AgentRunServiceQueueCoordinator queueCoordinator; // 队列与工作区占用协调器
    private final SessionContextMaintenance contextMaintenance; // 会话上下文维护器

    AgentRunServiceLifecycle(AgentRunServiceState state, AgentRunServiceWorker worker,
        AgentRunServiceQueueCoordinator queueCoordinator, SessionContextMaintenance contextMaintenance) {
        this.state = Checks.isNotNull(state, "state 不能为空");
        this.worker = Checks.isNotNull(worker, "worker 不能为空");
        this.queueCoordinator = Checks.isNotNull(queueCoordinator, "queueCoordinator 不能为空");
        this.contextMaintenance = Checks.isNotNull(contextMaintenance, "contextMaintenance 不能为空");
    }

    void launch(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, TaskControlService.Requirements requirements, LaunchOptions options) {
        boolean continuation = options.continuation();
        boolean regenerate = options.regenerate();
        String skill = options.skill();
        boolean sideSession = state.getSessions().find(sessionId).map(Session::isSide).orElse(false);
        boolean grillActive = !continuation && GrillMode.parse(input, skill).active();
        boolean planMode = options.planMode() || sideSession || grillActive
            || (!continuation && PlanSlashMode.parse(input).active() && !ReviewMode.parse(input).active());
        boolean collaborative = options.collaborative();
        String journalGroupId = options.journalGroupId();
        boolean boostMode = options.boost() || (!continuation && BoostMode.parse(input).active());

        state.getSessionQueue().withLock(sessionId, () -> {
            String effectiveJournalGroup =
                journalGroupId == null || journalGroupId.isBlank() ? runId : journalGroupId.strip();
            RunHandle handle = new RunHandle(sessionId, skill, planMode, collaborative, effectiveJournalGroup,
                options.previousCheckpointAt(),
                new RunHandle.ExecutionTuning(options.reasoningEffort(), options.modelProfileId(), boostMode));
            handle.continuation = continuation;
            state.getRuns().put(runId, handle);
            boolean leaseClaimed = false;
            try {
                state.getRegistry().register(runId, sessionId, state.sessionWorkspaces(sessionId), planMode,
                    collaborative);
                if (state.getRunStates() != null) {
                    List<String> knownDeferred = state.getDeferredTools().snapshot(sessionId);
                    state.getRunStates().begin(sessionId, runId, state.sessionWorkspace(sessionId).toString(),
                        planMode ? RunCheckpoint.MODE_PLAN : RunCheckpoint.MODE_ACT, skill, effectiveJournalGroup,
                        knownDeferred == null ? List.of() : knownDeferred);
                    leaseClaimed = true;
                }
                RunSnapshotService.RunSelection currentSelection = new RunSnapshotService.RunSelection(sessionId,
                    handle.reasoningEffort, handle.modelProfileId, handle.boostMode);
                if (!continuation || handle.reasoningEffort != null || handle.modelProfileId != null
                    || handle.boostMode) {
                    state.getLastSessionSelections().put(sessionId, currentSelection);
                }
                state.getSnapshots().saveConversation(runId, state.getConversations().load(sessionId),
                    state.getPlans().load(sessionId), planMode ? "plan" : "act", skill, currentSelection);
                prepareTaskContractForLaunch(sessionId, runId, input, requirements, handle, continuation, regenerate,
                    planMode);
                state.getLastRunWasPlanMode().put(sessionId, planMode);
                state.getRunRepository().started(runId, sessionId, Instant.now());
                // 不在整轮运行外层长期持有 maintenance 读锁，避免等待审批或模型响应时阻塞清理与备份
                handle.future = state.getExecutor().submit(
                    () -> worker.runOnWorker(sessionId, runId, input, attachments, imagePositions, handle,
                        continuation));
            } catch (RuntimeException e) {
                state.getRuns().remove(runId, handle);
                state.releaseWaiters(handle, null);
                state.getRegistry().unregister(runId);
                if (leaseClaimed) {
                    state.getRunStates().finish(sessionId, runId, TaskControlStatus.FAILED.name());
                }
                throw e;
            }
        });
    }

    boolean pause(String runId) {
        RunHandle handle = state.getRuns().get(runId);
        if (handle == null) {
            return false;
        }
        return state.getSessionQueue().withLock(handle.sessionId, () -> {
            if (!handle.accepting) {
                return false;
            }
            handle.paused = true;
            handle.accepting = false;
            handle.cancelled.set(true);
            // 暂停等待当前工具在安全边界自然结束以保留结果，但立即解除阻塞在审批、提问和浏览器接管上的等待
            state.releaseWaiters(handle, "运行已暂停");
            return true;
        });
    }

    boolean cancel(String runId) {
        RunHandle handle = state.getRuns().get(runId);
        if (handle == null) {
            return false;
        }
        boolean firstCancel;
        Thread workerThread;
        synchronized (handle) {
            handle.accepting = false;
            firstCancel = !handle.cancelled.getAndSet(true);
            workerThread = handle.workerThread;
        }
        if (workerThread != null) {
            workerThread.interrupt();
            BoundedHttp.abortThread(workerThread);
            WireClient.abortThread(workerThread);
        }
        state.releaseWaiters(handle, "运行已取消");
        if (firstCancel) {
            log.info("Run {} cancel requested", runId);
        } else {
            log.debug("Run {} duplicate cancel requested", runId);
        }
        return true;
    }

    void resume(String sessionId, String runId) {
        RunCheckpoint previous = state.getRunStates() == null ? null
            : state.getRunStates().latest(sessionId).filter(cp -> sessionId.equals(cp.sessionId())).orElse(null);
        boolean planMode = previous != null && previous.isPlanMode();
        String skill = previous == null ? null : previous.skill();
        String journalGroupId = previous == null ? runId : previous.journalGroupId();
        if (previous != null && !previous.deferredTools().isEmpty()
            && state.getDeferredTools().snapshot(sessionId) == null) {
            state.getDeferredTools().remember(sessionId, previous.deferredTools());
        }
        LaunchOptions options =
            LaunchOptions.resume(skill, planMode, journalGroupId, previous == null ? null : previous.updatedAt())
                .restoreSelection(sessionId,
                    previous == null ? null : state.getSnapshots().conversation(previous.runId()));
        if (options.reasoningEffort() == null && options.modelProfileId() == null && !options.boost()) {
            options = options.restoreSelectionDirect(sessionId, state.getLastSessionSelections().get(sessionId));
        }
        launch(sessionId, runId, null, List.of(), List.of(), null, options);
    }

    boolean resumable(String sessionId) {
        return state.getRegistry().activeRun(sessionId).isEmpty() && !state.getConversations().load(sessionId).isEmpty();
    }

    String resumableExecutionMode(String sessionId) {
        if (state.getRunStates() == null) {
            return "act";
        }
        return state.getRunStates().latest(sessionId).filter(RunCheckpoint::isPlanMode).map(ignored -> "plan")
            .orElse("act");
    }

    void regenerate(String sessionId, String runId, String input, String targetRunId, List<Attachment> attachments,
        List<Integer> imagePositions) {
        List<Attachment> safeAttachments = Copies.list(attachments);
        List<Integer> safePositions = Copies.list(imagePositions);
        TaskControlService.TaskContract task = state.getTaskControls().load(sessionId);
        String originalInput = task == null ? input : task.originalGoal();
        RunSnapshotService.ConversationCheckpoint checkpoint =
            targetRunId == null || targetRunId.isBlank() ? null : state.getSnapshots().conversation(targetRunId);
        if (checkpoint != null) {
            state.getConversations().save(sessionId, checkpoint.messages());
            state.getPlans().save(sessionId, checkpoint.plan());
            boolean planMode = "plan".equalsIgnoreCase(checkpoint.mode());
            LaunchOptions options = LaunchOptions.begin().skill(checkpoint.skill()).planMode(planMode);
            launch(sessionId, runId, originalInput, safeAttachments, safePositions, null,
                task != null ? options.regeneration() : options);
            return;
        }
        List<Message> history = state.getConversations().load(sessionId);
        int lastUser = -1;
        for (int i = history.size() - 1; i >= 0; i--) {
            if ("user".equals(history.get(i).role()) && originalInput.equals(history.get(i).content())) {
                lastUser = i;
                break;
            }
        }
        if (lastUser >= 0) {
            state.getConversations().save(sessionId, history.subList(0, lastUser));
        }
        launch(sessionId, runId, originalInput, safeAttachments, safePositions, null,
            task != null ? LaunchOptions.begin().regeneration() : LaunchOptions.begin());
    }

    void rewindToRun(String sessionId, String targetRunId) {
        RunSnapshotService.ConversationCheckpoint checkpoint =
            targetRunId == null || targetRunId.isBlank() ? null : state.getSnapshots().conversation(targetRunId);
        if (checkpoint != null) {
            state.getConversations().save(sessionId, checkpoint.messages());
            state.getPlans().save(sessionId, checkpoint.plan());
        } else {
            state.getPlans().delete(sessionId);
        }
        queueCoordinator.discardSteering(sessionId);
    }

    void forget(String sessionId) {
        state.stopManagedServicesForSession(sessionId);
        state.getRegistry().forget(sessionId);
        state.getSessionQueue().withLock(sessionId, () -> {
            state.getSessionQueue().forget(sessionId);
            state.getWorkspaceWaiters().remove(sessionId);
            try {
                state.getSessionQueue().clearHold(sessionId);
            } catch (RuntimeException e) {
                log.warn("清理会话 {} 的队列暂停状态失败", sessionId, e);
            }
            try {
                state.getSessionQueue().clear(sessionId);
                state.getSessionQueue().clearSteering(sessionId);
            } catch (RuntimeException e) {
                log.warn("清理会话 {} 的排队消息失败（会话可能已被删除）", sessionId, e);
            }
        });
        state.getAutoContinuePolicy().forget(sessionId);
        state.getDeferredTools().forget(sessionId);
        if (state.getPreparation() != null) {
            state.getPreparation().resetNegotiationForSession(sessionId);
        }
        state.getExtensions().releaseCoordinationQuietly(sessionId);
        if (state.getSnapshots() != null) {
            state.getSnapshots().clearUndoPoint(sessionId);
        }
        contextMaintenance.removePrefix(sessionId);
        state.getLastRunWasPlanMode().remove(sessionId);
        state.getLastSessionSelections().remove(sessionId);
        state.getSessionObservations().remove(sessionId);
        if (state.getRunStates() != null) {
            try {
                state.getRunStates().forget(sessionId);
            } catch (RuntimeException e) {
                log.warn("清理会话 {} 的可恢复运行状态失败", sessionId, e);
            }
        }
    }

    void logConfiguration() {
        ModelSettings.Snapshot snapshot = state.getModelSettings().snapshot();
        if (!snapshot.hasApiKey() && snapshot.isLocalEndpoint()) {
            log.info("模型已配置（本机免密钥模式）：model={} endpoint={} workspace={}", snapshot.model(), snapshot.endpoint(),
                state.getProperties().workspace());
        } else if (!snapshot.hasApiKey()) {
            log.warn("模型 API Key 未配置，非免密钥端点请求可能会失败；可在界面「模型设置」里填写，或设置环境变量 PILOT_MODEL_API_KEY");
        } else {
            log.info("模型已配置：model={} endpoint={} workspace={}", snapshot.model(), snapshot.endpoint(),
                state.getProperties().workspace());
        }
    }

    void shutdown() {
        // 先按服务重启取消所有在跑任务再中断线程，使模型请求走取消分支并保存可恢复进度
        for (RunHandle handle : state.getRuns().values()) {
            handle.interruptedReason = SHUTDOWN_INTERRUPT_REASON;
            Thread workerThread;
            synchronized (handle) {
                handle.cancelled.set(true);
                workerThread = handle.workerThread;
            }
            if (workerThread != null) {
                BoundedHttp.abortThread(workerThread);
                WireClient.abortThread(workerThread);
            }
            state.releaseWaiters(handle, null);
        }
        state.getNotificationHookExecutor().shutdownNow();
        state.getExecutor().shutdownNow();
        try {
            if (!state.getExecutor().awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("AgentRunService worker pool did not terminate within 5s");
            }
        } catch (InterruptedException interruptError) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for AgentRunService worker shutdown", interruptError);
        } finally {
            if (state.getPreparation() != null) {
                state.getPreparation().closeFallbackServiceHarness();
            }
        }
    }

    private void prepareTaskContractForLaunch(String sessionId, String runId, String input,
        TaskControlService.Requirements requirements, RunHandle handle, boolean continuation, boolean regenerate,
        boolean planMode) {
        TaskControlService taskControls = state.getTaskControls();
        taskControls.snapshot(sessionId, runId);
        TaskControlService.TaskContract previous = taskControls.load(sessionId);
        boolean priorWasPlan = Boolean.TRUE.equals(state.getLastRunWasPlanMode().get(sessionId));
        List<PlanItem> existingPlan = state.getPlans().load(sessionId);
        boolean hasExplicitReq =
            requirements != null && (!requirements.constraints().isEmpty() || !requirements.acceptance().isEmpty());
        boolean planReviewFollowUp = isPlanReviewReply(input);
        boolean planApprovalFollowUp = isPlanApprovalReply(input);
        boolean preservePlanAndGoal = !continuation && !regenerate && previous != null && !hasExplicitReq
            && (TaskControlStatus.WAITING.is(previous.status()) || TaskControlStatus.NEED_INPUT.is(previous.status())
                || (priorWasPlan && (!existingPlan.isEmpty() || planReviewFollowUp))
                || (!existingPlan.isEmpty() && planReviewFollowUp));

        if (preservePlanAndGoal) {
            // 交接、澄清回复或计划审批/修订是对同一任务的延续，不能清空计划或覆盖原始目标
            taskControls.correct(sessionId, input);
            if (!planMode && planApprovalFollowUp && (!existingPlan.isEmpty() || priorWasPlan)) {
                handle.planApprovedFromPriorTurn = true;
            }
        } else if (!continuation && !regenerate) {
            if (previous != null) {
                state.getPlans().delete(sessionId);
            }
            state.getPreparation().clearSwarmBoard(sessionId);
            WorkflowRecordStore.clearState(state.sessionWorkspace(sessionId), sessionId);
            taskControls.start(sessionId, input, requirements == null ? List.of() : requirements.constraints(),
                requirements == null ? List.of() : requirements.acceptance());
            if (requirements != null && requirements.automation() != null) {
                taskControls.configureAutomation(sessionId, requirements.automation());
            }
            state.getSessionQueue().clearSteering(sessionId);
        } else if (previous != null) {
            if (continuation && TaskControlStatus.BUDGET_LIMITED.is(previous.status())) {
                taskControls.extendBudget(sessionId);
            }
            if (regenerate) {
                taskControls.reassess(sessionId);
                state.getPlans().delete(sessionId);
                taskControls.update(sessionId, previous.constraints(), previous.acceptance().stream()
                    .map(item -> new TaskControlService.Acceptance(item.text(), false, item.evidence())).toList());
                state.getSessionQueue().clearSteering(sessionId);
            }
            taskControls.status(sessionId, TaskControlStatus.ACTIVE);
        } else {
            String original = state.getSessions().events(sessionId).stream()
                .filter(event -> event.payload() instanceof RunStarted started
                    && !started.input().equals("（继续上一次未完成的任务）"))
                .map(event -> ((RunStarted)event.payload()).input()).reduce((first, last) -> last)
                .orElse("继续对话中尚未完成的任务");
            taskControls.start(sessionId, original, List.of(), List.of());
        }
    }

    private static boolean isPlanReviewReply(String input) {
        if (input == null || input.isBlank()) {
            return false;
        }
        String trimmed = input.strip();
        return isPlanApprovalReply(trimmed) || trimmed.startsWith("针对上述方案") || trimmed.startsWith("请按以下批注修订")
            || trimmed.startsWith("请结合以下针对具体步骤的修订意见") || trimmed.startsWith("请先不要修改文件");
    }

    private static boolean isPlanApprovalReply(String input) {
        if (input == null || input.isBlank()) {
            return false;
        }
        String trimmed = input.strip();
        if (trimmed.contains("？") || trimmed.contains("?") || trimmed.contains("别改") || trimmed.contains("不要改")
            || trimmed.contains("先不要修改") || trimmed.contains("暂不执行")) {
            return false;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return trimmed.startsWith("方案已确认") || trimmed.startsWith("批准并按此执行") || trimmed.startsWith("确认计划")
            || trimmed.startsWith("同意计划") || trimmed.startsWith("按计划执行") || trimmed.startsWith("批准计划")
            || "lgtm".equals(lower) || "approve".equals(lower) || "approved".equals(lower);
    }
}
