package com.pilot.server.agent;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.ModelPhaseChanged;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.model.ContextComposition;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.RequestReport;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.tool.CoreToolExposure;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.CompletionGateSettings;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.multi.CoordinateSessionTool;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.run.GoalMode;
import com.pilot.server.run.ReviewMode;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

/**
 * 要看模型开跑前拿到了什么，先看 {@code prepare} 返回的 {@link PreparedRun}。
 * 等本轮权限、预算和审批方式确定后，{@code configureExecutionTools} 再补齐子任务和浏览器等工具。
 */
@Component
public class AgentRunPreparation extends AgentRunPrepWiring {

    public AgentRunPreparation(SessionService sessions, WorkspaceToolFactory toolFactory, AgentProperties properties,
        TaskControlService taskControls, CommandTaskManager commandTasks, RunSnapshotService snapshots,
        PlanRepository plans, ObjectMapper objectMapper, SkillService skills) {
        super(sessions, toolFactory, properties, taskControls, commandTasks, snapshots, plans, objectMapper, skills);
    }

    void clearSwarmBoard(String sessionId) {
        coordination.clearSwarmBoard(sessionId);
    }

    ServiceHarness serviceHarness() {
        return sessionTools.serviceHarness();
    }

    void closeFallbackServiceHarness() {
        sessionTools.closeFallbackServiceHarness();
    }

    public void resetNegotiationForSession(String sessionId) {
        coordination.resetNegotiationForSession(sessionId);
    }

    void releaseBrowserControl(String sessionId) {
        executionTools.releaseBrowserControl(sessionId);
    }

    /** 是否检查任务完成情况按这次的设置决定，计划内容则等用到时再读。 */
    @Override
    public AgentLoop.Config loopConfig(PreparedRun prepared, String sessionId) {
        CompletionGateSettings gateSettings = this.completionGateSettings;
        boolean completionChecks = gateSettings == null ? properties.completionChecksEnabled() : gateSettings.enabled();
        return new AgentLoop.Config(properties.maxSteps(), properties.repeatRemindAt(), properties.repeatAbortAt(),
            prepared.systemPrompt(), () -> plans.load(sessionId), properties.contextMaxChars(), completionChecks);
    }

    public ModelClient meteredMainClient(PreparedRun prepared, ModelClient delegate, String sessionId, String runId,
        Consumer<RequestReport> reports) {
        return meteredMainClient(prepared, delegate, sessionId, runId, reports, MainModelRouting.EMPTY);
    }

    public ModelClient meteredMainClient(PreparedRun prepared, ModelClient delegate, String sessionId, String runId,
        Consumer<RequestReport> reports, ModelSettings modelSettings) {
        return meteredMainClient(prepared, delegate, sessionId, runId, reports,
            new MainModelRouting(modelSettings, null, null));
    }

    /** 选好主模型时也要告诉它，哪些工具必须留在本地检查权限。 */
    public ModelClient meteredMainClient(PreparedRun prepared, ModelClient delegate, String sessionId, String runId,
        Consumer<RequestReport> reports, MainModelRouting routing) {
        return modelRouter.meteredMainClient(prepared, delegate, sessionId, runId, reports, routing,
            permissions.nativeToolPolicy(prepared.workspace()));
    }

    public ModelClient meteredReviewClient(ModelClient configuredDelegate, ModelClient executionClient,
        ModelSettings modelSettings, String sessionId, String runId, Consumer<RequestReport> reports) {
        return modelRouter.meteredReviewClient(configuredDelegate, executionClient, modelSettings, sessionId, runId,
            reports);
    }

    public static Function<String, ModelClient> meteredChildRoute(ModelClient configured, String sessionId,
        String runId, Consumer<RequestReport> reports) {
        return meteredChildRoute(configured, sessionId, runId, reports, () -> Set.of(NativeCapability.values()));
    }

    static Function<String, ModelClient> meteredChildRoute(ModelClient configured, String sessionId, String runId,
        Consumer<RequestReport> reports, Supplier<Set<NativeCapability>> nativePolicy) {
        return AgentRunPrepModelRouter.meteredChildRoute(configured, sessionId, runId, reports, nativePolicy);
    }

