package com.pilot.server.multi;

import static com.pilot.server.multi.SubagentPolicySupport.normalizeOwnedPaths;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator.WriteGuard;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.tool.WorkspaceToolFactory;

/**
 * 统一的单会话子代理运行时门面：协调持久化子会话派生/续跑、Git Worktree 隔离与三方合入、
 * 前后台并发调度、实时纠偏与操控台就地审批，内部职责分别委托给 {@code SubagentService*} 协作者。
 */
@Component
public class SubagentService {

    public static final int MAX_SUBAGENT_DEPTH = 3; // 子 Agent 允许的最大嵌套派生深度（主 Agent 为第 0 层）
    static final String READ_ISOLATION_PROMPT =
        PromptLibrary.standard().render("subagent/isolation-read", Map.of()).strip();
    static final String VERIFY_ISOLATION_PROMPT =
        PromptLibrary.standard().render("subagent/isolation-verify", Map.of()).strip();
    static final String WRITE_ISOLATION_PROMPT =
        PromptLibrary.standard().render("subagent/isolation-write", Map.of()).strip();

    private final ConcurrentMap<String, LiveAgent> liveAgents = new ConcurrentHashMap<>(); // 当前在途子代理注册表（与 registry 共享以兼容运行态观测）
    private final SubagentServiceRegistry registry; // 在途状态、并发槽位、取消信号与共享写锁注册表
    private final SubagentServiceHooks hooks; // SubagentStart / SubagentStop 钩子协作者
    private final SubagentServiceWorktrees worktrees; // Git Worktree 生命周期与三方合入协作者
    private final SubagentServiceRuntimeBuilder runtimeBuilder; // 子代理工具、E2E、嵌套派生与审批装配器
    private final SubagentServiceRunner runner; // 子循环启动与执行引擎
    private final SubagentServiceLifecycle lifecycle; // 派生、续跑、关闭与会话级联清理协作者
    private final SubagentServiceConsole console; // 聚合等待、列表详情查询与操控台审批协作者
    private volatile SwarmBoardService swarmBoard; // 可选蜂群消息板服务

    Function<Path, Hooks> hooksLoader = Hooks::load; // 测试接缝：独立调用时覆盖工作区钩子加载器
    ExecutionBackends.Selection hookExecutionOverride; // 测试接缝：独立调用时覆盖钩子执行后端

    @Autowired
    public SubagentService(SessionService sessions, ConversationRepository conversations, JdbcSubagentStore store,
        WorkspaceToolFactory toolFactory, ObjectProvider<GitWorktrees> worktrees) {
        this(sessions, conversations, store, toolFactory, worktrees == null ? null : worktrees.getIfAvailable());
    }

    /** 启动、等待和结束子任务都查同一份运行记录，控制台才看得到最新进度。 */
    public SubagentService(SessionService sessions, ConversationRepository conversations, JdbcSubagentStore store,
        WorkspaceToolFactory toolFactory, GitWorktrees worktrees) {
        JdbcSubagentStore checkedStore = Checks.isNotNull(store, "store 不能为空");
        WorkspaceToolFactory checkedTools = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        // 先备好共用的运行记录和工作树管理，任务执行和结束清理都要用到。
        this.registry = new SubagentServiceRegistry(checkedStore, this.liveAgents);
        this.hooks = new SubagentServiceHooks(checkedTools, () -> this.hooksLoader, () -> this.hookExecutionOverride);
        this.worktrees = new SubagentServiceWorktrees(sessions, checkedStore, checkedTools, this.registry, worktrees);
        // 消息板可能稍后才注入，各处使用时再取当前实例。
        SubagentServiceSettlement settlement =
            new SubagentServiceSettlement(checkedStore, this.registry, this.worktrees, this.hooks, this::swarmBoard);
        this.runtimeBuilder =
            new SubagentServiceRuntimeBuilder(this, conversations, checkedTools, this::swarmBoard);
        this.runner = new SubagentServiceRunner(conversations, checkedStore, checkedTools, this.registry,
            this.worktrees, this.hooks, settlement, this.runtimeBuilder, this::swarmBoard);
        this.lifecycle = new SubagentServiceLifecycle(sessions, conversations, checkedStore, this.registry,
            this.worktrees, this.runner, this::swarmBoard);
        this.console =
            new SubagentServiceConsole(conversations, checkedStore, this.registry, this.worktrees, this::swarmBoard);
    }

