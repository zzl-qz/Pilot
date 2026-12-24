package com.pilot.server.multi;

import static com.pilot.server.multi.SubagentLiveState.emit;
import static com.pilot.server.multi.SubagentPolicySupport.backgroundAutoDenyGate;
import static com.pilot.server.multi.SubagentPolicySupport.buildChildConfig;
import static com.pilot.server.multi.SubagentPolicySupport.buildScope;
import static com.pilot.server.multi.SubagentPolicySupport.resolveMaxSteps;
import static com.pilot.server.multi.SubagentPolicySupport.scopedPermissionGate;
import static com.pilot.server.multi.SubagentPolicySupport.wireContextShrinkListener;
import static com.pilot.server.multi.SubagentPolicySupport.withoutRecursion;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.PendingApproval;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ManageServiceTool;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.verify.RunE2eSpecTool;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.PathValidator.WriteGuard;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.SubagentLiveState.ExecutionPlan;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.multi.SubagentLiveState.RunSession;
import com.pilot.server.multi.SubagentService.RunContext;
import com.pilot.server.multi.SubagentServiceSettlement.ExecutionState;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.Getter;

/**
 * 子代理运行态装配器：负责按策略组装子代理隔离工具表、E2E 受管服务与测试工具、蜂群消息板工具、
 * 嵌套派生工具集、命名空间审批代理、事件回调以及受限 {@link AgentLoop} 实例。
 */
class SubagentServiceRuntimeBuilder {

    private final SubagentService facade; // 门面引用（供嵌套子代理工具回指运行时）
    private final ConversationRepository conversations; // 可选对话历史仓储（供嵌套上下文读取父历史）
    private final WorkspaceToolFactory toolFactory; // 工作区作用域工具工厂
    private final Supplier<SwarmBoardService> swarmBoardProvider; // 动态读取可选蜂群消息板

    private volatile EffectivePermissionResolver effectivePermissions; // 可选会话生效权限解析器
    private volatile CommandTaskManager commandTasks; // 子代理命令登记表（用于 worktree 退出前检测残留命令）
    private volatile ServiceHarness serviceHarness; // 可选共享受管服务引擎
    private volatile ServiceHarness fallbackServiceHarness; // 仅注入 commandTasks 时的兜底受管服务引擎

    SubagentServiceRuntimeBuilder(SubagentService facade, ConversationRepository conversations,
        WorkspaceToolFactory toolFactory, Supplier<SwarmBoardService> swarmBoardProvider) {
        this.facade = Checks.isNotNull(facade, "facade 不能为空");
        this.conversations = conversations;
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.swarmBoardProvider = Checks.isNotNull(swarmBoardProvider, "swarmBoardProvider 不能为空");
    }

    void setEffectivePermissions(EffectivePermissionResolver effectivePermissions) {
        this.effectivePermissions = effectivePermissions;
    }

    void setCommandTasks(CommandTaskManager commandTasks) {
        this.commandTasks = commandTasks;
    }

    CommandTaskManager commandTasks() {
        return commandTasks;
    }

    void setServiceHarness(ServiceHarness serviceHarness) {
        this.serviceHarness = serviceHarness;
    }

    /** 只关这里临时创建的管理器，共用的服务由提供方负责关闭。 */
    void closeFallbackHarness() {
        ServiceHarness fallback;
        synchronized (this) {
            fallback = this.fallbackServiceHarness;
            this.fallbackServiceHarness = null;
        }
        if (fallback != null) {
            fallback.close();
        }
    }