    PermissionMode effectivePermissionMode() {
        return permissions.effectivePermissionMode();
    }

    BooleanSupplier sandboxEnabledSupplier(String sessionId) {
        return permissions.sandboxEnabledSupplier(sessionId);
    }

    Supplier<SandboxMode> sandboxModeSupplier(String sessionId) {
        return permissions.sandboxModeSupplier(sessionId);
    }

    PermissionMode effectivePermissionMode(String sessionId) {
        return permissions.effectivePermissionMode(sessionId);
    }

    PermissionGate sessionPermissionGate(String sessionId, boolean planMode, boolean unattendedFullAccess,
        PermissionGate fallbackGate, Path workspace) {
        return permissions.sessionPermissionGate(sessionId, planMode, unattendedFullAccess, fallbackGate, workspace);
    }

    void publishInlinePlanArtifact(String sessionId, String runId, String title, String markdown) {
        promptAssembler.publishInlinePlanArtifact(sessionId, runId, title, markdown);
    }

    void registerWorkflowTools(ToolRegistry tools, WorkflowGuard guard, PlanSink planSink,
        Supplier<List<PlanItem>> planSupplier) {
        sessionTools.registerWorkflowTools(tools, guard, planSink, planSupplier);
    }

    @Override
    public AgentProfileCatalog profilesFor(String workspace) {
        return agentProfiles == null ? AgentProfileCatalog.EMPTY : agentProfiles.catalogFor(workspace);
    }

    public PreparedRun prepare(PreparationInput input, PlanSink planSink, Consumer<ToolRegistry> toolConfigurer) {
        return prepare(input, planSink, toolConfigurer, false);
    }

    public PreparedRun prepare(PreparationInput input, PlanSink planSink, Consumer<ToolRegistry> toolConfigurer,
        boolean requestedPlanMode) {
        return prepare(input, planSink, toolConfigurer, requestedPlanMode, false);
    }

    public PreparedRun prepare(PreparationInput input, PlanSink planSink, Consumer<ToolRegistry> toolConfigurer,
        boolean requestedPlanMode, boolean requestedBoost) {
        return sessionTools.prepare(input, planSink, toolConfigurer, requestedPlanMode, requestedBoost);
    }

    String recallMemoryForTurn(Path resolvedWorkspace, String rawInput) {
        return promptAssembler.recallMemoryForTurn(resolvedWorkspace, rawInput);
    }

    void configureExecutionTools(ExecutionToolsContext ctx) {
        executionTools.configureExecutionTools(ctx);
    }

    void alignCompactionExecutionTools(PreparedRun prepared, String sessionId, ModelClient modelClient,
        ConversationRepository conversations, ModelSettings modelSettings) {
        executionTools.alignCompactionExecutionTools(prepared, sessionId, modelClient, conversations, modelSettings);
    }

    boolean autonomousLocalBrowserFenceEnabled(ExecutionToolsContext ctx) {
        return permissions.autonomousLocalBrowserFenceEnabled(ctx);
    }

    public String currentTaskContext(String sessionId) {
        return promptAssembler.currentTaskContext(sessionId);
    }

    public String peerCoordinationBrief(String sessionId) {
        return coordination.peerCoordinationBrief(sessionId);
    }

    /** 保留本类方法声明以兼容同包与集成测试反射调用。 */
    PathValidator.WriteGuard collaborativeWriteGuard(String sessionId, Path resolvedRoot) {
        return coordination.collaborativeWriteGuard(sessionId, resolvedRoot);
    }

    public Supplier<String> taskContextSource(String sessionId) {
        return promptAssembler.taskContextSource(sessionId);
    }

    public List<Message> activateSkill(List<Message> history, String workspace, String requestedSkill) {
        return promptAssembler.activateSkill(history, workspace, requestedSkill);
    }

    public PermissionGate withWorkspaceRules(PermissionGate base, Path workspace) {
        return withWorkspaceRules(base, workspace, null);
    }

    public PermissionGate withWorkspaceRules(PermissionGate base, Path workspace, String sessionId) {
        return permissions.withWorkspaceRules(base, workspace, sessionId);
    }

