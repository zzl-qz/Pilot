package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.event.ExecutionUpdated;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.permission.PermissionRules;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.agent.ReadToolOutputTool;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.verify.RunE2eSpecTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.agent.AgentRunPreparation.ExecutionToolsContext;
import com.pilot.server.agent.AgentRunPreparation.PreparedRun;
import com.pilot.server.browser.BrowserEvidenceService;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.coordination.DelegateSessionTool;
import com.pilot.server.coordination.SessionDelegationOrchestrator;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.git.GitWorktrees.Created;
import com.pilot.server.git.GitWorktrees.Handoff;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.multi.BrowserSubagentTool;
import com.pilot.server.multi.CloseAgentTool;
import com.pilot.server.multi.CoordinateSessionTool;
import com.pilot.server.multi.MergeAgentWorktreeTool;
import com.pilot.server.multi.SendAgentMessageTool;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.multi.SubagentCheckouts;
import com.pilot.server.multi.SubagentCheckouts.Opened;
import com.pilot.server.multi.SubagentE2eSupport;
import com.pilot.server.multi.SubagentService;
import com.pilot.server.multi.SwarmBoardTool;
import com.pilot.server.multi.WaitAgentsTool;
import com.pilot.server.pipeline.AgenticMapReduceRunner;
import com.pilot.server.pipeline.DeterministicSelectorEngine;
import com.pilot.server.pipeline.MapReduceTool;
import com.pilot.server.pipeline.PipelineRunner;
import com.pilot.server.pipeline.PipelineStore;
import com.pilot.server.pipeline.RunPipelineTool;
import com.pilot.server.pipeline.SelectorStore;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.ObjectMapper;

/**
 * 有些工具得等本轮的模型、预算和审批方式确定后才能创建。
 * 这里把子任务、流水线、跨会话委派和浏览器接到已经准备好的工具列表里。
 */
class AgentRunPrepExecutionTools {

    private static final SpawnAgentTool.Budget PIPELINE_SUBAGENT_BUDGET = new SpawnAgentTool.Budget(24, 12, 60); // 流水线步骤子代理专用预算

    private final BiFunction<PreparedRun, String, AgentLoop.Config> loopConfigFactory; // 循环配置构造回调
    private final Function<String, AgentProfileCatalog> profilesFactory; // 子代理角色目录查询回调
    private final SessionService sessions; // 会话元数据服务
    private final WorkspaceToolFactory toolFactory; // 工作区工具工厂
    private final AgentProperties properties; // 全局代理配置
    private final TaskControlService taskControls; // 任务契约服务
    private final CommandTaskManager commandTasks; // 后台命令管理器
    private final ObjectMapper objectMapper; // JSON 序列化器
    private final AgentRunPrepPermissions permissions; // 执行时查当前权限和沙箱设置
    private final AgentRunPrepCoordination coordination; // 写文件前确认是否已被其他会话占用
    private final AgentRunPrepSessionTools sessionTools; // 子任务也要能查到会话启动的本地服务

    private SubagentService subagents; // 可选统一子代理服务
    private BrowserRuntime browserRuntime; // 可选浏览器运行时
    private BrowserEvidenceService browserEvidence; // 可选浏览器事实证据服务
    private BrowserHandoffBroker browserHandoffs; // 可选浏览器人工接管仲介
    private PipelineStore pipelineStore; // 可选流水线定义存储
    private PipelineRunner pipelineRunner; // 可选流水线执行器
    private SelectorStore selectorStore; // 可选确定性选择器存储
    private DeterministicSelectorEngine selectorEngine; // 可选确定性选择器引擎
    private AgenticMapReduceRunner mapReduceRunner; // 可选 MapReduce 批量分析执行器

