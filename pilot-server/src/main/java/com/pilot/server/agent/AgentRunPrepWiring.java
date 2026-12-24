package com.pilot.server.agent;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.kit.util.Checks;
import com.pilot.server.agent.AgentRunPreparation.PreparedRun;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.browser.BrowserDomainTrustStore;
import com.pilot.server.browser.BrowserEvidenceService;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.CompletionGateSettings;
import com.pilot.server.coordination.CoordinationWatchdog;
import com.pilot.server.coordination.SessionDelegationOrchestrator;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.memory.MemoryService;
import com.pilot.server.multi.SubagentService;
import com.pilot.server.multi.WorkspaceOverviewService;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.permission.SessionPermissionMemory;
import com.pilot.server.pipeline.AgenticMapReduceRunner;
import com.pilot.server.pipeline.DeterministicSelectorEngine;
import com.pilot.server.pipeline.PipelineRunner;
import com.pilot.server.pipeline.PipelineStore;
import com.pilot.server.pipeline.SelectorStore;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.session.library.MessageLibrary;
import com.pilot.server.skill.SkillInstallService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.work.products.SkillDraftService;
import com.pilot.server.work.products.WorkProductService;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.ObjectMapper;

/**
 * 为 {@link AgentRunPreparation} 接好各项服务。一个可选服务有时既影响提示内容，又决定工具能不能调用，
 * 这里把同一个实例传给两边，避免提示里写着能用，真正调用时却找不到。
 */
public abstract class AgentRunPrepWiring {

    protected final AgentProperties properties; // 全局代理运行配置
    protected final PlanRepository plans; // 会话执行计划仓储
    final AgentRunPrepModelRouter modelRouter; // 给主任务、审查和子任务选择模型
    final AgentRunPrepPermissions permissions; // 看当前会话能做什么、哪些操作要先问用户
    final AgentRunPrepCoordination coordination; // 查当前会话可用的目录和其他会话占用的路径
    final AgentRunPrepPromptAssembler promptAssembler; // 把规则、技能和记忆放到对话里
    final AgentRunPrepSessionTools sessionTools; // 按入口和模式决定先开放哪些工具
    final AgentRunPrepPreflight preflight; // 推荐相关文件，恢复上次读过的范围
    final AgentRunPrepExecutionTools executionTools; // 为子任务、测试和浏览器接入本轮权限与预算

    protected AgentProfileService agentProfiles; // 可选自定义子代理角色目录服务
    protected volatile CompletionGateSettings completionGateSettings; // 可选完工校验在线开关

    AgentRunPrepWiring(SessionService sessions, WorkspaceToolFactory toolFactory, AgentProperties properties,
        TaskControlService taskControls, CommandTaskManager commandTasks, RunSnapshotService snapshots,
        PlanRepository plans, ObjectMapper objectMapper, SkillService skills) {
        SessionService checkedSessions = Checks.isNotNull(sessions, "sessions 不能为空");
        WorkspaceToolFactory checkedToolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        TaskControlService checkedTaskControls = Checks.isNotNull(taskControls, "taskControls 不能为空");
        PlanRepository checkedPlans = Checks.isNotNull(plans, "plans 不能为空");
        this.properties = properties;
        this.plans = checkedPlans;
        // 会话开始时和真正执行时都要检查权限、文件占用，两处共用同一份设置。
        this.modelRouter = new AgentRunPrepModelRouter(properties);
        this.permissions = new AgentRunPrepPermissions(checkedToolFactory, properties);
        this.coordination = new AgentRunPrepCoordination(checkedSessions, checkedToolFactory);
        this.promptAssembler = new AgentRunPrepPromptAssembler(checkedSessions, checkedToolFactory, checkedTaskControls,
            checkedPlans, skills);
        this.sessionTools = new AgentRunPrepSessionTools(checkedSessions, checkedToolFactory, properties, commandTasks,
            snapshots, checkedPlans, objectMapper, skills, this.permissions, this.coordination, this.promptAssembler);
        this.preflight = new AgentRunPrepPreflight(properties);
        // 执行工具依赖前面准备好的会话工具，具体配置等知道是哪次运行再取。
        this.executionTools = new AgentRunPrepExecutionTools(this::loopConfig, this::profilesFor, checkedSessions,
            checkedToolFactory, properties, checkedTaskControls, commandTasks, objectMapper, this.permissions,
            this.coordination, this.sessionTools);
    }

    public abstract AgentLoop.Config loopConfig(PreparedRun prepared, String sessionId);

    public abstract AgentProfileCatalog profilesFor(String workspace);

    @Autowired
    public void setSkillInstaller(SkillInstallService skillInstaller) {
        sessionTools.setSkillInstaller(skillInstaller);
    }