    public ReadGuard readGuardOf(ToolRegistry tools) {
        return sessionTools.readGuardOf(tools);
    }

    public void warmReadGuardFromHistory(ReadGuard readGuard, PathValidator validator, List<Message> history,
        Instant checkpointUpdatedAt) {
        preflight.warmReadGuardFromHistory(readGuard, validator, history, checkpointUpdatedAt);
    }

    public PreFlightLocator.Result configurePreflight(AgentLoop loop, PreparedRun prepared, String input,
        boolean continuation) {
        return configurePreflight(loop, prepared, input, continuation, "");
    }

    public PreFlightLocator.Result configurePreflight(AgentLoop loop, PreparedRun prepared, String input,
        boolean continuation, String recalledMemory) {
        return preflight.configurePreflight(loop, prepared, input, continuation, recalledMemory);
    }

    public void refreshPlanPhaseHint(AgentLoop activeLoop, Path workspaceRoot, PathValidator validator,
        List<PlanItem> before, List<PlanItem> after) {
        preflight.refreshPlanPhaseHint(activeLoop, workspaceRoot, validator, before, after);
    }

    public void logPreflightTelemetry(String runId, PreFlightLocator.Result preflightResult, Set<String> observedPaths,
        List<String> changedFiles) {
        preflight.logPreflightTelemetry(runId, preflightResult, observedPaths, changedFiles);
    }

    Supplier<Set<NativeCapability>> nativeToolPolicy(String workspace) {
        return permissions.nativeToolPolicy(workspace);
    }

    List<Path> sessionWorkspaces(String sessionId, GitWorktrees activeWorktrees) {
        return coordination.sessionWorkspaces(sessionId, activeWorktrees);
    }

    // 兼容反射单测直接验证主会话与只读评审工具集
    @SuppressWarnings("unused")
    private ToolRegistry sessionTools(String sessionId, String runId, String workspace, PlanSink planSink,
        List<Path> extraRoots, CoreToolExposure.EditMode editMode) {
        return sessionTools.buildSessionTools(sessionId, runId, workspace, planSink, extraRoots, editMode);
    }

    @SuppressWarnings("unused")
    private ToolRegistry reviewTools(String workspace, List<Path> extraRoots) {
        return sessionTools.reviewTools(workspace, extraRoots);
    }

    /** 主模型路由覆盖参数：全局模型设置、单轮模型预设覆盖与规划/执行阶段切换监听。 */
    public record MainModelRouting(ModelSettings modelSettings, String modelProfileOverride,
        Consumer<ModelPhaseChanged> phaseListener, Consumer<PhaseRoutingModelClient> routerSink) {
        public static final MainModelRouting EMPTY = new MainModelRouting(null, null, null, null);

        public MainModelRouting(ModelSettings modelSettings, String modelProfileOverride,
            Consumer<ModelPhaseChanged> phaseListener) {
            this(modelSettings, modelProfileOverride, phaseListener, null);
        }
    }