    AgentRunPrepExecutionTools(BiFunction<PreparedRun, String, AgentLoop.Config> loopConfigFactory,
        Function<String, AgentProfileCatalog> profilesFactory, SessionService sessions,
        WorkspaceToolFactory toolFactory, AgentProperties properties, TaskControlService taskControls,
        CommandTaskManager commandTasks, ObjectMapper objectMapper, AgentRunPrepPermissions permissions,
        AgentRunPrepCoordination coordination, AgentRunPrepSessionTools sessionTools) {
        this.loopConfigFactory = Checks.isNotNull(loopConfigFactory, "loopConfigFactory 不能为空");
        this.profilesFactory = Checks.isNotNull(profilesFactory, "profilesFactory 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.properties = properties;
        this.taskControls = Checks.isNotNull(taskControls, "taskControls 不能为空");
        this.commandTasks = commandTasks;
        this.objectMapper = objectMapper;
        this.permissions = Checks.isNotNull(permissions, "permissions 不能为空");
        this.coordination = Checks.isNotNull(coordination, "coordination 不能为空");
        this.sessionTools = Checks.isNotNull(sessionTools, "sessionTools 不能为空");
    }

    void setSubagents(SubagentService subagents) {
        this.subagents = subagents;
    }

    void setBrowserServices(BrowserRuntime browserRuntime, BrowserEvidenceService browserEvidence,
        BrowserHandoffBroker browserHandoffs) {
        this.browserRuntime = browserRuntime;
        this.browserEvidence = browserEvidence;
        this.browserHandoffs = browserHandoffs;
    }

    void setPipelines(PipelineStore pipelineStore, PipelineRunner pipelineRunner) {
        this.pipelineStore = pipelineStore;
        this.pipelineRunner = pipelineRunner;
    }

    void setMapReduce(SelectorStore selectorStore, DeterministicSelectorEngine selectorEngine,
        AgenticMapReduceRunner mapReduceRunner) {
        this.selectorStore = selectorStore;
        this.selectorEngine = selectorEngine;
        this.mapReduceRunner = mapReduceRunner;
    }

    void releaseBrowserControl(String sessionId) {
        BrowserRuntime runtime = this.browserRuntime;
        if (runtime != null) {
            runtime.releaseSessionControls(sessionId);
        }
    }

    /** 按本轮模式决定哪些工具可以用，哪些要一开始就告诉模型。 */
    void configureExecutionTools(ExecutionToolsContext ctx) {
        PreparedRun prepared = ctx.prepared();
        String sessionId = ctx.sessionId();
        String workspace = ctx.workspace();
        ToolRegistry tools = prepared.tools();
        Set<String> availableTools = prepared.availableTools();
        boolean reviewActive = prepared.review().active();
        boolean planMode = prepared.planMode();
        List<String> inheritedDeferred = prepared.inheritedDeferredTools();
        // 子 Agent 与父会话共用同一组项目目录；worktree 会话保持严格隔离，不回连基础目录或其他共享文件夹
        GitWorktrees activeWorktrees = ctx.worktrees() != null ? ctx.worktrees() : coordination.worktrees();
        List<Path> extraRoots = coordination.projectFolders(sessionId, toolFactory.resolve(workspace), activeWorktrees);
        configureGoalPolicy(ctx, tools, availableTools, planMode);
        if (!reviewActive) {
            registerSubagentAndRuntimeTools(ctx, tools, extraRoots);
        }
        // 先注册再恢复上次打开的工具，否则刚补进来的工具会被漏掉。
        tools.enable(inheritedDeferred);
        if (prepared.browserMode() && !planMode && !reviewActive) {
            tools.enable(List.of(ToolNames.BROWSER_AGENT));
        }
        if ((prepared.teamworkMode() || prepared.swarmMode()) && !planMode && !reviewActive) {
            tools.enable(List.of(ToolNames.SEND_AGENT_MESSAGE, ToolNames.WAIT_AGENTS, ToolNames.CLOSE_AGENT,
                ToolNames.MERGE_AGENT_WORKTREE, ToolNames.SWARM_BOARD));
        }
        if (prepared.goalMode().active() && !planMode && !reviewActive
            && tools.find(ToolNames.SPAWN_AGENT).isPresent()) {
            tools.enable(List.of(ToolNames.SPAWN_AGENT, ToolNames.WAIT_AGENTS, ToolNames.MERGE_AGENT_WORKTREE,
                ToolNames.SEND_AGENT_MESSAGE, ToolNames.CLOSE_AGENT));
        }
    }

    /** 为重启后的手动压缩补齐与主运行一致的执行期工具定义，避免工具表失配导致前缀缓存击穿。 */
    void alignCompactionExecutionTools(PreparedRun prepared, String sessionId, ModelClient modelClient,
        ConversationRepository conversations, ModelSettings modelSettings) {
        if (prepared == null) {
            return;
        }
        ToolRegistry tools = prepared.tools();
        // 压缩时只需要工具的定义，不需要真的去查上轮的输出。
        if (tools.find(ToolNames.READ_TOOL_OUTPUT).isEmpty()) {
            tools.register(new ReadToolOutputTool(ToolCallJournal.none()));
        }
        if (prepared.review().active()) {
            return;
        }
        String workspace = prepared.workspace();
        Path goalWorkspace = toolFactory.resolve(workspace);
        GoalExecutionPolicy goalPolicy = (prepared.goalMode().active() || properties.goalModeEnabledValue())
            ? new GoalExecutionPolicy(modelClient, objectMapper, taskControls, sessionId, goalWorkspace, () -> false,
                properties.maxSteps(), properties.directMaxRequests(), properties.directMaxInputTokens(),
                properties.directMaxOutputTokens(), properties.directMaxActiveMillis(), properties.goalMaxInputTokens(),
                properties.goalMaxOutputTokens(), properties.goalMaxActiveMillis())
            : null;
        PermissionGate gate = permissions.sessionPermissionGate(sessionId, prepared.planMode(), false,
            new PolicyPermissionGate(permissions.effectivePermissionMode(sessionId)), goalWorkspace);
        // 和正常执行走同一套注册逻辑，但这里不允许批准操作。
        AgentLoop.Config config = loopConfigFactory.apply(prepared, sessionId);
        configureExecutionTools(new ExecutionToolsContext(prepared, goalPolicy, sessionId, "compact", workspace, false,
            taskControls.load(sessionId), modelClient, null, gate, config, () -> false, SpawnAgentTool.UsageSink.none(),
            profilesFactory.apply(workspace), event -> {
            }, ApprovalBroker.denyAll(), conversations, modelSettings, coordination.worktrees(), null, () -> true,
            () -> null));
    }

    /** 给子任务分好预算，再决定它能用哪些目录和工具。 */
    private void registerSubagentAndRuntimeTools(ExecutionToolsContext ctx, ToolRegistry tools, List<Path> extraRoots) {
        String sessionId = ctx.sessionId();
        String workspace = ctx.workspace();
        boolean planMode = ctx.prepared().planMode();
        BooleanSupplier sandboxSupplier = permissions.sandboxEnabledSupplier(sessionId);
        boolean swarmActive = ctx.prepared().swarmMode() || ctx.prepared().teamworkMode();
        // 重启后用户可能没再输入 /goal，还得看上次保存的任务模式。
        boolean persistedGoal = ctx.executionTask() != null && ctx.executionTask().execution() != null
            && ExecutionMode.GOAL.is(ctx.executionTask().execution().mode());
        boolean goalBudgetActive = ctx.prepared().goalMode().active() || ctx.unattended() || persistedGoal;
        SpawnAgentTool.Budget subagentBudget = swarmActive ? SpawnAgentTool.Budget.SWARM
            : (goalBudgetActive ? SpawnAgentTool.Budget.GOAL : SpawnAgentTool.Budget.DEFAULT);
        SpawnAgentTool spawnAgent = new SpawnAgentTool(ctx.measuredChild(), tools, ctx.sessionGate(), ctx.approvals(),
            ctx.config(), () -> ctx.conversations().load(sessionId), ctx.sink(), ctx.cancelled(), ctx.childUsage(),
            ctx.profiles(), subagentBudget)
            .withScopedTools(scope -> toolFactory.scopedLocalRegistryFor(workspace, scope, extraRoots,
                !scope.writable(), null, sandboxSupplier));
        if (ctx.routedChild() != null) {
            spawnAgent.withChildRoute(() -> childModelName(ctx.modelSettings()), ctx.routedChild());
        }
        // 流水线派出的子任务另算预算，不挤占普通子任务的名额。
        SubagentService.RunContext pipelineSubagentCtx =
            wireSubagentRuntime(ctx, tools, extraRoots, spawnAgent, subagentBudget, swarmActive);
        registerOrchestrationTools(ctx, tools, pipelineSubagentCtx, spawnAgent);
        if (!planMode) {
            registerE2eAndBrowserTools(ctx, tools, extraRoots);
        }
    }

    /** 把子任务挂到发起它的会话下，父会话才能收消息、等结果和合并改动。 */
    private SubagentService.RunContext wireSubagentRuntime(ExecutionToolsContext ctx, ToolRegistry tools,
        List<Path> extraRoots, SpawnAgentTool spawnAgent, SpawnAgentTool.Budget subagentBudget, boolean swarmActive) {
        String sessionId = ctx.sessionId();
        String runId = ctx.runId();
        String workspace = ctx.workspace();
        boolean planMode = ctx.prepared().planMode();
        // 没有常驻的子任务服务时，仍能直接启动单个子任务。
        if (subagents == null) {
            if (ctx.worktrees() != null && !planMode) {
                attachWorktreeCheckouts(ctx, spawnAgent, extraRoots);
            }
            tools.registerDeferred(spawnAgent);
            return null;
        }
        Path resolvedWorkspace = toolFactory.resolve(workspace);
        // 子任务和父会话写同一个目录，也要遵守文件占用规则。
        PathValidator.WriteGuard childGuard = coordination.collaborativeWriteGuard(sessionId, resolvedWorkspace);
        Consumer<String> parentNotifier =
            ctx.peerNotifier() == null ? null : notice -> ctx.peerNotifier().notifyPeer(sessionId, notice);
        if (parentNotifier != null) {
            subagents.registerCoordinator(sessionId, runId, parentNotifier);
        }
        SubagentService.Nesting rootNesting =
            SubagentService.Nesting.root(parentNotifier, sessionId, ctx.writesAllowed(), swarmActive)
                .withE2eSupport(subagentE2eSupport(ctx));
        Supplier<String> childRoute = ctx.routedChild() == null ? () -> "" : () -> childModelName(ctx.modelSettings());
        SubagentService.RunContext runContext = new SubagentService.RunContext(sessionId, runId, workspace, extraRoots,
            planMode, ctx.measuredChild(), Map.of(), childRoute,
            ctx.routedChild() == null ? name -> null : ctx.routedChild(), tools, ctx.sessionGate(), ctx.approvals(),
            ctx.config(), () -> ctx.conversations().load(sessionId), ctx.sink(), ctx.cancelled(), ctx.childUsage(),
            ctx.profiles(), subagentBudget, childGuard, rootNesting, null, ctx.activeLoop());
        // 流水线用单独的运行编号和预算，权限、取消信号仍跟父会话走。
        SubagentService.RunContext pipelineCtx = new SubagentService.RunContext(sessionId, runId + ":pipeline",
            workspace, extraRoots, planMode, ctx.measuredChild(), Map.of(), childRoute,
            ctx.routedChild() == null ? name -> null : ctx.routedChild(), tools, ctx.sessionGate(), ctx.approvals(),
            ctx.config(), () -> ctx.conversations().load(sessionId), ctx.sink(), ctx.cancelled(), ctx.childUsage(),
            ctx.profiles(), PIPELINE_SUBAGENT_BUDGET, childGuard, rootNesting, null, ctx.activeLoop());
        spawnAgent.withRuntime(subagents, runContext);
        tools.registerDeferred(spawnAgent);
        tools.register(new SendAgentMessageTool(subagents, runContext));
        tools.register(new WaitAgentsTool(subagents, runContext));
        tools.register(new CloseAgentTool(subagents, sessionId));
        // 合并会改工作区，计划阶段只允许查看和沟通。
        if (!planMode) {
            tools.register(new MergeAgentWorktreeTool(subagents, runContext));
        }
        return pipelineCtx;
    }

    /** 工具依赖的服务都在时，才把对应入口交给模型。 */
    private void registerOrchestrationTools(ExecutionToolsContext ctx, ToolRegistry tools,
        SubagentService.RunContext pipelineSubagentCtx, SpawnAgentTool spawnAgent) {
        String sessionId = ctx.sessionId();
        String workspace = ctx.workspace();
        boolean planMode = ctx.prepared().planMode();
        if (coordination.swarmBoard() != null) {
            tools.register(new SwarmBoardTool(coordination.swarmBoard(), sessionId, "coordinator"));
        }
        registerPipelineTool(ctx, tools, pipelineSubagentCtx, spawnAgent);
        // 批量任务既要能找出处理对象，也要能把它们分发出去。
        if (selectorStore != null && selectorEngine != null && mapReduceRunner != null) {
            tools.register(new MapReduceTool(selectorStore, selectorEngine, mapReduceRunner,
                toolFactory.resolve(workspace), ctx.measuredChild(), ctx.cancelled()).withUsageSink(ctx.childUsage()));
        }
        if (coordination.coordination() != null) {
            tools.register(new CoordinateSessionTool(coordination.coordination(), coordination.workspaceOverview(),
                sessions, toolFactory.resolve(workspace), sessionId, ctx.peerNotifier(),
                coordination.negotiationGuard()));
        }
        // 跨会话委派只向有写权限、能发起委派的主会话开放。
        SessionDelegationOrchestrator delegationOrchestrator = coordination.resolveDelegationOrchestrator();
        if (!planMode && delegationOrchestrator != null
            && permissions.executionPermissionMode(ctx) != PermissionMode.READ_ONLY
            && coordination.isMasterDelegationEligible(sessionId)) {
            tools.register(
                new DelegateSessionTool(delegationOrchestrator, coordination.resolveCoordinationWatchdog(), sessionId));
        }
    }

    /** 先装好端到端测试，再按这次选中的浏览器补上交互能力。 */
    private void registerE2eAndBrowserTools(ExecutionToolsContext ctx, ToolRegistry tools, List<Path> extraRoots) {
        String sessionId = ctx.sessionId();
        String runId = ctx.runId();
        Path resolvedWorkspace = toolFactory.resolve(ctx.workspace());
        PathValidator e2ePaths = new PathValidator(resolvedWorkspace, extraRoots);
        BrowserBackend runBrowserBackend = browserRuntime == null ? null
            : (ctx.prepared().egoBrowserMode() ? browserRuntime.forEgoSession() : browserRuntime);
        Consumer<BrowserTool.BrowserRuntimeHealth> healthListener = health -> forwardBrowserHealth(ctx, health);
        // 没接浏览器也可以跑纯命令的测试。
        registerE2eSpecTool(ctx, tools, resolvedWorkspace, e2ePaths, runBrowserBackend, healthListener);
        if (runBrowserBackend == null) return;
        Supplier<PermissionRules> workspaceRules = PermissionRuleStore.cachedRules(resolvedWorkspace);
        BrowserSubagentTool browserTool =
            new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(runBrowserBackend, sessionId, runId, e2ePaths,
                ctx.measuredChild(), ctx.sessionGate(), ctx.approvals(), ctx.config(), ctx.sink(), ctx.cancelled(),
                ctx.childUsage(), browserHandoffs, browserEvidence))
                .withAutoApprove(() -> permissions.executionPermissionMode(ctx) == PermissionMode.AUTO)
                .withAutonomousLocalFence(() -> permissions.autonomousLocalBrowserFenceEnabled(ctx))
                .withRuntimeHealthListener(healthListener)
                .withSiteTrust((action, args) -> workspaceRules.get().allowsBrowserAction(action, args))
                .withDomainAllowlist(host -> permissions.isBrowserDomainAllowed(sessionId, workspaceRules, host));
        // 浏览器子任务可以单独选模型，实际观察到的结果要留给主任务验收。
        if (ctx.routedChild() != null) {
            browserTool.withChildRoute(() -> browserModelName(ctx.modelSettings()), ctx.routedChild());
        }
        if (ctx.goalPolicy() != null) {
            browserTool.withHostObservations(ctx.goalPolicy()::captureBrowserEvidence);
        }
        tools.register(browserTool);
    }

