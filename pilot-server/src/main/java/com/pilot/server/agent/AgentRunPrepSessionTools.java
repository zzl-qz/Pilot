package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.pilot.core.flow.ClassifyRequestTool;
import com.pilot.core.flow.RequestPlanApprovalTool;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.mcp.McpNativeToolAdapter;
import com.pilot.core.mcp.McpToolsTool;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ContextComposition;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.tool.CoreToolExposure;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.agent.EnableToolsTool;
import com.pilot.core.tool.agent.UseSkillTool;
import com.pilot.core.tool.code.CodeSymbolTool;
import com.pilot.core.tool.command.CommandInputTool;
import com.pilot.core.tool.command.CommandLogsTool;
import com.pilot.core.tool.command.CommandStatusTool;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.CommandTasksTool;
import com.pilot.core.tool.command.ManageServiceTool;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.tool.command.StopCommandTool;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.plugin.ExternalPluginTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.agent.AgentRunPrepModeResolver.ResolvedModes;
import com.pilot.server.agent.AgentRunPreparation.PreparationInput;
import com.pilot.server.agent.AgentRunPreparation.PreparedRun;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.memory.MemoryService;
import com.pilot.server.memory.SearchMemoryTool;
import com.pilot.server.multi.SubagentService;
import com.pilot.server.session.library.MessageLibrary;
import com.pilot.server.skill.InstallSkillTool;
import com.pilot.server.skill.SkillInstallService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.work.products.ProposeSkillTool;
import com.pilot.server.work.products.PublishArtifactTool;
import com.pilot.server.work.products.SkillDraftService;
import com.pilot.server.work.products.WorkProductService;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

/**
 * 运行前会话工具装配协作者：负责基础工具注册表构建、只读 plan 裁剪、附件目录绑定、工作流工具注册与受管服务兜底实例。
 */
class AgentRunPrepSessionTools {

    private static final String MCP_TOOLS_NAME = "mcp_tools"; // MCP 动态工具管理名
    // 只读分析/规划模式（mode="plan"）下除 WritesFiles 外一并剥离的副作用工具（保留 publish_artifact 发布内联计划）
    private static final Set<String> PLAN_EXCLUDED_TOOLS =
        Set.of("propose_skill", "install_skill", ToolNames.PREPARE_RUNTIME, "stop_command", "command_input",
            ToolNames.MANAGE_SERVICE, ToolNames.RUN_E2E_SPEC, ToolNames.MERGE_AGENT_WORKTREE, ToolNames.BROWSER_AGENT,
            ToolNames.RUN_PIPELINE, ToolNames.OFFICE, ToolNames.DELEGATE_SESSION, "browser", "mcp_call");

    private final SessionService sessions; // 会话元数据服务
    private final WorkspaceToolFactory toolFactory; // 工作区工具工厂
    private final AgentProperties properties; // 全局代理配置
    private final CommandTaskManager commandTasks; // 后台命令管理器
    private final RunSnapshotService snapshots; // 文件回滚快照服务
    private final PlanRepository plans; // 会话计划仓储
    private final ObjectMapper objectMapper; // JSON 序列化器
    private final SkillService skills; // 技能目录服务
    private final AgentRunPrepPermissions permissions; // 权限与沙箱策略协作者
    private final AgentRunPrepCoordination coordination; // 多会话协调与工作区边界协作者
    private final AgentRunPrepPromptAssembler promptAssembler; // 系统提示词装配协作者

    private volatile ServiceHarness serviceHarness; // Spring 注入的共享受管服务引擎
    private volatile ServiceHarness fallbackServiceHarness; // 单测未注入时的懒创建兜底服务引擎
    private SkillInstallService skillInstaller; // 可选技能安装服务
    private WorkProductService workProducts; // 可选产物发布服务
    private SkillDraftService skillDrafts; // 可选技能草稿服务
    private PilotDataDir dataDir; // 可选数据目录
    private AttachmentService attachmentService; // 可选附件目录服务
    private BrowserRuntime browserRuntime; // 可选浏览器运行时
    private SubagentService subagents; // 可选统一子代理服务
    private MessageLibrary messageLibrary; // 可选历史消息检索库
    private ContextMentionResolver contextMentions; // 可选 @ 引用与会话摘要解析器
    private MemoryService memoryService; // 可选情景记忆检索服务

