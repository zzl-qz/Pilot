package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.event.ModelRequestCompleted;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.RetryBudget;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.quality.AdversarialReasoningReviewer;
import com.pilot.core.quality.WorkspaceTexts;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.trace.JsonlTraceRecorder;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.server.memory.SessionMemoryDistiller;
import com.pilot.server.run.ReviewMode;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;
import com.pilot.server.work.products.WalkthroughService;

import lombok.extern.slf4j.Slf4j;

/**
 * 代理循环执行引擎：组装 {@link AgentLoop}、绑定快照与后台命令监听、执行主循环并在收尾阶段记录证据、走查文档与持久记忆。
 */
@Slf4j
class AgentRunServiceExecutor {

    private final AgentRunServiceState state; // 共享运行态与依赖容器
    private final AgentRunServiceEvents events; // 运行事件发布与通知协作者
    private final AgentRunServiceExecutionBuilder executionBuilder; // 运行上下文与工作流装配器
    private final AgentRunServiceQueueCoordinator queueCoordinator; // 实时纠偏与完成占位协调器
    private final SessionContextMaintenance contextMaintenance; // 前缀工具快照维护器

    AgentRunServiceExecutor(AgentRunServiceState state, AgentRunServiceEvents events,
        AgentRunServiceExecutionBuilder executionBuilder, AgentRunServiceQueueCoordinator queueCoordinator,
        SessionContextMaintenance contextMaintenance) {
        this.state = Checks.isNotNull(state, "state 不能为空");
        this.events = Checks.isNotNull(events, "events 不能为空");
        this.executionBuilder = Checks.isNotNull(executionBuilder, "executionBuilder 不能为空");
        this.queueCoordinator = Checks.isNotNull(queueCoordinator, "queueCoordinator 不能为空");
        this.contextMaintenance = Checks.isNotNull(contextMaintenance, "contextMaintenance 不能为空");
    }

    String execute(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, RunHandle handle, boolean continuation, ExecutionRunContext execution) {
        PreparedRunContext runContext = execution.getPrepared();
        AgentRunPreparation.PreparedRun prepared = runContext.prepared();
        String workspace = prepared.workspace();
        Path resolvedWorkspace = prepared.resolvedWorkspace();
        ReviewMode review = prepared.review();
        ToolRegistry tools = prepared.tools();
        List<Path> extraRoots =
            prepared.workspaceValidator() == null || prepared.workspaceValidator().roots().size() <= 1 ? List.of()
                : prepared.workspaceValidator().roots().subList(1, prepared.workspaceValidator().roots().size());

        AgentLoop loop = buildAgentLoop(sessionId, runId, input, handle, continuation, execution, extraRoots);
        RunArtifactValidationTracker artifactTracker = state.getValidations() == null ? null
            : new RunArtifactValidationTracker(sessionId, runId, resolvedWorkspace, state.getValidations(),
                state.getSnapshots(), state.getCommandTasks());
        if (artifactTracker != null) {
            loop.withOutcomeListener(artifactTracker::onToolOutcome);
        }

        state.getSnapshots().bind(runId, state.getToolFactory().resolve(workspace), extraRoots);
        AutoCloseable commandCompletionHook = attachCommandCompletionObserver(sessionId);
        try {
            return runConfiguredLoop(sessionId, runId, input, attachments, imagePositions, handle, continuation,
                execution, loop, artifactTracker);
        } catch (RuntimeException e) {
            log.error("Agent run {} failed unexpectedly", runId, e);
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            state.getTaskControls().status(sessionId, TaskControlStatus.FAILED);
            state.finishSnapshots(runId);
            RunFailed failed = new RunFailed(RunFailureCode.INTERNAL_ERROR, "执行失败：" + reason, true);
            events.publish(sessionId, runId, failed);
            events.fireNotificationHook(sessionId, runId, loop, failed);
            return TaskControlStatus.FAILED.name();
        } finally {
            closeQuietly(commandCompletionHook);
            finalizeAfterExecution(sessionId, runId, review, tools);
        }
    }

    private void finalizeAfterExecution(String sessionId, String runId, ReviewMode review, ToolRegistry tools) {
        try {
            refreshDeferredToolsAfterRun(sessionId, runId, review, tools);
        } finally {
            finishAndClearSnapshots(runId);
        }
    }

    private void refreshDeferredToolsAfterRun(String sessionId, String runId, ReviewMode review, ToolRegistry tools) {
        if (review.active()) return;
        List<String> enabledDeferred = tools.enabledDeferredTools();
        state.getDeferredTools().remember(sessionId, enabledDeferred);
        if (state.getRunStates() != null) {
            state.getRunStates().updateDeferredTools(runId, enabledDeferred);
        }
        contextMaintenance.refreshPrefixTools(sessionId, tools.definitions());
    }