    /** 就算设置里允许写，没有能改文件的工具时也要按只读任务验收。 */
    private void configureGoalPolicy(ExecutionToolsContext ctx, ToolRegistry tools, Set<String> availableTools,
        boolean planMode) {
        GoalExecutionPolicy goalPolicy = ctx.goalPolicy();
        if (goalPolicy == null) return;
        String sessionId = ctx.sessionId();
        boolean readOnlySession = permissions.executionPermissionMode(ctx) == PermissionMode.READ_ONLY
            || tools.availableTools().stream().noneMatch(t -> t instanceof WritesFiles);
        goalPolicy.withCommandLookup(id -> commandTasks.get(sessionId, id)).withReadOnlySession(readOnlySession);
        goalPolicy.withAvailableTools(availableTools).withUpdates(state -> ctx.sink().accept(
            new ExecutionUpdated(state.mode(), state.phase(), state.requests(), state.reason(), state.gap())));
        tools.register(goalPolicy.promotionTool());
        if (taskControls.load(sessionId).automation() != null && !planMode) {
            tools.register(goalPolicy.researchTool());
        }
    }

    /** 流水线优先走子任务服务，没接服务时用普通的启动工具执行同一条指令。 */
    private void registerPipelineTool(ExecutionToolsContext ctx, ToolRegistry tools,
        SubagentService.RunContext pipelineSubagentCtx, SpawnAgentTool spawnAgent) {
        if (ctx.prepared().planMode() || pipelineStore == null || pipelineRunner == null) return;
        PipelineRunner.SubagentDispatcher pipelineDispatcher = pipelineSubagentCtx != null
            ? (role, name, task,
                writeMode) -> subagents.spawn(pipelineSubagentCtx,
                    new SubagentService.SpawnRequest(task, role, name, writeMode ? "write" : "read", "none", false,
                        "none", "", ""))
                    .text()
            : (role, name, task, writeMode) -> spawnAgent.execute(new SpawnAgentTool.Args(task, role, name,
                writeMode ? "write" : "read", "none", List.of(), false, "none", null, null));
        tools.register(new RunPipelineTool(pipelineStore, pipelineRunner, ctx.sessionId(), ctx.runId(),
            toolFactory.resolve(ctx.workspace()), pipelineDispatcher).withRuntime(ctx.approvals(), ctx.sink()));
    }