    /** 按实际分配的目录和角色权限准备一轮执行环境，同时接上父任务的取消和审批。 */
    ChildRuntime prepare(RunContext ctx, RunSession runSession, ExecutionPlan plan, LiveAgent live,
        ExecutionState state) {
        int childDepth = ctx.nesting().depth() + 1;
        boolean allowNestedSpawn = childDepth < ctx.nesting().maxDepth();
        AgentScope effectiveScope = buildScope(plan.mode(), plan.profile(), plan.ownedPaths());
        // 独立工作树不继承父任务额外开放的目录，只有直接写主工作区才共用父任务的写入检查。
        boolean isolatedSnapshots = !"write".equals(plan.mode()) || plan.worktreePath() != null;
        List<Path> childExtraRoots = plan.worktreePath() != null ? List.of() : ctx.extraRoots();
        WriteGuard childWriteGuard =
            plan.worktreePath() == null && "write".equals(plan.mode()) ? ctx.writeGuard() : null;
        // 沙箱跟随根会话，命令要执行时再取最新设置。
        String rootSessionId = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
        BooleanSupplier sandboxEnabled = () -> effectivePermissions != null
            ? effectivePermissions.resolve(rootSessionId).sandboxEnabled() : OsSandbox.isSandboxEnabled();
        Supplier<SandboxMode> sandboxMode = () -> effectivePermissions != null
            ? effectivePermissions.resolve(rootSessionId).sandboxMode() : OsSandbox.currentMode();

        // 先去掉能递归派活的工具，再按本轮权限加回验收、协作等能力。
        ToolRegistry childTools =
            withoutRecursion(ctx.parentTools(), scopedChildTools(plan, ctx, new ChildToolScope(state.getFinalWorkspace(),
                effectiveScope, childExtraRoots, isolatedSnapshots, childWriteGuard, sandboxEnabled)));
        state.setChildTools(childTools);
        registerChildE2eTools(ctx, plan, state,
            new ChildE2eBinding(childTools, effectiveScope, childExtraRoots, sandboxEnabled, sandboxMode));

        registerSwarmBoardTool(ctx, plan, childTools, rootSessionId);

        PermissionGate baseChildGate =
            scopedPermissionGate(ctx.permissionGate(), effectiveScope, plan.role(), allowNestedSpawn);
        // 主会话存在 ApprovalBroker 时，前后台子代理均支持按 agentId 归组的可挂起审批；无 broker 的后台模式自动拒绝
        boolean hasBroker = ctx.approvals() != null;
        PermissionGate childGate =
            plan.background() && !hasBroker ? backgroundAutoDenyGate(baseChildGate) : baseChildGate;
        ApprovalBroker childApprovals =
            hasBroker ? trackSubagentApprovals(ctx.approvals(), plan.agentId(), live) : ApprovalBroker.denyAll();
        live.configureApprovals(childApprovals, hasBroker);

        // 本轮有自己的步数限制，模型请求还要计入父任务下所有子代理的总额。
        int effectiveMaxSteps = resolveMaxSteps(plan.profile(), ctx.budget());
        AgentLoop.Config childConfig = buildChildConfig(ctx.parentConfig(), effectiveMaxSteps, plan, effectiveScope,
            childDepth, ctx.nesting().maxDepth(), hasBroker);
        BooleanSupplier childCancelled = () -> live.cancelled.get() || ctx.parentCancelled().getAsBoolean();
        ModelClient bounded = SubagentSupport.boundedClient(plan.client(), effectiveMaxSteps + 1,
            "子代理已达到独立模型请求上限 " + (effectiveMaxSteps + 1) + "，返回已有证据给父代理收尾。", runSession.runRequests,
            ctx.budget().maxRequestsPerRun(),
            "本轮所有子代理累计模型请求已达到 " + ctx.budget().maxRequestsPerRun() + "，请由父代理合并已有证据并收尾。", ctx.usageSink());
        Consumer<SessionEvent> childSink = event -> handleChildEvent(ctx, runSession, live, state, event);
        // 只有还没达到最大深度才开放下一层的派发和管理工具。
        if (allowNestedSpawn) {
            ChildToolBindings bindings =
                new ChildToolBindings(childTools, childGate, childApprovals, childConfig, childSink, childCancelled);
            registerNestedSubagentTools(ctx, plan, live, state, bindings, rootSessionId);
        }
        // 把取消息和确认结束都交给同一个运行对象，避免刚收到追加指令就退出。
        AgentLoop loop =
            new AgentLoop(bounded, childTools, childGate, childApprovals, childConfig, childCancelled::getAsBoolean)
                .withExecutionPolicy(state.getArtifacts()).withPendingMessages(live.steeringQueue::poll)
                .withCompletionClaim(live::claimCompletion);
        wireContextShrinkListener(loop, childTools);
        return new ChildRuntime(loop, childSink, childCancelled, isolatedSnapshots, rootSessionId);
    }