    AgentRunPrepSessionTools(SessionService sessions, WorkspaceToolFactory toolFactory, AgentProperties properties,
        CommandTaskManager commandTasks, RunSnapshotService snapshots, PlanRepository plans, ObjectMapper objectMapper,
        SkillService skills, AgentRunPrepPermissions permissions, AgentRunPrepCoordination coordination,
        AgentRunPrepPromptAssembler promptAssembler) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.properties = properties;
        this.commandTasks = commandTasks;
        this.snapshots = snapshots;
        this.plans = Checks.isNotNull(plans, "plans 不能为空");
        this.objectMapper = objectMapper;
        this.skills = skills;
        this.permissions = Checks.isNotNull(permissions, "permissions 不能为空");
        this.coordination = Checks.isNotNull(coordination, "coordination 不能为空");
        this.promptAssembler = Checks.isNotNull(promptAssembler, "promptAssembler 不能为空");
    }

    void setSkillInstaller(SkillInstallService skillInstaller) {
        this.skillInstaller = skillInstaller;
    }

    void setWorkProducts(WorkProductService workProducts, SkillDraftService skillDrafts) {
        this.workProducts = workProducts;
        this.skillDrafts = skillDrafts;
    }

    void setDataDir(PilotDataDir dataDir) {
        this.dataDir = dataDir;
    }

    void setAttachmentService(AttachmentService attachmentService) {
        this.attachmentService = attachmentService;
    }

    void setBrowserRuntime(BrowserRuntime browserRuntime) {
        this.browserRuntime = browserRuntime;
    }

    void setSubagents(SubagentService subagents) {
        this.subagents = subagents;
    }

    void setHistorySearch(MessageLibrary messageLibrary, ContextMentionResolver contextMentions) {
        this.messageLibrary = messageLibrary;
        this.contextMentions = contextMentions;
    }

    void setMemoryService(MemoryService memoryService) {
        this.memoryService = memoryService;
    }

    void setServiceHarness(ServiceHarness serviceHarness) {
        this.serviceHarness = serviceHarness;
    }

    /** 返回共享受管服务引擎；测试未注入 Spring Bean 时按当前 CommandTaskManager 懒创建兜底实例。 */
    ServiceHarness serviceHarness() {
        ServiceHarness injected = this.serviceHarness;
        if (injected != null) {
            return injected;
        }
        if (commandTasks == null) {
            return null;
        }
        ServiceHarness fallback = this.fallbackServiceHarness;
        if (fallback != null) {
            return fallback;
        }
        synchronized (this) {
            if (this.fallbackServiceHarness == null) {
                this.fallbackServiceHarness = new ServiceHarness(commandTasks);
            }
            return this.fallbackServiceHarness;
        }
    }

    /** 仅关闭由本类懒创建的非 Spring 兜底 ServiceHarness（Spring 托管实例由容器 destroyMethod 回收）。 */
    void closeFallbackServiceHarness() {
        ServiceHarness fallback;
        synchronized (this) {
            fallback = this.fallbackServiceHarness;
            this.fallbackServiceHarness = null;
        }
        if (fallback != null) {
            fallback.close();
        }
    }

    PreparedRun prepare(PreparationInput input, PlanSink planSink, Consumer<ToolRegistry> toolConfigurer,
        boolean requestedPlanMode, boolean requestedBoost) {
        Session currentSession = sessions.find(input.sessionId()).orElse(null);
        String workspace = currentSession == null ? null : currentSession.workspace();
        boolean sideSession = currentSession != null && currentSession.isSide();
        Path resolvedWorkspace = toolFactory.resolve(workspace);
        List<Path> extraRoots =
            coordination.projectFolders(input.sessionId(), resolvedWorkspace, coordination.worktrees());
        PathValidator workspaceValidator = new PathValidator(resolvedWorkspace, extraRoots);

        ResolvedModes modes =
            AgentRunPrepModeResolver.resolveModes(input, sideSession, requestedPlanMode, requestedBoost);
        if (modes.isBrowserModeActive() && !modes.isEgoBrowserModeActive() && browserRuntime != null) {
            browserRuntime.ensurePrepared();
        }
        boolean reviewActive = modes.getReview().active();
        boolean planMode = modes.isPlanMode();

        // 构建基础工具注册表并按工作区拒绝规则与只读模式裁剪
        CoreToolExposure.EditMode editMode = CoreToolExposure.resolveEditMode(input.modelProfile(),
            properties == null ? "auto" : properties.editToolMode());
        ToolRegistry tools = reviewActive ? reviewTools(workspace, extraRoots)
            : buildSessionTools(input.sessionId(), input.runId(), workspace, planSink, extraRoots, editMode);
        bindSessionAttachmentRoot(tools, input.sessionId());
        List<String> inheritedDeferred = AgentRunPrepModeResolver.resolveModeDeferredTools(input, modes);
        tools.enable(inheritedDeferred);
        var workspaceRules = PermissionRuleStore.cachedRules(resolvedWorkspace);
        tools.withDeclarationDenials(() -> workspaceRules.get().denyRules());

        SkillCatalog catalog = skills.catalogFor(workspace);
        if (!reviewActive && (!catalog.list().isEmpty() || (skills.enabled() && skillInstaller != null))) {
            tools.register(new UseSkillTool(() -> skills.catalogFor(workspace), tools));
        }
        toolConfigurer.accept(tools);
        if (planMode) {
            stripWriteToolsForPlanMode(tools);
        }

        // 计算可用工具集合并拼装前缀缓存稳定的顶层系统提示词
        Set<String> availableTools = new LinkedHashSet<>(
            reviewActive ? tools.names() : advertisedSessionTools(tools, planMode, modes.isBrowserModeActive()));
        if (modes.isBoostActive()) {
            availableTools.add(ToolNames.RECORD_HYPOTHESIS);
        }
        var denied = tools.declarationFilter().negate();
        Set<NativeCapability> allowedNative = AgentRunPrepPermissions.permittedNativeTools(workspaceRules.get());
        input.nativeCapabilities().stream().filter(allowedNative::contains).map(NativeCapability::toolName)
            .forEach(availableTools::add);
        availableTools.removeIf(denied);

        Set<String> promptTools = reviewActive ? availableTools
            : new LinkedHashSet<>(AgentRunPrepModeResolver.stablePromptTools(tools, planMode,
                modes.isBrowserModeActive(), modes.spawnPromptActive()));
        promptTools.removeIf(denied);
        List<ContextComposition.Source> promptSources =
            promptAssembler.systemPromptParts(workspace, promptTools, catalog, modes.toPromptModes(sideSession));
        String systemPrompt =
            promptSources.stream().map(ContextComposition.Source::text).collect(Collectors.joining("\n\n"));
        return new PreparedRun(workspace, resolvedWorkspace, workspaceValidator, modes.getReview(), tools,
            availableTools, promptSources, systemPrompt, inheritedDeferred, planMode, modes.isBrowserModeActive(),
            modes.isEgoBrowserModeActive(), modes.getGoalMode(), modes.isTeamworkModeActive(),
            modes.isSwarmModeActive(), modes.isBoostActive(), modes.isGrillActive());
    }

    /** 仅新任务且非直行模式需要分类；直行/已批准的执行和纯只读会话不注册审批与分类表单元数据。 */
    void registerWorkflowTools(ToolRegistry tools, WorkflowGuard guard, PlanSink planSink,
        Supplier<List<PlanItem>> planSupplier) {
        if (tools == null || guard == null || !guard.enabled() || guard.isDirectExecution()) {
            return;
        }
        WorkflowGuard.Phase phase = guard.phase();
        if (phase == WorkflowGuard.Phase.CLASSIFYING && tools.find(ToolNames.CLASSIFY_REQUEST).isEmpty()) {
            tools.registerTail(new ClassifyRequestTool(guard));
        }
        if ((phase == WorkflowGuard.Phase.CLASSIFYING || phase == WorkflowGuard.Phase.PLAN_ONLY
            || phase == WorkflowGuard.Phase.PLANNING) && tools.find(ToolNames.REQUEST_PLAN_APPROVAL).isEmpty()) {
            tools.registerTail(new RequestPlanApprovalTool(guard, planSink, planSupplier));
        }
    }

    ReadGuard readGuardOf(ToolRegistry tools) {
        for (Tool tool : tools.tools()) {
            if (tool instanceof ReadFileTool read) {
                return read.guard();
            }
        }
        return null;
    }

    private static void stripWriteToolsForPlanMode(ToolRegistry tools) {
        // mode="plan" 从源头剥离全部写文件与外部副作用工具，确保模型与 enable_tools 都无法触及写能力
        tools.removeIf(tool -> tool instanceof WritesFiles || tool instanceof McpNativeToolAdapter
            || PLAN_EXCLUDED_TOOLS.contains(tool.name()));
        tools.find(MCP_TOOLS_NAME).ifPresent(t -> {
            if (t instanceof McpToolsTool mcpTools) {
                mcpTools.withNativeToolRegistrar(null);
            }
        });
    }

    private ToolRegistry reviewTools(String workspace, List<Path> extraRoots) {
        AgentScope scope =
            AgentScope.readOnly(List.of(), List.of()).withTools(List.of("read_*", "list_*", "glob_*", "search_*",
                CodeSymbolTool.NAME, ToolNames.RUN_COMMAND, ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH), List.of());
        return toolFactory.scopedLocalRegistryFor(workspace, scope, extraRoots, true);
    }

    private ToolRegistry buildSessionTools(String sessionId, String runId, String workspace, PlanSink planSink,
        List<Path> extraRoots, CoreToolExposure.EditMode editMode) {
        ToolRegistry tools = new ToolRegistry();
        Path resolvedWorkspace = toolFactory.resolve(workspace);
        PathValidator.WriteGuard writeGuard = coordination.collaborativeWriteGuard(sessionId, resolvedWorkspace);
        toolFactory.usePlan(() -> plans.load(sessionId));
        toolFactory.useSession(sessionId);
        toolFactory.useWriteGuard(writeGuard);
        // 子代理命令登记到本次真实会话：worktree 交回/删除时可用同一个管理器查到子代理仍在跑的后台命令
        if (subagents != null) {
            toolFactory.useCommandRegistration(subagents.commandTasks(), sessionId);
        }
        try {
            ToolRegistry source = toolFactory.registryFor(workspace, extraRoots, planSink);
            source.tools().stream()
                .filter(tool -> !ToolNames.RUN_COMMAND.equals(tool.name()) && !EnableToolsTool.NAME.equals(tool.name()))
                .forEach(tool -> {
                    if (source.isDeferred(tool.name()) || CoreToolExposure.isSessionDeferred(tool.name(), editMode)) {
                        tools.registerDeferred(tool);
                    } else {
                        tools.register(tool);
                    }
                });
        } finally {
            toolFactory.useCommandRegistration(null, null);
            toolFactory.useWriteGuard(null);
            toolFactory.useSession(null);
            toolFactory.usePlan(null);
        }
        tools.register(new EnableToolsTool(tools));
        registerCommandAndSessionTools(tools, sessionId, runId, workspace, resolvedWorkspace, extraRoots);
        registerSessionExtras(tools, sessionId, workspace);
        return tools;
    }

    private void registerCommandAndSessionTools(ToolRegistry tools, String sessionId, String runId, String workspace,
        Path resolvedWorkspace, List<Path> extraRoots) {
        RunCommandTool commands = new RunCommandTool(new PathValidator(toolFactory.resolve(workspace), extraRoots),
            commandTasks, sessionId, snapshots).withDedicatedToolEnforcement(true)
            .withSandboxEnabled(permissions.sandboxEnabledSupplier(sessionId))
            .withSandboxMode(permissions.sandboxModeSupplier(sessionId));
        for (Tool tool : tools.tools()) {
            if (tool instanceof ReadFileTool read) {
                commands.withReads(read.guard());
            }
        }
        tools.register(commands);
        tools.register(new CommandStatusTool(commandTasks, sessionId, snapshots, toolFactory.resolve(workspace)));
        tools.register(new CommandTasksTool(commandTasks));
        tools.register(new CommandLogsTool(commandTasks, sessionId));
        tools.register(new CommandInputTool(commandTasks, sessionId));
        tools.register(new StopCommandTool(commandTasks, sessionId));
        ServiceHarness harness = serviceHarness();
        if (harness != null) {
            tools.register(new ManageServiceTool(harness, new PathValidator(resolvedWorkspace, extraRoots), sessionId)
                .withRunId(runId).withSandboxEnabled(permissions.sandboxEnabledSupplier(sessionId))
                .withSandboxMode(permissions.sandboxModeSupplier(sessionId)));
        }
        tools.register(new ReadTaskHistoryTool(sessions, sessionId));
        if (messageLibrary != null && contextMentions != null) {
            tools.register(new SearchHistoryTool(sessions, messageLibrary, contextMentions));
        }
        if (memoryService != null) {
            tools.register(new SearchMemoryTool(memoryService, resolvedWorkspace));
        }
        if (coordination.workspaceOverview() != null) {
            tools.register(new WorkspaceOverviewTool(coordination.workspaceOverview(), toolFactory.resolve(workspace)));
        }
        if (workProducts != null) {
            tools.register(new PublishArtifactTool(workProducts, objectMapper, sessionId, runId));
        }
        if (skillDrafts != null && skills != null && skills.enabled()) {
            tools.register(new ProposeSkillTool(skillDrafts, objectMapper, sessionId, runId));
        }
        if (skillInstaller != null && skills != null && skills.enabled()) {
            tools.register(new InstallSkillTool(skillInstaller, skills, objectMapper, workspace));
        }
    }

    private void registerSessionExtras(ToolRegistry tools, String sessionId, String workspace) {
        toolFactory.sessionExtras(sessionId, workspace).forEach(extra -> {
            if (extra instanceof McpNativeToolAdapter || extra instanceof ExternalPluginTool) {
                if (tools.find(extra.name()).isEmpty()) {
                    tools.registerDeferred(extra);
                }
            } else {
                if (extra instanceof McpToolsTool mcpTools) {
                    mcpTools
                        .withNativeToolRegistrar(adapters -> McpToolsTool.registerDeferredAdapters(tools, adapters));
                }
                tools.register(extra);
            }
        });
    }

    private Set<String> advertisedSessionTools(ToolRegistry base, boolean planMode, boolean browserMode) {
        Set<String> names = new LinkedHashSet<>(base.names());
        names.add(ToolNames.SPAWN_AGENT);
        addSubagentAdvertisedTools(names, planMode);
        if (coordination.swarmBoard() != null) {
            names.add(ToolNames.SWARM_BOARD);
        }
        if (coordination.coordination() != null) {
            names.add(ToolNames.COORDINATE_SESSION);
        }
        if (!planMode && coordination.resolveDelegationOrchestrator() != null) {
            names.add(ToolNames.DELEGATE_SESSION);
        }
        if (!planMode) {
            names.add(ToolNames.RUN_E2E_SPEC);
        }
        if (!planMode && ((browserRuntime != null && browserRuntime.availability().available()) || browserMode)) {
            names.add(ToolNames.BROWSER_AGENT);
        }
        return Set.copyOf(names);
    }

    private void addSubagentAdvertisedTools(Set<String> names, boolean planMode) {
        if (subagents == null) return;
        names.add(ToolNames.SEND_AGENT_MESSAGE);
        names.add(ToolNames.WAIT_AGENTS);
        names.add(ToolNames.CLOSE_AGENT);
        if (!planMode) names.add(ToolNames.MERGE_AGENT_WORKTREE);
    }

    private void bindSessionAttachmentRoot(ToolRegistry tools, String sessionId) {
        Path attachmentDir = sessionAttachmentDir(sessionId);
        if (tools == null || attachmentDir == null) {
            return;
        }
        for (Tool tool : tools.tools()) {
            if (tool instanceof ReadFileTool read) {
                read.withReadOnlyAttachmentRoot(attachmentDir);
            }
        }
    }

    private Path sessionAttachmentDir(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        if (attachmentService != null) {
            return attachmentService.sessionDir(sessionId);
        }
        return dataDir == null ? null
            : dataDir.file("attachments").resolve(AttachmentService.storageDirectory(sessionId));
    }
}