    private void registerE2eSpecTool(ExecutionToolsContext ctx, ToolRegistry tools, Path resolvedWorkspace,
        PathValidator e2ePaths, BrowserBackend runBrowserBackend,
        Consumer<BrowserTool.BrowserRuntimeHealth> healthListener) {
        if (tools.find(ToolNames.RUN_E2E_SPEC).isPresent()) return;
        String sessionId = ctx.sessionId();
        E2eSpecRunner e2eRunner = new E2eSpecRunner(
            E2eRuntimeAdapters.commandExecutor(commandTasks, sessionId, e2ePaths,
                permissions.sandboxEnabledSupplier(sessionId), permissions.sandboxModeSupplier(sessionId)),
            E2eRuntimeAdapters.browserAssertionExecutor(runBrowserBackend, sessionId, ctx.runId(), e2ePaths,
                browserEvidence, healthListener));
        tools.register(new RunE2eSpecTool(resolvedWorkspace, sessionId, e2eRunner));
    }

    /** 子任务跑测试时按自己的工作目录和沙箱设置检查路径。 */
    private SubagentE2eSupport subagentE2eSupport(ExecutionToolsContext ctx) {
        if (ctx.prepared().planMode()) {
            return SubagentE2eSupport.NONE;
        }
        BrowserBackend runBrowserBackend = browserRuntime == null ? null
            : (ctx.prepared().egoBrowserMode() ? browserRuntime.forEgoSession() : browserRuntime);
        Consumer<BrowserTool.BrowserRuntimeHealth> healthListener = health -> forwardBrowserHealth(ctx, health);
        return new SubagentE2eSupport(sessionTools.serviceHarness(),
            (serviceSessionId, subagentRunId, childPaths, sandboxEnabled, sandboxMode) -> new E2eSpecRunner(
                E2eRuntimeAdapters.commandExecutor(commandTasks, serviceSessionId, childPaths, sandboxEnabled,
                    sandboxMode),
                E2eRuntimeAdapters.browserAssertionExecutor(runBrowserBackend, serviceSessionId, subagentRunId,
                    childPaths, browserEvidence, healthListener)));
    }