    private void finishAndClearSnapshots(String runId) {
        try {
            state.finishSnapshots(runId);
        } finally {
            if (state.getSnapshots() != null) state.getSnapshots().clear();
        }
    }

    private AgentLoop buildAgentLoop(String sessionId, String runId, String input, RunHandle handle,
        boolean continuation, ExecutionRunContext execution, List<Path> extraRoots) {
        PreparedRunContext runContext = execution.getPrepared();
        AgentRunPreparation.PreparedRun prepared = runContext.prepared();
        String workspace = prepared.workspace();
        Path resolvedWorkspace = prepared.resolvedWorkspace();
        ReviewMode review = prepared.review();
        ToolRegistry tools = prepared.tools();
        ModelClient executionClient = execution.getExecutionClient();
        Consumer<SessionEvent> sink = execution.getSink();
        var properties = state.getProperties();

        // 与会话数据库、快照保持一致，追踪文件统一落在数据目录（默认项目下的 .pilot）
        JsonlTraceRecorder traceRecorder = new JsonlTraceRecorder(
            state.getDataDir().file("traces", sessionId + ".jsonl"), state.getObjectMapper(), sessionId, runId);
        ApprovalBroker sessionApprovals = executionBuilder.wrapWithGuardian(sessionId,
            ApprovalBroker.forSession(state.getApprovals(), sessionId), tools, runContext::activatedHistory, sink);

        ExecutionBackends.Selection hookSelection = state.getTestSeams().getHookExecutionOverride().get();
        AgentLoop loop = new AgentLoop(executionClient, tools, runContext.sessionGate(), sessionApprovals,
            execution.getConfig(),
            () -> handle.cancelled.get() || state.getRunStates() != null && state.getRunStates().leaseLost(runId),
            () -> null, traceRecorder)
            .withReadOnlySession(prepared.planMode() || review.active()
                || state.getPreparation().effectivePermissionMode(sessionId) == PermissionMode.READ_ONLY)
            .withBoostMode(prepared.boostMode()).withSelfReview(properties.selfReviewEnabledValue())
            .withPendingMessages(() -> queueCoordinator.pollSteering(sessionId))
            .withObservationMessages(() -> state.pollObservation(sessionId))
            .withBlockAssembler(new AssistantBlockAssembler(runId)).withTaskContext(runContext.taskContextSource())
            .withCompactionStateOverlay(() -> state.getCompactionStateCollector().collect(sessionId, runId))
            .withCompletionClaim(() -> queueCoordinator.claimCompletion(sessionId, handle))
            .withRestoredPaths(state.getSnapshots()::restoredPaths).withQualityWorkspace(resolvedWorkspace)
            .withQualityTexts(state.getSnapshots()::originalText, path -> WorkspaceTexts.read(resolvedWorkspace, path))
            .withLintGate(state.effectiveLintGate()).withScopedRules(paths -> {
                String scoped = ProjectRuleLoader.scoped(resolvedWorkspace, paths, PromptLibrary.standard());
                String peer = state.getPreparation().peerCoordinationBrief(sessionId);
                if (peer.isEmpty()) {
                    return scoped;
                }
                return scoped.isEmpty() ? peer : scoped + "\n\n" + peer;
            })
            .withIndependentCodeReviewer(review.active() || !properties.independentReviewEnabledValue() ? null
                : executionBuilder.buildIndependentCodeReviewer(executionClient, resolvedWorkspace, handle, sessionId,
                    runId, report -> events.publish(sessionId, runId, new ModelRequestCompleted(report))))
            .withAdversarialReviewer(
                review.active() || (!properties.adversarialReviewEnabledValue() && !prepared.boostMode()) ? null
                    : new AdversarialReasoningReviewer(executionClient, handle.cancelled::get))
            // 编辑后自动格式化/lint 交给 .pilot/settings.json，不再占用模型注意力
            .withHooks(state.getTestSeams().getHooksLoader().get().apply(state.getToolFactory().resolve(workspace)))
            .withHookExecution(
                hookSelection != null ? hookSelection : state.getToolFactory().executionSelection())
            .withHookTrustStore(state.resolveHookTrustStore())
            // 重启接管与分段续跑共用同一 journalGroupId，重复的写文件调用不重复落盘
            .withToolJournal(handle.journalGroupId,
                state.getJournals() == null ? ToolCallJournal.none()
                    : state.getJournals().forWorkspace(sessionId,
                        prepared.workspaceValidator() == null ? state.getToolFactory().resolve(workspace)
                            : prepared.workspaceValidator().root(),
                        extraRoots));

        RetryBudget.Settings retryOverride = state.getTestSeams().getRetryBudgetSettings().get();
        if (retryOverride != null) {
            loop.withRetryBudget(new RetryBudget(retryOverride));
        }
        attachReadGuard(loop, runContext, handle, continuation);
        runContext.configurePreflight().accept(loop);
        runContext.activeLoopRef().set(loop);

        PhaseRoutingModelClient phaseRouter = PhaseRoutingModelClient.unwrap(execution.getMeasuredMain());
        if (phaseRouter != null) {
            loop.withPhaseRouter(phaseRouter);
        }
        if (execution.getGoalPolicy() != null) {
            loop.withExecutionPolicy(execution.getGoalPolicy());
        }
        loop.withParallelWorkerScope(() -> state.getSnapshots().attachToRun(runId));
        executionBuilder.wireWorkflow(sessionId, runId, input, handle, execution, sessionApprovals, loop);
        loop.withWorktreeSubagentSupported(executionBuilder.isWorktreeSubagentSupported(tools, resolvedWorkspace));
        if (!review.active()) {
            // 在 withToolJournal（注册 read_tool_output）与 wireWorkflow 之后刷新前缀工具快照，
            // 即使关闭工作流开关也确保压缩请求与主循环 tools 前缀逐字节对齐
            contextMaintenance.recordPrefixSnapshot(sessionId, prepared);
        }
        return loop;
    }

