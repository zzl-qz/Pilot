package com.pilot.server.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.coordination.CoordinationClaim;
import com.pilot.core.coordination.CoordinationClaimKind;
import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.CoordinationRequest;
import com.pilot.core.coordination.CoordinationSessionView;
import com.pilot.core.coordination.CoordinationSnapshot;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.event.ExecutionUpdated;
import com.pilot.core.event.ModelPhaseChanged;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.flow.ClassifyRequestTool;
import com.pilot.core.flow.RequestPlanApprovalTool;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.mcp.McpNativeToolAdapter;
import com.pilot.core.mcp.McpToolsTool;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ContextComposition;
import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.RequestReport;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.permission.PermissionRules;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.tool.CoreToolExposure;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.agent.EnableToolsTool;
import com.pilot.core.tool.agent.ReadToolOutputTool;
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
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.verify.RunE2eSpecTool;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.browser.BrowserDomainTrustStore;
import com.pilot.server.browser.BrowserEvidenceService;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.CompletionGateSettings;
import com.pilot.server.coordination.CoordinationWatchdog;
import com.pilot.server.coordination.DelegateSessionTool;
import com.pilot.server.coordination.SessionDelegationOrchestrator;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.git.GitWorktrees.Created;
import com.pilot.server.git.GitWorktrees.Handoff;
import com.pilot.server.memory.MemoryService;
import com.pilot.server.memory.SearchMemoryTool;
import com.pilot.server.model.ModelClientProvider;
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
import com.pilot.server.multi.WorkspaceOverviewService;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.permission.SessionPermissionMemory;
import com.pilot.server.pipeline.AgenticMapReduceRunner;
import com.pilot.server.pipeline.DeterministicSelectorEngine;
import com.pilot.server.pipeline.MapReduceTool;
import com.pilot.server.pipeline.PipelineRunner;
import com.pilot.server.pipeline.PipelineStore;
import com.pilot.server.pipeline.RunPipelineTool;
import com.pilot.server.pipeline.SelectorStore;
import com.pilot.server.run.BoostMode;
import com.pilot.server.run.BrowserMode;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.GoalMode;
import com.pilot.server.run.GrillMode;
import com.pilot.server.run.PipelineMode;
import com.pilot.server.run.PlanSlashMode;
import com.pilot.server.run.ReviewMode;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.SwarmMode;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TeamworkMode;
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

import lombok.extern.slf4j.Slf4j;

/** 为单次 Agent 运行准备工具、技能和上下文；实例不保存运行间状态。 */
@Component
@Slf4j
public final class AgentRunPreparation {
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();
    /** 仅在 /goal 且允许子代理时追加的精炼编排指引，绝不注入普通 DIRECT 模式前缀。 */
    private static final String GOAL_ORCHESTRATION_GUIDANCE =
        "[/goal 大模块编排] 首轮已直接开启 `spawn_agent`、`wait_agents` 与 `merge_agent_worktree`（无需先调 `enable_tools`）。"
            + "跨 ≥4 文件或含多处兄弟入口时，先并行派只读 `explorer`（`background=true`）盘清全量入口、公共 helper 与测试脚本再建清单；"
            + "3 处以上共享逻辑先抽公共 helper，再按互不重叠 `owned_paths` + `isolation=\"worktree\"` 并行分片实施并逐个合入；"
            + "交卷前派独立 `verifier`（`mode=\"read\"`）先做只读代码审计（逐条需求覆盖、同级兄弟入口遗漏与边界/props/key 匹配），再仅针对缺口或疑点按需补跑定向测试。";
    /** 只读分析/规划模式（mode="plan"）下除 WritesFiles 外一并剥离的副作用工具（保留 publish_artifact 以便发布内联实施计划）。 */
    private static final Set<String> PLAN_EXCLUDED_TOOLS =
        Set.of("propose_skill", "install_skill", ToolNames.PREPARE_RUNTIME, "stop_command", "command_input",
            ToolNames.MANAGE_SERVICE, ToolNames.RUN_E2E_SPEC, ToolNames.MERGE_AGENT_WORKTREE, ToolNames.BROWSER_AGENT,
            ToolNames.RUN_PIPELINE, ToolNames.OFFICE, ToolNames.DELEGATE_SESSION, "browser", "mcp_call");

    private final SessionService sessions;
    private final WorkspaceToolFactory toolFactory;
    private final AgentProperties properties;
    private final TaskControlService taskControls;
    private final CommandTaskManager commandTasks;
    private volatile ServiceHarness serviceHarness;
    private volatile ServiceHarness fallbackServiceHarness;
    private final RunSnapshotService snapshots;
    private final PlanRepository plans;
    private final ObjectMapper objectMapper;
    private final SkillService skills;
    /** 工作区看板；容器装配时注入，单测直接构造时为 null，此时不注册汇总工具。 */
    private WorkspaceOverviewService workspaceOverview;
    private final PreFlightLocator preFlightLocator = new PreFlightLocator();

    private SkillInstallService skillInstaller;
    private WorkProductService workProducts;
    private SkillDraftService skillDrafts;
    private AgentProfileService agentProfiles;
    private ProjectRepository projects;
    private PilotDataDir dataDir;
    private AttachmentService attachmentService;
    private BrowserRuntime browserRuntime;
    private BrowserEvidenceService browserEvidence;
    private BrowserHandoffBroker browserHandoffs;
    private BrowserDomainTrustStore browserDomainTrust;
    private GitWorktrees worktrees;
    private SubagentService subagents;
    private SwarmBoardService swarmBoard;
    private PipelineStore pipelineStore;
    private PipelineRunner pipelineRunner;
    private SelectorStore selectorStore;
    private DeterministicSelectorEngine selectorEngine;
    private AgenticMapReduceRunner mapReduceRunner;
    private MessageLibrary messageLibrary;
    private ContextMentionResolver contextMentions;
    private MemoryService memoryService;
    private SessionCoordinationService coordination;
    private ObjectProvider<SessionDelegationOrchestrator> delegationOrchestratorProvider;
    private ObjectProvider<CoordinationWatchdog> coordinationWatchdogProvider;
    private SessionDelegationOrchestrator directDelegationOrchestrator;
    private CoordinationWatchdog directCoordinationWatchdog;
    private RunRegistry runRegistry;
    private volatile CompletionGateSettings completionGateSettings;
    private volatile PermissionSettings permissionSettings;
    private final CoordinateSessionTool.NegotiationGuard negotiationGuard =
        new CoordinateSessionTool.NegotiationGuard();

    public AgentRunPreparation(SessionService sessions, WorkspaceToolFactory toolFactory, AgentProperties properties,
        TaskControlService taskControls, CommandTaskManager commandTasks, RunSnapshotService snapshots,
        PlanRepository plans, ObjectMapper objectMapper, SkillService skills) {
        this.sessions = sessions;
        this.toolFactory = toolFactory;
        this.properties = properties;
        this.taskControls = taskControls;
        this.commandTasks = commandTasks;
        this.snapshots = snapshots;
        this.plans = plans;
        this.objectMapper = objectMapper;
        this.skills = skills;
    }

    @Autowired
    public void setSkillInstaller(SkillInstallService skillInstaller) {
        this.skillInstaller = skillInstaller;
    }

    @Autowired(required = false)
    public void setPermissionSettings(PermissionSettings permissionSettings) {
        this.permissionSettings = permissionSettings;
    }

    @Autowired
    public void setWorkProducts(WorkProductService workProducts, SkillDraftService skillDrafts) {
        this.workProducts = workProducts;
        this.skillDrafts = skillDrafts;
    }

    @Autowired(required = false)
    public void setWorkspaceOverview(WorkspaceOverviewService workspaceOverview) {
        this.workspaceOverview = workspaceOverview;
    }

    @Autowired(required = false)
    public void setAgentProfiles(AgentProfileService agentProfiles) {
        this.agentProfiles = agentProfiles;
    }

    /** 项目绑定的其他文件夹会作为会话的额外可读写根；没注入时只看默认工作区。 */
    @Autowired(required = false)
    public void setProjects(ProjectRepository projects) {
        this.projects = projects;
    }

    @Autowired(required = false)
    public void setDataDir(PilotDataDir dataDir) {
        this.dataDir = dataDir;
    }

    @Autowired(required = false)
    public void setAttachmentService(AttachmentService attachmentService) {
        this.attachmentService = attachmentService;
    }

    @Autowired(required = false)
    public void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    @Autowired(required = false)
    public void setSubagents(SubagentService subagents) {
        this.subagents = subagents;
    }

    @Autowired(required = false)
    public void setSwarmBoard(SwarmBoardService swarmBoard) {
        this.swarmBoard = swarmBoard;
    }

    /** 开启全新顶层任务时清理旧会话遗留的蜂群任务板与消息，防止历史任务污染新一轮 /swarm 协同。 */
    void clearSwarmBoard(String sessionId) {
        if (swarmBoard != null && sessionId != null && !sessionId.isBlank()) {
            swarmBoard.clearSession(sessionId);
        }
    }

    @Autowired(required = false)
    public void setPipelines(PipelineStore pipelineStore, PipelineRunner pipelineRunner) {
        this.pipelineStore = pipelineStore;
        this.pipelineRunner = pipelineRunner;
    }

    @Autowired(required = false)
    public void setMapReduce(SelectorStore selectorStore, DeterministicSelectorEngine selectorEngine,
        AgenticMapReduceRunner mapReduceRunner) {
        this.selectorStore = selectorStore;
        this.selectorEngine = selectorEngine;
        this.mapReduceRunner = mapReduceRunner;
    }

    @Autowired(required = false)
    public void setHistorySearch(MessageLibrary messageLibrary, ContextMentionResolver contextMentions) {
        this.messageLibrary = messageLibrary;
        this.contextMentions = contextMentions;
    }

    @Autowired(required = false)
    public void setMemoryService(MemoryService memoryService) {
        this.memoryService = memoryService;
    }

    @Autowired(required = false)
    public void setCoordination(SessionCoordinationService coordination) {
        this.coordination = coordination;
    }