    /** 命令登记到子代理 agentId 下便于 worktree 退出前检查；共享主工作区写入则沿用父会话登记。 */
    private ToolRegistry scopedChildTools(ExecutionPlan plan, RunContext ctx, ChildToolScope scope) {
        boolean sharedMainWorkspace = plan.worktreePath() == null && "write".equals(plan.mode());
        String commandSession =
            sharedMainWorkspace ? ctx.nesting().effectiveRootSessionId(ctx.parentSessionId()) : plan.agentId();
        toolFactory.useCommandRegistration(commandTasks, commandSession);
        try {
            return toolFactory.scopedLocalRegistryFor(scope.getWorkspace(), scope.getView(), scope.getExtraRoots(),
                scope.isIsolatedSnapshots(), scope.getWriteGuard(), scope.getSandboxEnabled());
        } finally {
            toolFactory.useCommandRegistration(null, null);
        }
    }

    /** 同一棵会话树共用根会话的消息板，发消息时用子代理自己的编号署名。 */
    private void registerSwarmBoardTool(RunContext ctx, ExecutionPlan plan, ToolRegistry childTools,
        String rootSessionId) {
        SwarmBoardService swarmBoard = swarmBoardProvider.get();
        if (swarmBoard == null) return;
        boolean swarmOn = ctx.nesting().swarmActive() || swarmBoard.hasActivity(rootSessionId);
        childTools.register(new SwarmBoardTool(swarmBoard, rootSessionId, plan.agentId()));
        if (swarmOn) childTools.enable(List.of(ToolNames.SWARM_BOARD));
    }

    /** 启动本地服务和运行验收可以单独授权，但都必须使用子代理实际分到的目录。 */
    private void registerChildE2eTools(RunContext ctx, ExecutionPlan plan, ExecutionState state,
        ChildE2eBinding binding) {
        if (ctx.planMode() || !binding.getScope().writable()) return;
        boolean allowService = SubagentPolicySupport.allowsE2eTool(binding.getScope(), ToolNames.MANAGE_SERVICE);
        boolean allowSpec = SubagentPolicySupport.allowsE2eTool(binding.getScope(), ToolNames.RUN_E2E_SPEC);
        if (!allowService && !allowSpec) return;
        // 同一个子代理可以多次续跑，每一次单独编号，结束时才能只回收这轮的服务。
        String serviceSessionId = !plan.childSessionId().isEmpty() ? plan.childSessionId() : plan.agentId();
        String parentRun =
            ctx.parentRunId() == null || ctx.parentRunId().isBlank() ? "subrun" : ctx.parentRunId().strip();
        String subagentRunId = parentRun + ":" + plan.agentId() + ":" + UUID.randomUUID().toString().substring(0, 8);
        Path childRoot = toolFactory.resolve(state.getFinalWorkspace());
        PathValidator childPaths = new PathValidator(childRoot, binding.getExtraRoots(), binding.getScope());
        registerManageServiceTool(ctx, state, binding, allowService, serviceSessionId, subagentRunId, childPaths);
        registerE2eSpecTool(ctx, binding, allowSpec, serviceSessionId, subagentRunId, childRoot, childPaths);
    }

    /** 注册前记下由谁管理本轮服务，任务结束时还要用同一组编号找到它们。 */
    private void registerManageServiceTool(RunContext ctx, ExecutionState state, ChildE2eBinding binding,
        boolean allowService, String serviceSessionId, String subagentRunId, PathValidator childPaths) {
        if (!allowService || binding.getTools().find(ToolNames.MANAGE_SERVICE).isPresent()) return;
        ServiceHarness harness = resolveServiceHarness(ctx);
        if (harness == null) return;
        state.setActiveServiceHarness(harness);
        state.setServiceSessionId(serviceSessionId);
        state.setSubagentRunId(subagentRunId);
        binding.getTools()
            .register(new ManageServiceTool(harness, childPaths, serviceSessionId).withRunId(subagentRunId)
                .withSandboxEnabled(binding.getSandboxEnabled()).withSandboxMode(binding.getSandboxMode()));
    }

