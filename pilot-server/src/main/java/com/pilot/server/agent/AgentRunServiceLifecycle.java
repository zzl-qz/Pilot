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
 * 新任务、继续和重新生成最后都走 {@code launch}，区别在于保留哪段对话、哪些计划和要求。
 * 这里也接收暂停和停止请求，负责让工作线程和等用户回答的工具退出。
 */
@Slf4j
class AgentRunServiceLifecycle {

    private static final String SHUTDOWN_INTERRUPT_REASON = "Pilot 服务正在重启或关闭，本轮已中断；进度已保存，恢复后可继续执行。"; // 服务停机中断提示

    private final AgentRunServiceState state; // 开始或恢复任务时要核对会话队列和上次保存的进度
    private final AgentRunServiceWorker worker; // 接手已登记的任务，执行完释放目录
    private final AgentRunServiceQueueCoordinator queueCoordinator; // 清理会话时丢弃还没送出的补充指令
    private final SessionContextMaintenance contextMaintenance; // 会话上下文维护器

    AgentRunServiceLifecycle(AgentRunServiceState state, AgentRunServiceWorker worker,
        AgentRunServiceQueueCoordinator queueCoordinator, SessionContextMaintenance contextMaintenance) {
        this.state = Checks.isNotNull(state, "state 不能为空");
        this.worker = Checks.isNotNull(worker, "worker 不能为空");
        this.queueCoordinator = Checks.isNotNull(queueCoordinator, "queueCoordinator 不能为空");
        this.contextMaintenance = Checks.isNotNull(contextMaintenance, "contextMaintenance 不能为空");
    }

    /** 登记这次运行，把开跑前的对话和计划留好，最后才把任务交给工作线程。 */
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

        // 和发消息、取消共用会话锁，不能让外面拿到只登记了一半的任务。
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
                // 续跑没重新指定模型时，保留用户上次的选择。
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
                // 线程还没来得及接手，前面申请到的运行权得在这里退回去。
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

    /** 暂停也会叫停当前循环，另外记下暂停标记，方便恢复时接着做。 */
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