    record ExecutionToolsContext(PreparedRun prepared, GoalExecutionPolicy goalPolicy, String sessionId, String runId,
        String workspace, boolean unattended, TaskControlService.TaskContract executionTask, ModelClient measuredChild,
        Function<String, ModelClient> routedChild, PermissionGate sessionGate, AgentLoop.Config config,
        BooleanSupplier cancelled, SpawnAgentTool.UsageSink childUsage, AgentProfileCatalog profiles,
        Consumer<SessionEvent> sink, ApprovalBroker approvals, ConversationRepository conversations,
        ModelSettings modelSettings, GitWorktrees worktrees, CoordinateSessionTool.PeerNotifier peerNotifier,
        BooleanSupplier writesAllowed, Supplier<AgentLoop> activeLoop) {
        /** 允许调用方省略回调，子任务发起请求时就不用逐个判断有没有接收方。 */
        ExecutionToolsContext {
            writesAllowed = writesAllowed == null ? () -> true : writesAllowed;
            childUsage = childUsage == null ? SpawnAgentTool.UsageSink.none() : childUsage;
            activeLoop = activeLoop == null ? () -> null : activeLoop;
        }

        ExecutionToolsContext(PreparedRun prepared, GoalExecutionPolicy goalPolicy, String sessionId, String runId,
            String workspace, boolean unattended, TaskControlService.TaskContract executionTask,
            ModelClient measuredChild, Function<String, ModelClient> routedChild, PermissionGate sessionGate,
            AgentLoop.Config config, BooleanSupplier cancelled, SpawnAgentTool.UsageSink childUsage,
            AgentProfileCatalog profiles, Consumer<SessionEvent> sink, ApprovalBroker approvals,
            ConversationRepository conversations, ModelSettings modelSettings, GitWorktrees worktrees,
            CoordinateSessionTool.PeerNotifier peerNotifier, BooleanSupplier writesAllowed) {
            this(prepared, goalPolicy, sessionId, runId, workspace, unattended, executionTask, measuredChild,
                routedChild, sessionGate, config, cancelled, childUsage, profiles, sink, approvals, conversations,
                modelSettings, worktrees, peerNotifier, writesAllowed, () -> null);
        }

        ExecutionToolsContext(PreparedRun prepared, GoalExecutionPolicy goalPolicy, String sessionId, String runId,
            String workspace, boolean unattended, TaskControlService.TaskContract executionTask,
            ModelClient measuredChild, Function<String, ModelClient> routedChild, PermissionGate sessionGate,
            AgentLoop.Config config, BooleanSupplier cancelled, SpawnAgentTool.UsageSink childUsage,
            AgentProfileCatalog profiles, Consumer<SessionEvent> sink, ApprovalBroker approvals,
            ConversationRepository conversations, ModelSettings modelSettings, GitWorktrees worktrees,
            CoordinateSessionTool.PeerNotifier peerNotifier) {
            this(prepared, goalPolicy, sessionId, runId, workspace, unattended, executionTask, measuredChild,
                routedChild, sessionGate, config, cancelled, childUsage, profiles, sink, approvals, conversations,
                modelSettings, worktrees, peerNotifier, () -> true, () -> null);
        }

        ExecutionToolsContext(PreparedRun prepared, GoalExecutionPolicy goalPolicy, String sessionId, String runId,
            String workspace, boolean unattended, TaskControlService.TaskContract executionTask,
            ModelClient measuredChild, Function<String, ModelClient> routedChild, PermissionGate sessionGate,
            AgentLoop.Config config, BooleanSupplier cancelled, SpawnAgentTool.UsageSink childUsage,
            AgentProfileCatalog profiles, Consumer<SessionEvent> sink, ApprovalBroker approvals,
            ConversationRepository conversations, ModelSettings modelSettings, GitWorktrees worktrees) {
            this(prepared, goalPolicy, sessionId, runId, workspace, unattended, executionTask, measuredChild,
                routedChild, sessionGate, config, cancelled, childUsage, profiles, sink, approvals, conversations,
                modelSettings, worktrees, null, () -> true, () -> null);
        }
    }

    public record PreparationInput(String sessionId, String runId, String input, String requestedSkill,
        boolean continuation, List<Message> history, boolean unattended, String automationGoal, boolean fullAccess,
        Set<NativeCapability> nativeCapabilities, List<String> deferredToolSnapshot, boolean hasCurrentAttachments,
        ModelProfile modelProfile) {
        /** 没有工具快照和存过一份空快照含义不同，前者还要从历史里推断。 */
        public PreparationInput {
            history = List.copyOf(history);
            nativeCapabilities = Set.copyOf(nativeCapabilities);
            deferredToolSnapshot = deferredToolSnapshot == null ? null : List.copyOf(deferredToolSnapshot);
        }

        public PreparationInput(String sessionId, String runId, String input, String requestedSkill,
            boolean continuation, List<Message> history, boolean unattended, String automationGoal, boolean fullAccess,
            Set<NativeCapability> nativeCapabilities, List<String> deferredToolSnapshot,
            boolean hasCurrentAttachments) {
            this(sessionId, runId, input, requestedSkill, continuation, history, unattended, automationGoal, fullAccess,
                nativeCapabilities, deferredToolSnapshot, hasCurrentAttachments, null);
        }

        public PreparationInput(String sessionId, String runId, String input, String requestedSkill,
            boolean continuation, List<Message> history, boolean unattended, String automationGoal, boolean fullAccess,
            Set<NativeCapability> nativeCapabilities, List<String> deferredToolSnapshot) {
            this(sessionId, runId, input, requestedSkill, continuation, history, unattended, automationGoal, fullAccess,
                nativeCapabilities, deferredToolSnapshot, false, null);
        }
    }

