package com.pilot.server.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.HypothesisUpdated;
import com.pilot.core.event.ModelRequestCompleted;
import com.pilot.core.event.PlanUpdated;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.flow.GoalIntent;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.RequestReport;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.tool.ToolCallScope;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.agent.RecordHypothesisTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.WorkflowSettings;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.permission.GuardianApprovalService;
import com.pilot.server.run.PlanSlashMode;
import com.pilot.server.run.ReviewMode;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.usage.BudgetSettings;
import com.pilot.server.usage.UsageService;

/**
 * 运行上下文装配器：负责解析本轮有效模型、装配工具/提示词/目标执行策略，以及接入工作流守卫与计划审批处理器。
 */
class AgentRunServiceExecutionBuilder {

    private final AgentRunServiceState state; // 共享运行态与依赖容器
    private final AgentRunServiceEvents events; // 事件发布与预算硬停协作者
    private final SessionContextMaintenance contextMaintenance; // 会话前缀快照与压缩维护器

    AgentRunServiceExecutionBuilder(AgentRunServiceState state, AgentRunServiceEvents events,
        SessionContextMaintenance contextMaintenance) {
        this.state = Checks.isNotNull(state, "state 不能为空");
        this.events = Checks.isNotNull(events, "events 不能为空");
        this.contextMaintenance = Checks.isNotNull(contextMaintenance, "contextMaintenance 不能为空");
    }

    PreparedRunContext prepareExecutionContext(String sessionId, String runId, String input,
        boolean hasCurrentAttachments, RunHandle handle, boolean continuation) {
        List<Message> history = state.getConversations().load(sessionId);
        TaskControlService.TaskContract executionTask = state.getTaskControls().load(sessionId);
        boolean unattended = executionTask != null && executionTask.automation() != null;
        String rawInput = unattended && executionTask != null ? executionTask.originalGoal() : input;
        boolean reviewActive = ReviewMode.parse(rawInput).active();
        boolean effectivePlanMode = (handle.planMode || PlanSlashMode.parse(rawInput).active()) && !reviewActive;
        ModelClient effectiveClient = resolveEffectiveModelClient(handle.modelProfileId, effectivePlanMode, reviewActive);
        Set<NativeCapability> nativeCapabilities = effectiveClient.nativeCapabilities();

        AtomicReference<AgentLoop> activeLoopRef = new AtomicReference<>();
        AtomicReference<Path> resolvedWorkspaceRef = new AtomicReference<>();
        AtomicReference<PathValidator> workspaceValidatorRef = new AtomicReference<>();
        AtomicReference<List<PlanItem>> previousPlanRef = new AtomicReference<>(state.getPlans().load(sessionId));
        AgentRunPreparation preparation = state.getPreparation();

        PlanSink planSink = (items, explanation) -> {
            List<PlanItem> beforePlan = previousPlanRef.getAndSet(items);
            state.getPlans().save(sessionId, items);
            events.publish(sessionId, runId, new PlanUpdated(items.stream().map(
                item -> new PlanUpdated.PlanItemPayload(item.step(), item.status(), item.note(), item.verification()))
                .toList(), explanation));
            preparation.refreshPlanPhaseHint(activeLoopRef.get(), resolvedWorkspaceRef.get(),
                workspaceValidatorRef.get(), beforePlan, items);
        };

        AgentRunPreparation.PreparationInput preparationInput = new AgentRunPreparation.PreparationInput(sessionId,
            runId, input, handle.skill, continuation, history, unattended,
            executionTask == null ? null : executionTask.originalGoal(),
            executionTask != null && executionTask.automation() != null && executionTask.automation().fullAccess(),
            nativeCapabilities, state.getDeferredTools().snapshot(sessionId), hasCurrentAttachments,
            effectiveClient.profile());
        AgentRunPreparation.PreparedRun prepared = preparation.prepare(preparationInput, planSink, tools -> {
            if (unattended && !effectivePlanMode) {
                state.getExtensions().registerWakeTool(sessionId, tools);
            }
        }, handle.planMode, handle.boostMode);
        resolvedWorkspaceRef.set(prepared.resolvedWorkspace());
        workspaceValidatorRef.set(prepared.workspaceValidator());

        Path resolvedWorkspace = state.getToolFactory().resolve(prepared.workspace());
        boolean unattendedFullAccess = unattended && executionTask.automation().fullAccess();
        PermissionGate sessionGate = preparation.sessionPermissionGate(sessionId, prepared.planMode(),
            unattendedFullAccess, state.getPermissionGate(), resolvedWorkspace);
        List<Message> activatedHistory = continuation ? history
            : preparation.activateSkill(
                state.getRepositoryContext().withRepositoryBrief(history, prepared.workspace(), sessionId),
                prepared.workspace(), handle.skill);

        AtomicReference<PreFlightLocator.Result> preflight = new AtomicReference<>();
        String recalledMemory = (!continuation && !prepared.review().active())
            ? preparation.recallMemoryForTurn(resolvedWorkspace, input) : "";
        Consumer<AgentLoop> configurePreflight =
            loop -> preflight.set(preparation.configurePreflight(loop, prepared, input, continuation, recalledMemory));
        Consumer<AgentLoop.Result> logPreflightTelemetry = result -> {
            AgentLoop active = activeLoopRef.get();
            preparation.logPreflightTelemetry(runId, preflight.get(),
                active == null ? Set.of() : active.observedPathsSnapshot(), result.changedFiles());
        };

        RunUsageAccumulator runUsage = new RunUsageAccumulator();
        AtomicReference<RunCompleted> lastCompleted = new AtomicReference<>();
        Consumer<SessionEvent> sink =
            events.runEventSink(sessionId, runId, handle, planSink, runUsage, lastCompleted, activeLoopRef);
        return new PreparedRunContext(history, executionTask, unattended, planSink, prepared, sessionGate,
            preparation.readGuardOf(prepared.tools()), activeLoopRef, configurePreflight, activatedHistory,
            logPreflightTelemetry, preparation.taskContextSource(sessionId), runUsage, lastCompleted, sink);
    }