    private String runConfiguredLoop(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, RunHandle handle, boolean continuation, ExecutionRunContext execution,
        AgentLoop loop, RunArtifactValidationTracker artifactTracker) {
        PreparedRunContext runContext = execution.getPrepared();
        AgentRunPreparation.PreparedRun prepared = runContext.prepared();
        ReviewMode review = prepared.review();
        ToolRegistry tools = prepared.tools();
        Consumer<List<Message>> checkpoint = messages -> {
            state.getConversations().save(sessionId, messages);
            if (!review.active() && state.getRunStates() != null) {
                state.getRunStates().updateDeferredTools(runId, tools.enabledDeferredTools());
            }
        };

        TaskControlService.TaskContract activeTask = state.getTaskControls().load(sessionId);
        String completionGoal = activeTask == null ? null : activeTask.originalGoal();
        ContextMentionResolver mentions = state.getContextMentions();
        String modelInput = (!continuation && mentions != null)
            ? mentions.resolve(sessionId, prepared.resolvedWorkspace(), prepared.workspaceValidator(), input) : input;
        if (handle.budgetCaps != null && handle.budgetCaps.dailyCostCapUsd() > 0.0
            && handle.todayPriorUsd >= handle.budgetCaps.dailyCostCapUsd()) {
            handle.budgetExceededReason = String.format(Locale.ROOT, "今日累计费用 $%.4f 已达到每日上限 $%.4f，本次运行未发起模型请求。",
                handle.todayPriorUsd, handle.budgetCaps.dailyCostCapUsd());
            execution.getSink().accept(new RunFailed(RunFailureCode.BUDGET_LIMITED, handle.budgetExceededReason, true));
            return TaskControlStatus.BUDGET_LIMITED.name();
        }

        int turnHistoryStart = runContext.activatedHistory().size();
        String effectiveEffort =
            handle.reasoningEffort != null ? handle.reasoningEffort : (prepared.boostMode() ? "high" : null);
        AgentLoop.Result result = ModelRequestScope.withReasoningEffort(effectiveEffort,
            () -> continuation
                ? loop.resume(runContext.history(), execution.getSink(), checkpoint, completionGoal)
                : loop.run(modelInput, attachments, imagePositions, runContext.activatedHistory(), execution.getSink(),
                    checkpoint));
        if (handle.cancelled.get()) {
            // 清理线程中断位，避免后续落库对话、快照与发布终态事件被中断异常打断
            Thread.interrupted();
        }
        state.getConversations().save(sessionId, result.conversation());
        runContext.logPreflightTelemetry().accept(result);
        log.info("Agent run {} completed: failureCode={}, messages={}, workspace={}", runId, result.failureCode(),
            result.conversation().size(),
            prepared.workspace() == null ? state.getProperties().workspace() : prepared.workspace());
        recordPostRunArtifacts(sessionId, runId, input, completionGoal, turnHistoryStart, prepared,
            execution.getLastCompleted(), result, artifactTracker);
        return resolveExecutionStatus(sessionId, handle, result);
    }