    @Autowired(required = false)
    public void setPermissionSettings(PermissionSettings permissionSettings) {
        permissions.setPermissionSettings(permissionSettings);
    }

    @Autowired
    public void setWorkProducts(WorkProductService workProducts, SkillDraftService skillDrafts) {
        promptAssembler.setWorkProducts(workProducts);
        sessionTools.setWorkProducts(workProducts, skillDrafts);
    }

    @Autowired(required = false)
    public void setWorkspaceOverview(WorkspaceOverviewService workspaceOverview) {
        coordination.setWorkspaceOverview(workspaceOverview);
    }

    @Autowired(required = false)
    public void setAgentProfiles(AgentProfileService agentProfiles) {
        this.agentProfiles = agentProfiles;
    }

    @Autowired(required = false)
    public void setProjects(ProjectRepository projects) {
        coordination.setProjects(projects);
    }

    @Autowired(required = false)
    public void setDataDir(PilotDataDir dataDir) {
        promptAssembler.setDataDir(dataDir);
        sessionTools.setDataDir(dataDir);
    }

    @Autowired(required = false)
    public void setAttachmentService(AttachmentService attachmentService) {
        sessionTools.setAttachmentService(attachmentService);
    }

    @Autowired(required = false)
    public void setWorktrees(GitWorktrees worktrees) {
        coordination.setWorktrees(worktrees);
    }

    @Autowired(required = false)
    public void setSubagents(SubagentService subagents) {
        sessionTools.setSubagents(subagents);
        executionTools.setSubagents(subagents);
    }

    @Autowired(required = false)
    public void setSwarmBoard(SwarmBoardService swarmBoard) {
        coordination.setSwarmBoard(swarmBoard);
    }

    @Autowired(required = false)
    public void setPipelines(PipelineStore pipelineStore, PipelineRunner pipelineRunner) {
        executionTools.setPipelines(pipelineStore, pipelineRunner);
    }

    @Autowired(required = false)
    public void setMapReduce(SelectorStore selectorStore, DeterministicSelectorEngine selectorEngine,
        AgenticMapReduceRunner mapReduceRunner) {
        executionTools.setMapReduce(selectorStore, selectorEngine, mapReduceRunner);
    }

    @Autowired(required = false)
    public void setHistorySearch(MessageLibrary messageLibrary, ContextMentionResolver contextMentions) {
        sessionTools.setHistorySearch(messageLibrary, contextMentions);
    }

    @Autowired(required = false)
    public void setMemoryService(MemoryService memoryService) {
        promptAssembler.setMemoryService(memoryService);
        sessionTools.setMemoryService(memoryService);
    }

    @Autowired(required = false)
    public void setCoordination(SessionCoordinationService coordination) {
        this.coordination.setCoordination(coordination);
    }

    @Autowired(required = false)
    public void setDelegation(ObjectProvider<SessionDelegationOrchestrator> orchestrator,
        ObjectProvider<CoordinationWatchdog> watchdog) {
        coordination.setDelegation(orchestrator, watchdog);
    }

    public void setDelegationDirect(SessionDelegationOrchestrator orchestrator, CoordinationWatchdog watchdog) {
        coordination.setDelegationDirect(orchestrator, watchdog);
    }

    @Autowired(required = false)
    public void setRunRegistry(RunRegistry runRegistry) {
        coordination.setRunRegistry(runRegistry);
    }

    @Autowired(required = false)
    public void setServiceHarness(ServiceHarness serviceHarness) {
        sessionTools.setServiceHarness(serviceHarness);
    }

    @Autowired(required = false)
    public void setCompletionGateSettings(CompletionGateSettings completionGateSettings) {
        this.completionGateSettings = completionGateSettings;
    }

    /** 准备阶段检查可用性，实际操作和采集证据时也要指向同一个浏览器。 */
    @Autowired(required = false)
    public void setBrowserServices(BrowserRuntime browserRuntime, BrowserEvidenceService browserEvidence,
        BrowserHandoffBroker browserHandoffs) {
        sessionTools.setBrowserRuntime(browserRuntime);
        executionTools.setBrowserServices(browserRuntime, browserEvidence, browserHandoffs);
    }

    @Autowired(required = false)
    public void setBrowserDomainTrust(BrowserDomainTrustStore browserDomainTrust) {
        permissions.setBrowserDomainTrust(browserDomainTrust);
    }

    @Autowired(required = false)
    public void setPermissionExtensions(EffectivePermissionResolver effectivePermissions,
        SessionPermissionMemory sessionPermissionMemory) {
        permissions.setPermissionExtensions(effectivePermissions, sessionPermissionMemory);
    }
}