    /** 验收命令和普通工具共用子代理的目录限制与沙箱设置。 */
    private void registerE2eSpecTool(RunContext ctx, ChildE2eBinding binding, boolean allowSpec,
        String serviceSessionId, String subagentRunId, Path childRoot, PathValidator childPaths) {
        if (!allowSpec) return;
        if (binding.getTools().find(ToolNames.RUN_E2E_SPEC).isEmpty()) {
            E2eSpecRunner runner = SubagentE2eSupport.createRunner(ctx.nesting().e2eSupport(), commandTasks,
                new SubagentE2eSupport.RunnerRequest(serviceSessionId, subagentRunId, childPaths,
                    binding.getSandboxEnabled(), binding.getSandboxMode()));
            binding.getTools().register(new RunE2eSpecTool(childRoot, serviceSessionId, runner));
        }
        // 主会话默认延迟加载 run_e2e_spec，显式授权的非只读子代理首轮直接可见
        binding.getTools().enable(List.of(ToolNames.RUN_E2E_SPEC));
    }

    /** 优先沿用本次验收指定的服务管理器，其次用应用提供的实例。 */
    private ServiceHarness resolveServiceHarness(RunContext ctx) {
        SubagentE2eSupport support = ctx == null ? null : ctx.nesting().e2eSupport();
        if (support != null && support.serviceHarness() != null) {
            return support.serviceHarness();
        }
        ServiceHarness injected = this.serviceHarness;
        if (injected != null) {
            return injected;
        }
        // 两者都没有时，至少得有命令任务管理器才能自行启动服务。
        CommandTaskManager tasks = this.commandTasks;
        if (tasks == null) {
            return null;
        }
        ServiceHarness fallback = this.fallbackServiceHarness;
        if (fallback != null) {
            return fallback;
        }
        // 并发子任务可能同时走到这里，拿锁后再检查一次，避免各建一份。
        synchronized (this) {
            if (this.fallbackServiceHarness == null) {
                this.fallbackServiceHarness = new ServiceHarness(tasks);
            }
            return this.fallbackServiceHarness;
        }
    }

    /** 让本层子代理充当下一层的父会话，仍受原来的读写权限和总预算约束。 */
    private void registerNestedSubagentTools(RunContext ctx, ExecutionPlan plan, LiveAgent live, ExecutionState state,
        ChildToolBindings bindings, String rootSessionId) {
        List<Path> childExtraRoots = plan.worktreePath() != null ? List.of() : ctx.extraRoots();
        WriteGuard childWriteGuard =
            plan.worktreePath() == null && "write".equals(plan.mode()) ? ctx.writeGuard() : null;
        // 以当前子会话的历史和目录为起点，下一层的完成提醒也发回当前子代理。
        RunContext nestedCtx = new RunContext(plan.childSessionId(), ctx.parentRunId(), state.getFinalWorkspace(),
            childExtraRoots, ctx.planMode() || !"write".equals(plan.mode()), plan.client(), ctx.alternateModels(),
            ctx.childRoute(), ctx.routedModels(), bindings.getTools(), bindings.getGate(), bindings.getApprovals(),
            bindings.getConfig(), () -> loadPriorMessages(plan.childSessionId()), bindings.getSink(),
            bindings.getCancelled(), ctx.usageSink(), ctx.profiles(), ctx.budget(), childWriteGuard,
            ctx.nesting().child(notice -> live.offerSteering(Message.user(notice)), rootSessionId),
            ctx.parentWorkerThread(), ctx.parentLoop());
        SpawnAgentTool nestedSpawn = new SpawnAgentTool(plan.client(), bindings.getTools(), bindings.getGate(),
            bindings.getApprovals(), bindings.getConfig(), () -> loadPriorMessages(plan.childSessionId()),
            bindings.getSink(), bindings.getCancelled(), ctx.usageSink(), ctx.profiles(), ctx.budget())
                .withRuntime(facade, nestedCtx);
        // 这里只开放派发、等待和关闭，子代理不能借此接管父会话的其他操作。
        bindings.getTools().register(nestedSpawn);
        bindings.getTools().register(new WaitAgentsTool(facade, nestedCtx));
        bindings.getTools().register(new CloseAgentTool(facade, plan.childSessionId()));
        bindings.getTools().enable(List.of(ToolNames.SPAWN_AGENT, ToolNames.WAIT_AGENTS, ToolNames.CLOSE_AGENT));
    }