    private static void forwardBrowserHealth(ExecutionToolsContext ctx, BrowserTool.BrowserRuntimeHealth health) {
        if (ctx == null || health == null) {
            return;
        }
        AgentLoop loop = ctx.activeLoop().get();
        if (loop != null) {
            loop.recordBrowserRuntimeHealth(health);
        }
    }

    /** 让子任务在单独检出的目录里改文件，结束后再把改动交回来。 */
    private void attachWorktreeCheckouts(ExecutionToolsContext ctx, SpawnAgentTool spawnAgent, List<Path> extraRoots) {
        Path base = toolFactory.resolve(ctx.workspace());
        spawnAgent.withCheckouts(base, new SubagentCheckouts(ignored -> {
            try {
                // 建好工作树就记下起始差异，后面才知道哪些是这次改的。
                Created created = ctx.worktrees().create(base, "");
                Path checkout = Path.of(created.path());
                String diff = String.join("\n", ctx.worktrees().preview(checkout).files());
                return new Opened(checkout, diff, "");
            } catch (RuntimeException failure) {
                return new Opened(null, "", failure.getMessage() == null ? "无法创建独立检出" : failure.getMessage());
            }
        }));
        // 工具要按新目录重新创建，不能拿着父会话的工具写回原目录。
        spawnAgent.withWorkspaceTools(path -> toolFactory.uncachedRegistryFor(path.toString(), extraRoots), path -> {
            Handoff handed = ctx.worktrees().handoff(path, null, ctx.runId());
            return handed.note();
        });
    }

    private static String childModelName(ModelSettings modelSettings) {
        return modelSettings == null ? "" : modelSettings.snapshot().childModel();
    }

    private static String browserModelName(ModelSettings modelSettings) {
        return modelSettings == null ? "" : modelSettings.snapshot().effectiveBrowserModel();
    }
}