    @Autowired(required = false)
    public void setWorktrees(GitWorktrees worktrees) {
        this.worktrees.setWorktrees(worktrees);
    }

    /** 消息板启用后，谁被点名就给谁正在运行的任务捎一条提醒。 */
    @Autowired(required = false)
    public void setSwarmBoard(SwarmBoardService swarmBoard) {
        this.swarmBoard = swarmBoard;
        if (swarmBoard != null) {
            swarmBoard.addPostListener(
                (rootId, msg) -> notifySwarmMentions(rootId, msg.sender(), msg.mentions(), msg.content()));
        }
    }

    @Autowired(required = false)
    public void setEffectivePermissions(EffectivePermissionResolver effectivePermissions) {
        this.runtimeBuilder.setEffectivePermissions(effectivePermissions);
    }

    @Autowired(required = false)
    public void setCommandTasks(CommandTaskManager commandTasks) {
        this.runtimeBuilder.setCommandTasks(commandTasks);
    }

    @Autowired(required = false)
    public void setServiceHarness(ServiceHarness serviceHarness) {
        this.runtimeBuilder.setServiceHarness(serviceHarness);
    }

    @Autowired(required = false)
    public void setHookTrustStore(HookTrustStore hookTrustStore) {
        this.hooks.setHookTrustStore(hookTrustStore);
    }

    /** 子代理命令登记表在 Worktree 交回/删除前用于判断是否仍有后台命令。 */
    public CommandTaskManager commandTasks() {
        return runtimeBuilder.commandTasks();
    }

    public SwarmBoardService swarmBoard() {
        return swarmBoard;
    }

    /** 查询同父会话下持久化子代理的模式（read / write），供 SpawnAgentTool.readOnly 预检 resume_agent_id。 */
    public String findMode(String parentSessionId, String rawAgentId) {
        return lifecycle.findMode(parentSessionId, rawAgentId);
    }

    /** 允许用户直接向正在后台运行的子代理发送实时纠偏指令（steering），不阻塞请求线程。 */
    public boolean steerLiveAgent(String parentSessionId, String rawAgentId, String rawMessage) {
        return registry.steerLiveAgent(parentSessionId, rawAgentId, rawMessage);
    }

    /** 注册根会话协调者通知回调，使蜂群消息板中的 @coordinator / @all 可实时路由回主运行协调者。 */
    public void registerCoordinator(String rootSessionId, String rootRunId, Consumer<String> notifier) {
        registry.registerCoordinator(rootSessionId, rootRunId, notifier);
    }

    /** 当蜂群消息板出现 @mention 时实时通知同根会话下的活跃子代理及协调者（按 agentId、displayName 或 @coordinator 匹配）。 */
    public int notifySwarmMentions(String rootSessionId, String sender, List<String> mentions, String content) {
        return registry.notifySwarmMentions(rootSessionId, sender, mentions, content);
    }

    /** 应用退出时先停子任务，再关掉为验收临时创建的服务管理器。 */
    @PreDestroy
    void shutdown() {
        registry.shutdown();
        runtimeBuilder.closeFallbackHarness();
    }

    /** 派生新子代理（或兼容 resumeAgentId 续跑已有子代理）。 */
    public ToolResult spawn(RunContext ctx, SpawnRequest req) {
        return lifecycle.spawn(ctx, req);
    }

    /** 向已有子代理发消息：运行中投递实时纠偏，空闲/已完成则恢复持久化子会话与原 Worktree 继续执行。 */
    public ToolResult sendMessage(RunContext ctx, String rawAgentId, String rawMessage, boolean wait) {
        return lifecycle.sendMessage(ctx, rawAgentId, rawMessage, wait);
    }

    /** 等待一个或多个后台子代理完成并汇总返回。 */
    public ToolResult waitAgents(RunContext ctx, List<String> requestedIds, int timeoutSeconds, boolean waitAny) {
        return console.waitAgents(ctx, requestedIds, timeoutSeconds, waitAny);
    }

    /** 停止运行中的子代理或关闭空闲子代理；可选择是否同时丢弃其未合入的 Worktree 分支。 */
    public ToolResult closeAgent(String parentSessionId, String rawAgentId, boolean discardWorktree) {
        return lifecycle.closeAgent(parentSessionId, rawAgentId, discardWorktree);
    }