    private List<Message> loadPriorMessages(String childSessionId) {
        if (conversations == null || childSessionId == null || childSessionId.isBlank()) {
            return List.of();
        }
        return conversations.load(childSessionId);
    }

    /** 对外转发子代理事件前，先更新控制台当前步骤和待审批列表。 */
    private static void handleChildEvent(RunContext ctx, RunSession runSession, LiveAgent live, ExecutionState state,
        SessionEvent event) {
        if (event instanceof ToolStarted started) {
            String summary = SubagentSupport.stepSummary(started);
            live.currentStep = summary;
            state.recordToolStep(summary);
        } else if (event instanceof ApprovalRequired req) {
            // 只有接上父会话审批的请求才会在控制台挂起等待处理。
            if (live.forwardApprovals) {
                live.recordPendingApproval(SubagentSupport.enrichApprovalRequired(req, live.agentId));
            }
        } else if (event instanceof ApprovalResolved res) {
            if (live.forwardApprovals) {
                live.removePendingApproval(SubagentSupport.namespaceCallId(live.agentId, res.callId()), res.decision());
            }
        } else if (event instanceof ToolCompleted) {
            live.onToolCompleted();
        } else if (event instanceof RunCompleted) {
            live.currentStep = "收尾汇总中";
        }
        // 多个子代理同时上报时，把事件按顺序送入父任务的事件流。
        emit(runSession, e -> SubagentSupport.forwardChildEvent(ctx.events(), e, live.agentId, state.getCompletion(),
            live.forwardApprovals), event);
    }

