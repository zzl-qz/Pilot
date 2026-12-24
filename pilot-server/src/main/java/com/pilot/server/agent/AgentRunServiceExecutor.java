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
 * 真正调用 {@link AgentLoop} 的地方。新输入和中断续跑在这里分开，结束后再保存对话、核对检查结果。
 * 要看一次运行如何处理后台命令和文件快照，从 {@code execute} 的准备和清理步骤读起。
 */
@Slf4j
class AgentRunServiceExecutor {

    private final AgentRunServiceState state; // 执行时记录文件快照、工具调用和检查结果
    private final AgentRunServiceEvents events; // 把工具进度和最终结果发回会话
    private final AgentRunServiceExecutionBuilder executionBuilder; // 把审批、阶段切换和写权限接到循环上
    private final AgentRunServiceQueueCoordinator queueCoordinator; // 结束前确认有没有刚到的补充要求
    private final SessionContextMaintenance contextMaintenance; // 记住这轮模型实际看到的工具列表

    AgentRunServiceExecutor(AgentRunServiceState state, AgentRunServiceEvents events,
        AgentRunServiceExecutionBuilder executionBuilder, AgentRunServiceQueueCoordinator queueCoordinator,
        SessionContextMaintenance contextMaintenance) {
        this.state = Checks.isNotNull(state, "state 不能为空");
        this.events = Checks.isNotNull(events, "events 不能为空");
        this.executionBuilder = Checks.isNotNull(executionBuilder, "executionBuilder 不能为空");
        this.queueCoordinator = Checks.isNotNull(queueCoordinator, "queueCoordinator 不能为空");
        this.contextMaintenance = Checks.isNotNull(contextMaintenance, "contextMaintenance 不能为空");
    }

    /** 跑完这一轮并返回任务状态。工具产生的证据、后台命令和快照都跟这次运行绑定。 */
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

        // 第一条工具调用就可能改文件，开始执行前先装好结果监听。
        AgentLoop loop = buildAgentLoop(sessionId, runId, input, handle, continuation, execution, extraRoots);
        RunArtifactValidationTracker artifactTracker = state.getValidations() == null ? null
            : new RunArtifactValidationTracker(sessionId, runId, resolvedWorkspace, state.getValidations(),
                state.getSnapshots(), state.getCommandTasks());
        if (artifactTracker != null) {
            loop.withOutcomeListener(artifactTracker::onToolOutcome);
        }

        // 快照要覆盖所有允许修改的目录，不能只记主项目。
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
            // 任务失败也得撤掉监听，否则下一轮会收到重复的命令结果。
            closeQuietly(commandCompletionHook);
            finalizeAfterExecution(sessionId, runId, review, tools);
        }
    }

    /** 更新工具列表失败也得把这轮的文件快照收好。 */
    private void finalizeAfterExecution(String sessionId, String runId, ReviewMode review, ToolRegistry tools) {
        try {
            refreshDeferredToolsAfterRun(sessionId, runId, review, tools);
        } finally {
            finishAndClearSnapshots(runId);
        }
    }

    /** 审查用的是单独的只读工具列表，不要覆盖正常对话之前启用的工具。 */
    private void refreshDeferredToolsAfterRun(String sessionId, String runId, ReviewMode review, ToolRegistry tools) {
        if (review.active()) return;
        List<String> enabledDeferred = tools.enabledDeferredTools();
        state.getDeferredTools().remember(sessionId, enabledDeferred);
        if (state.getRunStates() != null) {
            state.getRunStates().updateDeferredTools(runId, enabledDeferred);
        }
        contextMaintenance.refreshPrefixTools(sessionId, tools.definitions());
    }

    /** 快照保存失败也要解除绑定，免得下个任务把文件记到这轮名下。 */
    private void finishAndClearSnapshots(String runId) {
        try {
            state.finishSnapshots(runId);
        } finally {
            if (state.getSnapshots() != null) state.getSnapshots().clear();
        }
    }

    /** 主循环除了接收用户输入，还要能响应取消、临时补充和其他任务发来的消息。 */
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
        // 运行权被其他进程接走时，当前循环也得和用户点了停止一样尽快退出。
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

        // 模型外面可能还包着费用统计，找到负责切换模型的那一层再交给循环。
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

    /** 用户发新消息走 run，点继续走 resume。后者不能给历史再添一条用户输入。 */
    private String runConfiguredLoop(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, RunHandle handle, boolean continuation, ExecutionRunContext execution,
        AgentLoop loop, RunArtifactValidationTracker artifactTracker) {
        PreparedRunContext runContext = execution.getPrepared();
        AgentRunPreparation.PreparedRun prepared = runContext.prepared();
        ReviewMode review = prepared.review();
        ToolRegistry tools = prepared.tools();
        // 保存对话时顺手记下刚启用的工具，重启后才能从同一处接着跑。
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
        // 如果今天已经花完预算，第一条请求也不用发。
        if (handle.budgetCaps != null && handle.budgetCaps.dailyCostCapUsd() > 0.0
            && handle.todayPriorUsd >= handle.budgetCaps.dailyCostCapUsd()) {
            handle.budgetExceededReason = String.format(Locale.ROOT, "今日累计费用 $%.4f 已达到每日上限 $%.4f，本次运行未发起模型请求。",
                handle.todayPriorUsd, handle.budgetCaps.dailyCostCapUsd());
            execution.getSink().accept(new RunFailed(RunFailureCode.BUDGET_LIMITED, handle.budgetExceededReason, true));
            return TaskControlStatus.BUDGET_LIMITED.name();
        }

        // 记下这轮开始的位置，结束后只从新对话里提炼项目记忆。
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

    /** 检查结果、走查文档和长期记忆各有自己的保存条件。 */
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

        // 只有正常完成的非审查、非计划任务才继续处理走查和记忆。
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

    /** 压缩可能把读过的内容挤掉。续跑时只恢复还能从历史确认的读文件记录。 */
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

    /** 底层循环结束后，任务可能还在等验收，也可能因为预算或暂停停下来。 */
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

    /** 后台命令结束时只提醒所属会话，其他会话不应该收到它的输出。 */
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

    /** 用任务号和末尾输出提醒模型，完整日志留到需要时再查。 */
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