    /** 父 run 结束/取消前清理该 run 遗留的在途后台子代理（含 :pipeline 子代理作用域），避免在父锁释放后继续写工作区。 */
    public void cancelRunAgents(String parentRunId) {
        registry.cancelRunAgents(parentRunId);
    }

    /** 删除父会话时联动中止并清理全部直接与嵌套子代理元数据（子会话本身由 SessionCleanupService 级联删除）。 */
    public void deleteByParentSession(String parentSessionId) {
        lifecycle.deleteByParentSession(parentSessionId);
    }

    /** 列出父会话下的全部子代理（持久化 + 实时运行状态）。 */
    public List<SubagentSummary> list(String parentSessionId) {
        return console.list(parentSessionId);
    }

    /** 查询单个子代理的完整详情（含真实子会话对话历史与实时 Worktree Diff 预览）。 */
    public Optional<SubagentDetail> detail(String parentSessionId, String agentId) {
        return console.detail(parentSessionId, agentId, true);
    }

    /** 查询单个子代理详情（支持 full=true 返回全部轮次无截断对话与每条工具调用，并携带待审批列表与当前步骤摘要）。 */
    public Optional<SubagentDetail> detail(String parentSessionId, String agentId, boolean full) {
        return console.detail(parentSessionId, agentId, full);
    }

    /** 就地批准或拒绝指定子代理挂起中的待审批工具调用，委托底层 ApprovalBroker 唤醒阻塞线程并清理状态。 */
    public ApprovalResolution resolveApproval(String parentSessionId, String rawAgentId, String rawCallId,
        boolean approved, String reason) {
        return console.resolveApproval(parentSessionId, rawAgentId, rawCallId, approved, reason);
    }

    /** 把子代理独立 Worktree 分支的改动三方合入主工作区（受 GitWorktrees + RunRegistry 锁保护）。 */
    public MergeResult mergeWorktree(String parentSessionId, String agentId, boolean allowConflicts,
        boolean deleteBranch) {
        return mergeWorktree(parentSessionId, agentId, allowConflicts, deleteBranch, null);
    }

    /** 把子代理独立 Worktree 分支的改动三方合入主工作区；parentRunId 非空时允许重入父运行写锁。 */
    public MergeResult mergeWorktree(String parentSessionId, String agentId, boolean allowConflicts,
        boolean deleteBranch, String parentRunId) {
        return mergeWorktree(parentSessionId, agentId, allowConflicts, deleteBranch, parentRunId, null, null);
    }

    /** 工具合入时额外带上看过的版本和父任务信息，避免把新变化直接合进去。 */
    MergeResult mergeWorktree(String parentSessionId, String agentId, boolean allowConflicts, boolean deleteBranch,
        String parentRunId, String expectedRevision, RunContext ctx) {
        return worktrees.mergeWorktree(parentSessionId, agentId, allowConflicts, deleteBranch, parentRunId,
            expectedRevision, ctx);
    }

    /** 丢弃子代理独立 Worktree 与临时分支。 */
    public SubagentSummary discardWorktree(String parentSessionId, String agentId) {
        return console.toSummary(worktrees.discardWorktree(parentSessionId, agentId));
    }

    static PermissionGate scopedPermissionGate(PermissionGate base, AgentScope scope, String roleName) {
        return SubagentPolicySupport.scopedPermissionGate(base, scope, roleName, false);
    }

    static PermissionGate scopedPermissionGate(PermissionGate base, AgentScope scope, String roleName,
        boolean allowNestedSpawn) {
        return SubagentPolicySupport.scopedPermissionGate(base, scope, roleName, allowNestedSpawn);
    }

    static ReadGuard readGuardOf(ToolRegistry registry) {
        return SubagentPolicySupport.readGuardOf(registry);
    }

    static void wireContextShrinkListener(AgentLoop loop, ToolRegistry tools) {
        SubagentPolicySupport.wireContextShrinkListener(loop, tools);
    }

    static PermissionGate backgroundAutoDenyGate(PermissionGate base) {
        return SubagentPolicySupport.backgroundAutoDenyGate(base);
    }

    static void recordToolStep(List<String> recentSteps, AtomicInteger counter, SessionEvent event) {
        SubagentServiceSettlement.recordToolStep(recentSteps, counter, event);
    }

    static String formatCompletedProgress(List<String> recentSteps, int totalSteps, List<String> changedFiles,
        List<String> checks) {
        return SubagentServiceSettlement.formatCompletedProgress(recentSteps, totalSteps, changedFiles, checks);
    }

