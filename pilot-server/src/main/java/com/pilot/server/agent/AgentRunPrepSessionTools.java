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
 * 会话开始时先按模式决定能用哪些工具，再把命令、附件和历史查询绑定到这个会话。
 * 如果要查某个工具为什么在审查或计划模式下看不到，从这里的 prepare 开始看。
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
    private final AgentRunPrepPermissions permissions; // 执行时查当前权限和沙箱设置
    private final AgentRunPrepCoordination coordination; // 写文件前确认是否已被其他会话占用
    private final AgentRunPrepPromptAssembler promptAssembler; // 只向模型介绍当前能用的工具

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
        // 没注入现成的服务管理器时也要复用同一个实例，否则下次就找不到之前启动的服务。
        ServiceHarness fallback = this.fallbackServiceHarness;
        if (fallback != null) {
            return fallback;
        }
        // 可能有两个会话同时第一次启动服务，拿到锁后再确认一次。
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

    /** 为这次会话备好可访问的目录、能调用的工具和模型开头看到的说明。 */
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
        // 等额外工具也注册完再去掉写入能力，避免计划模式漏掉后加的工具。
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

        // 真正能用的工具可能随时增加，固定提示只写相对稳定的那一部分。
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

    /** 取读文件工具自己记录的已读范围，其他入口要跟它看同一份记录。 */
    ReadGuard readGuardOf(ToolRegistry tools) {
        for (Tool tool : tools.tools()) {
            if (tool instanceof ReadFileTool read) {
                return read.guard();
            }
        }
        return null;
    }

    /** 既移除现有写工具，也关掉稍后动态注册工具的入口。 */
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

    /** 审查从只读范围里挑工具，不把普通会话的整套工具直接拿过来。 */
    ToolRegistry reviewTools(String workspace, List<Path> extraRoots) {
        AgentScope scope =
            AgentScope.readOnly(List.of(), List.of()).withTools(List.of("read_*", "list_*", "glob_*", "search_*",
                CodeSymbolTool.NAME, ToolNames.RUN_COMMAND, ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH), List.of());
        return toolFactory.scopedLocalRegistryFor(workspace, scope, extraRoots, true);
    }

    /** 先按会话创建项目工具，再补上命令、历史查询和插件等入口。 */
    ToolRegistry buildSessionTools(String sessionId, String runId, String workspace, PlanSink planSink,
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
            // 命令和启用工具两个入口要绑定本次会话，不能直接复用原来的对象。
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
            // 工厂还会服务其他会话，注册失败也要撤掉这次临时放进去的信息。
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

    /** 命令、服务和历史查询都要能找到这次任务所属的会话。 */
    private void registerCommandAndSessionTools(ToolRegistry tools, String sessionId, String runId, String workspace,
        Path resolvedWorkspace, List<Path> extraRoots) {
        RunCommandTool commands = new RunCommandTool(new PathValidator(toolFactory.resolve(workspace), extraRoots),
            commandTasks, sessionId, snapshots).withDedicatedToolEnforcement(true)
            .withSandboxEnabled(permissions.sandboxEnabledSupplier(sessionId))
            .withSandboxMode(permissions.sandboxModeSupplier(sessionId));
        // 命令读过的内容和读文件工具共用记录，避免两边各算各的。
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
        // 管理长期运行的服务时也沿用本会话的沙箱设置。
        ServiceHarness harness = serviceHarness();
        if (harness != null) {
            tools.register(new ManageServiceTool(harness, new PathValidator(resolvedWorkspace, extraRoots), sessionId)
                .withRunId(runId).withSandboxEnabled(permissions.sandboxEnabledSupplier(sessionId))
                .withSandboxMode(permissions.sandboxModeSupplier(sessionId)));
        }
        // 读取当前任务原文不依赖搜索服务，跨历史检索则需要额外索引。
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
        // 只有装好了发布或安装服务，才把这些操作提供给模型。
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

    /** 插件工具先按名字登记，需要时再把完整说明发给模型。 */
    private void registerSessionExtras(ToolRegistry tools, String sessionId, String workspace) {
        toolFactory.sessionExtras(sessionId, workspace).forEach(extra -> {
            // 外部工具和已有工具同名时，保留原来的实现。
            if (extra instanceof McpNativeToolAdapter || extra instanceof ExternalPluginTool) {
                if (tools.find(extra.name()).isEmpty()) {
                    tools.registerDeferred(extra);
                }
            } else {
                // 运行中刚发现的工具也要登记到本会话的列表里。
                if (extra instanceof McpToolsTool mcpTools) {
                    mcpTools
                        .withNativeToolRegistrar(adapters -> McpToolsTool.registerDeferredAdapters(tools, adapters));
                }
                tools.register(extra);
            }
        });
    }

    /** 有些工具要等主循环创建后才能注册，这里先算出模型可以预期有哪些能力。 */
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
        // 委派和端到端执行可能改动项目，做计划时不要提示模型使用。
        if (!planMode && coordination.resolveDelegationOrchestrator() != null) {
            names.add(ToolNames.DELEGATE_SESSION);
        }
        if (!planMode) {
            names.add(ToolNames.RUN_E2E_SPEC);
        }
        // 用户明确要求浏览器时也留着入口，运行时才能反馈具体的不可用原因。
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

    /** 附件可以在工作区之外，只给读文件工具额外开放本会话的目录。 */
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

    /** 优先从附件服务拿真实路径，没接服务时按同一套目录命名规则找。 */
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