    ExecutionRunContext configureExecutionContext(String sessionId, String runId, PreparedRunContext runContext,
        RunHandle handle) {
        BooleanSupplier cancelled = handle.cancelled::get;
        AgentRunPreparation.PreparedRun prepared = runContext.prepared();
        boolean unattended = runContext.unattended();
        TaskControlService.TaskContract executionTask = runContext.executionTask();
        String workspace = prepared.workspace();
        boolean reviewActive = prepared.review().active();
        RunUsageAccumulator runUsage = runContext.runUsage();
        AtomicReference<RunCompleted> lastCompleted = runContext.lastCompleted();
        Consumer<SessionEvent> sink = runContext.sink();

        BudgetSettings budgetSettings = state.getBudgetSettings();
        BudgetSettings.Snapshot caps =
            budgetSettings == null ? BudgetSettings.Snapshot.DISABLED : budgetSettings.snapshot();
        UsageService usageService = state.getUsageService();
        double todayPriorUsd =
            usageService == null || caps.dailyCostCapUsd() <= 0.0 ? 0.0 : usageService.todayUsdCost();
        handle.budgetCaps = caps;
        handle.todayPriorUsd = todayPriorUsd;

        Consumer<RequestReport> reports = report -> {
            if (SessionContextMaintenance.isWarmCacheReport(report)) {
                contextMaintenance.markPrefixWarm(sessionId);
            }
            synchronized (runUsage) {
                events.publish(sessionId, runId, new ModelRequestCompleted(report));
                RunUsageUpdated updated = runUsage.request(report);
                if (runUsage.shouldPublish(updated)) {
                    events.publish(sessionId, runId, updated);
                }
                events.enforceBudgetCap(runId, handle, runUsage, caps, todayPriorUsd);
            }
        };

        AgentRunPreparation preparation = state.getPreparation();
        ModelClient measuredMain = preparation.meteredMainClient(prepared, state.getModelClient(), sessionId, runId,
            reports, new AgentRunPreparation.MainModelRouting(state.getModelSettings(), handle.modelProfileId,
                phaseEvent -> events.publish(sessionId, runId, phaseEvent)));
        if (prepared.boostMode() && prepared.tools().find(ToolNames.RECORD_HYPOTHESIS).isEmpty()) {
            prepared.tools().registerTail(new RecordHypothesisTool(
                entry -> sink.accept(new HypothesisUpdated(entry.hypothesisId(), entry.title(), entry.status(),
                    entry.falsificationCriteria(), entry.evidence(), entry.round(), entry.evidenceCallId(),
                    entry.evidenceVersion(), entry.reason())),
                prepared.workspaceValidator()::resolve, runContext.readGuard()));
        }

        ModelClient modelClient = state.getModelClient();
        ModelClient runChildBase =
            modelClient instanceof ModelClientProvider provider ? provider.forRun() : modelClient;
        var nativePolicy = preparation.nativeToolPolicy(prepared.workspace());
        ModelClient measuredChild =
            new MeteredModelClient(runChildBase, sessionId + ":subagent", "subagent", List.of(), reports)
                .withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy);
        // 子代理切换模型时也走同一记账边界，不再返回裸客户端
        Function<String, ModelClient> routedChild =
            AgentRunPreparation.meteredChildRoute(modelClient, sessionId, runId, reports, nativePolicy);