    public record PreparedRun(String workspace, Path resolvedWorkspace, PathValidator workspaceValidator,
        ReviewMode review, ToolRegistry tools, Set<String> availableTools,
        List<ContextComposition.Source> promptSources, String systemPrompt, List<String> inheritedDeferredTools,
        boolean planMode, boolean browserMode, boolean egoBrowserMode, GoalMode goalMode, boolean teamworkMode,
        boolean swarmMode, boolean boostMode, boolean grillMode) {
        /** 记住开跑时的工具和提示，后续启用新工具不应改掉起点。 */
        public PreparedRun {
            availableTools = Set.copyOf(availableTools);
            promptSources = List.copyOf(promptSources);
            inheritedDeferredTools = List.copyOf(inheritedDeferredTools);
            goalMode = goalMode == null ? new GoalMode(false, "") : goalMode;
        }

        public PreparedRun(String workspace, Path resolvedWorkspace, PathValidator workspaceValidator,
            ReviewMode review, ToolRegistry tools, Set<String> availableTools,
            List<ContextComposition.Source> promptSources, String systemPrompt, List<String> inheritedDeferredTools,
            boolean planMode, boolean browserMode, GoalMode goalMode, boolean teamworkMode, boolean swarmMode,
            boolean boostMode, boolean grillMode) {
            this(workspace, resolvedWorkspace, workspaceValidator, review, tools, availableTools, promptSources,
                systemPrompt, inheritedDeferredTools, planMode, browserMode, false, goalMode, teamworkMode, swarmMode,
                boostMode, grillMode);
        }

        public PreparedRun(String workspace, Path resolvedWorkspace, PathValidator workspaceValidator,
            ReviewMode review, ToolRegistry tools, Set<String> availableTools,
            List<ContextComposition.Source> promptSources, String systemPrompt, List<String> inheritedDeferredTools,
            boolean planMode, boolean browserMode, GoalMode goalMode, boolean teamworkMode, boolean swarmMode) {
            this(workspace, resolvedWorkspace, workspaceValidator, review, tools, availableTools, promptSources,
                systemPrompt, inheritedDeferredTools, planMode, browserMode, false, goalMode, teamworkMode, swarmMode,
                false, false);
        }

        public PreparedRun(String workspace, Path resolvedWorkspace, PathValidator workspaceValidator,
            ReviewMode review, ToolRegistry tools, Set<String> availableTools,
            List<ContextComposition.Source> promptSources, String systemPrompt, List<String> inheritedDeferredTools,
            boolean planMode) {
            this(workspace, resolvedWorkspace, workspaceValidator, review, tools, availableTools, promptSources,
                systemPrompt, inheritedDeferredTools, planMode, false, new GoalMode(false, ""), false, false);
        }

        public PreparedRun(String workspace, Path resolvedWorkspace, PathValidator workspaceValidator,
            ReviewMode review, ToolRegistry tools, Set<String> availableTools,
            List<ContextComposition.Source> promptSources, String systemPrompt, List<String> inheritedDeferredTools,
            boolean planMode, boolean browserMode) {
            this(workspace, resolvedWorkspace, workspaceValidator, review, tools, availableTools, promptSources,
                systemPrompt, inheritedDeferredTools, planMode, browserMode, new GoalMode(false, ""), false, false);
        }

        public PreparedRun(String workspace, Path resolvedWorkspace, PathValidator workspaceValidator,
            ReviewMode review, ToolRegistry tools, Set<String> availableTools,
            List<ContextComposition.Source> promptSources, String systemPrompt, List<String> inheritedDeferredTools,
            boolean planMode, boolean browserMode, GoalMode goalMode) {
            this(workspace, resolvedWorkspace, workspaceValidator, review, tools, availableTools, promptSources,
                systemPrompt, inheritedDeferredTools, planMode, browserMode, goalMode, false, false);
        }
    }
}