    /** 停掉正在执行的请求，也让等审批、等用户回答的工具能退出来。 */
    boolean cancel(String runId) {
        RunHandle handle = state.getRuns().get(runId);
        if (handle == null) {
            return false;
        }
        boolean firstCancel;
        Thread workerThread;
        // 先关掉接收新消息的入口，再拿到这次真正要打断的线程。
        synchronized (handle) {
            handle.accepting = false;
            firstCancel = !handle.cancelled.getAndSet(true);
            workerThread = handle.workerThread;
        }
        // 线程可能阻塞在网络读写上，还得主动断开请求。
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

    /** 点继续时从最近的检查点找回模式和工具，启动时不再塞一条用户消息。 */
    void resume(String sessionId, String runId) {
        RunCheckpoint previous = state.getRunStates() == null ? null
            : state.getRunStates().latest(sessionId).filter(cp -> sessionId.equals(cp.sessionId())).orElse(null);
        boolean planMode = previous != null && previous.isPlanMode();
        String skill = previous == null ? null : previous.skill();
        String journalGroupId = previous == null ? runId : previous.journalGroupId();
        // 内存里的工具列表可能更新，只在重启后还没记录时补回。
        if (previous != null && !previous.deferredTools().isEmpty()
            && state.getDeferredTools().snapshot(sessionId) == null) {
            state.getDeferredTools().remember(sessionId, previous.deferredTools());
        }
        LaunchOptions options =
            LaunchOptions.resume(skill, planMode, journalGroupId, previous == null ? null : previous.updatedAt())
                .restoreSelection(sessionId,
                    previous == null ? null : state.getSnapshots().conversation(previous.runId()));
        // 老快照可能没保存模型选择，再试试会话里记住的那份。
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

    /** 重新生成要回到上次提问之前，不能把旧答案也带给模型。 */
    void regenerate(String sessionId, String runId, String input, String targetRunId, List<Attachment> attachments,
        List<Integer> imagePositions) {
        List<Attachment> safeAttachments = Copies.list(attachments);
        List<Integer> safePositions = Copies.list(imagePositions);
        TaskControlService.TaskContract task = state.getTaskControls().load(sessionId);
        String originalInput = task == null ? input : task.originalGoal();
        RunSnapshotService.ConversationCheckpoint checkpoint =
            targetRunId == null || targetRunId.isBlank() ? null : state.getSnapshots().conversation(targetRunId);
        // 有快照时对话和计划一起还原，避免拿着后来的计划重答旧问题。
        if (checkpoint != null) {
            state.getConversations().save(sessionId, checkpoint.messages());
            state.getPlans().save(sessionId, checkpoint.plan());
            boolean planMode = "plan".equalsIgnoreCase(checkpoint.mode());
            LaunchOptions options = LaunchOptions.begin().skill(checkpoint.skill()).planMode(planMode);
            launch(sessionId, runId, originalInput, safeAttachments, safePositions, null,
                task != null ? options.regeneration() : options);
            return;
        }
        // 旧记录没有快照，从最近一次相同的提问开始截掉历史。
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

    /** 回退后的对话用不上后来追加的指令，还没处理的也要清掉。 */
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

    /** 忘掉会话时，连它启动的服务、占住的文件和等待续跑的任务一起清理。 */
    void forget(String sessionId) {
        state.stopManagedServicesForSession(sessionId);
        state.getRegistry().forget(sessionId);
        // 清空队列和移出等待名单放在同一把锁里，避免刚删的会话又被唤醒。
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
        // 数据库里的消息可能已经随会话删除，内存里的续跑次数等仍要清。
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
        if (state.getRunStates() == null) return;
        try {
            state.getRunStates().forget(sessionId);
        } catch (RuntimeException e) {
            log.warn("清理会话 {} 的可恢复运行状态失败", sessionId, e);
        }
    }

    /** 本地模型可能允许免密钥调用，不能一看到空密钥就提示配置错误。 */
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

    /** 关服务前让等待中的请求先退出，给工作线程一点时间保存结果。 */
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

    /** 区分新任务、对上轮计划的答复和续跑，决定哪些目标和验收项要留下。 */
    private void prepareTaskContractForLaunch(String sessionId, String runId, String input,
        TaskControlService.Requirements requirements, RunHandle handle, boolean continuation, boolean regenerate,
        boolean planMode) {
        TaskControlService taskControls = state.getTaskControls();
        // 清空或修改任务之前先留底，回退时还要用。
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
            // 真正换了目标才清旧计划、分工和审批进度。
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
            // 重新生成沿用原来的要求，但之前通过的验收得重新检查。
            if (regenerate) {
                taskControls.reassess(sessionId);
                state.getPlans().delete(sessionId);
                taskControls.update(sessionId, previous.constraints(), previous.acceptance().stream()
                    .map(item -> new TaskControlService.Acceptance(item.text(), false, item.evidence())).toList());
                state.getSessionQueue().clearSteering(sessionId);
            }
            taskControls.status(sessionId, TaskControlStatus.ACTIVE);
        } else {
            // 旧会话可能没存任务，往回找最后一条真实输入，跳过界面显示的继续占位文字。
            String original = state.getSessions().events(sessionId).stream()
                .filter(event -> event.payload() instanceof RunStarted started
                    && !started.input().equals("（继续上一次未完成的任务）"))
                .map(event -> ((RunStarted)event.payload()).input()).reduce((first, last) -> last)
                .orElse("继续对话中尚未完成的任务");
            taskControls.start(sessionId, original, List.of(), List.of());
        }
    }

    /** 批注和要求暂缓修改也算对原计划的回应，应保留原来的目标。 */
    private static boolean isPlanReviewReply(String input) {
        if (input == null || input.isBlank()) {
            return false;
        }
        String trimmed = input.strip();
        return isPlanApprovalReply(trimmed) || trimmed.startsWith("针对上述方案") || trimmed.startsWith("请按以下批注修订")
            || trimmed.startsWith("请结合以下针对具体步骤的修订意见") || trimmed.startsWith("请先不要修改文件");
    }

    /** 先排除疑问和否定句，避免把“确认计划？”当成允许改文件。 */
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