        AgentLoop.Config config = preparation.loopConfig(prepared, sessionId);
        Path goalWorkspace = state.getToolFactory().resolve(workspace);
        GoalExecutionPolicy goalPolicy = buildGoalPolicy(sessionId, goalWorkspace, unattended, reviewActive, prepared,
            measuredMain, cancelled);
        ModelClient executionClient = goalPolicy == null ? measuredMain : goalPolicy.budgetedClient();
        SpawnAgentTool.UsageSink childUsage = events.childUsageSink(goalPolicy, runUsage, sessionId, runId);
        var profiles = preparation.profilesFor(workspace);
        ApprovalBroker sessionApprovals = wrapWithGuardian(sessionId,
            ApprovalBroker.forSession(state.getApprovals(), sessionId), prepared.tools(), runContext::activatedHistory,
            sink);

        preparation.configureExecutionTools(new AgentRunPreparation.ExecutionToolsContext(prepared, goalPolicy,
            sessionId, runId, workspace, unattended, executionTask, measuredChild, routedChild,
            runContext.sessionGate(), config, cancelled, childUsage, profiles, sink, sessionApprovals,
            state.getConversations(), state.getModelSettings(), state.getExtensions().worktrees(),
            state::enqueueObservation, () -> handle.writesAllowed.get().getAsBoolean(), runContext.activeLoopRef()::get));
        if (!reviewActive) {
            contextMaintenance.recordPrefixSnapshot(sessionId, prepared);
        }
        return new ExecutionRunContext(runContext, runUsage, lastCompleted, sink, measuredMain, config, goalPolicy,
            executionClient);
    }

    void wireWorkflow(String sessionId, String runId, String input, RunHandle handle, ExecutionRunContext execution,
        ApprovalBroker sessionApprovals, AgentLoop loop) {
        WorkflowSettings workflowSettings = state.getWorkflowSettings();
        if (workflowSettings == null || !workflowSettings.enabled()) {
            return;
        }
        PreparedRunContext runContext = execution.getPrepared();
        AgentRunPreparation.PreparedRun prepared = runContext.prepared();
        if (prepared.review().active()) {
            return;
        }
        TaskControlService.TaskContract activeTask = state.getTaskControls().load(sessionId);
        String goal = activeTask != null && activeTask.originalGoal() != null && !activeTask.originalGoal().isBlank()
            ? activeTask.originalGoal() : input;
        WorkflowGuard.PlanApprovalHandler approvalHandler =
            buildPlanApprovalHandler(sessionId, handle, execution, sessionApprovals);
        BiConsumer<String, String> planPublisher =
            (kind, markdown) -> state.getPreparation().publishInlinePlanArtifact(sessionId, runId, "实施计划", markdown);
        WorkflowGuard guard = resolveWorkflowGuard(sessionId, goal, handle, runContext, workflowSettings,
            approvalHandler, planPublisher).withAllowBrowserAgent(prepared.browserMode())
            .withFastTrackSimpleEdit(workflowSettings::fastTrackSimpleEdit);
        handle.writesAllowed.set(guard::allowsWrites);
        state.getPreparation().registerWorkflowTools(prepared.tools(), guard, runContext.planSink(),
            () -> state.getPlans().load(sessionId));
        contextMaintenance.refreshPrefixTools(sessionId, prepared.tools().definitions());
        PhaseRoutingModelClient phaseRouter = PhaseRoutingModelClient.unwrap(execution.getMeasuredMain());
        if (guard.phase() == WorkflowGuard.Phase.IMPLEMENTING && !guard.isDirectExecution() && phaseRouter != null) {
            phaseRouter.switchToExecution("已获批或续跑进入实施阶段，切换至执行模型");
        }
        if (execution.getGoalPolicy() != null) {
            execution.getGoalPolicy().withAllowEditNudge(guard::allowsInvestigationEditNudge);
        }
        // 验证由模型通过普通工具发起并留下证据；运行时不替模型执行隐藏测试命令或否决交付
        loop.withWorkflowGuard(guard);
    }

    ApprovalBroker wrapWithGuardian(String sessionId, ApprovalBroker base, ToolRegistry tools,
        Supplier<List<Message>> historySupplier, Consumer<SessionEvent> sink) {
        GuardianApprovalService guardian = state.getGuardianApprovalService();
        if (guardian == null) {
            return base;
        }
        return guardian.wrap(base, new GuardianApprovalService.WrapContext(sessionId, tools, historySupplier, sink));
    }

    IndependentCodeReviewer buildIndependentCodeReviewer(ModelClient executionClient, Path resolvedWorkspace,
        RunHandle handle, String sessionId, String runId, Consumer<RequestReport> reports) {
        ModelClient reviewClient = state.getPreparation().meteredReviewClient(state.getModelClient(), executionClient,
            state.getModelSettings(), sessionId, runId, reports);
        ModelClient fallback = reviewClient == executionClient ? null : executionClient;
        return new IndependentCodeReviewer(reviewClient, fallback, resolvedWorkspace, handle.cancelled::get)
            .withAuthorProfile(executionClient.profile());
    }

    boolean isWorktreeSubagentSupported(ToolRegistry tools, Path resolvedWorkspace) {
        if (tools == null || resolvedWorkspace == null || tools.find(ToolNames.SPAWN_AGENT).isEmpty()) {
            return false;
        }
        return Files.exists(resolvedWorkspace.resolve(".git"));
    }

    // 在装配工具集与提示词之前先解析本轮实际生效的模型客户端，确保单轮模型预设与双模型执行端覆盖对工具路由生效
    private ModelClient resolveEffectiveModelClient(String modelProfileOverride, boolean planMode,
        boolean reviewActive) {
        ModelClient base = state.getModelClient();
        if (!(base instanceof ModelClientProvider provider)) {
            return base;
        }
        if (modelProfileOverride != null && !modelProfileOverride.isBlank()) {
            return provider.clientFor(modelProfileOverride);
        }
        ModelSettings settings = state.getModelSettings();
        if (settings != null) {
            ModelSettings.Snapshot snap = settings.snapshot();
            if (planMode && !snap.planningModel().isBlank()) {
                return provider.clientFor(snap.planningModel());
            }
            if (!reviewActive && !planMode && snap.hasDualModelRouting()) {
                return provider.clientFor(snap.effectiveExecutionModel());
            }
        }
        return base;
    }

    private GoalExecutionPolicy buildGoalPolicy(String sessionId, Path goalWorkspace, boolean unattended,
        boolean reviewActive, AgentRunPreparation.PreparedRun prepared, ModelClient measuredMain,
        BooleanSupplier cancelled) {
        var properties = state.getProperties();
        if (!unattended && !prepared.goalMode().active() && (reviewActive || !properties.goalModeEnabledValue())) {
            return null;
        }
        var snapshots = state.getSnapshots();
        return new GoalExecutionPolicy(measuredMain, state.getObjectMapper(), state.getTaskControls(), sessionId,
            goalWorkspace, cancelled, properties.maxSteps(), properties.directMaxRequests(),
            properties.directMaxInputTokens(), properties.directMaxOutputTokens(), properties.directMaxActiveMillis(),
            properties.goalMaxInputTokens(), properties.goalMaxOutputTokens(), properties.goalMaxActiveMillis())
            .withRestoredPaths(snapshots == null ? Set::of : snapshots::restoredPaths)
            .withExplicitGoal(prepared.goalMode())
            .withGreenCheckpoints(
                (version, passedChecks) -> snapshots == null ? Optional.empty()
                    : snapshots.captureCheckpoint(goalWorkspace),
                checkpoint -> snapshots != null && checkpoint != null && !checkpoint.snapshotHandle().isEmpty()
                    && snapshots.restoreCheckpoint(goalWorkspace, checkpoint.snapshotHandle()));
    }

    private WorkflowGuard.PlanApprovalHandler buildPlanApprovalHandler(String sessionId, RunHandle handle,
        ExecutionRunContext execution, ApprovalBroker sessionApprovals) {
        return (summary, planMarkdown, items) -> {
            String activeCallId = ToolCallScope.callId();
            String callId =
                activeCallId != null && !activeCallId.isBlank() ? activeCallId : "plan_" + UUID.randomUUID();
            String label = summary == null || summary.isBlank() ? "编码前实施计划确认" : summary;
            Map<String, Object> args = Map.of("kind", "implementation_plan", "planMarkdown", planMarkdown);
            CompletableFuture<Boolean> pending =
                sessionApprovals.register(sessionId, callId, ToolNames.REQUEST_PLAN_APPROVAL, label, args);
            execution.getSink().accept(new ApprovalRequired(callId, ToolNames.REQUEST_PLAN_APPROVAL, label, args));
            boolean approved;
            try {
                approved = Boolean.TRUE.equals(pending.join());
            } catch (CompletionException e) {
                approved = false;
            }
            String reason = sessionApprovals.takeRejectionReason(callId);
            execution.getSink().accept(new ApprovalResolved(callId,
                approved ? ApprovalDecision.APPROVED : ApprovalDecision.DENIED,
                reason == null || reason.isBlank() ? null : reason));
            if (approved) {
                return WorkflowGuard.PlanApprovalDecision.approve();
            }
            if (handle.cancelled.get()) {
                return WorkflowGuard.PlanApprovalDecision.cancelled("运行已取消，计划审批中止且未修改文件。");
            }
            return WorkflowGuard.PlanApprovalDecision.reject(reason);
        };
    }

    private WorkflowGuard resolveWorkflowGuard(String sessionId, String goal, RunHandle handle,
        PreparedRunContext runContext, WorkflowSettings workflowSettings,
        WorkflowGuard.PlanApprovalHandler approvalHandler, BiConsumer<String, String> planPublisher) {
        AgentRunPreparation.PreparedRun prepared = runContext.prepared();
        Path resolvedWorkspace = prepared.resolvedWorkspace();
        if (prepared.planMode()) {
            return WorkflowGuard.startAt(WorkflowGuard.Phase.PLAN_ONLY, WorkflowGuard.RequestCategory.COMPLEX_CODING,
                resolvedWorkspace, sessionId, goal, approvalHandler, planPublisher);
        }
        if (state.getPreparation().effectivePermissionMode(sessionId) == PermissionMode.READ_ONLY
            && !(runContext.unattended() && runContext.executionTask().automation().fullAccess())) {
            return WorkflowGuard.startAt(WorkflowGuard.Phase.READ_ONLY_ANSWER, WorkflowGuard.RequestCategory.RESEARCH,
                resolvedWorkspace, sessionId, goal, approvalHandler, planPublisher);
        }
        if (GoalIntent.isExplicitReadOnly(goal)) {
            return WorkflowGuard.startAt(WorkflowGuard.Phase.READ_ONLY_ANSWER, WorkflowGuard.RequestCategory.RESEARCH,
                resolvedWorkspace, sessionId, goal, approvalHandler, planPublisher);
        }
        boolean strictPlan =
            workflowSettings.planApprovalBeforeEdit() || WorkflowGuard.requiresExplicitPlanApproval(goal);
        if (handle.continuation) {
            return WorkflowGuard.restoreForContinuation(resolvedWorkspace, sessionId, goal, approvalHandler,
                planPublisher, strictPlan);
        }
        if (runContext.unattended() || handle.planApprovedFromPriorTurn) {
            return WorkflowGuard.startAt(WorkflowGuard.Phase.IMPLEMENTING, WorkflowGuard.RequestCategory.COMPLEX_CODING,
                resolvedWorkspace, sessionId, goal, approvalHandler, planPublisher);
        }
        if (!strictPlan) {
            return WorkflowGuard.directExecution(resolvedWorkspace, sessionId, goal, approvalHandler, planPublisher);
        }
        WorkflowGuard guard =
            WorkflowGuard.enforce(resolvedWorkspace, sessionId, goal, approvalHandler, planPublisher);
        TaskControlService.TaskContract task = runContext.executionTask();
        if (task != null && task.constraints().isEmpty() && task.corrections().isEmpty() && task.acceptance().isEmpty()
            && !prepared.browserMode() && !prepared.teamworkMode() && !prepared.swarmMode()) {
            guard.withSingleFileEdits(() -> {
                PermissionMode mode = state.getPreparation().effectivePermissionMode(sessionId);
                return mode == PermissionMode.AUTO || mode == PermissionMode.AUTO_EDIT;
            });
        }
        return guard;
    }
}