    private void recordPostRunArtifacts(String sessionId, String runId, String input, String completionGoal,
        int turnHistoryStart, AgentRunPreparation.PreparedRun prepared, AtomicReference<RunCompleted> lastCompleted,
        AgentLoop.Result result, RunArtifactValidationTracker artifactTracker) {
        // 失败/部分交付也要把已跑过的检查记进证据账本，仅取消与启动失败这类无产物终态跳过
        if (WireEnum.in(result.failureCode(), RunFailureCode.CANCELLED, RunFailureCode.START_FAILED)) {
            return;
        }
        RunCompleted completed = lastCompleted.get();
        List<String> checks = completed == null ? result.checks() : completed.checks();
        state.getValidationRecorder().record(sessionId, runId, prepared.workspace(), checks,
            result.failureCode() == null, artifactTracker);

        boolean cleanWritableSuccess =
            result.failureCode() == null && !prepared.review().active() && !prepared.planMode();
        if (!cleanWritableSuccess) return;
        publishWalkthroughIfChanged(sessionId, runId, result);
        SessionMemoryDistiller memoryDistiller = state.getMemoryDistiller();
        if (state.getPreparation().effectivePermissionMode(sessionId) == PermissionMode.READ_ONLY
            || memoryDistiller == null) {
            return;
        }
        try {
            String effectiveGoal = (completionGoal != null && !completionGoal.isBlank()) ? completionGoal : input;
            List<Message> conv = result.conversation();
            int from = Math.min(turnHistoryStart, conv.size());
            List<Message> turnSlice = from < conv.size() ? conv.subList(from, conv.size()) : conv;
            memoryDistiller.distill(prepared.resolvedWorkspace(), sessionId, effectiveGoal, turnSlice,
                result.changedFiles(), checks);
        } catch (RuntimeException e) {
            log.debug("自动提炼持久记忆跳过：{}", e.getMessage());
        }
    }

    private void attachReadGuard(AgentLoop loop, PreparedRunContext runContext, RunHandle handle, boolean continuation) {
        ReadGuard readGuard = runContext.readGuard();
        if (readGuard == null) return;
        loop.withContextShrinkListener(readGuard::invalidateDeliveredViews);
        if (!continuation) return;
        state.getPreparation().warmReadGuardFromHistory(readGuard, runContext.prepared().workspaceValidator(),
            runContext.history(), handle.previousCheckpointAt);
    }

    private void publishWalkthroughIfChanged(String sessionId, String runId, AgentLoop.Result result) {
        WalkthroughService walkthroughs = state.getWalkthroughs();
        if (result.changedFiles().isEmpty() || walkthroughs == null) return;
        try {
            walkthroughs.autoPublishIfChanged(sessionId, runId);
        } catch (RuntimeException e) {
            log.debug("自动生成走查文档跳过：{}", e.getMessage());
        }
    }

    private String resolveExecutionStatus(String sessionId, RunHandle handle, AgentLoop.Result result) {
        if (result.failureCode() == null) {
            TaskControlService.TaskContract task = state.getTaskControls().load(sessionId);
            return task == null ? TaskControlStatus.COMPLETED.name() : task.status();
        }
        if (handle.budgetExceededReason != null) {
            return TaskControlStatus.BUDGET_LIMITED.name();
        }
        if (handle.paused) {
            return TaskControlStatus.PAUSED.name();
        }
        // 部分交付不是失败：任务状态由 RunEnded 落到 AWAITING_REVIEW，这里原样带回供外层映射可恢复运行状态
        if (RunFailureCode.TASK_INCOMPLETE.is(result.failureCode())) {
            return result.failureCode();
        }
        // 步数触顶与需保留状态的失败码必须原样返回，让外层自动续跑或任务状态正确识别
        if (AgentRunServiceEvents.preservedAsTaskStatus(result.failureCode())
            || WireEnum.in(result.failureCode(), RunFailureCode.CANCELLED, RunFailureCode.MAX_STEPS)) {
            return result.failureCode();
        }
        return TaskControlStatus.FAILED.name();
    }

    private AutoCloseable attachCommandCompletionObserver(String sessionId) {
        CommandTaskManager commandTasks = state.getCommandTasks();
        if (commandTasks == null) {
            return () -> {
            };
        }
        return commandTasks.addCompletionListener(event -> {
            if (event.task().background() && sessionId.equals(event.task().sessionId())) {
                state.enqueueObservation(sessionId, formatBackgroundCommandCompletion(event));
            }
        });
    }

    private static String formatBackgroundCommandCompletion(CommandTaskManager.CompletionEvent event) {
        CommandTaskManager.Task task = event.task();
        StringBuilder notice =
            new StringBuilder("[后台命令已完成] 任务ID: ").append(task.taskId()).append(" | 状态: ").append(task.status());
        if (task.exitCode() != null) {
            notice.append(" | 退出码: ").append(task.exitCode());
        }
        notice.append("\n命令: ").append(task.command());
        if (!event.tailOutput().isBlank()) {
            notice.append("\n尾部输出:\n").append(event.tailOutput().strip());
        }
        return notice.toString();
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception e) {
            log.debug("注销运行期后台命令监听跳过: {}", e.getMessage());
        }
    }
}