    /** 让子代理共用父任务的审批入口，同时记下本轮还在等待的请求，取消时能逐个唤醒。 */
    private static ApprovalBroker trackSubagentApprovals(ApprovalBroker parentApprovals, String agentId,
        LiveAgent live) {
        ApprovalBroker namespaced = SubagentSupport.namespacedApprovals(parentApprovals, agentId);
        return new ApprovalBroker() {
            @Override
            public CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary,
                Map<String, Object> args) {
                return registerTracked("", callId, toolName, argsSummary, args, false);
            }

            @Override
            public CompletableFuture<Boolean> register(String sessionId, String callId, String toolName,
                String argsSummary, Map<String, Object> args) {
                return registerTracked(sessionId, callId, toolName, argsSummary, args, true);
            }

            private CompletableFuture<Boolean> registerTracked(String sessionId, String callId, String toolName,
                String argsSummary, Map<String, Object> args, boolean withSession) {
                if (live.cancelled.get()) {
                    return CompletableFuture.completedFuture(false);
                }
                // 交给父任务的调用编号和本地登记的编号要一致，避免不同子代理互相覆盖。
                String namespacedCallId = SubagentSupport.namespaceCallId(agentId, callId);
                CompletableFuture<Boolean> future =
                    withSession ? namespaced.register(sessionId, callId, toolName, argsSummary, args)
                        : namespaced.register(callId, toolName, argsSummary, args);
                live.pendingFutures.put(namespacedCallId, future);
                future.whenComplete((approved, error) -> live.pendingFutures.remove(namespacedCallId, future));
                // 登记过程中也可能恰好收到取消，再查一次以免漏掉刚加入的审批。
                if (live.cancelled.get()) {
                    namespaced.resolve(callId, false, "子代理已中止");
                    future.complete(false);
                }
                return future;
            }

            @Override
            public boolean resolve(String callId, boolean approved) {
                return namespaced.resolve(callId, approved);
            }

            @Override
            public boolean resolve(String callId, boolean approved, String reason) {
                return namespaced.resolve(callId, approved, reason);
            }

            @Override
            public String takeRejectionReason(String callId) {
                return namespaced.takeRejectionReason(callId);
            }

            @Override
            public List<PendingApproval> pending() {
                return namespaced.pending();
            }

            @Override
            public Optional<PendingApproval> find(String callId) {
                return namespaced.find(callId);
            }
        };
    }

    @Getter
    private static class ChildToolScope {

        private final String workspace; // 子代理工作区目录
        private final AgentScope view; // 生效权限与路径作用域
        private final List<Path> extraRoots; // 允许访问的附加只读目录
        private final boolean isolatedSnapshots; // 是否隔离父运行快照记录
        private final WriteGuard writeGuard; // 主工作区写前路径守卫
        private final BooleanSupplier sandboxEnabled; // 是否启用 OS 命令沙箱

        private ChildToolScope(String workspace, AgentScope view, List<Path> extraRoots, boolean isolatedSnapshots,
            WriteGuard writeGuard, BooleanSupplier sandboxEnabled) {
            this.workspace = workspace;
            this.view = view;
            this.extraRoots = extraRoots;
            this.isolatedSnapshots = isolatedSnapshots;
            this.writeGuard = writeGuard;
            this.sandboxEnabled = sandboxEnabled;
        }
    }

    @Getter
    private static class ChildToolBindings {

        private final ToolRegistry tools; // 子代理工具注册表
        private final PermissionGate gate; // 子代理权限门
        private final ApprovalBroker approvals; // 子代理命名空间审批代理
        private final AgentLoop.Config config; // 子代理循环配置
        private final Consumer<SessionEvent> sink; // 子代理事件出口
        private final BooleanSupplier cancelled; // 子代理取消信号

        private ChildToolBindings(ToolRegistry tools, PermissionGate gate, ApprovalBroker approvals,
            AgentLoop.Config config, Consumer<SessionEvent> sink, BooleanSupplier cancelled) {
            this.tools = tools;
            this.gate = gate;
            this.approvals = approvals;
            this.config = config;
            this.sink = sink;
            this.cancelled = cancelled;
        }
    }

    @Getter
    private static class ChildE2eBinding {

        private final ToolRegistry tools; // 子代理工具注册表
        private final AgentScope scope; // 子代理权限作用域
        private final List<Path> extraRoots; // 附加目录白名单
        private final BooleanSupplier sandboxEnabled; // 沙箱开关读取器
        private final Supplier<SandboxMode> sandboxMode; // 沙箱模式读取器

        private ChildE2eBinding(ToolRegistry tools, AgentScope scope, List<Path> extraRoots,
            BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
            this.tools = tools;
            this.scope = scope;
            this.extraRoots = extraRoots;
            this.sandboxEnabled = sandboxEnabled;
            this.sandboxMode = sandboxMode;
        }
    }

    @Getter
    static class ChildRuntime {

        private final AgentLoop loop; // 子代理循环实例
        private final Consumer<SessionEvent> childSink; // 子代理事件回调
        private final BooleanSupplier cancelled; // 子代理取消状态判断
        private final boolean isolatedSnapshots; // 是否隔离父撤销快照
        private final String rootSessionId; // 归属根会话 ID

        ChildRuntime(AgentLoop loop, Consumer<SessionEvent> childSink, BooleanSupplier cancelled,
            boolean isolatedSnapshots, String rootSessionId) {
            this.loop = loop;
            this.childSink = childSink;
            this.cancelled = cancelled;
            this.isolatedSnapshots = isolatedSnapshots;
            this.rootSessionId = rootSessionId;
        }
    }
}