    @Autowired(required = false)
    public void setDelegation(ObjectProvider<SessionDelegationOrchestrator> orchestrator,
        ObjectProvider<CoordinationWatchdog> watchdog) {
        this.delegationOrchestratorProvider = orchestrator;
        this.coordinationWatchdogProvider = watchdog;
    }

    /** 测试直注入口：绕开 Spring ObjectProvider 直接装配多会话委派编排器与看门狗。 */
    public void setDelegationDirect(SessionDelegationOrchestrator orchestrator, CoordinationWatchdog watchdog) {
        this.directDelegationOrchestrator = orchestrator;
        this.directCoordinationWatchdog = watchdog;
    }

    @Autowired(required = false)
    public void setRunRegistry(RunRegistry runRegistry) {
        this.runRegistry = runRegistry;
    }

    @Autowired(required = false)
    public void setServiceHarness(ServiceHarness serviceHarness) {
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

    @Autowired(required = false)
    public void setCompletionGateSettings(CompletionGateSettings completionGateSettings) {
        this.completionGateSettings = completionGateSettings;
    }

    public void resetNegotiationForSession(String sessionId) {
        negotiationGuard.resetForSession(sessionId);
    }

    @Autowired(required = false)
    public void setBrowserServices(BrowserRuntime browserRuntime, BrowserEvidenceService browserEvidence,
        BrowserHandoffBroker browserHandoffs) {
        this.browserRuntime = browserRuntime;
        this.browserEvidence = browserEvidence;
        this.browserHandoffs = browserHandoffs;
    }

    private volatile EffectivePermissionResolver effectivePermissions;
    private volatile SessionPermissionMemory sessionPermissionMemory;

    @Autowired(required = false)
    public void setBrowserDomainTrust(BrowserDomainTrustStore browserDomainTrust) {
        this.browserDomainTrust = browserDomainTrust;
    }

    @Autowired(required = false)
    public void setPermissionExtensions(EffectivePermissionResolver effectivePermissions,
        SessionPermissionMemory sessionPermissionMemory) {
        this.effectivePermissions = effectivePermissions;
        this.sessionPermissionMemory = sessionPermissionMemory;
    }

    /** 运行彻底结束时释放该会话及子通道残留的浏览器智能体控制态。 */
    void releaseBrowserControl(String sessionId) {
        BrowserRuntime runtime = this.browserRuntime;
        if (runtime != null) {
            runtime.releaseSessionControls(sessionId);
        }
    }

    public AgentLoop.Config loopConfig(PreparedRun prepared, String sessionId) {
        CompletionGateSettings gateSettings = this.completionGateSettings;
        boolean completionChecks = gateSettings == null ? properties.completionChecksEnabled() : gateSettings.enabled();
        return new AgentLoop.Config(properties.maxSteps(), properties.repeatRemindAt(), properties.repeatAbortAt(),
            prepared.systemPrompt(), () -> plans.load(sessionId), properties.contextMaxChars(), completionChecks);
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

    public ModelClient meteredMainClient(PreparedRun prepared, ModelClient delegate, String sessionId, String runId,
        Consumer<RequestReport> reports) {
        return meteredMainClient(prepared, delegate, sessionId, runId, reports, MainModelRouting.EMPTY);
    }

    public ModelClient meteredMainClient(PreparedRun prepared, ModelClient delegate, String sessionId, String runId,
        Consumer<RequestReport> reports, ModelSettings modelSettings) {
        return meteredMainClient(prepared, delegate, sessionId, runId, reports,
            new MainModelRouting(modelSettings, null, null));
    }

    public ModelClient meteredMainClient(PreparedRun prepared, ModelClient delegate, String sessionId, String runId,
        Consumer<RequestReport> reports, MainModelRouting routing) {
        var nativePolicy = nativeToolPolicy(prepared.workspace());
        MainModelRouting effective = routing == null ? MainModelRouting.EMPTY : routing;
        ModelSettings modelSettings = effective.modelSettings();
        String modelProfileOverride = effective.modelProfileOverride();
        Consumer<ModelPhaseChanged> phaseListener = effective.phaseListener();
        if (delegate instanceof ModelClientProvider provider) {
            if (modelProfileOverride != null && !modelProfileOverride.isBlank()) {
                return new MeteredModelClient(provider.forRunModel(modelProfileOverride),
                    sessionId + ":profile:" + modelProfileOverride.strip(), "main", prepared.promptSources(), reports)
                    .withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy);
            }
            if (modelSettings != null) {
                ModelSettings.Snapshot snap = modelSettings.snapshot();
                if (prepared.planMode() && !snap.planningModel().isBlank()) {
                    return new MeteredModelClient(provider.forRunModel(snap.planningModel()), sessionId + ":planning",
                        "planning", prepared.promptSources(), reports).withRunContext(sessionId, runId)
                        .withNativeToolPolicy(nativePolicy);
                }
                if (!prepared.review().active() && !prepared.planMode() && snap.hasDualModelRouting()) {
                    ModelClient planner = provider.forRunModel(snap.effectivePlanningModel());
                    ModelClient executor = provider.forRunModel(snap.effectiveExecutionModel());
                    String configuredReview = resolveConfiguredReviewModel(modelSettings);
                    ModelClient reviewClient =
                        configuredReview.isEmpty() ? null : provider.forRunModel(configuredReview);
                    PhaseRoutingModelClient router = new PhaseRoutingModelClient(planner, executor, reviewClient);
                    if (phaseListener != null) {
                        router.withTransitionListener(transition -> {
                            String activeModel = router.profile() != null ? router.profile().model() : "";
                            phaseListener.accept(new ModelPhaseChanged(transition.from().name(), transition.to().name(),
                                activeModel, transition.reason()));
                        });
                    }
                    if (effective.routerSink() != null) {
                        effective.routerSink().accept(router);
                    }
                    // 外层统一包一层 MeteredModelClient：保证 target instanceof PhaseRoutingModelClient 生效
                    // 从而恢复 REPLAN 阶段遥测，且跨阶段切模型时共享同一 previousModel 触发 MODEL_SWITCH_MARKER。
                    return new MeteredModelClient(router, sessionId, "main", prepared.promptSources(), reports)
                        .withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy);
                }
            }
            return new MeteredModelClient(provider.forRun(), sessionId, "main", prepared.promptSources(), reports)
                .withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy);
        }
        return new MeteredModelClient(delegate, sessionId, "main", prepared.promptSources(), reports)
            .withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy);
    }

    /**
     * 为独立对抗 Diff 审阅解析异构模型客户端：
     * 优先显式 {@code reviewModel}（设置项或 {@code pilot.agent.review-model}），其次阶段路由器中跨家族的规划/审阅模型，
     * 再其次备用预设链中首个不同家族/供应商的异构客户端；均未命中时回退至当前执行客户端。
     *
     * <p>示例：{@code ModelClient reviewer = preparation.meteredReviewClient(modelClient, executionClient,
     * modelSettings, sessionId, runId, reports);}
     */
    public ModelClient meteredReviewClient(ModelClient configuredDelegate, ModelClient executionClient,
        ModelSettings modelSettings, String sessionId, String runId, Consumer<RequestReport> reports) {
        String configuredReview = resolveConfiguredReviewModel(modelSettings);
        if (!configuredReview.isEmpty() && configuredDelegate instanceof ModelClientProvider provider) {
            return new MeteredModelClient(provider.forRunModel(configuredReview),
                sessionId + ":code-review:" + configuredReview, "code-review", List.of(), reports)
                .withRunContext(sessionId, runId);
        }
        PhaseRoutingModelClient router = PhaseRoutingModelClient.unwrap(executionClient);
        if (router != null) {
            ModelClient selected = router.selectReviewClient(executionClient);
            if (selected != null && (router.reviewClient() == selected
                || PhaseRoutingModelClient.isHeterogeneous(executionClient.profile(), selected.profile()))) {
                return new MeteredModelClient(selected, sessionId + ":code-review:phase", "code-review", List.of(),
                    reports).withRunContext(sessionId, runId);
            }
        }
        if (configuredDelegate instanceof ModelClientProvider provider && executionClient != null) {
            var crossProvider = provider.heterogeneousFallbackFor(executionClient.profile());
            if (crossProvider.isPresent()) {
                return new MeteredModelClient(crossProvider.get(), sessionId + ":code-review:fallback", "code-review",
                    List.of(), reports).withRunContext(sessionId, runId);
            }
        }
        return executionClient;
    }

    private String resolveConfiguredReviewModel(ModelSettings modelSettings) {
        if (modelSettings != null) {
            String configured = modelSettings.reviewModel();
            if (configured != null && !configured.isBlank()) {
                return configured.strip();
            }
        }
        return properties == null ? "" : properties.reviewModel();
    }

    /**
     * 子代理按 childModel 或 spawn_agent(model=...) 切换模型时的客户端工厂。
     *
     * <p>切换后仍是子代理请求：独立缓存组、{@code purpose="subagent"}、不带主会话提示词来源，
     * 同时透传用量上报，保证 {@code prompt_cache_key}、缓存参数 400 降级与请求统计都不被绕过。
     */
    public static Function<String, ModelClient> meteredChildRoute(ModelClient configured, String sessionId,
        String runId, Consumer<RequestReport> reports) {
        return meteredChildRoute(configured, sessionId, runId, reports, () -> Set.of(NativeCapability.values()));
    }

    static Function<String, ModelClient> meteredChildRoute(ModelClient configured, String sessionId, String runId,
        Consumer<RequestReport> reports, Supplier<Set<NativeCapability>> nativePolicy) {
        if (!(configured instanceof ModelClientProvider provider)) {
            return null;
        }
        Map<String, ModelClient> routed = new ConcurrentHashMap<>();
        return model -> routed.computeIfAbsent(model.strip(),
            name -> new MeteredModelClient(provider.forRunModel(name), sessionId + ":subagent:" + name, "subagent",
                List.of(), reports).withRunContext(sessionId, runId).withNativeToolPolicy(nativePolicy));
    }

    /** 返回当前运行时生效的权限模式（优先使用用户在线切换的 PermissionSettings，避免陈旧启动值）。 */
    PermissionMode effectivePermissionMode() {
        return permissionSettings != null ? permissionSettings.mode() : properties.permissionMode();
    }

    BooleanSupplier sandboxEnabledSupplier(String sessionId) {
        return () -> {
            EffectivePermissionResolver resolver = this.effectivePermissions;
            if (resolver != null && sessionId != null && !sessionId.isBlank()) {
                return resolver.resolve(sessionId).sandboxEnabled();
            }
            PermissionSettings settings = this.permissionSettings;
            return settings != null ? settings.sandboxEnabled() : OsSandbox.isSandboxEnabled();
        };
    }

    Supplier<SandboxMode> sandboxModeSupplier(String sessionId) {
        return () -> {
            EffectivePermissionResolver resolver = this.effectivePermissions;
            if (resolver != null && sessionId != null && !sessionId.isBlank()) {
                return resolver.resolve(sessionId).sandboxMode();
            }
            return OsSandbox.currentMode();
        };
    }

    /** 按会话 > 项目安全预设 > 全局默认解析该会话生效的权限模式。 */
    PermissionMode effectivePermissionMode(String sessionId) {
        EffectivePermissionResolver resolver = this.effectivePermissions;
        if (resolver != null && sessionId != null && !sessionId.isBlank()) {
            return resolver.resolveMode(sessionId);
        }
        return effectivePermissionMode();
    }

    /** 目标验收与浏览器审批沿用本次运行的权限覆盖，普通会话每次按当前设置解析。 */
    private PermissionMode executionPermissionMode(ExecutionToolsContext ctx) {
        if (ctx.prepared().planMode() || ctx.prepared().review().active()) {
            return PermissionMode.READ_ONLY;
        }
        var task = ctx.executionTask();
        if (ctx.unattended() && task != null && task.automation() != null && task.automation().fullAccess()) {
            return PermissionMode.AUTO;
        }
        return effectivePermissionMode(ctx.sessionId());
    }

    /** 为会话装配完整权限门禁：项目级预设 + 三层安全模型 + 工作区规则 + 会话临时允许记忆。 */
    PermissionGate sessionPermissionGate(String sessionId, boolean planMode, boolean unattendedFullAccess,
        PermissionGate fallbackGate, Path workspace) {
        PermissionGate base;
        EffectivePermissionResolver resolver = this.effectivePermissions;
        if (resolver != null && sessionId != null && !sessionId.isBlank()) {
            PermissionMode explicitMode =
                planMode ? PermissionMode.READ_ONLY : (unattendedFullAccess ? PermissionMode.AUTO : null);
            base = resolver.gateForSession(sessionId, explicitMode, null);
        } else if (planMode) {
            base = new PolicyPermissionGate(PermissionMode.READ_ONLY);
        } else if (unattendedFullAccess) {
            base = new PolicyPermissionGate(PermissionMode.AUTO);
        } else {
            base = fallbackGate;
        }
        return withWorkspaceRules(base, workspace, sessionId);
    }

    /** 将编码前实施计划以只读内联产物发布到会话产物栏，便于前端浏览与评论。 */
    void publishInlinePlanArtifact(String sessionId, String runId, String title, String markdown) {
        if (workProducts == null || markdown == null || markdown.isBlank()) {
            return;
        }
        try {
            workProducts.publishInline(sessionId, runId, null, title == null || title.isBlank() ? "实施计划" : title,
                "编码前待确认/已确认实施计划（含任务分解与每步验证方式）", WorkProductService.ARTIFACT_IMPLEMENTATION_PLAN, markdown);
        } catch (RuntimeException e) {
            log.debug("发布内联实施计划产物跳过: {}", e.getMessage());
        }
    }

    /** 仅新任务且非直行模式需要分类。只读规划可以发布方案，直行/已批准的执行和纯只读会话不注册审批与分类表单元数据。 */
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

    private List<String> resolveModeDeferredTools(PreparationInput input, String rawInput, boolean reviewActive,
        boolean browserModeActive, boolean swarmOrTeamworkActive, boolean boostModeActive, boolean goalModeActive,
        boolean pipelineModeActive) {
        List<String> base =
            reviewActive ? List.of() : inheritedDeferredTools(input.deferredToolSnapshot(), input.history());
        ArrayList<String> combined = new ArrayList<>(base);
        if (browserModeActive && !combined.contains(ToolNames.BROWSER_AGENT)) {
            combined.add(ToolNames.BROWSER_AGENT);
        }
        if (swarmOrTeamworkActive || goalModeActive || boostModeActive) {
            if (!combined.contains(ToolNames.SPAWN_AGENT)) {
                combined.add(ToolNames.SPAWN_AGENT);
            }
            for (String toolName : List.of(ToolNames.WAIT_AGENTS, ToolNames.CLOSE_AGENT)) {
                if (!combined.contains(toolName)) {
                    combined.add(toolName);
                }
            }
        }
        if (swarmOrTeamworkActive || goalModeActive) {
            for (String toolName : List.of(ToolNames.SEND_AGENT_MESSAGE, ToolNames.MERGE_AGENT_WORKTREE)) {
                if (!combined.contains(toolName)) {
                    combined.add(toolName);
                }
            }
        }
        if (swarmOrTeamworkActive && !combined.contains(ToolNames.SWARM_BOARD)) {
            combined.add(ToolNames.SWARM_BOARD);
        }
        if (goalModeActive && !combined.contains(ToolNames.PROMOTE_GOAL)) {
            combined.add(ToolNames.PROMOTE_GOAL);
        }
        if (pipelineModeActive && !combined.contains(ToolNames.RUN_PIPELINE)) {
            combined.add(ToolNames.RUN_PIPELINE);
        }
        if (hasAttachmentContext(input, rawInput) && !combined.contains("read_attachment")) {
            combined.add("read_attachment");
        }
        return List.copyOf(combined);
    }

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
        Session currentSession = sessions.find(input.sessionId()).orElse(null);
        String workspace = currentSession == null ? null : currentSession.workspace();
        boolean sideSession = currentSession != null && currentSession.isSide();
        Path resolvedWorkspace = toolFactory.resolve(workspace);
        List<Path> extraRoots = projectFolders(input.sessionId(), resolvedWorkspace, this.worktrees);
        PathValidator workspaceValidator = new PathValidator(resolvedWorkspace, extraRoots);
        String rawInput = input.unattended() ? input.automationGoal() : input.input();
        String modeSource = (rawInput != null && !rawInput.isBlank()) ? rawInput
            : (input.continuation() ? input.automationGoal() : null);
        ReviewMode review = ReviewMode.parse(rawInput);
        PlanSlashMode planSlash = PlanSlashMode.parse(rawInput);
        GrillMode grillMode = GrillMode.parse(rawInput, input.requestedSkill());
        BoostMode boostMode = BoostMode.parse(modeSource);
        BrowserMode browserMode = BrowserMode.parse(modeSource, input.requestedSkill());
        TeamworkMode teamworkMode = TeamworkMode.parse(modeSource);
        SwarmMode swarmMode = SwarmMode.parse(modeSource);
        PipelineMode pipelineMode = PipelineMode.parse(rawInput);
        GoalMode parsedGoal = GoalMode.parse(modeSource);
        // 侧边旁路问答（/btw）与 /grill-me 面试阶段强锁只读，绝不越权修改文件或阻塞主工作区写锁。
        boolean planMode =
            (requestedPlanMode || planSlash.active() || sideSession || grillMode.active()) && !review.active();
        boolean boostActive = (requestedBoost || boostMode.active()) && !review.active() && !sideSession;
        boolean browserModeActive = browserMode.active() && !review.active() && !planMode;
        boolean egoBrowserModeActive = browserModeActive && browserMode.preferEgo();
        boolean teamworkModeActive = teamworkMode.active() && !review.active() && !planMode;
        boolean swarmModeActive = swarmMode.active() && !review.active() && !planMode;
        boolean pipelineModeActive = pipelineMode.active() && !review.active() && !planMode;
        if (browserModeActive && !egoBrowserModeActive && browserRuntime != null) {
            browserRuntime.ensurePrepared();
        }
        boolean goalModeActive = parsedGoal.active() && !review.active() && !planMode;
        GoalMode goalMode = goalModeActive ? parsedGoal : new GoalMode(false, "");
        CoreToolExposure.EditMode editMode = CoreToolExposure.resolveEditMode(input.modelProfile(),
            properties == null ? "auto" : properties.editToolMode());
        ToolRegistry tools = review.active() ? reviewTools(workspace, extraRoots)
            : sessionTools(input.sessionId(), input.runId(), workspace, planSink, extraRoots, editMode);
        bindSessionAttachmentRoot(tools, input.sessionId());
        List<String> inheritedDeferred = resolveModeDeferredTools(input, rawInput, review.active(), browserModeActive,
            teamworkModeActive || swarmModeActive, boostActive, goalModeActive, pipelineModeActive);
        tools.enable(inheritedDeferred);
        var workspaceRules = PermissionRuleStore.cachedRules(resolvedWorkspace);
        tools.withDeclarationDenials(() -> workspaceRules.get().denyRules());

        SkillCatalog catalog = skills.catalogFor(workspace);
        if (!review.active() && (!catalog.list().isEmpty() || (skills.enabled() && skillInstaller != null))) {
            tools.register(new UseSkillTool(() -> skills.catalogFor(workspace), tools));
        }
        toolConfigurer.accept(tools);
        if (planMode) {
            // mode="plan" 从源头剥离全部写文件与外部副作用工具，确保模型与 enable_tools 都无法触及写能力
            tools.removeIf(tool -> tool instanceof WritesFiles || tool instanceof McpNativeToolAdapter
                || PLAN_EXCLUDED_TOOLS.contains(tool.name()));
            tools.find("mcp_tools").ifPresent(t -> {
                if (t instanceof McpToolsTool mcpTools) {
                    mcpTools.withNativeToolRegistrar(null);
                }
            });
        }

        Set<String> availableTools =
            new LinkedHashSet<>(review.active() ? tools.names() : sessionTools(tools, planMode, browserModeActive));
        if (boostActive) {
            availableTools.add(ToolNames.RECORD_HYPOTHESIS);
        }
        // 会话预告的子代理等工具稍后才注册，提示词也应跳过明确拒绝的能力。
        var denied = tools.declarationFilter().negate();
        Set<NativeCapability> allowedNative = permittedNativeTools(workspaceRules.get());
        input.nativeCapabilities().stream().filter(allowedNative::contains).map(NativeCapability::toolName)
            .forEach(availableTools::add);
        availableTools.removeIf(denied);
        // 顶层系统提示词只按会话稳定核心能力裁剪，避免中途激活延迟工具或每轮记忆召回改写 systemPrompt 击穿前缀缓存。
        boolean spawnPromptActive = teamworkModeActive || swarmModeActive || boostActive || goalModeActive;
        Set<String> promptTools = review.active() ? availableTools
            : new LinkedHashSet<>(stablePromptTools(tools, planMode, browserModeActive, spawnPromptActive));
        promptTools.removeIf(denied);
        PromptModes modes = new PromptModes(review, planMode, browserModeActive, egoBrowserModeActive, goalModeActive,
            teamworkModeActive, swarmModeActive, pipelineModeActive ? pipelineMode : null, grillMode.active(),
            boostActive, sideSession);
        List<ContextComposition.Source> promptSources = systemPromptParts(workspace, promptTools, catalog, modes);
        String systemPrompt =
            promptSources.stream().map(ContextComposition.Source::text).collect(Collectors.joining("\n\n"));
        return new PreparedRun(workspace, resolvedWorkspace, workspaceValidator, review, tools, availableTools,
            promptSources, systemPrompt, inheritedDeferred, planMode, browserModeActive, egoBrowserModeActive, goalMode,
            teamworkModeActive, swarmModeActive, boostActive, grillMode.active());
    }

    /** 按本轮用户输入召回工作区情景记忆，挂接在当前轮输入上下文而非系统提示，防止击穿多轮 KV 前缀缓存。 */
    String recallMemoryForTurn(Path resolvedWorkspace, String rawInput) {
        if (memoryService == null || resolvedWorkspace == null || rawInput == null || rawInput.isBlank()) {
            return "";
        }
        try {
            return memoryService.recallForTask(resolvedWorkspace, rawInput, 5);
        } catch (RuntimeException e) {
            log.debug("本轮情景记忆召回跳过: {}", e.getMessage());
            return "";
        }
    }

    record ExecutionToolsContext(PreparedRun prepared, GoalExecutionPolicy goalPolicy, String sessionId, String runId,
        String workspace, boolean unattended, TaskControlService.TaskContract executionTask, ModelClient measuredChild,
        Function<String, ModelClient> routedChild, PermissionGate sessionGate, AgentLoop.Config config,
        BooleanSupplier cancelled, SpawnAgentTool.UsageSink childUsage, AgentProfileCatalog profiles,
        Consumer<SessionEvent> sink, ApprovalBroker approvals, ConversationRepository conversations,
        ModelSettings modelSettings, GitWorktrees worktrees, CoordinateSessionTool.PeerNotifier peerNotifier,
        BooleanSupplier writesAllowed, Supplier<AgentLoop> activeLoop) {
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

    void configureExecutionTools(ExecutionToolsContext ctx) {
        PreparedRun prepared = ctx.prepared();
        GoalExecutionPolicy goalPolicy = ctx.goalPolicy();
        String sessionId = ctx.sessionId();
        String runId = ctx.runId();
        String workspace = ctx.workspace();
        ToolRegistry tools = prepared.tools();
        Set<String> availableTools = prepared.availableTools();
        boolean reviewActive = prepared.review().active();
        boolean planMode = prepared.planMode();
        List<String> inheritedDeferred = prepared.inheritedDeferredTools();
        // 子 Agent 与父会话共用同一组项目目录；worktree 会话保持严格隔离，不回连基础目录或其他共享文件夹
        List<Path> extraRoots = projectFolders(sessionId, toolFactory.resolve(workspace),
            ctx.worktrees() != null ? ctx.worktrees() : this.worktrees);
        if (goalPolicy != null) {
            boolean readOnlySession = executionPermissionMode(ctx) == PermissionMode.READ_ONLY
                || tools.availableTools().stream().noneMatch(t -> t instanceof WritesFiles);
            goalPolicy.withCommandLookup(id -> commandTasks.get(sessionId, id)).withReadOnlySession(readOnlySession);
            goalPolicy.withAvailableTools(availableTools).withUpdates(state -> ctx.sink().accept(
                new ExecutionUpdated(state.mode(), state.phase(), state.requests(), state.reason(), state.gap())));
            tools.register(goalPolicy.promotionTool());
            if (taskControls.load(sessionId).automation() != null && !planMode) {
                tools.register(goalPolicy.researchTool());
            }
        }
        if (!reviewActive) {
            registerSubagentTools(ctx, tools, extraRoots);
        }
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

    /**
     * 为重启后的手动压缩补齐与主运行一致的执行期工具定义（含 Goal 策略工具、子代理/浏览器/协同工具与 {@code read_tool_output}），
     * 避免压缩请求与主运行 {@code tools} 列表失配导致前缀缓存击穿。
     */
    void alignCompactionExecutionTools(PreparedRun prepared, String sessionId, ModelClient modelClient,
        ConversationRepository conversations, ModelSettings modelSettings) {
        if (prepared == null) {
            return;
        }
        ToolRegistry tools = prepared.tools();
        if (tools.find(ToolNames.READ_TOOL_OUTPUT).isEmpty()) {
            tools.register(new ReadToolOutputTool(ToolCallJournal.none()));
        }
        boolean reviewActive = prepared.review().active();
        if (reviewActive) {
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
        PermissionGate gate = sessionPermissionGate(sessionId, prepared.planMode(), false,
            new PolicyPermissionGate(effectivePermissionMode(sessionId)), goalWorkspace);
        AgentLoop.Config config = loopConfig(prepared, sessionId);
        configureExecutionTools(new ExecutionToolsContext(prepared, goalPolicy, sessionId, "compact", workspace, false,
            taskControls.load(sessionId), modelClient, null, gate, config, () -> false, SpawnAgentTool.UsageSink.none(),
            profilesFor(workspace), event -> {
            }, ApprovalBroker.denyAll(), conversations, modelSettings, worktrees, null, () -> true, () -> null));
    }

    private void registerSubagentTools(ExecutionToolsContext ctx, ToolRegistry tools, List<Path> extraRoots) {
        String sessionId = ctx.sessionId();
        String runId = ctx.runId();
        String workspace = ctx.workspace();
        boolean planMode = ctx.prepared().planMode();
        BooleanSupplier sandboxSupplier = sandboxEnabledSupplier(sessionId);
        boolean swarmActive = ctx.prepared().swarmMode() || ctx.prepared().teamworkMode();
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
            spawnAgent.withChildRoute(() -> ctx.modelSettings().snapshot().childModel(), ctx.routedChild());
        }
        SubagentService.RunContext pipelineSubagentCtx = null;
        if (subagents != null) {
            Path resolvedWorkspace = toolFactory.resolve(workspace);
            PathValidator.WriteGuard childGuard = collaborativeWriteGuard(sessionId, resolvedWorkspace);
            Consumer<String> parentNotifier =
                ctx.peerNotifier() == null ? null : notice -> ctx.peerNotifier().notifyPeer(sessionId, notice);
            if (parentNotifier != null) {
                subagents.registerCoordinator(sessionId, runId, parentNotifier);
            }
            SubagentService.Nesting rootNesting =
                SubagentService.Nesting.root(parentNotifier, sessionId, ctx.writesAllowed(), swarmActive)
                    .withE2eSupport(subagentE2eSupport(ctx));
            SubagentService.RunContext runContext = new SubagentService.RunContext(sessionId, runId, workspace,
                extraRoots, planMode, ctx.measuredChild(), Map.of(),
                ctx.routedChild() == null ? () -> "" : () -> ctx.modelSettings().snapshot().childModel(),
                ctx.routedChild() == null ? name -> null : ctx.routedChild(), tools, ctx.sessionGate(), ctx.approvals(),
                ctx.config(), () -> ctx.conversations().load(sessionId), ctx.sink(), ctx.cancelled(), ctx.childUsage(),
                ctx.profiles(), subagentBudget, childGuard, rootNesting, null, ctx.activeLoop());
            pipelineSubagentCtx = new SubagentService.RunContext(sessionId, runId + ":pipeline", workspace, extraRoots,
                planMode, ctx.measuredChild(), Map.of(),
                ctx.routedChild() == null ? () -> "" : () -> ctx.modelSettings().snapshot().childModel(),
                ctx.routedChild() == null ? name -> null : ctx.routedChild(), tools, ctx.sessionGate(), ctx.approvals(),
                ctx.config(), () -> ctx.conversations().load(sessionId), ctx.sink(), ctx.cancelled(), ctx.childUsage(),
                ctx.profiles(), new SpawnAgentTool.Budget(24, 12, 60), childGuard, rootNesting, null, ctx.activeLoop());
            spawnAgent.withRuntime(subagents, runContext);
            tools.registerDeferred(spawnAgent);
            tools.register(new SendAgentMessageTool(subagents, runContext));
            tools.register(new WaitAgentsTool(subagents, runContext));
            tools.register(new CloseAgentTool(subagents, sessionId));
            if (!planMode) {
                tools.register(new MergeAgentWorktreeTool(subagents, runContext));
            }
        } else {
            if (ctx.worktrees() != null && !planMode) {
                attachWorktreeCheckouts(ctx, spawnAgent, extraRoots);
            }
            tools.registerDeferred(spawnAgent);
        }
        if (swarmBoard != null) {
            tools.register(new SwarmBoardTool(swarmBoard, sessionId, "coordinator"));
        }
        if (!planMode && pipelineStore != null && pipelineRunner != null) {
            SubagentService.RunContext dedicatedPipelineCtx = pipelineSubagentCtx;
            PipelineRunner.SubagentDispatcher pipelineDispatcher = dedicatedPipelineCtx != null
                ? (role, name, task,
                    writeMode) -> subagents.spawn(dedicatedPipelineCtx,
                        new SubagentService.SpawnRequest(task, role, name, writeMode ? "write" : "read", "none", false,
                            "none", "", ""))
                        .text()
                : (role, name, task, writeMode) -> spawnAgent.execute(new SpawnAgentTool.Args(task, role, name,
                    writeMode ? "write" : "read", "none", List.of(), false, "none", null, null));
            tools.register(new RunPipelineTool(pipelineStore, pipelineRunner, sessionId, runId,
                toolFactory.resolve(workspace), pipelineDispatcher).withRuntime(ctx.approvals(), ctx.sink()));
        }
        if (selectorStore != null && selectorEngine != null && mapReduceRunner != null) {
            tools.register(new MapReduceTool(selectorStore, selectorEngine, mapReduceRunner,
                toolFactory.resolve(workspace), ctx.measuredChild(), ctx.cancelled()).withUsageSink(ctx.childUsage()));
        }
        if (coordination != null) {
            tools.register(new CoordinateSessionTool(coordination, workspaceOverview, sessions,
                toolFactory.resolve(workspace), sessionId, ctx.peerNotifier(), negotiationGuard));
        }
        SessionDelegationOrchestrator delegationOrchestrator = resolveDelegationOrchestrator();
        if (!planMode && delegationOrchestrator != null && executionPermissionMode(ctx) != PermissionMode.READ_ONLY
            && isMasterDelegationEligible(sessionId)) {
            tools.register(new DelegateSessionTool(delegationOrchestrator, resolveCoordinationWatchdog(), sessionId));
        }
        if (!planMode) {
            Path resolvedWorkspace = toolFactory.resolve(workspace);
            PathValidator e2ePaths = new PathValidator(resolvedWorkspace, extraRoots);
            BrowserBackend runBrowserBackend = browserRuntime == null ? null
                : (ctx.prepared().egoBrowserMode() ? browserRuntime.forEgoSession() : browserRuntime);
            Consumer<BrowserTool.BrowserRuntimeHealth> healthListener = health -> forwardBrowserHealth(ctx, health);
            if (tools.find(ToolNames.RUN_E2E_SPEC).isEmpty()) {
                E2eSpecRunner e2eRunner = new E2eSpecRunner(
                    E2eRuntimeAdapters.commandExecutor(commandTasks, sessionId, e2ePaths,
                        sandboxEnabledSupplier(sessionId), sandboxModeSupplier(sessionId)),
                    E2eRuntimeAdapters.browserAssertionExecutor(runBrowserBackend, sessionId, runId, e2ePaths,
                        browserEvidence, healthListener));
                tools.register(new RunE2eSpecTool(resolvedWorkspace, sessionId, e2eRunner));
            }
            if (runBrowserBackend != null) {
                Supplier<PermissionRules> workspaceRules = PermissionRuleStore.cachedRules(resolvedWorkspace);
                BrowserSubagentTool browserTool =
                    new BrowserSubagentTool(new BrowserSubagentTool.Dependencies(runBrowserBackend, sessionId, runId,
                        e2ePaths, ctx.measuredChild(), ctx.sessionGate(), ctx.approvals(), ctx.config(), ctx.sink(),
                        ctx.cancelled(), ctx.childUsage(), browserHandoffs, browserEvidence))
                        .withAutoApprove(() -> executionPermissionMode(ctx) == PermissionMode.AUTO)
                        .withAutonomousLocalFence(() -> autonomousLocalBrowserFenceEnabled(ctx))
                        .withRuntimeHealthListener(healthListener)
                        .withSiteTrust((action, args) -> workspaceRules.get().allowsBrowserAction(action, args))
                        .withDomainAllowlist(host -> isBrowserDomainAllowed(sessionId, workspaceRules, host));
                if (ctx.routedChild() != null) {
                    browserTool.withChildRoute(() -> ctx.modelSettings().snapshot().effectiveBrowserModel(),
                        ctx.routedChild());
                }
                if (ctx.goalPolicy() != null) {
                    browserTool.withHostObservations(ctx.goalPolicy()::captureBrowserEvidence);
                }
                tools.register(browserTool);
            }
        }
    }

    private SubagentE2eSupport subagentE2eSupport(ExecutionToolsContext ctx) {
        if (ctx.prepared().planMode()) {
            return SubagentE2eSupport.NONE;
        }
        BrowserBackend runBrowserBackend = browserRuntime == null ? null
            : (ctx.prepared().egoBrowserMode() ? browserRuntime.forEgoSession() : browserRuntime);
        Consumer<BrowserTool.BrowserRuntimeHealth> healthListener = health -> forwardBrowserHealth(ctx, health);
        return new SubagentE2eSupport(serviceHarness(),
            (serviceSessionId, subagentRunId, childPaths, sandboxEnabled, sandboxMode) -> new E2eSpecRunner(
                E2eRuntimeAdapters.commandExecutor(commandTasks, serviceSessionId, childPaths, sandboxEnabled,
                    sandboxMode),
                E2eRuntimeAdapters.browserAssertionExecutor(runBrowserBackend, serviceSessionId, subagentRunId,
                    childPaths, browserEvidence, healthListener)));
    }

    private boolean isMasterDelegationEligible(String sessionId) {
        return sessions.find(sessionId).map(session -> !session.isSide()).orElse(false);
    }

    private SessionDelegationOrchestrator resolveDelegationOrchestrator() {
        return directDelegationOrchestrator != null ? directDelegationOrchestrator
            : (delegationOrchestratorProvider == null ? null : delegationOrchestratorProvider.getIfAvailable());
    }

    private CoordinationWatchdog resolveCoordinationWatchdog() {
        return directCoordinationWatchdog != null ? directCoordinationWatchdog
            : (coordinationWatchdogProvider == null ? null : coordinationWatchdogProvider.getIfAvailable());
    }

    /** Goal 或 AUTO 自主模式且非只读会话时开启本地回环自治围栏；外网/登录/支付/敏感文件/CDP 硬边界由 BrowserTool 强制保留。 */
    boolean autonomousLocalBrowserFenceEnabled(ExecutionToolsContext ctx) {
        PermissionMode mode = executionPermissionMode(ctx);
        if (mode == PermissionMode.READ_ONLY) {
            return false;
        }
        boolean persistedGoal = ctx.executionTask() != null && ctx.executionTask().execution() != null
            && ExecutionMode.GOAL.is(ctx.executionTask().execution().mode());
        return mode == PermissionMode.AUTO || ctx.prepared().goalMode().active() || persistedGoal;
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

    private boolean isBrowserDomainAllowed(String sessionId, Supplier<PermissionRules> rules, String host) {
        if (browserDomainTrust != null && browserDomainTrust.isDomainAllowed(sessionId, host)) {
            return true;
        }
        return rules != null && rules.get().allowsBrowserDomain(host);
    }

    private void attachWorktreeCheckouts(ExecutionToolsContext ctx, SpawnAgentTool spawnAgent, List<Path> extraRoots) {
        Path base = toolFactory.resolve(ctx.workspace());
        spawnAgent.withCheckouts(base, new SubagentCheckouts(ignored -> {
            try {
                Created created = ctx.worktrees().create(base, "");
                Path checkout = Path.of(created.path());
                String diff = String.join("\n", ctx.worktrees().preview(checkout).files());
                return new Opened(checkout, diff, "");
            } catch (RuntimeException failure) {
                return new Opened(null, "", failure.getMessage() == null ? "无法创建独立检出" : failure.getMessage());
            }
        }));
        spawnAgent.withWorkspaceTools(path -> toolFactory.uncachedRegistryFor(path.toString(), extraRoots), path -> {
            Handoff handed = ctx.worktrees().handoff(path, null, ctx.runId());
            return handed.note();
        });
    }

    public String currentTaskContext(String sessionId) {
        return currentTaskContext(sessionId, planBrief(sessionId), LocalDate.now().toString());
    }

    private String currentTaskContext(String sessionId, String planSummary, String todayDate) {
        String workspace = sessions.find(sessionId).map(Session::workspace).orElse(null);
        String workspaceName = PromptLibrary.environment(workspace).get("workspace");
        StringBuilder out = new StringBuilder();
        out.append("当前工作区：").append(workspaceName).append("\n\n").append(taskControls.stablePrompt(sessionId))
            .append("\n历史目标或验收范围不明时，先 read_task_history 恢复用户原文，不能按摘要自行缩小范围。\n\n")
            .append(PROMPTS.render("system/today", Map.of("today", todayDate)).strip());
        if (planSummary != null && !planSummary.isBlank()) {
            out.append("\n\n").append(planSummary);
        }
        // 实时并发协同态势改为经 RuntimePromptAssembler 瞬态尾部注入，不再写入持久 taskContext 避免反复污染对话历史与前缀缓存。
        return out.toString();
    }

    /**
     * 同工作区/项目存在其他并发会话、未合入 Worktree、活跃路径占用或发给本会话的协作请求时，
     * 注入精简实时协同态势；单会话独自工作时返回空串（零 Token 开销）。
     */
    public String peerCoordinationBrief(String sessionId) {
        if (coordination == null || sessionId == null || sessionId.isBlank()) {
            return "";
        }
        try {
            CoordinationSnapshot snap = coordination.snapshot(sessionId);
            Session self = sessions.find(sessionId).orElse(null);
            Path selfRoot = self == null ? null : toolFactory.resolve(self.workspace());
            List<CoordinationSessionView> activePeers = snap.sessions().stream()
                .filter(peer -> !sessionId.equals(peer.sessionId()) && isPeerActive(peer)).toList();
            List<CoordinationClaim> peerClaims =
                snap.claims().stream().filter(claim -> !claim.ownedBy(sessionId)).toList();
            List<CoordinationRequest> incomingRequests = snap.requests().stream()
                .filter(req -> req.status().open() && sessionId.equals(req.toSessionId())).toList();
            List<WorkspaceOverviewService.WorktreeView> peerWorktrees = peerWorktreesFor(sessionId, selfRoot);
            if (activePeers.isEmpty() && peerClaims.isEmpty() && incomingRequests.isEmpty()
                && peerWorktrees.isEmpty()) {
                return "";
            }
            return formatPeerCoordinationBrief(selfRoot, activePeers, peerClaims, peerWorktrees, incomingRequests);
        } catch (RuntimeException e) {
            log.debug("生成并发会话协作态势跳过: {}", e.getMessage());
            return "";
        }
    }

    private static boolean isPeerActive(CoordinationSessionView peer) {
        return peer.online() || "RUNNING".equalsIgnoreCase(peer.status())
            || "WAITING_APPROVAL".equalsIgnoreCase(peer.status());
    }

    private List<WorkspaceOverviewService.WorktreeView> peerWorktreesFor(String sessionId, Path selfRoot) {
        if (workspaceOverview == null || selfRoot == null) {
            return List.of();
        }
        try {
            return workspaceOverview.overview(selfRoot.toString()).worktrees().stream()
                .filter(wt -> !sessionId.equals(wt.sessionId()) && !wt.changedFiles().isEmpty()).toList();
        } catch (RuntimeException e) {
            log.debug("读取其他 Worktree 变更列表跳过: {}", e.getMessage());
            return List.of();
        }
    }

    private String formatPeerCoordinationBrief(Path selfRoot, List<CoordinationSessionView> activePeers,
        List<CoordinationClaim> peerClaims, List<WorkspaceOverviewService.WorktreeView> peerWorktrees,
        List<CoordinationRequest> incomingRequests) {
        StringBuilder brief = new StringBuilder("[并发会话协作态势]\n");
        if (selfRoot != null && runRegistry != null && runRegistry.hasConcurrentWriters(selfRoot)) {
            brief.append("- 注意：当前目录正由多个会话协同编辑，系统已自动启用文件级原子认领；改文件前避免触碰他人负责范围，如需协调请调用 coordinate_session。\n");
        }
        if (!activePeers.isEmpty()) {
            brief.append("- 其他活跃会话：")
                .append(activePeers.stream().map(p -> "「" + p.title() + "」(" + p.sessionId() + ", " + p.status() + ")")
                    .collect(Collectors.joining("；")))
                .append('\n');
        }
        if (!peerClaims.isEmpty()) {
            brief.append("- 其他会话已占用的路径（禁止直接覆盖，需改请先 coordinate_session 协商）：")
                .append(peerClaims.stream()
                    .map(c -> relativeDisplay(selfRoot, c.path()) + " ← " + sessionTitleOf(c.sessionId()))
                    .collect(Collectors.joining("；")))
                .append('\n');
        }
        if (!peerWorktrees.isEmpty()) {
            brief
                .append("- 同仓库其他未合入 Worktree：").append(peerWorktrees.stream()
                    .map(wt -> wt.worktreeBranch() + "（" + wt.changedFiles() + "）").collect(Collectors.joining("；")))
                .append('\n');
        }
        if (!incomingRequests.isEmpty()) {
            brief.append("- 发给本会话的待处理协作请求（请尽快评估并用 coordinate_session respond 回应）：\n");
            for (CoordinationRequest req : incomingRequests) {
                brief.append("  - [").append(req.id()).append("] 来自「").append(sessionTitleOf(req.fromSessionId()))
                    .append("」：").append(req.reason()).append('\n');
            }
        }
        return brief.toString().strip();
    }

    /**
     * 写前动态守卫（严格非阻塞，绝不嵌套锁）：
     * - 同工作区存在 2 个及以上并发写会话时，写文件前原子认领该路径；已被他人占用立即拒绝并给出对方会话与协商指令；
     * - 单会话模式下仅在他人显式认领该路径时拦截，常规单会话几乎零开销。
     */
    PathValidator.WriteGuard collaborativeWriteGuard(String sessionId, Path resolvedRoot) {
        if (coordination == null || resolvedRoot == null || sessionId == null || sessionId.isBlank()) {
            return null;
        }
        return resolved -> {
            boolean concurrent = runRegistry != null && runRegistry.hasConcurrentWriters(resolvedRoot);
            try {
                if (concurrent) {
                    coordination.claimOrRenew(sessionId, resolved.toString(), CoordinationClaimKind.FILE, null);
                } else {
                    coordination.requireUnclaimed(sessionId, resolved.toString());
                }
            } catch (CoordinationRefusedException e) {
                if (CoordinationRefusedException.CLAIMED.equals(e.code())) {
                    String owner = sessionTitleOf(e.ownerSessionId());
                    throw new WorkspaceViolationException("路径 " + relativeDisplay(resolvedRoot, resolved.toString())
                        + " 正被并发会话「" + owner + "」(" + e.ownerSessionId()
                        + ") 占用。请先处理其他无关文件，或调用 coordinate_session(action=\"notify\", target_session_id=\""
                        + e.ownerSessionId() + "\", message=\"...\") 与对方协商后再修改。");
                }
            }
        };
    }

    private String sessionTitleOf(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "其他会话";
        }
        return sessions.find(sessionId).map(Session::title).filter(t -> !t.isBlank()).orElse(sessionId);
    }

    private static String relativeDisplay(Path root, String absPath) {
        if (root == null || absPath == null) {
            return absPath == null ? "" : absPath;
        }
        try {
            Path p = Path.of(absPath).toAbsolutePath().normalize();
            if (p.startsWith(root)) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                return rel.isEmpty() ? "." : rel;
            }
        } catch (RuntimeException ignored) {
        }
        return absPath;
    }

    /**
     * 冻结本次运行启动时的初始计划快照与运行日期：续跑/重启时仍能看到既有未完成计划，但运行中调用 {@code update_plan}
     * 或跨午夜不再触发重复把整份 {@code user_task_data_json} 塞进持久历史，保持多轮上下文稳定。
     */
    public Supplier<String> taskContextSource(String sessionId) {
        String initialPlan = planBrief(sessionId);
        String runDate = LocalDate.now().toString();
        return () -> currentTaskContext(sessionId, initialPlan, runDate);
    }

    public List<Message> activateSkill(List<Message> history, String workspace, String requestedSkill) {
        if (requestedSkill == null) {
            return history;
        }
        String activate = skills.activateText(skills.catalogFor(workspace), requestedSkill);
        if (activate == null) {
            activate = "（用户指定了技能 " + requestedSkill + "，但该技能当前不可用：未找到或校验未通过。）";
        }
        List<Message> seeded = new ArrayList<>(history);
        seeded.add(Message.user(activate));
        return List.copyOf(seeded);
    }

    public PermissionGate withWorkspaceRules(PermissionGate base, Path workspace) {
        return withWorkspaceRules(base, workspace, null);
    }

    public PermissionGate withWorkspaceRules(PermissionGate base, Path workspace, String sessionId) {
        Supplier<PermissionRules> rules = PermissionRuleStore.cachedRules(workspace);
        SessionPermissionMemory memory = this.sessionPermissionMemory;
        return new PermissionGate() {
            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                var baseline = base.check(call, tool);
                if (baseline.decision() == PermissionDecision.DENY) {
                    return baseline;
                }
                var ruled = rules.get().evaluate(call);
                if (ruled != null) {
                    // 工作区宽泛 allow 规则绝不能绕过 SensitiveFileGuard / CommandRiskGuard / 不可逆三层门禁
                    boolean blockedBySafety =
                        ruled.decision() == PermissionDecision.ALLOW && ((tool != null && tool.confirm(call.args()))
                            || (baseline.tier() == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE
                                && (tool == null || !tool.readOnly(call.args()))));
                    if (blockedBySafety) {
                        return baseline.decision() == PermissionDecision.ASK ? baseline
                            : PermissionResult.ask("本次操作命中敏感或不可逆门禁，工作区 allow 规则不能替代人工确认", baseline.tier());
                    }
                    return ruled.withTier(baseline.tier());
                }
                if (baseline.decision() == PermissionDecision.ASK && memory != null && sessionId != null
                    && !sessionId.isBlank() && baseline.tier().allowsBatchOrAutoAllow()
                    && (tool == null || !tool.confirm(call.args())) && memory.isAllowed(sessionId, call)) {
                    return PermissionResult.allow(baseline.tier());
                }
                return baseline;
            }

            @Override
            public boolean supportsParallelPrecheck() {
                return base.supportsParallelPrecheck();
            }

            @Override
            public boolean fullyPermissive() {
                return base.fullyPermissive();
            }
        };
    }

    public ReadGuard readGuardOf(ToolRegistry tools) {
        for (Tool tool : tools.tools()) {
            if (tool instanceof ReadFileTool read) {
                return read.guard();
            }
        }
        return null;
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

    /**
     * 续跑/重启恢复时按历史中成功执行的 {@code read_file} 预热 {@link ReadGuard}：
     * 仅当文件在检查点时刻之后未被外部修改（mtime &lt;= {@code checkpointUpdatedAt}）时才登记为已观察，
     * 既避免重启后被迫重读全部未变文件，也绝不放过外部编辑过的陈旧内容导致盲写。
     */
    public void warmReadGuardFromHistory(ReadGuard readGuard, PathValidator validator, List<Message> history,
        Instant checkpointUpdatedAt) {
        if (readGuard == null || validator == null || history == null || history.isEmpty()
            || checkpointUpdatedAt == null) {
            return;
        }
        Map<String, String> toolResults = new LinkedHashMap<>();
        for (Message msg : history) {
            if ("tool".equals(msg.role()) && msg.toolCallId() != null) {
                toolResults.put(msg.toolCallId(), msg.content() == null ? "" : msg.content());
            }
        }
        for (Message msg : history) {
            if (!"assistant".equals(msg.role()) || msg.toolCalls() == null) {
                continue;
            }
            for (ToolCall call : msg.toolCalls()) {
                if (!ToolNames.READ_FILE.equals(call.name()) || call.args() == null) {
                    continue;
                }
                String result = toolResults.get(call.callId());
                if (result == null || result.startsWith("ERROR")) {
                    continue;
                }
                Object rawPath = call.args().get("path");
                if (!(rawPath instanceof String pathText) || pathText.isBlank()) {
                    continue;
                }
                try {
                    Path resolved = validator.resolve(pathText.strip());
                    if (!Files.isRegularFile(resolved)) {
                        continue;
                    }
                    Instant modified = Files.getLastModifiedTime(resolved).toInstant();
                    if (!modified.isAfter(checkpointUpdatedAt)) {
                        readGuard.observed(resolved);
                    }
                } catch (IOException | RuntimeException ignored) {
                }
            }
        }
    }

    public PreFlightLocator.Result configurePreflight(AgentLoop loop, PreparedRun prepared, String input,
        boolean continuation) {
        return configurePreflight(loop, prepared, input, continuation, "");
    }

    public PreFlightLocator.Result configurePreflight(AgentLoop loop, PreparedRun prepared, String input,
        boolean continuation, String recalledMemory) {
        PreFlightLocator.Result preflight = null;
        if (!continuation && properties.preflightLocalizationEnabledValue()) {
            preflight =
                preFlightLocator.locate(prepared.resolvedWorkspace(), prepared.workspaceValidator(), input, Set.of());
        }
        String preflightBlock = preflight != null && preflight.hasCandidates() ? preflight.renderBlock() : "";
        String memoryBlock = recalledMemory == null ? "" : recalledMemory.strip();
        String combinedHint = preflightBlock.isEmpty() ? memoryBlock
            : (memoryBlock.isEmpty() ? preflightBlock : preflightBlock + "\n\n" + memoryBlock);
        if (!combinedHint.isEmpty()) {
            Set<String> candidates =
                preflight != null && preflight.hasCandidates() ? preflight.candidatePaths() : Set.of();
            loop.withInitialPhaseHint(combinedHint, candidates);
        }
        if (!continuation && properties.preflightLocalizationEnabledValue()) {
            loop.withSteeringHintProvider(text -> {
                if (text == null || text.isBlank()) {
                    return "";
                }
                PreFlightLocator.Result steering = preFlightLocator.locate(prepared.resolvedWorkspace(),
                    prepared.workspaceValidator(), text, loop.observedPathsSnapshot());
                return steering.hasCandidates() ? steering.renderBlock() : "";
            });
        }
        return preflight;
    }

    public void refreshPlanPhaseHint(AgentLoop activeLoop, Path workspaceRoot, PathValidator validator,
        List<PlanItem> before, List<PlanItem> after) {
        if (activeLoop == null || !properties.preflightLocalizationEnabledValue() || after == null || after.isEmpty()) {
            return;
        }
        long beforeDone = before == null ? 0 : before.stream().filter(PlanItem::done).count();
        long afterDone = after.stream().filter(PlanItem::done).count();
        if (afterDone <= beforeDone) {
            return;
        }
        String beforeActive = activeStepOf(before);
        String afterActive = activeStepOf(after);
        if (afterActive.isBlank() || afterActive.equals(beforeActive)) {
            return;
        }
        PreFlightLocator.Result next =
            preFlightLocator.locate(workspaceRoot, validator, afterActive, activeLoop.observedPathsSnapshot());
        if (next.hasCandidates()) {
            activeLoop.refreshPhaseHint(next.renderBlock(), next.candidatePaths());
        }
    }

    public void logPreflightTelemetry(String runId, PreFlightLocator.Result preflight, Set<String> observedPaths,
        List<String> changedFiles) {
        if (preflight == null) {
            return;
        }
        if (!preflight.hasCandidates()) {
            String reason = preflight.skipReason();
            if (PreFlightLocator.SKIP_TRIVIAL_INPUT.equals(reason)
                || PreFlightLocator.SKIP_INVALID_WORKSPACE.equals(reason)) {
                log.debug("Pre-flight localization skipped run={}: elapsedMs={}, anchors={}, timedOut={}, reason={}",
                    runId, preflight.elapsedMs(), preflight.anchorCount(), preflight.timedOut(), reason);
            } else {
                log.info("Pre-flight localization skipped run={}: reason={}, anchors={}, elapsedMs={}", runId, reason,
                    preflight.anchorCount(), preflight.elapsedMs());
            }
            return;
        }
        Set<String> normalizedObserved = observedPaths.stream().filter(Objects::nonNull)
            .map(path -> path.strip().replace('\\', '/')).collect(Collectors.toSet());
        Set<String> normalizedChanged = changedFiles.stream().filter(Objects::nonNull)
            .map(path -> path.strip().replace('\\', '/')).collect(Collectors.toSet());
        Set<String> candidates = preflight.candidatePaths();
        long hitRead = candidates.stream().filter(normalizedObserved::contains).count();
        long hitEdit = candidates.stream().filter(normalizedChanged::contains).count();
        log.info(
            "Pre-flight localization run={}: elapsedMs={}, anchors={}, candidates={}, hitRead={}, hitEdit={}, timedOut={}",
            runId, preflight.elapsedMs(), preflight.anchorCount(), candidates.size(), hitRead, hitEdit,
            preflight.timedOut());
    }

    private static String activeStepOf(List<PlanItem> items) {
        if (items == null) {
            return "";
        }
        return items.stream().filter(item -> PlanItem.IN_PROGRESS.equals(item.status())).map(PlanItem::step).findFirst()
            .orElse("");
    }

    private record PromptModes(ReviewMode review, boolean planMode, boolean browserMode, boolean egoBrowserMode,
        boolean goalMode, boolean teamworkMode, boolean swarmMode, PipelineMode pipelineMode, boolean grillMode,
        boolean boostMode, boolean sideSession) {
    }

    private List<ContextComposition.Source> systemPromptParts(String workspace, Set<String> availableTools,
        SkillCatalog catalog, PromptModes modes) {
        Map<String, String> variables = new LinkedHashMap<>(PromptLibrary.environment(workspace));
        variables.put("skills", skills.catalogText(catalog));
        List<ContextComposition.Source> staticParts = new ArrayList<>();
        List<ContextComposition.Source> dynamicParts = new ArrayList<>();
        for (ContextComposition.Source source : PROMPTS.systemParts(variables, availableTools)) {
            if ("skills".equals(source.category())) {
                dynamicParts.add(source);
            } else {
                staticParts.add(source);
            }
        }
        String rules = projectRules(workspace);
        if (!rules.isEmpty()) {
            staticParts.add(new ContextComposition.Source("rules", rules));
        }
        if (modes.review().active()) {
            staticParts.add(new ContextComposition.Source("system",
                PROMPTS.render("review/protocol", Map.of("scope", modes.review().scopeText())).strip()));
        } else if (modes.sideSession()) {
            staticParts.add(new ContextComposition.Source("system",
                "当前处于旁路只读问答模式（/btw）：直接基于已有上下文与只读代码事实简洁回答用户的支线问题；严禁修改文件或执行副作用命令，不打断主线任务。"));
        } else if (modes.grillMode()) {
            staticParts.add(new ContextComposition.Source("system",
                "当前处于 /grill-me 开工前逐题追问模式（已强锁只读）：先做必要的只读调研，再使用 ask_user 每次只问 1 个关键决策问题，必须填写 recommendedIndex（推荐项 0 基索引）、rationales（各选项简短权衡）与 stepHint（如 1/4）；严禁一次抛出长列表追问，也不要修改文件，等关键分歧全部收敛后给出结构化决策摘要。"));
        } else if (modes.planMode()) {
            staticParts.add(new ContextComposition.Source("system",
                "当前处于只读分析与规划模式（plan）：只读代码、分析问题与制定可执行方案或计划；写工具已剥离，不得修改工作区文件或运行写命令。"));
        } else {
            appendActiveModeProtocols(staticParts, modes, availableTools);
        }
        String memory = ProjectRuleLoader.loadMemory(toolFactory.resolve(workspace),
            dataDir == null ? null : dataDir.file("memory"), PROMPTS);
        if (!memory.isEmpty()) {
            dynamicParts.add(new ContextComposition.Source("rules", memory));
        }
        List<ContextComposition.Source> parts = new ArrayList<>(staticParts);
        if (!dynamicParts.isEmpty()) {
            // 在静态前缀与动态会话段之间插入明确缓存边界，确保记忆或技能变更不击穿静态系统提示缓存。
            ContextComposition.Source first = dynamicParts.getFirst();
            parts.add(new ContextComposition.Source(first.category(),
                ContextComposition.DYNAMIC_SYSTEM_BOUNDARY + "\n" + first.text()));
            for (int i = 1; i < dynamicParts.size(); i++) {
                parts.add(dynamicParts.get(i));
            }
        }
        return List.copyOf(parts);
    }

    private void appendActiveModeProtocols(List<ContextComposition.Source> staticParts, PromptModes modes,
        Set<String> availableTools) {
        if (modes.browserMode()) {
            staticParts
                .add(new ContextComposition.Source("system", PROMPTS.render("browser/protocol", Map.of()).strip()));
        }
        if (modes.egoBrowserMode()) {
            staticParts.add(new ContextComposition.Source("system",
                "当前已通过 /ego-browser 将本轮 browser_agent 浏览器子代理定向路由至本机 Ego Lite 引擎（保留 Pilot 审批、敏感页拦截与事实证据链，且不受命令沙箱限制）。请直接调用 browser_agent 执行网页操作，不要通过 run_command 调用 ego-browser CLI；若本机 Ego Lite 未就绪，请如实反馈探测原因，不得伪造页面结果。"));
        }
        if (modes.teamworkMode()) {
            staticParts
                .add(new ContextComposition.Source("system", PROMPTS.render("teamwork/protocol", Map.of()).strip()));
        }
        if (modes.swarmMode()) {
            staticParts
                .add(new ContextComposition.Source("system", PROMPTS.render("swarm/protocol", Map.of()).strip()));
        }
        if (modes.goalMode()) {
            staticParts.add(new ContextComposition.Source("system", PROMPTS.render("goal/protocol", Map.of()).strip()));
            if (availableTools.contains(ToolNames.SPAWN_AGENT)) {
                staticParts.add(new ContextComposition.Source("system", GOAL_ORCHESTRATION_GUIDANCE));
            }
        }
        if (modes.boostMode()) {
            staticParts
                .add(new ContextComposition.Source("system", PROMPTS.render("boost/protocol", Map.of()).strip()));
        }
        if (modes.pipelineMode() != null && modes.pipelineMode().active()) {
            String target = modes.pipelineMode().pipelineName();
            String arg = modes.pipelineMode().argument();
            StringBuilder hint = new StringBuilder("当前通过 /pipeline 显式启用流水线编排模式，请使用 run_pipeline 工具执行并汇报真实结果。");
            if (!target.isBlank()) {
                hint.append(" 目标流水线：").append(target).append("。");
            }
            if (!arg.isBlank()) {
                hint.append(" 附加参数/命令：").append(arg).append("。");
            }
            staticParts.add(new ContextComposition.Source("system", hint.toString()));
        }
    }

    Supplier<Set<NativeCapability>> nativeToolPolicy(String workspace) {
        var rules = PermissionRuleStore.cachedRules(toolFactory.resolve(workspace));
        return () -> permittedNativeTools(rules.get());
    }

    private static Set<NativeCapability> permittedNativeTools(PermissionRules rules) {
        var permitted = EnumSet.allOf(NativeCapability.class);
        permitted.removeIf(capability -> rules.requiresLocalGate(capability.toolName()));
        return Set.copyOf(permitted);
    }

    /** 会话所属项目绑定的其他文件夹；worktree 会话只隔离在自身检出目录内，不连带暴露主目录与共享目录。 */
    private List<Path> projectFolders(String sessionId, Path resolvedWorkspace, GitWorktrees activeWorktrees) {
        if (activeWorktrees != null && resolvedWorkspace != null
            && activeWorktrees.findByPath(resolvedWorkspace).isPresent()) {
            return List.of();
        }
        if (projects == null) {
            return List.of();
        }
        return sessions.find(sessionId).map(Session::projectId).flatMap(projects::find).map(Project::folders)
            .orElse(List.of()).stream().map(Path::of).toList();
    }

    /** 本会话实际会触及的全部可读写目录（主目录 + 项目附加目录），供运行写锁与工具边界使用同一份范围。 */
    List<Path> sessionWorkspaces(String sessionId, GitWorktrees activeWorktrees) {
        String workspace = sessions.find(sessionId).map(Session::workspace).orElse(null);
        Path primary = toolFactory.resolve(workspace);
        if (primary == null) {
            return List.of();
        }
        List<Path> extras =
            projectFolders(sessionId, primary, activeWorktrees != null ? activeWorktrees : this.worktrees);
        if (extras.isEmpty()) {
            return List.of(primary);
        }
        ArrayList<Path> all = new ArrayList<>(extras.size() + 1);
        all.add(primary);
        all.addAll(extras);
        return List.copyOf(all);
    }

    private ToolRegistry reviewTools(String workspace, List<Path> extraRoots) {
        AgentScope scope =
            AgentScope.readOnly(List.of(), List.of()).withTools(List.of("read_*", "list_*", "glob_*", "search_*",
                CodeSymbolTool.NAME, ToolNames.RUN_COMMAND, ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH), List.of());
        return toolFactory.scopedLocalRegistryFor(workspace, scope, extraRoots, true);
    }

    /**
     * 用于渲染稳定顶层 systemPrompt 的能力集合：只保留核心能力与显式模式能力，
     * 防止跨 run 继承已激活的延迟工具（如 browser、publish_artifact）时中途插入新系统段落击穿前缀缓存。
     */
    private Set<String> stablePromptTools(ToolRegistry base, boolean planMode, boolean browserMode,
        boolean spawnPromptActive) {
        Set<String> names = new LinkedHashSet<>();
        for (Tool tool : base.availableTools()) {
            if (!base.isDeferred(tool.name())) {
                names.add(tool.name());
            }
        }
        if (spawnPromptActive) {
            names.add(ToolNames.SPAWN_AGENT);
        }
        if (!planMode && base.find("publish_artifact").isPresent()) {
            names.add("publish_artifact");
        }
        if (!planMode && browserMode) {
            names.add(ToolNames.BROWSER_AGENT);
        }
        return Set.copyOf(names);
    }

    private Set<String> sessionTools(ToolRegistry base, boolean planMode, boolean browserMode) {
        Set<String> names = new LinkedHashSet<>(base.names());
        names.add(ToolNames.SPAWN_AGENT);
        if (subagents != null) {
            names.add(ToolNames.SEND_AGENT_MESSAGE);
            names.add(ToolNames.WAIT_AGENTS);
            names.add(ToolNames.CLOSE_AGENT);
            if (!planMode) {
                names.add(ToolNames.MERGE_AGENT_WORKTREE);
            }
        }
        if (swarmBoard != null) {
            names.add(ToolNames.SWARM_BOARD);
        }
        if (coordination != null) {
            names.add(ToolNames.COORDINATE_SESSION);
        }
        if (!planMode && resolveDelegationOrchestrator() != null) {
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

    private String projectRules(String workspace) {
        Path root;
        try {
            root = toolFactory.resolve(workspace);
        } catch (RuntimeException failure) {
            return "";
        }
        return ProjectRuleLoader.load(root, PROMPTS);
    }

    private String planBrief(String sessionId) {
        List<PlanItem> items = plans.load(sessionId);
        if (items.isEmpty()) {
            return "";
        }
        List<PlanItem> open = items.stream().filter(PlanItem::open).toList();
        if (open.isEmpty()) {
            return PROMPTS.render("system/plan-done", Map.of()).strip();
        }
        String list =
            open.stream().map(item -> "- [" + item.status() + "] " + item.step()).collect(Collectors.joining("\n"));
        return PROMPTS.render("system/plan-context", Map.of("planItems", list)).strip();
    }

    private ToolRegistry sessionTools(String sessionId, String runId, String workspace, PlanSink planSink,
        List<Path> extraRoots, CoreToolExposure.EditMode editMode) {
        ToolRegistry tools = new ToolRegistry();
        Path resolvedWorkspace = toolFactory.resolve(workspace);
        PathValidator.WriteGuard writeGuard = collaborativeWriteGuard(sessionId, resolvedWorkspace);
        toolFactory.usePlan(() -> plans.load(sessionId));
        toolFactory.useSession(sessionId);
        toolFactory.useWriteGuard(writeGuard);
        // 子代理命令登记到本次真实会话：worktree 交回/删除时可用同一个管理器查到子代理仍在跑的后台命令。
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
        RunCommandTool commands = new RunCommandTool(new PathValidator(toolFactory.resolve(workspace), extraRoots),
            commandTasks, sessionId, snapshots).withDedicatedToolEnforcement(true)
            .withSandboxEnabled(sandboxEnabledSupplier(sessionId)).withSandboxMode(sandboxModeSupplier(sessionId));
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
                .withRunId(runId).withSandboxEnabled(sandboxEnabledSupplier(sessionId))
                .withSandboxMode(sandboxModeSupplier(sessionId)));
        }
        tools.register(new ReadTaskHistoryTool(sessions, sessionId));
        if (messageLibrary != null && contextMentions != null) {
            tools.register(new SearchHistoryTool(sessions, messageLibrary, contextMentions));
        }
        if (memoryService != null) {
            tools.register(new SearchMemoryTool(memoryService, resolvedWorkspace));
        }
        if (workspaceOverview != null) {
            tools.register(new WorkspaceOverviewTool(workspaceOverview, toolFactory.resolve(workspace)));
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
        return tools;
    }

    private List<String> inheritedDeferredTools(List<String> remembered, List<Message> history) {
        if (remembered != null) {
            return remembered;
        }
        List<String> called = new ArrayList<>();
        for (Message message : history) {
            for (ToolCall call : message.toolCalls()) {
                if (EnableToolsTool.NAME.equals(call.name())) {
                    openedNames(call).stream().filter(name -> !called.contains(name)).forEach(called::add);
                } else if (!called.contains(call.name())) {
                    called.add(call.name());
                }
            }
        }
        return List.copyOf(called);
    }

    private static List<String> openedNames(ToolCall call) {
        Object raw = call.args() == null ? null : call.args().get("names");
        if (raw instanceof List<?> values) {
            return values.stream().filter(Objects::nonNull).map(Object::toString).map(String::strip)
                .filter(name -> !name.isEmpty()).toList();
        }
        return raw == null || raw.toString().isBlank() ? List.of() : List.of(raw.toString().strip());
    }

    private static boolean hasAttachmentContext(PreparationInput input, String rawInput) {
        return input.hasCurrentAttachments() || mentionsSavedAttachment(rawInput)
            || input.history().stream().anyMatch(m -> m.hasAttachments() || mentionsSavedAttachment(m.content()));
    }

    /** 匹配 AttachmentService 为非图片落盘附件写入的正文提示，首轮即预激活 read_attachment 避免次轮 tools_changed 击穿缓存。 */
    private static boolean mentionsSavedAttachment(String text) {
        return text != null && text.contains("，可用 read_attachment 读取]");
    }

    public record PreparationInput(String sessionId, String runId, String input, String requestedSkill,
        boolean continuation, List<Message> history, boolean unattended, String automationGoal, boolean fullAccess,
        Set<NativeCapability> nativeCapabilities, List<String> deferredToolSnapshot, boolean hasCurrentAttachments,
        ModelProfile modelProfile) {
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