    static String recoveryBlock(RecoveryInfo info, String worktreeBranch, String nextAction) {
        return SubagentServiceSettlement.recoveryBlock(info, worktreeBranch, nextAction);
    }

    /** 子 Agent 嵌套深度、根会话归属、工作流写门禁、后台完成通知与 E2E 运行时配置。 */
    public record Nesting(int depth, int maxDepth, Consumer<String> parentNotifier, String rootSessionId,
        BooleanSupplier writesAllowed, boolean swarmActive, SubagentE2eSupport e2eSupport) {
        public static final Nesting ROOT =
            new Nesting(0, MAX_SUBAGENT_DEPTH, null, "", () -> true, false, SubagentE2eSupport.NONE);

        public Nesting(int depth, int maxDepth, Consumer<String> parentNotifier) {
            this(depth, maxDepth, parentNotifier, "", () -> true, false, SubagentE2eSupport.NONE);
        }

        public Nesting(int depth, int maxDepth, Consumer<String> parentNotifier, String rootSessionId,
            BooleanSupplier writesAllowed, boolean swarmActive) {
            this(depth, maxDepth, parentNotifier, rootSessionId, writesAllowed, swarmActive, SubagentE2eSupport.NONE);
        }

        /** 根任务从第零层算起，外部指定的深度上限也不能超过系统限制。 */
        public Nesting {
            depth = Math.max(0, depth);
            maxDepth = maxDepth <= 0 ? MAX_SUBAGENT_DEPTH : Math.min(maxDepth, MAX_SUBAGENT_DEPTH);
            rootSessionId = rootSessionId == null ? "" : rootSessionId.strip();
            writesAllowed = writesAllowed == null ? () -> true : writesAllowed;
            e2eSupport = e2eSupport == null ? SubagentE2eSupport.NONE : e2eSupport;
        }

        public static Nesting root(Consumer<String> parentNotifier) {
            return new Nesting(0, MAX_SUBAGENT_DEPTH, parentNotifier, "", () -> true, false, SubagentE2eSupport.NONE);
        }

        public static Nesting root(Consumer<String> parentNotifier, String rootSessionId, BooleanSupplier writesAllowed,
            boolean swarmActive) {
            return new Nesting(0, MAX_SUBAGENT_DEPTH, parentNotifier, rootSessionId, writesAllowed, swarmActive,
                SubagentE2eSupport.NONE);
        }

        public Nesting withE2eSupport(SubagentE2eSupport support) {
            return new Nesting(depth, maxDepth, parentNotifier, rootSessionId, writesAllowed, swarmActive, support);
        }

        /** 再往下派活只增加一级深度，仍沿用根会话的消息板和写入审批。 */
        public Nesting child(Consumer<String> childParentNotifier, String fallbackRootSessionId) {
            String effectiveRoot = rootSessionId.isEmpty() ? fallbackRootSessionId : rootSessionId;
            return new Nesting(depth + 1, maxDepth, childParentNotifier, effectiveRoot, writesAllowed, swarmActive,
                e2eSupport);
        }

        public Nesting child(Consumer<String> childParentNotifier) {
            return child(childParentNotifier, rootSessionId);
        }

        public String effectiveRootSessionId(String parentSessionId) {
            return rootSessionId.isEmpty() ? parentSessionId : rootSessionId;
        }

        public boolean canSpawnMore() {
            return depth < maxDepth;
        }
    }

    /** 一次父 run 期间传给子代理运行时的只读上下文快照。 */
    public record RunContext(String parentSessionId, String parentRunId, String workspace, List<Path> extraRoots,
        boolean planMode, ModelClient defaultClient, Map<String, ModelClient> alternateModels,
        Supplier<String> childRoute, Function<String, ModelClient> routedModels, ToolRegistry parentTools,
        PermissionGate permissionGate, ApprovalBroker approvals, AgentLoop.Config parentConfig,
        Supplier<List<Message>> parentHistory, Consumer<SessionEvent> events, BooleanSupplier parentCancelled,
        SpawnAgentTool.UsageSink usageSink, AgentProfileCatalog profiles, SpawnAgentTool.Budget budget,
        WriteGuard writeGuard, Nesting nesting, Thread parentWorkerThread, Supplier<AgentLoop> parentLoop) {
        public RunContext {
            // 缺省构造总是发生在父运行线程上；嵌套上下文会显式续传父运行线程
            parentWorkerThread = parentWorkerThread == null ? Thread.currentThread() : parentWorkerThread;
            // 把父任务交来的目录和模型表复制一份，后面并发使用时互不影响。
            extraRoots = Copies.list(extraRoots);
            alternateModels = Copies.map(alternateModels);
            childRoute = childRoute == null ? () -> "" : childRoute;
            routedModels = routedModels == null ? name -> null : routedModels;
            parentHistory = parentHistory == null ? List::of : parentHistory;
            events = events == null ? ignored -> {
            } : events;
            parentCancelled = parentCancelled == null ? () -> false : parentCancelled;
            usageSink = usageSink == null ? SpawnAgentTool.UsageSink.none() : usageSink;
            profiles = profiles == null ? AgentProfileCatalog.EMPTY : profiles;
            budget = budget == null ? SpawnAgentTool.Budget.DEFAULT : budget;
            nesting = nesting == null ? Nesting.ROOT : nesting;
            parentLoop = parentLoop == null ? () -> null : parentLoop;
        }

        public RunContext(String parentSessionId, String parentRunId, String workspace, List<Path> extraRoots,
            boolean planMode, ModelClient defaultClient, Map<String, ModelClient> alternateModels,
            Supplier<String> childRoute, Function<String, ModelClient> routedModels, ToolRegistry parentTools,
            PermissionGate permissionGate, ApprovalBroker approvals, AgentLoop.Config parentConfig,
            Supplier<List<Message>> parentHistory, Consumer<SessionEvent> events, BooleanSupplier parentCancelled,
            SpawnAgentTool.UsageSink usageSink, AgentProfileCatalog profiles, SpawnAgentTool.Budget budget,
            WriteGuard writeGuard, Nesting nesting, Thread parentWorkerThread) {
            this(parentSessionId, parentRunId, workspace, extraRoots, planMode, defaultClient, alternateModels,
                childRoute, routedModels, parentTools, permissionGate, approvals, parentConfig, parentHistory, events,
                parentCancelled, usageSink, profiles, budget, writeGuard, nesting, parentWorkerThread, () -> null);
        }

        public RunContext(String parentSessionId, String parentRunId, String workspace, List<Path> extraRoots,
            boolean planMode, ModelClient defaultClient, Map<String, ModelClient> alternateModels,
            Supplier<String> childRoute, Function<String, ModelClient> routedModels, ToolRegistry parentTools,
            PermissionGate permissionGate, ApprovalBroker approvals, AgentLoop.Config parentConfig,
            Supplier<List<Message>> parentHistory, Consumer<SessionEvent> events, BooleanSupplier parentCancelled,
            SpawnAgentTool.UsageSink usageSink, AgentProfileCatalog profiles, SpawnAgentTool.Budget budget,
            WriteGuard writeGuard) {
            this(parentSessionId, parentRunId, workspace, extraRoots, planMode, defaultClient, alternateModels,
                childRoute, routedModels, parentTools, permissionGate, approvals, parentConfig, parentHistory, events,
                parentCancelled, usageSink, profiles, budget, writeGuard, Nesting.ROOT, null, () -> null);
        }

        public RunContext(String parentSessionId, String parentRunId, String workspace, List<Path> extraRoots,
            boolean planMode, ModelClient defaultClient, Map<String, ModelClient> alternateModels,
            Supplier<String> childRoute, Function<String, ModelClient> routedModels, ToolRegistry parentTools,
            PermissionGate permissionGate, ApprovalBroker approvals, AgentLoop.Config parentConfig,
            Supplier<List<Message>> parentHistory, Consumer<SessionEvent> events, BooleanSupplier parentCancelled,
            SpawnAgentTool.UsageSink usageSink, AgentProfileCatalog profiles, SpawnAgentTool.Budget budget,
            WriteGuard writeGuard, Nesting nesting) {
            this(parentSessionId, parentRunId, workspace, extraRoots, planMode, defaultClient, alternateModels,
                childRoute, routedModels, parentTools, permissionGate, approvals, parentConfig, parentHistory, events,
                parentCancelled, usageSink, profiles, budget, writeGuard, nesting, null, () -> null);
        }

        public RunContext(String parentSessionId, String parentRunId, String workspace, List<Path> extraRoots,
            boolean planMode, ModelClient defaultClient, Map<String, ModelClient> alternateModels,
            Supplier<String> childRoute, Function<String, ModelClient> routedModels, ToolRegistry parentTools,
            PermissionGate permissionGate, ApprovalBroker approvals, AgentLoop.Config parentConfig,
            Supplier<List<Message>> parentHistory, Consumer<SessionEvent> events, BooleanSupplier parentCancelled,
            SpawnAgentTool.UsageSink usageSink, AgentProfileCatalog profiles, SpawnAgentTool.Budget budget) {
            this(parentSessionId, parentRunId, workspace, extraRoots, planMode, defaultClient, alternateModels,
                childRoute, routedModels, parentTools, permissionGate, approvals, parentConfig, parentHistory, events,
                parentCancelled, usageSink, profiles, budget, null, Nesting.ROOT, null, () -> null);
        }

        /** 非隔离写入子代理在主工作区落盘：无论前后台都挂到父 run 的撤销快照作用域。 */
        String snapshotRunId() {
            return parentRunId;
        }
    }

    public record SpawnRequest(String task, String agent, String name, String mode, String isolation,
        boolean background, String forkTurns, String resumeAgentId, String model, List<String> ownedPaths) {
        public SpawnRequest {
            ownedPaths = normalizeOwnedPaths(ownedPaths);
        }

        public SpawnRequest(String task, String agent, String name, String mode, String isolation, boolean background,
            String forkTurns, String resumeAgentId, String model) {
            this(task, agent, name, mode, isolation, background, forkTurns, resumeAgentId, model, List.of());
        }
    }

    /** 单个子代理当前挂起等待人工确认的工具审批项。 */
    public record PendingSubagentApproval(String callId, String toolName, String argsSummary, String safetyTier,
        String reversibilityNote, String requestedAt) {
        public PendingSubagentApproval {
            callId = SubagentSupport.text(callId);
            toolName = SubagentSupport.text(toolName);
            argsSummary = Copies.text(argsSummary);
            safetyTier = SubagentSupport.text(safetyTier);
            reversibilityNote = Copies.text(reversibilityNote);
            requestedAt = SubagentSupport.text(requestedAt);
        }
    }

    /** 就地审批处理结果。 */
    public record ApprovalResolution(String callId, boolean resolved, SubagentSummary agent) {
    }

    public record SubagentSummary(String agentId, String parentSessionId, String childSessionId, String name,
        String role, String mode, String isolation, String workspace, String worktreePath, String worktreeBranch,
        String task, String status, String stopReason, String summary, List<String> changedFiles, List<String> checks,
        boolean background, boolean live, boolean hasUnmergedWorktree, String createdAt, String updatedAt,
        String finishedAt, List<String> ownedPaths, List<PendingSubagentApproval> pendingApprovals,
        int pendingApprovalCount, String currentStep) {
        /** 待审批数从这次返回的列表算，避免界面上的数字和实际条目对不上。 */
        public SubagentSummary {
            pendingApprovals = Copies.list(pendingApprovals);
            pendingApprovalCount = pendingApprovals.size();
            currentStep = Copies.text(currentStep);
        }
    }

    public record SubagentDetail(SubagentSummary agent, List<Message> messages, GitWorktrees.Preview worktreePreview,
        List<PendingSubagentApproval> pendingApprovals, int pendingApprovalCount, String currentStep) {
        public SubagentDetail {
            messages = Copies.list(messages);
            pendingApprovals = Copies.list(pendingApprovals);
            pendingApprovalCount = pendingApprovals.size();
            currentStep = Copies.text(currentStep);
        }

        public SubagentDetail(SubagentSummary agent, List<Message> messages, GitWorktrees.Preview worktreePreview) {
            this(agent, messages, worktreePreview, agent == null ? List.of() : agent.pendingApprovals(),
                agent == null ? 0 : agent.pendingApprovalCount(), agent == null ? "" : agent.currentStep());
        }
    }

    public record MergeResult(String agentId, String base, int files, String note, boolean threeWay,
        List<String> conflictedFiles, String worktreeBranch, boolean cleaned, List<String> mergedFiles) {
        public MergeResult(String agentId, String base, int files, String note, boolean threeWay,
            List<String> conflictedFiles, String worktreeBranch, boolean cleaned) {
            this(agentId, base, files, note, threeWay, conflictedFiles, worktreeBranch, cleaned, List.of());
        }
    }

    record RecoveryInfo(String agentId, String status, String stopReason, List<String> changedFiles,
        List<String> checks, String completedProgress) {
    }
}
