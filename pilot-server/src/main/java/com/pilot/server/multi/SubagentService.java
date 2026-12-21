package com.pilot.server.multi;

import static com.pilot.server.multi.SubagentLiveState.acquireDepthSlot;
import static com.pilot.server.multi.SubagentLiveState.awaitOne;
import static com.pilot.server.multi.SubagentLiveState.awaitQuietly;
import static com.pilot.server.multi.SubagentLiveState.emit;
import static com.pilot.server.multi.SubagentPolicySupport.abbreviate;
import static com.pilot.server.multi.SubagentPolicySupport.agentLine;
import static com.pilot.server.multi.SubagentPolicySupport.buildBackgroundCompletionNotice;
import static com.pilot.server.multi.SubagentPolicySupport.buildChildConfig;
import static com.pilot.server.multi.SubagentPolicySupport.buildPrompt;
import static com.pilot.server.multi.SubagentPolicySupport.buildScope;
import static com.pilot.server.multi.SubagentPolicySupport.isRecoverableNonWorktreeError;
import static com.pilot.server.multi.SubagentPolicySupport.normalizeOwnedPaths;
import static com.pilot.server.multi.SubagentPolicySupport.resolveMaxSteps;
import static com.pilot.server.multi.SubagentPolicySupport.resultManifest;
import static com.pilot.server.multi.SubagentPolicySupport.withoutRecursion;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.PendingApproval;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.multi.profile.AgentProfile;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ManageServiceTool;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.verify.RunE2eSpecTool;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.PathValidator.WriteGuard;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.multi.JdbcSubagentStore.SubagentRecord;
import com.pilot.server.multi.SubagentLiveState.ExecutionPlan;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.multi.SubagentLiveState.RunSession;
import com.pilot.server.multi.SubagentLiveState.SlotCancelledException;
import com.pilot.server.multi.SubagentLiveState.SubagentOutcome;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.extern.slf4j.Slf4j;

/**
 * 统一的单会话子代理运行时（对标 Claude Code / Codex / OpenCode / Cursor）。
 *
 * <p>核心原则：
 * <ul>
 *   <li>每个子代理对应一条真实的持久化子 {@link Session}（{@code parentSessionId} 指向父会话），
 *       对话历史落盘在 {@code conversations}，跨轮可 {@code send_agent_message} 续跑，父会话删除自动级联清理；</li>
 *   <li>只读调研（{@code explorer}）、审查（{@code reviewer}）与验证（{@code verifier}）直接在当前目录跑，
 *       无 Docker 也能按 {@link AgentScope} 白名单执行测试命令；</li>
 *   <li>并发编码隔离走真实 {@link GitWorktrees} 命名分支（携带未提交基线、不泄漏 {@code extraRoots}）：
 *       无改动退出自动清理，有改动保留分支交回审阅并支持三方合入或丢弃，绝不静默污染主工作区；</li>
 *   <li>支持同轮同步并发、后台异步运行、运行中实时纠偏（steering）、聚合等待与精准中止。</li>
 * </ul>
 */
@Component
@Slf4j
public class SubagentService {
    static final String READ_ISOLATION_PROMPT =
        "[子代理隔离] 你是只读探索子代理。只完成派发的子任务，把精炼结论与精确文件行号证据交回父代理。不能改文件，不能创建 Goal，不能再派生子代理。";
    static final String VERIFY_ISOLATION_PROMPT =
        "[子代理隔离] 你是只读验证子代理。只读取代码并运行白名单内的构建、测试与诊断命令，如实汇报命令、退出码与关键输出。绝不修改业务源码，不能创建 Goal，不能再派生子代理。";
    static final String WRITE_ISOLATION_PROMPT =
        "[子代理隔离] 你是可写实现子代理。严格围绕派发目标修改代码并在当前目录运行必要的编译/测试验证，把改动摘要、文件清单与验证结果交回父代理。不能创建 Goal，不能再派生子代理，不要执行 git push。";

    private static final int MAX_WORKTREE_PREVIEW_CHARS = 4_000;
    /** 事件等待时用于兜底复检非中断父取消标志的最大切片时长（完成与 cancelRunAgents 立即事件唤醒，无轮询延迟）。 */
    private static final long WAIT_CANCEL_CHECK_MILLIS = 200L;
    private static final int MAX_RECENT_PROGRESS_STEPS = 5;

    private final SessionService sessions;
    private final ConversationRepository conversations;
    private final JdbcSubagentStore store;
    private final WorkspaceToolFactory toolFactory;
    /** 子代理命令登记表：worktree 交回/删除前据此判断子代理是否仍有后台命令在跑。 */
    private volatile CommandTaskManager commandTasks;
    /** 共享受管服务引擎：供非只读子代理运行 manage_service 并在退出时按子代理 runId 零泄漏回收。 */
    private volatile ServiceHarness serviceHarness;
    private volatile ServiceHarness fallbackServiceHarness;
    private final ExecutorService backgroundPool = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentMap<String, RunSession> runSessions = new ConcurrentHashMap<>();
    /** 按 (parentRunId, depth) 解耦只读（6 路）与写（4 路）并发槽位，避免重型写任务阻塞只读探索与核验。 */
    private final ConcurrentMap<String, ConcurrentMap<Integer, Semaphore>> readDepthSlots = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ConcurrentMap<Integer, Semaphore>> writeDepthSlots = new ConcurrentHashMap<>();
    /** 父 run 级取消事件信号：cancelRunAgents / shutdown 时立即完成，驱动 wait_agents 零延迟唤醒。 */
    private final ConcurrentMap<String, CompletableFuture<Void>> runCancelSignals = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, LiveAgent> liveAgents = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CoordinatorBinding> coordinatorNotifiers = new ConcurrentHashMap<>();
    /** 非隔离写子代理同会话写锁表：支持声明互不重叠 owned_paths 的子代理安全并行，未声明或路径重叠时严格互斥（绝不阻塞防死锁）。 */
    private final Object sharedWriterLock = new Object();
    private final Map<String, List<ActiveWriter>> activeSharedWriters = new LinkedHashMap<>();
    private GitWorktrees worktrees;
    private SwarmBoardService swarmBoard;
    private EffectivePermissionResolver effectivePermissions;
    private HookTrustStore hookTrustStore;
    /** 测试接缝：独立调用 SubagentService 时覆盖工作区钩子加载器与执行后端。 */
    Function<Path, Hooks> hooksLoader = Hooks::load;
    ExecutionBackends.Selection hookExecutionOverride;

    @Autowired
    public SubagentService(SessionService sessions, ConversationRepository conversations, JdbcSubagentStore store,
        WorkspaceToolFactory toolFactory, ObjectProvider<GitWorktrees> worktrees) {
        this(sessions, conversations, store, toolFactory, worktrees == null ? null : worktrees.getIfAvailable());
    }

    public SubagentService(SessionService sessions, ConversationRepository conversations, JdbcSubagentStore store,
        WorkspaceToolFactory toolFactory, GitWorktrees worktrees) {
        this.sessions = sessions;
        this.conversations = conversations;
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.toolFactory = Objects.requireNonNull(toolFactory, "toolFactory must not be null");
        this.worktrees = worktrees;
    }

    @Autowired(required = false)
    public void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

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
        this.effectivePermissions = effectivePermissions;
    }

    @Autowired(required = false)
    public void setCommandTasks(CommandTaskManager commandTasks) {
        this.commandTasks = commandTasks;
    }

    @Autowired(required = false)
    public void setServiceHarness(ServiceHarness serviceHarness) {
        this.serviceHarness = serviceHarness;
    }

    private ServiceHarness resolveServiceHarness(RunContext ctx) {
        SubagentE2eSupport support = ctx == null ? null : ctx.nesting().e2eSupport();
        if (support != null && support.serviceHarness() != null) {
            return support.serviceHarness();
        }
        ServiceHarness injected = this.serviceHarness;
        if (injected != null) {
            return injected;
        }
        CommandTaskManager tasks = this.commandTasks;
        if (tasks == null) {
            return null;
        }
        ServiceHarness fallback = this.fallbackServiceHarness;
        if (fallback != null) {
            return fallback;
        }
        synchronized (this) {
            if (this.fallbackServiceHarness == null) {
                this.fallbackServiceHarness = new ServiceHarness(tasks);
            }
            return this.fallbackServiceHarness;
        }
    }

    @Autowired(required = false)
    public void setHookTrustStore(HookTrustStore hookTrustStore) {
        this.hookTrustStore = hookTrustStore;
    }

    /** 子代理命令登记表在 Worktree 交回/删除前用于判断是否仍有后台命令。 */
    public CommandTaskManager commandTasks() {
        return commandTasks;
    }

    public SwarmBoardService swarmBoard() {
        return swarmBoard;
    }

    /** 查询同父会话下持久化子代理的模式（read / write），供 SpawnAgentTool.readOnly 预检 resume_agent_id。 */
    public String findMode(String parentSessionId, String rawAgentId) {
        String agentId = SubagentSupport.text(rawAgentId);
        if (agentId.isEmpty() || parentSessionId == null || parentSessionId.isBlank()) {
            return "";
        }
        SubagentRecord record = store.find(agentId).orElse(null);
        if (record == null || !parentSessionId.equals(record.parentSessionId())) {
            return "";
        }
        return SubagentSupport.text(record.mode()).toLowerCase(Locale.ROOT);
    }

    /** 允许用户直接向正在后台运行的子代理发送实时纠偏指令（steering），不阻塞请求线程。 */
    public boolean steerLiveAgent(String parentSessionId, String rawAgentId, String rawMessage) {
        String agentId = SubagentSupport.text(rawAgentId);
        String message = SubagentSupport.text(rawMessage);
        if (agentId.isEmpty() || message.isEmpty()) {
            return false;
        }
        LiveAgent live = liveAgents.get(agentId);
        if (live == null || !live.parentSessionId.equals(parentSessionId) || live.completion.isDone()) {
            return false;
        }
        // 与循环收口抢同一把锁：已经收口的轮次不再接受纠偏，由调用方引导用户重发而不默默丢弃。
        return live.offerSteering(Message.user("[用户实时指示] " + message));
    }

    /** 注册根会话协调者通知回调，使蜂群消息板中的 @coordinator / @all 可实时路由回主运行协调者。 */
    public void registerCoordinator(String rootSessionId, String rootRunId, Consumer<String> notifier) {
        if (rootSessionId == null || rootSessionId.isBlank() || notifier == null) {
            return;
        }
        coordinatorNotifiers.put(rootSessionId, new CoordinatorBinding(rootRunId == null ? "" : rootRunId, notifier));
    }

    /** 当蜂群消息板出现 @mention 时实时通知同根会话下的活跃子代理及协调者（按 agentId、displayName 或 @coordinator 匹配）。 */
    public int notifySwarmMentions(String rootSessionId, String sender, List<String> mentions, String content) {
        if (rootSessionId == null || rootSessionId.isBlank() || mentions == null || mentions.isEmpty()
            || content == null || content.isBlank()) {
            return 0;
        }
        String cleanSender = sender == null ? "" : sender.strip();
        String notice = "[蜂群消息板 @" + cleanSender + "] " + content.strip();
        int delivered = 0;
        for (LiveAgent live : liveAgents.values()) {
            if (live.completion.isDone() || !rootSessionId.equals(live.rootSessionId)
                || isSameSender(cleanSender, live.agentId, live.displayName)) {
                continue;
            }
            if (matchesMention(mentions, live.agentId, live.displayName)) {
                // 走与 sendMessage 同一条投递入口：循环已收口就不再计为已送达。
                if (live.offerSteering(Message.user(notice))) {
                    delivered++;
                }
            }
        }
        if (!"coordinator".equalsIgnoreCase(cleanSender) && matchesCoordinatorMention(mentions)) {
            CoordinatorBinding coordinator = coordinatorNotifiers.get(rootSessionId);
            if (coordinator != null) {
                try {
                    coordinator.notifier().accept(notice);
                    delivered++;
                } catch (RuntimeException e) {
                    log.debug("蜂群消息板通知协调者失败 rootSession={}: {}", rootSessionId, e.getMessage());
                }
            }
        }
        return delivered;
    }

    private static boolean isSameSender(String sender, String agentId, String displayName) {
        if (sender.isEmpty()) {
            return false;
        }
        return sender.equalsIgnoreCase(agentId) || (!displayName.isBlank() && sender.equalsIgnoreCase(displayName));
    }

    private static boolean matchesCoordinatorMention(List<String> mentions) {
        for (String mention : mentions) {
            if (mention == null || mention.isBlank()) {
                continue;
            }
            String norm = mention.strip().toLowerCase(Locale.ROOT);
            if ("coordinator".equals(norm) || "all".equals(norm)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesMention(List<String> mentions, String agentId, String displayName) {
        for (String mention : mentions) {
            if (mention == null || mention.isBlank()) {
                continue;
            }
            String norm = mention.strip().toLowerCase(Locale.ROOT);
            if ("all".equals(norm) || norm.equals(agentId.toLowerCase(Locale.ROOT))
                || (!displayName.isBlank() && norm.equals(displayName.toLowerCase(Locale.ROOT)))) {
                return true;
            }
        }
        return false;
    }

    @PreDestroy
    void shutdown() {
        for (CompletableFuture<Void> signal : runCancelSignals.values()) {
            signal.complete(null);
        }
        runCancelSignals.clear();
        for (LiveAgent live : liveAgents.values()) {
            live.cancel();
        }
        readDepthSlots.clear();
        writeDepthSlots.clear();
        backgroundPool.shutdownNow();
        ServiceHarness fallback;
        synchronized (this) {
            fallback = this.fallbackServiceHarness;
            this.fallbackServiceHarness = null;
        }
        if (fallback != null) {
            fallback.close();
        }
    }

    public static final int MAX_SUBAGENT_DEPTH = 3;

    /** 子 Agent 嵌套深度、根会话归属、工作流写门禁、后台完成通知与 E2E 运行时配置（主 Agent 为第 0 层，最多允许 3 层嵌套派生）。 */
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
            // 缺省的紧凑构造总是发生在父运行线程上；嵌套上下文会显式续传父运行线程。
            parentWorkerThread = parentWorkerThread == null ? Thread.currentThread() : parentWorkerThread;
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

    /** 派生新子代理（或兼容 resumeAgentId 续跑已有子代理）。 */
    public ToolResult spawn(RunContext ctx, SpawnRequest req) {
        String task = req == null ? "" : SubagentSupport.text(req.task());
        if (task.isBlank()) {
            return ToolResult.text("ERROR: task 不能为空");
        }
        String resumeId = SubagentSupport.text(req.resumeAgentId());
        if (!resumeId.isEmpty()) {
            return sendMessage(ctx, resumeId, task, !req.background());
        }
        if (!ctx.nesting().canSpawnMore()) {
            return ToolResult.text("ERROR: 已达到子 Agent 最大派生深度上限（" + ctx.nesting().maxDepth() + " 层），禁止继续递归派生。");
        }

        String agentName = SubagentSupport.text(req.agent());
        AgentProfile profile = null;
        if (!agentName.isEmpty()) {
            profile = ctx.profiles().find(agentName).orElse(null);
            if (profile == null) {
                String available = ctx.profiles().nameListText();
                return ToolResult
                    .text("ERROR: 引用的代理 " + agentName + " 不存在（可用：" + (available.isEmpty() ? "无" : available) + "）");
            }
        }

        String explicitMode = SubagentSupport.text(req.mode()).toLowerCase(Locale.ROOT);
        if (!explicitMode.isEmpty() && !"read".equals(explicitMode) && !"write".equals(explicitMode)) {
            return ToolResult.text("ERROR: mode 只支持 read 或 write，收到：" + explicitMode);
        }
        String mode =
            !explicitMode.isEmpty() ? explicitMode : (profile != null && profile.writable() ? "write" : "read");
        if (profile != null && !profile.writable() && "write".equals(mode)) {
            return ToolResult.text("ERROR: 代理 " + agentName + " 配置为只读（writable=false），禁止以 write 模式运行");
        }
        if (ctx.planMode() && "write".equals(mode)) {
            return ToolResult.text("ERROR: 当前处于只读 Plan 模式，禁止派生可写子代理");
        }
        if ("write".equals(mode) && !ctx.nesting().writesAllowed().getAsBoolean()) {
            return ToolResult.text("ERROR: [工作流硬门禁] 当前尚未通过编码前计划审批，禁止派生可写子代理。");
        }

        String explicitIsolation = SubagentSupport.text(req.isolation()).toLowerCase(Locale.ROOT);
        if (!explicitIsolation.isEmpty() && !"none".equals(explicitIsolation)
            && !"worktree".equals(explicitIsolation)) {
            return ToolResult.text("ERROR: isolation 只支持 none 或 worktree，收到：" + explicitIsolation);
        }
        String isolation = "read".equals(mode) ? "none" : (!explicitIsolation.isEmpty() ? explicitIsolation
            : (profile != null && profile.wantsWorktree() ? "worktree" : "none"));

        ModelSelection modelSelection =
            resolveModel(ctx, SubagentSupport.text(req.model()), profile == null ? "" : profile.model());
        if (modelSelection.error() != null) {
            return ToolResult.text("ERROR: " + modelSelection.error());
        }

        RunSession runSession = sessionFor(ctx.parentRunId());
        int spawnCount = runSession.runSpawns.incrementAndGet();
        if (spawnCount > ctx.budget().maxSpawnsPerRun()) {
            runSession.runSpawns.decrementAndGet();
            return ToolResult.text(
                "ERROR: 本轮子代理派生次数已达到 " + ctx.budget().maxSpawnsPerRun() + " 次；请先汇总已有子代理结论或复用于 send_agent_message。");
        }

        String agentId = "agent_" + UUID.randomUUID().toString().substring(0, 8);
        List<String> ownedPaths = req.ownedPaths();
        Path worktreePath = null;
        String worktreeBranch = "";
        String downgradeNote = "";
        boolean sharedWriterAcquired = false;
        if ("write".equals(mode) && "worktree".equals(isolation)) {
            Path base = toolFactory.resolve(ctx.workspace());
            if (worktrees == null || !worktrees.isGitRepository(base)) {
                isolation = "none";
                downgradeNote = "当前目录不是 Git 仓库，已自动降级为主工作区安全写入模式（受快照与路径范围保护）。";
            } else {
                try {
                    GitWorktrees.Created created =
                        worktrees.create(base, "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
                    worktreePath = Path.of(created.path());
                    worktreeBranch = created.worktreeBranch();
                } catch (RuntimeException failure) {
                    String reason = failure.getMessage() == null ? "无法创建独立 Worktree" : failure.getMessage();
                    if (isRecoverableNonWorktreeError(reason)) {
                        isolation = "none";
                        downgradeNote = "当前仓库暂无法创建 Worktree（" + reason + "），已自动降级为主工作区安全写入模式。";
                    } else {
                        runSession.runSpawns.decrementAndGet();
                        return ToolResult.text("ERROR: " + reason + "。未修改父工作区。");
                    }
                }
            }
        }
        if ("write".equals(mode) && "none".equals(isolation)) {
            String lockRoot = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
            String conflict = acquireSharedWriter(lockRoot, agentId, ownedPaths);
            if (conflict != null) {
                runSession.runSpawns.decrementAndGet();
                return ToolResult.text("ERROR: " + conflict);
            }
            sharedWriterAcquired = true;
        }

        String displayName = SubagentSupport.text(req.name()).isEmpty() ? agentName : SubagentSupport.text(req.name());
        String childWorkspace = worktreePath != null ? worktreePath.toString() : ctx.workspace();
        String childSessionId = createChildSession(ctx, displayName, task, childWorkspace,
            "all".equals(SubagentSupport.text(req.forkTurns())));
        String now = Instant.now().toString();
        SubagentRecord initial = new SubagentRecord(agentId, ctx.parentSessionId(), childSessionId, ctx.parentRunId(),
            displayName, agentName, mode, isolation, childWorkspace,
            worktreePath == null ? "" : worktreePath.toString(), worktreeBranch, task, "running", "", "", List.of(),
            List.of(), req.background(), now, now, null, ownedPaths);
        store.save(initial);

        ExecutionPlan plan = new ExecutionPlan(agentId, childSessionId, displayName, agentName, profile, mode,
            isolation, worktreePath, worktreeBranch, task, false, req.background(), sharedWriterAcquired,
            modelSelection.client(), initial, ownedPaths, downgradeNote);
        return launch(ctx, runSession, plan);
    }

    /**
     * 向已有子代理发消息：
     * - 正在后台运行：投递实时纠偏消息（steering）到其执行队列；
     * - 空闲/已完成：恢复持久化子会话与原 Worktree 继续执行。
     */
    public ToolResult sendMessage(RunContext ctx, String rawAgentId, String rawMessage, boolean wait) {
        String agentId = SubagentSupport.text(rawAgentId);
        String message = SubagentSupport.text(rawMessage);
        if (agentId.isEmpty()) {
            return ToolResult.text("ERROR: agent_id 不能为空");
        }
        if (message.isEmpty()) {
            return ToolResult.text("ERROR: message 不能为空");
        }
        LiveAgent live = liveAgents.get(agentId);
        if (live != null && live.parentSessionId.equals(ctx.parentSessionId())) {
            // 投递与「循环收口占位」抢同一把锁：要么这条纠偏一定被本轮 poll 到，要么返回 false 走下面的恢复分支。
            if (!live.completion.isDone() && live.offerSteering(Message.user(message))) {
                if (!wait) {
                    return ToolResult.text("已向运行中的子代理 " + agentId + " 发送实时纠偏消息，将在下一步生效。可继续推进或调用 wait_agents 等待结果。");
                }
                SubagentOutcome outcome = awaitOne(live, ctx.parentCancelled(), 300);
                if (outcome == null) {
                    return ToolResult.text("ERROR: 等待子代理 " + agentId + " 响应超时或父运行已取消。");
                }
                return outcome.toolResult();
            }
            // 循环已收口但任务还没彻底退出：等它落盘收尾，再按下面的持久化恢复分支真正执行这条消息，不静默丢弃。
            awaitQuietly(live, 30_000L);
        }

        SubagentRecord existing = store.find(agentId).orElse(null);
        if (existing == null || !existing.parentSessionId().equals(ctx.parentSessionId())) {
            return ToolResult.text("ERROR: 没有找到属于当前会话的子代理 " + agentId + availableAgentsHint(ctx.parentSessionId()));
        }
        if (ctx.planMode() && "write".equals(existing.mode())) {
            return ToolResult.text("ERROR: 当前处于只读 Plan 模式，无法恢复可写子代理 " + agentId);
        }
        if ("write".equals(existing.mode()) && !ctx.nesting().writesAllowed().getAsBoolean()) {
            return ToolResult.text("ERROR: [工作流硬门禁] 当前尚未通过编码前计划审批，无法恢复可写子代理 " + agentId);
        }

        AgentProfile profile = existing.role().isEmpty() ? null : ctx.profiles().find(existing.role()).orElse(null);
        ModelSelection modelSelection = resolveModel(ctx, "", profile == null ? "" : profile.model());
        if (modelSelection.error() != null) {
            return ToolResult.text("ERROR: " + modelSelection.error());
        }

        Path worktreePath = null;
        String worktreeBranch = existing.worktreeBranch();
        String effectiveIsolation = existing.isolation();
        String downgradeNote = "";
        boolean sharedWriterAcquired = false;
        if ("write".equals(existing.mode()) && "worktree".equals(effectiveIsolation)) {
            if (!existing.worktreePath().isEmpty() && Files.isDirectory(Path.of(existing.worktreePath()))) {
                worktreePath = Path.of(existing.worktreePath());
            } else {
                Path base = toolFactory.resolve(ctx.workspace());
                if (worktrees == null || !worktrees.isGitRepository(base)) {
                    effectiveIsolation = "none";
                    worktreeBranch = "";
                    downgradeNote = "当前目录不是 Git 仓库，续跑已自动降级为主工作区安全写入模式。";
                } else {
                    try {
                        GitWorktrees.Created created =
                            worktrees.create(base, "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
                        worktreePath = Path.of(created.path());
                        worktreeBranch = created.worktreeBranch();
                        if (sessions != null && !existing.childSessionId().isEmpty()) {
                            sessions.moveToWorkspace(existing.childSessionId(), worktreePath.toString());
                        }
                    } catch (RuntimeException failure) {
                        return ToolResult.text("ERROR: 无法重建 Worktree：" + failure.getMessage());
                    }
                }
            }
        }
        if ("write".equals(existing.mode()) && "none".equals(effectiveIsolation)) {
            String lockRoot = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
            String conflict = acquireSharedWriter(lockRoot, agentId, existing.ownedPaths());
            if (conflict != null) {
                return ToolResult.text("ERROR: " + conflict);
            }
            sharedWriterAcquired = true;
        }

        String effectiveWorkspace = worktreePath != null ? worktreePath.toString() : ctx.workspace();
        SubagentRecord updated = existing.withRunning(ctx.parentRunId(), message, effectiveWorkspace,
            worktreePath == null ? "" : worktreePath.toString(), worktreeBranch, !wait);
        store.save(updated);

        RunSession runSession = sessionFor(ctx.parentRunId());
        ExecutionPlan plan = new ExecutionPlan(agentId, existing.childSessionId(), existing.name(), existing.role(),
            profile, existing.mode(), effectiveIsolation, worktreePath, worktreeBranch, message, true, !wait,
            sharedWriterAcquired, modelSelection.client(), updated, existing.ownedPaths(), downgradeNote);
        return launch(ctx, runSession, plan);
    }

    /** 等待一个或多个后台子代理完成并汇总返回。 */
    public ToolResult waitAgents(RunContext ctx, List<String> requestedIds, int timeoutSeconds, boolean waitAny) {
        int clampedTimeout = timeoutSeconds <= 0 ? 120 : Math.min(timeoutSeconds, 600);
        List<String> targetIds = new ArrayList<>();
        if (requestedIds != null && !requestedIds.isEmpty()) {
            for (String raw : requestedIds) {
                String id = SubagentSupport.text(raw);
                if (!id.isEmpty() && !targetIds.contains(id)) {
                    targetIds.add(id);
                }
            }
        } else {
            for (LiveAgent live : liveAgents.values()) {
                if (ctx.parentSessionId().equals(live.parentSessionId) && !live.completion.isDone()) {
                    targetIds.add(live.agentId);
                }
            }
        }
        if (targetIds.isEmpty()) {
            return ToolResult.text("当前没有运行中的后台子代理。");
        }

        Map<String, LiveAgent> tracked = new LinkedHashMap<>();
        List<LiveAgent> activeTargets = new ArrayList<>();
        List<String> unknownIds = new ArrayList<>();
        for (String id : targetIds) {
            LiveAgent live = liveAgents.get(id);
            if (live != null && ctx.parentSessionId().equals(live.parentSessionId)) {
                tracked.put(id, live);
                if (!live.completion.isDone()) {
                    activeTargets.add(live);
                }
                continue;
            }
            Optional<SubagentRecord> stored =
                store.find(id).filter(record -> ctx.parentSessionId().equals(record.parentSessionId()));
            if (stored.isEmpty()) {
                unknownIds.add(id);
            }
        }
        if (!unknownIds.isEmpty() && unknownIds.size() == targetIds.size()) {
            return ToolResult
                .text("ERROR: 未找到以下子代理：" + String.join("、", unknownIds) + availableAgentsHint(ctx.parentSessionId()));
        }

        awaitActiveTargets(ctx, activeTargets, clampedTimeout, waitAny);

        StringBuilder report = new StringBuilder();
        StringBuilder indexSummary = new StringBuilder();
        RunSession runSession = sessionFor(ctx.parentRunId());
        LinkedHashSet<String> allChanged = new LinkedHashSet<>();
        LinkedHashSet<String> allChecks = new LinkedHashSet<>();
        int pendingCount = 0;
        for (String id : targetIds) {
            if (unknownIds.contains(id)) {
                indexSummary.append("- ").append(id).append(" [missing]\n");
                report.append("### ").append(id).append("（不存在）").append(availableAgentsHint(ctx.parentSessionId()))
                    .append("\n\n");
                continue;
            }
            LiveAgent live = tracked.getOrDefault(id, liveAgents.get(id));
            if (live != null && !live.completion.isDone()) {
                pendingCount++;
                indexSummary.append("- ").append(id).append(" [running]\n");
                report.append("### ").append(id)
                    .append("（仍在运行）\n- 状态：running（等待超时或提前返回，可稍后再次 wait_agents 或 close_agent）\n\n");
                continue;
            }
            if (live != null && live.completion.isDone()) {
                SubagentOutcome outcome = live.completion.getNow(null);
                if (outcome != null) {
                    allChanged.addAll(outcome.toolResult().changedPaths());
                    if (canForwardChecks(ctx, live.parentRunId, outcome.status())) {
                        allChecks.addAll(outcome.toolResult().checks());
                    }
                    appendAgentIndexLine(indexSummary, id, store.find(id).orElse(null), outcome.status(),
                        runSession.reviewedRevisions.get(id));
                    report.append("### ").append(id).append("（").append(outcome.status()).append("）\n")
                        .append(outcome.toolResult().text()).append("\n\n");
                    continue;
                }
            }
            SubagentRecord record = store.find(id).orElse(null);
            if (record != null) {
                boolean isolated = "worktree".equals(record.isolation()) || !record.worktreePath().isEmpty();
                if (!isolated) {
                    allChanged.addAll(record.changedFiles());
                    if (canForwardChecks(ctx, record.parentRunId(), record.status())) {
                        allChecks.addAll(record.checks());
                    }
                }
                report.append("### ").append(id).append("（").append(record.status()).append("）\n")
                    .append(record.summary().isBlank() ? "（无文本摘要）" : record.summary());
                if (!record.worktreeBranch().isEmpty()) {
                    GitWorktrees.Preview preview = loadWorktreePreview(record, id);
                    if (preview == null) {
                        report.append("\nworktree_branch: ").append(record.worktreeBranch())
                            .append("\n无法核实当前差异，请检查独立工作区后重新预览。");
                    } else {
                        report.append(worktreeReport(runSession, record, preview));
                    }
                }
                if (!"done".equals(record.status()) && !"running".equals(record.status())
                    && !record.summary().contains("<subagent_recovery>")) {
                    String progress = formatCompletedProgress(List.of(), 0, record.changedFiles(), record.checks());
                    report.append(recoveryBlock(
                        new RecoveryInfo(id, record.status(), record.stopReason(), record.changedFiles(),
                            record.checks(), progress),
                        record.worktreeBranch(), runtimeResumeHint(id)));
                }
                appendAgentIndexLine(indexSummary, id, record, record.status(), runSession.reviewedRevisions.get(id));
                report.append("\n\n");
            }
        }
        String header = pendingCount == 0 ? "已回收 " + targetIds.size() + " 个子代理结果：\n\n"
            : "子代理等待返回（仍有 " + pendingCount + " 个在运行）：\n\n";
        // 回收含 worktree 预览或并发多子代理时，将状态与 preview_revision 置顶，避免长 Diff 首尾截断导致合入校验丢失 revision。
        boolean showIndex =
            !indexSummary.isEmpty() && (targetIds.size() > 1 || indexSummary.indexOf("preview_revision=") >= 0);
        String summaryBlock = showIndex ? "子代理总览：\n" + indexSummary + "\n" : "";
        String boardSummary = swarmBoard == null ? ""
            : swarmBoard.summaryLine(ctx.nesting().effectiveRootSessionId(ctx.parentSessionId()));
        String footer = boardSummary.isEmpty() ? "" : "\n\n" + boardSummary;
        return new ToolResult(header + summaryBlock + report.toString().strip() + footer, List.copyOf(allChanged),
            List.copyOf(allChecks));
    }

    /** 基于 CompletableFuture.anyOf/allOf 与父取消信号事件驱动等待，消除 150ms 忙等轮询延迟。 */
    private void awaitActiveTargets(RunContext ctx, List<LiveAgent> activeTargets, int clampedTimeout,
        boolean waitAny) {
        if (activeTargets.isEmpty()) {
            return;
        }
        CompletableFuture<?>[] futures =
            activeTargets.stream().map(agent -> agent.completion).toArray(CompletableFuture[]::new);
        CompletableFuture<?> barrier = futures.length == 1 ? futures[0]
            : (waitAny ? CompletableFuture.anyOf(futures) : CompletableFuture.allOf(futures));
        CompletableFuture<Void> cancelSignal = cancelSignalFor(ctx.parentRunId());
        CompletableFuture<?> gate = CompletableFuture.anyOf(barrier, cancelSignal);
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(clampedTimeout);
        while (!barrier.isDone() && !cancelSignal.isDone()) {
            if (ctx.parentCancelled().getAsBoolean() || Thread.currentThread().isInterrupted()) {
                break;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            long sliceMillis = Math.max(1L, Math.min(TimeUnit.NANOSECONDS.toMillis(remainingNanos),
                WAIT_CANCEL_CHECK_MILLIS));
            try {
                gate.get(sliceMillis, TimeUnit.MILLISECONDS);
                break;
            } catch (TimeoutException timeout) {
                log.trace("wait_agents 切片到期，复检父取消标志与剩余超时");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException executionError) {
                log.debug("wait_agents 等待子代理完成捕获异常终态：{}", executionError.getMessage());
                break;
            }
        }
    }

    private static void appendAgentIndexLine(StringBuilder out, String agentId, SubagentRecord record, String status,
        String previewRevision) {
        out.append("- ").append(agentId);
        if (record != null && !record.name().isBlank()) {
            out.append(" (").append(record.name()).append(')');
        }
        out.append(" [").append(status).append(']');
        if (record != null && !record.changedFiles().isEmpty()) {
            out.append(" files=").append(record.changedFiles());
        }
        if (previewRevision != null && !previewRevision.isBlank()) {
            out.append(" preview_revision=").append(previewRevision);
        }
        out.append('\n');
    }

    /** 旧运行和未成功结束的检查仅保留在子代理历史，不能作为当前主工作区的验收证据。 */
    private static boolean canForwardChecks(RunContext ctx, String parentRunId, String status) {
        return "done".equals(status) && parentRunId != null && !parentRunId.isBlank()
            && parentRunId.equals(ctx.parentRunId());
    }

    /** 拼写错误或误传子代理 ID 时返回当前会话可用候选（优先活跃与最新记录），避免模型反复盲猜 agent_id。 */
    private String availableAgentsHint(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return "";
        }
        Map<String, String> candidates = new LinkedHashMap<>();
        for (LiveAgent live : liveAgents.values()) {
            if (parentSessionId.equals(live.parentSessionId)) {
                String state = live.completion.isDone() ? "done" : "running";
                String label = live.displayName == null || live.displayName.isBlank()
                    ? live.agentId + " [" + state + "]" : live.agentId + " (" + live.displayName + ", " + state + ")";
                candidates.put(live.agentId, label);
                if (candidates.size() >= 8) {
                    break;
                }
            }
        }
        List<SubagentRecord> stored = store.listByParentSession(parentSessionId);
        for (int i = stored.size() - 1; i >= 0 && candidates.size() < 8; i--) {
            SubagentRecord record = stored.get(i);
            candidates.computeIfAbsent(record.agentId(),
                ignored -> record.name().isBlank() ? record.agentId() + " [" + record.status() + "]"
                    : record.agentId() + " (" + record.name() + ", " + record.status() + ")");
        }
        if (candidates.isEmpty()) {
            return "";
        }
        return "；当前会话可用子代理：" + String.join("、", candidates.values());
    }

    /** 停止运行中的子代理或关闭空闲子代理；可选择是否同时丢弃其未合入的 Worktree 分支。 */
    public ToolResult closeAgent(String parentSessionId, String rawAgentId, boolean discardWorktree) {
        String agentId = SubagentSupport.text(rawAgentId);
        if (agentId.isEmpty()) {
            return ToolResult.text("ERROR: agent_id 不能为空");
        }
        SubagentRecord record = store.find(agentId).orElse(null);
        if (record == null || !record.parentSessionId().equals(parentSessionId)) {
            return ToolResult.text("ERROR: 没有找到属于当前会话的子代理 " + agentId + availableAgentsHint(parentSessionId));
        }

        LiveAgent live = liveAgents.get(agentId);
        boolean wasRunning = live != null && !live.completion.isDone();
        if (live != null) {
            live.cancel();
            awaitQuietly(live, 5_000L);
            if (!live.completion.isDone()) {
                return ToolResult.text("已请求中止子代理 " + agentId + "，仍在等待执行退出。独立工作区已保留，退出后可再次清理。");
            }
        }
        record = store.find(agentId).orElse(record);

        String worktreeNote = "";
        if (!record.worktreePath().isEmpty() && worktrees != null) {
            Path wt = Path.of(record.worktreePath());
            if (discardWorktree) {
                worktreeNote = removeWorktreeAndUpdateRecord(record, wt, "已丢弃 Worktree 分支 " + record.worktreeBranch());
            } else if (Files.isDirectory(wt)) {
                try {
                    GitWorktrees.Preview preview = worktrees.preview(wt);
                    if (preview.files().isEmpty()) {
                        worktreeNote = removeWorktreeAndUpdateRecord(record, wt, "Worktree 无改动已自动清理");
                    } else {
                        worktreeNote = "Worktree 分支 " + record.worktreeBranch() + " 包含 " + preview.files().size()
                            + " 个未合入改动已保留，供用户审阅后合入或丢弃。";
                    }
                } catch (RuntimeException e) {
                    worktreeNote = "保留 Worktree 目录：" + record.worktreePath();
                }
            }
        }
        if ("running".equals(record.status())) {
            SubagentRecord stopped = record.withFinished("stopped", "CANCELLED",
                record.summary().isBlank() ? "子代理已手动中止。" : record.summary(), record.changedFiles(), record.checks(),
                record.workspace(), record.worktreePath(), record.worktreeBranch());
            store.save(stopped);
            if (swarmBoard != null) {
                swarmBoard.releaseOwnedTasks(parentSessionId, agentId, "子代理 " + agentId + " 已手动关闭，任务已自动释放回 open");
            }
        }
        String prefix = wasRunning ? "已中止运行中的子代理 " + agentId : "已关闭子代理 " + agentId;
        return ToolResult.text(worktreeNote.isEmpty() ? prefix + "。" : prefix + "。" + worktreeNote);
    }

    /** 父 run 结束/取消前清理该 run 遗留的在途后台子代理（含 :pipeline 子代理作用域），避免在父锁释放后继续写工作区。 */
    public void cancelRunAgents(String parentRunId) {
        if (parentRunId == null || parentRunId.isBlank()) {
            return;
        }
        String pipelineRunId = parentRunId + ":pipeline";
        // 父 run 取消必须一次覆盖完整后代树：孙代/曾孙代子代理仍在同一个 run 名下，
        // 只取消直接子代理会让它们在父锁释放后继续写工作区。
        List<LiveAgent> direct = liveAgents.values().stream().filter(agent -> !agent.completion.isDone()
            && (parentRunId.equals(agent.parentRunId) || pipelineRunId.equals(agent.parentRunId))).toList();
        List<LiveAgent> all = new ArrayList<>(direct);
        // 孙代往往与直接子代理同属一个 parentRunId，子树遍历会再命中一次，去重避免重复 abort 与重复等待。
        for (LiveAgent descendant : liveSubtree(direct.stream().map(agent -> agent.childSessionId).toList())) {
            if (!all.contains(descendant)) {
                all.add(descendant);
            }
        }
        completeCancelSignal(parentRunId);
        completeCancelSignal(pipelineRunId);
        cancelLiveAgents(all, 5_000L);
        runSessions.remove(parentRunId);
        runSessions.remove(pipelineRunId);
        readDepthSlots.remove(parentRunId);
        readDepthSlots.remove(pipelineRunId);
        writeDepthSlots.remove(parentRunId);
        writeDepthSlots.remove(pipelineRunId);
        coordinatorNotifiers.entrySet().removeIf(entry -> parentRunId.equals(entry.getValue().rootRunId())
            || pipelineRunId.equals(entry.getValue().rootRunId()));
    }

    /** 删除父会话时联动中止并清理全部直接与嵌套子代理元数据（子会话本身由 SessionCleanupService 级联删除）。 */
    public void deleteByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return;
        }
        coordinatorNotifiers.remove(parentSessionId);
        List<LiveAgent> matching = liveAgents.values().stream()
            .filter(
                agent -> parentSessionId.equals(agent.parentSessionId) || parentSessionId.equals(agent.rootSessionId))
            .toList();
        for (LiveAgent agent : matching) {
            agent.cancel();
        }
        for (LiveAgent agent : matching) {
            awaitQuietly(agent, 3_000L);
        }
        synchronized (sharedWriterLock) {
            activeSharedWriters.remove(parentSessionId);
        }
        List<SubagentRecord> directRecords = store.listByParentSession(parentSessionId);
        store.deleteByParentSession(parentSessionId);
        for (SubagentRecord child : directRecords) {
            if (child.childSessionId() != null && !child.childSessionId().isBlank()) {
                store.deleteByParentSession(child.childSessionId());
            }
        }
    }

    /** 列出父会话下的全部子代理（持久化 + 实时运行状态）。 */
    public List<SubagentSummary> list(String parentSessionId) {
        return store.listByParentSession(parentSessionId).stream().map(this::toSummary).toList();
    }

    /** 查询单个子代理的完整详情（含真实子会话对话历史与实时 Worktree Diff 预览）。 */
    public Optional<SubagentDetail> detail(String parentSessionId, String agentId) {
        return detail(parentSessionId, agentId, true);
    }

    /** 查询单个子代理详情（支持 full=true 返回全部轮次无截断对话与每条工具调用，并携带待审批列表与当前步骤摘要）。 */
    public Optional<SubagentDetail> detail(String parentSessionId, String agentId, boolean full) {
        SubagentRecord record = store.find(agentId).orElse(null);
        if (record == null || !record.parentSessionId().equals(parentSessionId)) {
            return Optional.empty();
        }
        List<Message> messages = loadDetailMessages(record, full);
        GitWorktrees.Preview preview = loadWorktreePreview(record, agentId);
        SubagentSummary summary = toSummary(record);
        return Optional.of(new SubagentDetail(summary, messages, preview, summary.pendingApprovals(),
            summary.pendingApprovalCount(), summary.currentStep()));
    }

    /** 就地批准或拒绝指定子代理挂起中的待审批工具调用，委托底层 ApprovalBroker 唤醒阻塞线程并清理状态。 */
    public ApprovalResolution resolveApproval(String parentSessionId, String rawAgentId, String rawCallId,
        boolean approved, String reason) {
        String agentId = SubagentSupport.text(rawAgentId);
        String callId = SubagentSupport.text(rawCallId);
        SubagentRecord record = store.find(agentId).filter(item -> parentSessionId.equals(item.parentSessionId()))
            .orElseThrow(() -> new NoSuchElementException("没有找到子代理：" + agentId + availableAgentsHint(parentSessionId)));
        LiveAgent live = liveAgents.get(agentId);
        if (live == null || !parentSessionId.equals(live.parentSessionId)) {
            throw new NoSuchElementException("子代理 " + agentId + " 当前没有待审批项：" + callId);
        }
        String namespacedCallId = SubagentSupport.namespaceCallId(agentId, callId);
        boolean resolved = live.resolveApproval(namespacedCallId, approved, reason);
        if (!resolved) {
            throw new NoSuchElementException("没有找到待审批项：" + callId + "（可能已超时或已处理）");
        }
        return new ApprovalResolution(namespacedCallId, true, toSummary(record));
    }

    private List<Message> loadDetailMessages(SubagentRecord record, boolean full) {
        List<Message> persisted = conversations == null || record.childSessionId().isEmpty() ? List.of()
            : conversations.load(record.childSessionId());
        LiveAgent live = liveAgents.get(record.agentId());
        List<Message> liveMessages = live == null ? List.of() : live.latestMessagesSnapshot();
        List<Message> effective = liveMessages.size() > persisted.size() ? liveMessages : persisted;
        return full ? List.copyOf(effective) : effective;
    }

    private GitWorktrees.Preview loadWorktreePreview(SubagentRecord record, String agentId) {
        if (worktrees == null || record.worktreePath().isEmpty()
            || !Files.isDirectory(Path.of(record.worktreePath()))) {
            return null;
        }
        try {
            return worktrees.preview(Path.of(record.worktreePath()));
        } catch (RuntimeException e) {
            log.debug("读取子代理 {} Worktree 预览失败：{}", agentId, e.getMessage());
            return null;
        }
    }

    /** 把子代理独立 Worktree 分支的改动三方合入主工作区（受 GitWorktrees + RunRegistry 锁保护）。 */
    public MergeResult mergeWorktree(String parentSessionId, String agentId, boolean allowConflicts,
        boolean deleteBranch) {
        return mergeWorktree(parentSessionId, agentId, allowConflicts, deleteBranch, null);
    }

    /**
     * 把子代理独立 Worktree 分支的改动三方合入主工作区。
     *
     * @param parentRunId 由父 Agent 工具在运行中发起合入时传入，允许重入自身持有的主工作区写锁；UI 调用传 {@code null}
     */
    public MergeResult mergeWorktree(String parentSessionId, String agentId, boolean allowConflicts,
        boolean deleteBranch, String parentRunId) {
        return mergeWorktree(parentSessionId, agentId, allowConflicts, deleteBranch, parentRunId, null, null);
    }

    MergeResult mergeWorktree(String parentSessionId, String agentId, boolean allowConflicts, boolean deleteBranch,
        String parentRunId, String expectedRevision, RunContext ctx) {
        SubagentRecord record = store.find(agentId).filter(item -> parentSessionId.equals(item.parentSessionId()))
            .orElseThrow(() -> new NoSuchElementException("没有找到子代理：" + agentId + availableAgentsHint(parentSessionId)));
        LiveAgent live = liveAgents.get(agentId);
        Checks.isTrue(live == null || live.completion.isDone(),
            () -> new IllegalStateException("子代理仍在运行，请先等待完成或中止后再合入"));
        Checks.isTrue(ctx == null || !"stopped".equals(record.status()),
            () -> new IllegalStateException("子代理已中止，请先恢复任务核实遗留改动，或由用户在界面审阅处理"));
        Checks.isTrue(worktrees != null && !record.worktreePath().isEmpty(),
            () -> new IllegalStateException("该子代理没有可合入的独立 Worktree 分支"));
        Path wt = Path.of(record.worktreePath());
        Checks.isTrue(Files.isDirectory(wt),
            () -> new IllegalStateException("子代理 Worktree 目录已不存在：" + record.worktreePath()));
        GitWorktrees.Preview preview = worktrees.preview(wt);
        String reviewed = expectedRevision;
        if (ctx != null && reviewed == null) {
            reviewed = sessionFor(parentRunId).reviewedRevisions.get(agentId);
            Checks.isTrue(reviewed != null, () -> new IllegalStateException("本轮未收到该子代理的差异，请先用 wait_agents 重新预览"));
        }
        Checks.isTrue(reviewed == null || reviewed.equals(preview.revision()),
            () -> new IllegalStateException("预览后目标分支或文件已变化，请重新预览再合入"));
        Checks.isTrue(!preview.files().isEmpty(), () -> new IllegalStateException("独立工作区没有可合入的实际改动"));
        checkMergeTargets(record, preview, ctx);
        Checks.isTrue(ctx == null || (!ctx.parentCancelled().getAsBoolean() && !Thread.currentThread().isInterrupted()),
            () -> new IllegalStateException("父任务已取消，未合入子代理改动"));
        GitWorktrees.Handoff handed = worktrees.handoff(wt,
            new GitWorktrees.HandoffOptions(preview.revision(), parentRunId, true, allowConflicts, true, deleteBranch));
        if (handed.cleaned()) {
            if (sessions != null && !record.childSessionId().isEmpty()) {
                sessions.moveToWorkspace(record.childSessionId(), handed.base());
            }
            store.save(record.withWorktreeCleared(handed.base(), "[已三方合入主工作区] " + handed.note()));
        }
        return new MergeResult(agentId, handed.base(), handed.files(), handed.note(), handed.threeWay(),
            handed.conflictedFiles(), handed.worktreeBranch(), handed.cleaned(), preview.files());
    }

    private void checkMergeTargets(SubagentRecord record, GitWorktrees.Preview preview, RunContext ctx) {
        String workspace = sessions == null ? preview.base() : sessions.find(record.parentSessionId())
            .map(Session::workspace).orElseThrow(() -> new IllegalStateException("父会话已失效，未合入改动"));
        AgentProfile profile =
            ctx == null || record.role().isEmpty() ? null : ctx.profiles().find(record.role()).orElse(null);
        AgentScope scope = buildScope(record.mode(), profile, record.ownedPaths());
        try {
            Path base = Path.of(preview.base()).toRealPath();
            Path parent = Path.of(workspace).toRealPath();
            Checks.isTrue(parent.startsWith(base), () -> new IllegalStateException("父会话工作区已变化，未合入改动"));
            for (String file : preview.files()) {
                Path target = base.resolve(file).normalize();
                Checks.isTrue(target.startsWith(parent) && scope.allowsWritePath(file),
                    () -> new IllegalStateException("改动超出子代理负责范围，未合入任何文件：" + file));
            }
            if (ctx != null && ctx.writeGuard() != null) {
                for (String file : preview.files()) {
                    ctx.writeGuard().checkWrite(base.resolve(file).normalize());
                }
            }
        } catch (IOException | WorkspaceViolationException e) {
            throw new IllegalStateException("无法确认主工作区写入范围，未合入改动：" + e.getMessage(), e);
        }
    }

    /** 丢弃子代理独立 Worktree 与临时分支。 */
    public SubagentSummary discardWorktree(String parentSessionId, String agentId) {
        SubagentRecord record = store.find(agentId).filter(item -> parentSessionId.equals(item.parentSessionId()))
            .orElseThrow(() -> new NoSuchElementException("没有找到子代理：" + agentId + availableAgentsHint(parentSessionId)));
        LiveAgent live = liveAgents.get(agentId);
        Checks.isTrue(live == null || live.completion.isDone(),
            () -> new IllegalStateException("子代理仍在运行，请先中止后再丢弃 Worktree"));
        Checks.isTrue(worktrees != null && !record.worktreePath().isEmpty(),
            () -> new IllegalStateException("该子代理没有关联的独立 Worktree"));
        Path wt = Path.of(record.worktreePath());
        removeWorktreeAndUpdateRecord(record, wt, "[已丢弃独立 Worktree 分支 " + record.worktreeBranch() + "]");
        return toSummary(store.find(agentId).orElse(record));
    }

    /* ---------- 内部执行 ---------- */

    /**
     * 子代理工具表：命令一律登记到子代理自己的 agentId 下，worktree 交回/删除时用同一个
     * {@link CommandTaskManager} 才能看到它仍在跑的后台命令。非隔离写入共享主工作区时沿用父会话登记，
     * 避免同一目录出现两套互不可见的命令记录。
     */
    private ToolRegistry scopedChildTools(ExecutionPlan plan, RunContext ctx, ChildToolScope scope) {
        boolean sharedMainWorkspace = plan.worktreePath() == null && "write".equals(plan.mode());
        String commandSession =
            sharedMainWorkspace ? ctx.nesting().effectiveRootSessionId(ctx.parentSessionId()) : plan.agentId();
        toolFactory.useCommandRegistration(commandTasks, commandSession);
        try {
            return toolFactory.scopedLocalRegistryFor(scope.workspace(), scope.view(), scope.extraRoots(),
                scope.isolatedSnapshots(), scope.writeGuard(), scope.sandboxEnabled());
        } finally {
            toolFactory.useCommandRegistration(null, null);
        }
    }

    private record ChildToolScope(String workspace, AgentScope view, List<Path> extraRoots, boolean isolatedSnapshots,
        WriteGuard writeGuard, BooleanSupplier sandboxEnabled) {
    }

    private ToolResult launch(RunContext ctx, RunSession runSession, ExecutionPlan plan) {
        Hooks.Result startHook = fireSubagentStartHook(ctx, runSession, plan);
        if (startHook.blocked()) {
            return rollbackVetoedLaunch(ctx, runSession, plan, startHook.output());
        }
        String startContext = startHook.additionalContext();
        String rootSessionId = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
        if (ctx.nesting().depth() == 0 && ctx.nesting().parentNotifier() != null) {
            coordinatorNotifiers.putIfAbsent(rootSessionId, new CoordinatorBinding(
                ctx.parentRunId() == null ? "" : ctx.parentRunId(), ctx.nesting().parentNotifier()));
        }
        LiveAgent live = new LiveAgent(plan.agentId(), ctx.parentSessionId(), rootSessionId, ctx.parentRunId(),
            plan.childSessionId(), plan.displayName());
        // 同一 agentId 续跑可能紧接上一轮（先 close 再 send）：旧任务收尾时按值删除自己的槽位，不会顶掉这一轮。
        liveAgents.put(plan.agentId(), live);
        emit(runSession, ctx.events(),
            new SubagentStarted(plan.agentId(),
                plan.profile() == null ? plan.task() : plan.profile().prefixGoal(plan.task()), plan.displayName(),
                plan.childSessionId(), plan.role(), plan.mode(), plan.isolation(), plan.worktreeBranch(),
                plan.background(), plan.ownedPaths()));

        String inheritedEffort = ModelRequestScope.current().reasoningEffort();
        if (plan.background()) {
            try {
                backgroundPool
                    .submit(() -> executeInternal(ctx, runSession, plan, live, startContext, inheritedEffort));
            } catch (RuntimeException submitFailure) {
                if (plan.sharedWriterAcquired()) {
                    releaseSharedWriter(rootSessionId, plan.agentId());
                }
                String reason = "后台子代理提交失败：" + (submitFailure.getMessage() == null
                    ? submitFailure.getClass().getSimpleName() : submitFailure.getMessage());
                String effectiveWorkspace =
                    plan.worktreePath() != null ? plan.worktreePath().toString() : ctx.workspace();
                String wtPath = plan.worktreePath() == null ? "" : plan.worktreePath().toString();
                store.save(plan.initialRecord().withFinished("failed", "SUBMIT_FAILED", reason, List.of(), List.of(),
                    effectiveWorkspace, wtPath, plan.worktreeBranch()));
                fireSubagentStopHook(ctx, runSession, plan, live, new StopHookSummary("failed", "SUBMIT_FAILED", reason,
                    List.of(), List.of(), effectiveWorkspace, 0L));
                live.completion
                    .complete(new SubagentOutcome("failed", List.of(), List.of(), ToolResult.text("ERROR: " + reason)));
                liveAgents.remove(plan.agentId(), live);
                throw submitFailure;
            }
            StringBuilder note = new StringBuilder();
            note.append("子代理已在后台启动。\n");
            note.append("agent_id: ").append(plan.agentId()).append('\n');
            if (!plan.displayName().isBlank()) {
                note.append("name: ").append(plan.displayName()).append('\n');
            }
            if (!plan.childSessionId().isEmpty()) {
                note.append("child_session_id: ").append(plan.childSessionId()).append('\n');
            }
            note.append("status: running\n");
            note.append("mode: ").append(plan.mode()).append(" | isolation: ").append(plan.isolation());
            if (!plan.worktreeBranch().isEmpty()) {
                note.append(" | worktree_branch: ").append(plan.worktreeBranch());
            }
            if (!plan.ownedPaths().isEmpty()) {
                note.append(" | owned_paths: ").append(plan.ownedPaths());
            }
            if (!plan.downgradeNote().isEmpty()) {
                note.append('\n').append(plan.downgradeNote());
            }
            note.append("\n可继续主线工作，用 send_agent_message 中途纠偏，并在收尾前用 wait_agents 回收结果或 close_agent 终止。");
            return ToolResult.text(note.toString());
        }
        SubagentOutcome outcome = executeInternal(ctx, runSession, plan, live, startContext, inheritedEffort);
        return outcome.toolResult();
    }

    private SubagentOutcome executeInternal(RunContext ctx, RunSession runSession, ExecutionPlan plan, LiveAgent live,
        String startContext, String inheritedEffort) {
        // 后台子代理拥有独占线程，前台子代理则可能跑在 ToolTurn 的虚拟线程上：两种情况下
        // close_agent/取消都必须能登记到当前执行线程并打断它，但父运行自身的线程绝不登记（会连带打断父 AgentLoop）。
        if (plan.background() || !ctx.parentWorkerThread().equals(Thread.currentThread())) {
            live.workerThread = Thread.currentThread();
        }
        ExecutionState state = new ExecutionState(ctx, plan);
        boolean writeSlot = "write".equals(plan.mode()) || "worktree".equals(plan.isolation());
        Semaphore depthSlots = slotsFor(ctx.parentRunId(), ctx.nesting().depth(), writeSlot);
        try {
            live.currentStep = "等待并发槽位";
            acquireDepthSlot(depthSlots, live, ctx.parentCancelled());
            state.slotHeld = true;
            live.currentStep = "思考中";
            ChildRuntime runtime = prepareChildRuntime(ctx, runSession, plan, live, state);
            AgentLoop.Result result = runChildLoop(plan, ctx, live, runtime, startContext, inheritedEffort);
            settleLoopResult(ctx, runSession, plan, state, runtime, result);
        } catch (SlotCancelledException e) {
            handleCancelledExecution(ctx, runSession, plan, state, "CANCELLED", "子代理等待并发槽位时已取消。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            handleCancelledExecution(ctx, runSession, plan, state, "INTERRUPTED", "子代理等待或执行时被中断。");
        } catch (RuntimeException e) {
            handleRuntimeFailure(ctx, runSession, plan, state, e);
        } finally {
            cleanupExecution(ctx, runSession, plan, live, state, depthSlots);
        }
        return live.completion.getNow(state.toOutcome());
    }

    private ChildRuntime prepareChildRuntime(RunContext ctx, RunSession runSession, ExecutionPlan plan, LiveAgent live,
        ExecutionState state) {
        int childDepth = ctx.nesting().depth() + 1;
        boolean allowNestedSpawn = childDepth < ctx.nesting().maxDepth();
        AgentScope effectiveScope = buildScope(plan.mode(), plan.profile(), plan.ownedPaths());
        boolean isolatedSnapshots = !"write".equals(plan.mode()) || plan.worktreePath() != null;
        List<Path> childExtraRoots = plan.worktreePath() != null ? List.of() : ctx.extraRoots();
        WriteGuard childWriteGuard =
            plan.worktreePath() == null && "write".equals(plan.mode()) ? ctx.writeGuard() : null;
        String rootSessionId = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
        BooleanSupplier sandboxEnabled = () -> effectivePermissions != null
            ? effectivePermissions.resolve(rootSessionId).sandboxEnabled() : OsSandbox.isSandboxEnabled();
        Supplier<SandboxMode> sandboxMode = () -> effectivePermissions != null
            ? effectivePermissions.resolve(rootSessionId).sandboxMode() : OsSandbox.currentMode();
        ToolRegistry childTools =
            withoutRecursion(ctx.parentTools(), scopedChildTools(plan, ctx, new ChildToolScope(state.finalWorkspace,
                effectiveScope, childExtraRoots, isolatedSnapshots, childWriteGuard, sandboxEnabled)));
        state.childTools = childTools;
        registerChildE2eTools(ctx, plan, state,
            new ChildE2eBinding(childTools, effectiveScope, childExtraRoots, sandboxEnabled, sandboxMode));
        if (swarmBoard != null) {
            boolean swarmOn = ctx.nesting().swarmActive() || swarmBoard.hasActivity(rootSessionId);
            childTools.register(new SwarmBoardTool(swarmBoard, rootSessionId, plan.agentId()));
            if (swarmOn) {
                childTools.enable(List.of(ToolNames.SWARM_BOARD));
            }
        }
        PermissionGate baseChildGate =
            scopedPermissionGate(ctx.permissionGate(), effectiveScope, plan.role(), allowNestedSpawn);
        // 当主会话存在 ApprovalBroker 时，前后台子代理均支持按 agentId 归组的可挂起审批；仅无 broker 的 headless 后台场景默认自动拒绝。
        boolean hasBroker = ctx.approvals() != null;
        PermissionGate childGate =
            plan.background() && !hasBroker ? backgroundAutoDenyGate(baseChildGate) : baseChildGate;
        ApprovalBroker childApprovals =
            hasBroker ? trackSubagentApprovals(ctx.approvals(), plan.agentId(), live) : ApprovalBroker.denyAll();
        live.configureApprovals(childApprovals, hasBroker);

        int effectiveMaxSteps = resolveMaxSteps(plan.profile(), ctx.budget());
        AgentLoop.Config childConfig = buildChildConfig(ctx.parentConfig(), effectiveMaxSteps, plan, effectiveScope,
            childDepth, ctx.nesting().maxDepth(), hasBroker);
        BooleanSupplier childCancelled = () -> live.cancelled.get() || ctx.parentCancelled().getAsBoolean();
        ModelClient bounded = SubagentSupport.boundedClient(plan.client(), effectiveMaxSteps + 1,
            "子代理已达到独立模型请求上限 " + (effectiveMaxSteps + 1) + "，返回已有证据给父代理收尾。", runSession.runRequests,
            ctx.budget().maxRequestsPerRun(),
            "本轮所有子代理累计模型请求已达到 " + ctx.budget().maxRequestsPerRun() + "，请由父代理合并已有证据并收尾。", ctx.usageSink());
        Consumer<SessionEvent> childSink = event -> handleChildEvent(ctx, runSession, live, state, event);
        if (allowNestedSpawn) {
            ChildToolBindings bindings =
                new ChildToolBindings(childTools, childGate, childApprovals, childConfig, childSink, childCancelled);
            registerNestedSubagentTools(ctx, plan, live, state, bindings, rootSessionId);
        }
        AgentLoop loop =
            new AgentLoop(bounded, childTools, childGate, childApprovals, childConfig, childCancelled::getAsBoolean)
                .withExecutionPolicy(state.artifacts).withPendingMessages(live.steeringQueue::poll)
                .withCompletionClaim(live::claimCompletion);
        wireContextShrinkListener(loop, childTools);
        return new ChildRuntime(loop, childSink, childCancelled, isolatedSnapshots, rootSessionId);
    }

    private void registerChildE2eTools(RunContext ctx, ExecutionPlan plan, ExecutionState state,
        ChildE2eBinding binding) {
        if (ctx.planMode() || !binding.scope().writable()) {
            return;
        }
        boolean allowService = SubagentPolicySupport.allowsE2eTool(binding.scope(), ToolNames.MANAGE_SERVICE);
        boolean allowSpec = SubagentPolicySupport.allowsE2eTool(binding.scope(), ToolNames.RUN_E2E_SPEC);
        if (!allowService && !allowSpec) {
            return;
        }
        String serviceSessionId = !plan.childSessionId().isEmpty() ? plan.childSessionId() : plan.agentId();
        String parentRun =
            ctx.parentRunId() == null || ctx.parentRunId().isBlank() ? "subrun" : ctx.parentRunId().strip();
        String subagentRunId = parentRun + ":" + plan.agentId() + ":" + UUID.randomUUID().toString().substring(0, 8);
        Path childRoot = toolFactory.resolve(state.finalWorkspace);
        PathValidator childPaths = new PathValidator(childRoot, binding.extraRoots(), binding.scope());
        if (allowService && binding.tools().find(ToolNames.MANAGE_SERVICE).isEmpty()) {
            ServiceHarness harness = resolveServiceHarness(ctx);
            if (harness != null) {
                state.activeServiceHarness = harness;
                state.serviceSessionId = serviceSessionId;
                state.subagentRunId = subagentRunId;
                binding.tools()
                    .register(new ManageServiceTool(harness, childPaths, serviceSessionId).withRunId(subagentRunId)
                        .withSandboxEnabled(binding.sandboxEnabled()).withSandboxMode(binding.sandboxMode()));
            }
        }
        if (allowSpec) {
            if (binding.tools().find(ToolNames.RUN_E2E_SPEC).isEmpty()) {
                E2eSpecRunner runner = SubagentE2eSupport.createRunner(ctx.nesting().e2eSupport(), commandTasks,
                    new SubagentE2eSupport.RunnerRequest(serviceSessionId, subagentRunId, childPaths,
                        binding.sandboxEnabled(), binding.sandboxMode()));
                binding.tools().register(new RunE2eSpecTool(childRoot, serviceSessionId, runner));
            }
            // 主会话默认延迟加载 run_e2e_spec，但显式授权 E2E 的非只读验证/worker 子代理首轮必须直接可见。
            binding.tools().enable(List.of(ToolNames.RUN_E2E_SPEC));
        }
    }

    private void stopSubagentManagedServices(ExecutionState state) {
        if (state == null) {
            return;
        }
        SubagentE2eSupport.stopManagedServices(state.activeServiceHarness, state.serviceSessionId, state.subagentRunId);
    }

    private void registerNestedSubagentTools(RunContext ctx, ExecutionPlan plan, LiveAgent live, ExecutionState state,
        ChildToolBindings bindings, String rootSessionId) {
        List<Path> childExtraRoots = plan.worktreePath() != null ? List.of() : ctx.extraRoots();
        WriteGuard childWriteGuard =
            plan.worktreePath() == null && "write".equals(plan.mode()) ? ctx.writeGuard() : null;
        RunContext nestedCtx = new RunContext(plan.childSessionId(), ctx.parentRunId(), state.finalWorkspace,
            childExtraRoots, ctx.planMode() || !"write".equals(plan.mode()), plan.client(), ctx.alternateModels(),
            ctx.childRoute(), ctx.routedModels(), bindings.tools(), bindings.gate(), bindings.approvals(),
            bindings.config(), () -> loadPriorMessages(plan.childSessionId()), bindings.sink(), bindings.cancelled(),
            ctx.usageSink(), ctx.profiles(), ctx.budget(), childWriteGuard,
            ctx.nesting().child(notice -> live.offerSteering(Message.user(notice)), rootSessionId),
            ctx.parentWorkerThread(), ctx.parentLoop());
        SpawnAgentTool nestedSpawn = new SpawnAgentTool(plan.client(), bindings.tools(), bindings.gate(),
            bindings.approvals(), bindings.config(), () -> loadPriorMessages(plan.childSessionId()), bindings.sink(),
            bindings.cancelled(), ctx.usageSink(), ctx.profiles(), ctx.budget()).withRuntime(this, nestedCtx);
        bindings.tools().register(nestedSpawn);
        bindings.tools().register(new WaitAgentsTool(this, nestedCtx));
        bindings.tools().register(new CloseAgentTool(this, plan.childSessionId()));
        bindings.tools().enable(List.of(ToolNames.SPAWN_AGENT, ToolNames.WAIT_AGENTS, ToolNames.CLOSE_AGENT));
    }

    private AgentLoop.Result runChildLoop(ExecutionPlan plan, RunContext ctx, LiveAgent live, ChildRuntime runtime,
        String startContext, String inheritedEffort) throws InterruptedException {
        List<Message> prior = loadPriorMessages(plan.childSessionId());
        boolean swarmOn =
            ctx.nesting().swarmActive() || (swarmBoard != null && swarmBoard.hasActivity(runtime.rootSessionId()));
        String prompt = buildPrompt(plan, swarmOn);
        if (startContext != null && !startContext.isBlank()) {
            prompt = "[SubagentStart]\n" + startContext.strip() + "\n\n" + prompt;
        }
        live.seedMessages(prior, prompt);
        Consumer<List<Message>> checkpoint = msgs -> {
            live.updateMessages(msgs);
            saveConversation(plan.childSessionId(), msgs);
        };
        AgentLoop.Result result = runWithSnapshotScope(ctx, runtime, prompt, prior, checkpoint, inheritedEffort);
        if (result != null && result.conversation() != null && !result.conversation().isEmpty()) {
            saveConversation(plan.childSessionId(), result.conversation());
        }
        // 步数/预算上限会强制停下循环，此时队列里可能还有没被 poll 到的纠偏：写进子会话，下一次续跑必然读到。
        List<Message> leftoverSteering = live.drainSteering();
        if (!leftoverSteering.isEmpty()) {
            List<Message> persisted = new ArrayList<>(loadPriorMessages(plan.childSessionId()));
            persisted.addAll(leftoverSteering);
            saveConversation(plan.childSessionId(), persisted);
        }
        return result;
    }

    private AgentLoop.Result runWithSnapshotScope(RunContext ctx, ChildRuntime runtime, String prompt,
        List<Message> prior, Consumer<List<Message>> checkpoint, String inheritedEffort) throws InterruptedException {
        // 非隔离写入子代理在主工作区落盘，必须挂到父 run 的撤销快照作用域：快照上下文按线程绑定，
        // 前台子代理跑在 ToolTurn 虚拟线程上，不显式 attach 就会在无上下文线程上写盘从而漏掉撤销快照。
        AutoCloseable snapshotScope =
            !runtime.isolatedSnapshots() ? toolFactory.attachSnapshotScope(ctx.snapshotRunId()) : () -> {
            };
        try (AutoCloseable attachedSnapshot = snapshotScope) {
            return ModelRequestScope.withReasoningEffort(
                inheritedEffort == null || inheritedEffort.isBlank() ? null : inheritedEffort,
                () -> runtime.loop().run(prompt, prior, runtime.childSink(), checkpoint));
        } catch (Exception scopeCloseError) {
            if (scopeCloseError instanceof RuntimeException runtimeError) {
                throw runtimeError;
            }
            if (scopeCloseError instanceof InterruptedException interruptedError) {
                throw interruptedError;
            }
            throw new IllegalStateException("子代理快照作用域关闭失败", scopeCloseError);
        }
    }

    private void settleLoopResult(RunContext ctx, RunSession runSession, ExecutionPlan plan, ExecutionState state,
        ChildRuntime runtime, AgentLoop.Result result) {
        // 后代与本子代理拉起的受管本地服务必须先回收，再收口 worktree，防止仍在运行的本地服务阻塞目录清理。
        cancelDescendants(plan.childSessionId());
        stopSubagentManagedServices(state);
        // Worktree 后置收口：无改动自动清理；有改动保留分支与真实文件清单，不自动写回主工作区
        WorktreeFinalization wtFinal = finalizeWorktree(ctx, runSession, plan, state.artifacts.changedPaths());
        state.applyWorktree(ctx, wtFinal);
        state.finalChecks = state.artifacts.checks();
        // 独立 Worktree 中的改动与校验尚未合入主工作区，不能上报为父工作区已改文件，否则会误触发父循环的 CompletionGate/LintGate
        boolean isolatedWorktree = plan.worktreePath() != null;
        List<String> parentChanged = isolatedWorktree ? List.of() : state.finalChanged;
        String manifest = resultManifest(plan, ctx.nesting().depth() + 1, state.finalChanged, state.finalChecks,
            state.completion.get());
        String closing = SubagentSupport.truncateSummary(result == null ? "" : result.finalText());
        boolean cancelled = runtime.cancelled().getAsBoolean() || Thread.currentThread().isInterrupted();
        if (cancelled || (result != null && result.failed())) {
            String code =
                cancelled ? RunFailureCode.CANCELLED.name() : Objects.toString(result.failureCode(), "UNKNOWN");
            settleFailedOrCancelled(ctx, runSession, plan, state,
                new SettlementContext(code, closing, manifest, wtFinal.note(), parentChanged, cancelled));
            return;
        }
        settleCompleted(ctx, runSession, plan, state,
            new SettlementContext("COMPLETED", closing, manifest, wtFinal.note(), parentChanged, isolatedWorktree));
    }

    private void settleFailedOrCancelled(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        ExecutionState state, SettlementContext settlement) {
        String code = settlement.code();
        state.finalStopReason = code;
        if (RunFailureCode.CANCELLED.is(code)) {
            state.finalStatus = "stopped";
            state.finalSummary =
                settlement.flag() || settlement.closing().isBlank() ? "子代理已中止，遗留改动需重新核实。" : settlement.closing();
            String text = "[子代理已中止]\n" + state.finalSummary + settlement.manifest() + buildRecovery(plan, state, code)
                + settlement.worktreeNote() + agentLine(plan);
            emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(state.finalSummary, false, code, false));
            state.toolResult = new ToolResult(text, settlement.parentChanged(), List.of());
            return;
        }
        if (SubagentSupport.hasAuthoredConclusion(settlement.closing(), code)) {
            state.finalStatus = "partial";
            String header = "[子代理阶段结算：" + SubagentSupport.settlementNote(code) + "]";
            state.finalSummary = header + "\n\n" + settlement.closing();
            String report = state.finalSummary + settlement.manifest() + buildRecovery(plan, state, code)
                + settlement.worktreeNote() + agentLine(plan);
            emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(report, false, code, true));
            state.toolResult = new ToolResult(report, settlement.parentChanged(), List.of());
            return;
        }
        state.finalStatus = "failed";
        state.finalSummary = "子代理未完成：" + code;
        String report = "ERROR: " + state.finalSummary + settlement.manifest() + buildRecovery(plan, state, code)
            + settlement.worktreeNote() + agentLine(plan);
        emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(report, false, code, false));
        state.toolResult = new ToolResult(report, settlement.parentChanged(), List.of());
    }

    private void settleCompleted(RunContext ctx, RunSession runSession, ExecutionPlan plan, ExecutionState state,
        SettlementContext settlement) {
        state.finalStatus = "done";
        state.finalStopReason = "COMPLETED";
        state.finalSummary = settlement.closing().isBlank() ? "子代理完成，但没有返回文本结论。" : settlement.closing();
        if (settlement.flag() && state.finalChanged.isEmpty()) {
            state.finalSummary = "[无可合入改动] 本轮仅有核查结论，若任务要求修改文件，仍需补做。\n" + state.finalSummary;
        }
        String report = state.finalSummary + settlement.manifest();
        emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(report, true, "COMPLETED", false));
        state.toolResult = new ToolResult(report + settlement.worktreeNote() + agentLine(plan),
            settlement.parentChanged(), settlement.flag() ? List.of() : state.finalChecks);
    }

    private void handleCancelledExecution(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        ExecutionState state, String stopReason, String summary) {
        state.finalStatus = "stopped";
        state.finalStopReason = stopReason;
        state.finalSummary = summary;
        String report = "ERROR: " + summary;
        emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(report, false, stopReason, false));
        state.toolResult = ToolResult.text(report);
    }

    private void handleRuntimeFailure(RunContext ctx, RunSession runSession, ExecutionPlan plan, ExecutionState state,
        RuntimeException e) {
        log.warn("子代理 {} 执行异常", plan.agentId(), e);
        state.finalStatus = "failed";
        state.finalStopReason = "RUNTIME_ERROR";
        String reason = "子代理异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        state.finalSummary = reason;
        state.finalChanged = state.artifacts.changedPaths();
        state.finalChecks = state.artifacts.checks();
        String worktreeNote = "";
        if (plan.worktreePath() != null) {
            cancelDescendants(plan.childSessionId());
            stopSubagentManagedServices(state);
            try {
                WorktreeFinalization wtFinal = finalizeWorktree(ctx, runSession, plan, state.finalChanged);
                state.applyWorktree(ctx, wtFinal);
                worktreeNote = wtFinal.note();
            } catch (RuntimeException cleanupError) {
                log.debug("异常退出后收口 Worktree 失败 {}", plan.worktreePath(), cleanupError);
            }
        }
        boolean isolatedWorktree = plan.worktreePath() != null;
        List<String> parentChanged = isolatedWorktree ? List.of() : state.finalChanged;
        String report = "ERROR: " + reason + resultManifest(plan, ctx.nesting().depth() + 1, state.finalChanged,
            state.finalChecks, state.completion.get()) + buildRecovery(plan, state, "RUNTIME_ERROR") + worktreeNote
            + agentLine(plan);
        emitFinishedOnce(ctx, runSession, plan, state, new FinishedReport(report, false, "RUNTIME_ERROR", false));
        state.toolResult = new ToolResult(report, parentChanged, List.of());
    }

    private void emitFinishedOnce(RunContext ctx, RunSession runSession, ExecutionPlan plan, ExecutionState state,
        FinishedReport report) {
        if (state.finishedSent) {
            return;
        }
        emit(runSession, ctx.events(),
            new SubagentFinished(plan.agentId(), report.text(), report.ok(), report.stopReason(), report.partial(),
                plan.childSessionId(), state.finalWorktreePath, state.finalWorktreeBranch, state.finalChanged));
        state.finishedSent = true;
    }

    private void cleanupExecution(RunContext ctx, RunSession runSession, ExecutionPlan plan, LiveAgent live,
        ExecutionState state, Semaphore depthSlots) {
        // 无论正常结束、异常还是取消，首位强制回收该子代理拉起的所有受管本地服务，绝不泄漏端口与子进程。
        stopSubagentManagedServices(state);
        // 子代理退出前必须先收掉整棵后代树：嵌套后台子代理仍可能在父锁释放后继续写工作区或删 worktree。
        cancelDescendants(plan.childSessionId());
        if (state.childTools != null) {
            state.childTools.close();
        }
        if (state.slotHeld) {
            depthSlots.release();
        }
        String rootSessionId = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
        if (plan.sharedWriterAcquired()) {
            releaseSharedWriter(rootSessionId, plan.agentId());
        }
        if (swarmBoard != null && ("failed".equals(state.finalStatus) || "stopped".equals(state.finalStatus)
            || "partial".equals(state.finalStatus))) {
            swarmBoard.releaseOwnedTasks(rootSessionId, plan.agentId(), "子代理 " + plan.agentId() + " 已以 "
                + state.finalStatus + " 退出（" + state.finalStopReason + "），任务已自动释放回 open");
        }
        live.clearPendingApprovals("子代理已结束");
        live.currentStep = "";
        SubagentRecord current = store.find(plan.agentId()).orElse(plan.initialRecord());
        store
            .save(current.withFinished(state.finalStatus, state.finalStopReason, state.finalSummary, state.finalChanged,
                state.finalChecks, state.finalWorkspace, state.finalWorktreePath, state.finalWorktreeBranch));
        fireSubagentStopHook(ctx, runSession, plan, live, state.toStopHookSummary());
        live.completion.complete(state.toOutcome());
        liveAgents.remove(plan.agentId(), live);
        if (plan.background() && ctx.nesting().parentNotifier() != null) {
            try {
                ctx.nesting().parentNotifier()
                    .accept(buildBackgroundCompletionNotice(plan, ctx.nesting().depth() + 1, state.finalStatus,
                        state.finalSummary, state.finalChanged, state.finalChecks, state.finalWorktreeBranch));
            } catch (RuntimeException notifyError) {
                log.debug("后台子代理 {} 完成通知父代理跳过: {}", plan.agentId(), notifyError.getMessage());
            }
        }
    }

    private Hooks.Result fireSubagentStartHook(RunContext ctx, RunSession runSession, ExecutionPlan plan) {
        String effectiveWorkspace = plan.worktreePath() != null ? plan.worktreePath().toString() : ctx.workspace();
        Map<String, Object> payload = buildSubagentHookPayload(ctx, plan, effectiveWorkspace);
        payload.put("resuming", plan.resuming());
        payload.put("task", Texts.oneLine(plan.task(), 500));
        if (!plan.worktreeBranch().isEmpty()) {
            payload.put("worktree_branch", plan.worktreeBranch());
        }
        if (plan.worktreePath() != null) {
            payload.put("worktree_path", plan.worktreePath().toString());
        }
        if (!plan.ownedPaths().isEmpty()) {
            payload.put("owned_paths", List.copyOf(plan.ownedPaths()));
        }
        try {
            return fireSubagentHook(ctx, runSession, Hooks.Event.SUBAGENT_START, subagentHookTarget(plan), payload,
                false);
        } catch (RuntimeException e) {
            log.warn("SubagentStart 钩子执行失败 agent={}: {}", plan.agentId(), e.getMessage());
            return Hooks.Result.NONE;
        }
    }

    private ToolResult rollbackVetoedLaunch(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        String rawReason) {
        String reason = rawReason == null || rawReason.isBlank() ? "SubagentStart 钩子阻止了子代理启动" : rawReason.strip();
        String rootSessionId = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
        if (plan.sharedWriterAcquired()) {
            releaseSharedWriter(rootSessionId, plan.agentId());
        }
        if (!plan.resuming()) {
            runSession.runSpawns.decrementAndGet();
            if (plan.worktreePath() != null && worktrees != null) {
                try {
                    worktrees.remove(plan.worktreePath(), true);
                    if (sessions != null && !plan.childSessionId().isEmpty()) {
                        sessions.moveToWorkspace(plan.childSessionId(), ctx.workspace());
                    }
                } catch (RuntimeException cleanupError) {
                    log.debug("SubagentStart 否决后清理 Worktree 失败 {}: {}", plan.worktreePath(), cleanupError.getMessage());
                }
            }
            store.save(plan.initialRecord().withFinished("stopped", "HOOK_BLOCKED", reason, List.of(), List.of(),
                ctx.workspace(), "", ""));
        } else {
            String keepWtPath = plan.worktreePath() == null ? "" : plan.worktreePath().toString();
            String keepWorkspace = plan.worktreePath() != null ? keepWtPath : ctx.workspace();
            store.save(plan.initialRecord().withFinished("stopped", "HOOK_BLOCKED", reason,
                plan.initialRecord().changedFiles(), plan.initialRecord().checks(), keepWorkspace, keepWtPath,
                plan.worktreeBranch()));
        }
        return ToolResult.text("ERROR: SubagentStart 钩子阻止了子代理启动：" + reason);
    }

    private void fireSubagentStopHook(RunContext ctx, RunSession runSession, ExecutionPlan plan, LiveAgent live,
        StopHookSummary summary) {
        if (!live.stopHookFired.compareAndSet(false, true)) {
            return;
        }
        Map<String, Object> payload = buildSubagentHookPayload(ctx, plan, summary.workspace());
        payload.put("status", summary.status());
        payload.put("stop_reason", summary.stopReason());
        payload.put("duration_ms", summary.durationMs());
        payload.put("summary", Texts.oneLine(summary.summary(), 500));
        payload.put("changed_files", List.copyOf(summary.changedFiles()));
        payload.put("checks", List.copyOf(summary.checks()));
        // 取消/中断路径进入 finally 时线程中断位可能仍置位，暂存清除以防钩子子进程 waitFor 立刻抛出 InterruptedException。
        boolean wasInterrupted = Thread.interrupted();
        try {
            fireSubagentHook(ctx, runSession, Hooks.Event.SUBAGENT_STOP, subagentHookTarget(plan), payload, true);
        } catch (RuntimeException e) {
            log.warn("SubagentStop 钩子执行失败 agent={}: {}", plan.agentId(), e.getMessage());
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Map<String, Object> buildSubagentHookPayload(RunContext ctx, ExecutionPlan plan, String workspace) {
        String agentType = !plan.role().isBlank() ? plan.role() : plan.mode();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("session_id", ctx.parentSessionId());
        payload.put("parent_session_id", ctx.parentSessionId());
        payload.put("child_session_id", plan.childSessionId());
        payload.put("run_id", Copies.text(ctx.parentRunId()));
        payload.put("agent_id", plan.agentId());
        payload.put("agent_name", plan.displayName());
        payload.put("role", plan.role());
        payload.put("agent_type", agentType);
        payload.put("mode", plan.mode());
        payload.put("isolation", plan.isolation());
        payload.put("workspace", workspace);
        payload.put("subagent_workspace", workspace);
        payload.put("depth", ctx.nesting().depth() + 1);
        payload.put("background", plan.background());
        return payload;
    }

    private Hooks.Result fireSubagentHook(RunContext ctx, RunSession runSession, Hooks.Event event, String target,
        Map<String, Object> payload, boolean nonInteractive) {
        Consumer<SessionEvent> hookEvents = hookEvent -> {
            try {
                emit(runSession, ctx.events(), hookEvent);
            } catch (RuntimeException emitError) {
                log.debug("子代理 {} 钩子侧通道事件发射跳过: {}", event, emitError.getMessage());
            }
        };
        AgentLoop parentLoop = ctx.parentLoop().get();
        if (parentLoop != null) {
            if (!parentLoop.hasHooks(event)) {
                return Hooks.Result.NONE;
            }
            return parentLoop.fireLifecycleHook(event, target, payload, hookEvents, nonInteractive);
        }
        Path workspacePath = toolFactory.resolve(ctx.workspace());
        Hooks hooks = hooksLoader.apply(workspacePath);
        if (hooks == null || !hooks.hasHooks(event) || ctx.permissionGate() == null) {
            return Hooks.Result.NONE;
        }
        ApprovalBroker broker = ctx.approvals() == null ? ApprovalBroker.denyAll() : ctx.approvals();
        ExecutionBackends.Selection execution =
            hookExecutionOverride != null ? hookExecutionOverride : toolFactory.executionSelection();
        ToolExecutor executor = new ToolExecutor(new ToolRegistry(), ctx.permissionGate(), broker).withHooks(hooks)
            .withHookExecution(execution).withHookTrustStore(hookTrustStore);
        Supplier<String> guard = nonInteractive ? () -> "" : () -> ctx.parentCancelled().getAsBoolean() ? "父运行已取消" : "";
        return executor.runLifecycleHook(event, target, payload, hookEvents, guard, nonInteractive);
    }

    private static String subagentHookTarget(ExecutionPlan plan) {
        if (!plan.role().isBlank()) {
            return plan.role();
        }
        if (!plan.displayName().isBlank()) {
            return plan.displayName();
        }
        return !plan.mode().isBlank() ? plan.mode() : "subagent";
    }

    private WorktreeFinalization finalizeWorktree(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        List<String> toolChanged) {
        if (plan.worktreePath() == null || worktrees == null) {
            String note = plan.downgradeNote().isEmpty() ? "" : "\n\n[说明] " + plan.downgradeNote();
            return new WorktreeFinalization("", "", toolChanged, note);
        }
        Path wt = plan.worktreePath();
        if (!Files.isDirectory(wt)) {
            return new WorktreeFinalization("", "", toolChanged, "");
        }
        try {
            GitWorktrees.Preview preview = worktrees.preview(wt);
            if (preview.files().isEmpty()) {
                // 对齐 Claude Code：Worktree 无任何文件改动时自动回收目录与分支，不留垃圾
                try {
                    worktrees.remove(wt, true);
                    if (sessions != null && !plan.childSessionId().isEmpty()) {
                        sessions.moveToWorkspace(plan.childSessionId(), ctx.workspace());
                    }
                } catch (RuntimeException cleanupError) {
                    log.debug("自动清理空 Worktree {} 失败：{}", wt, cleanupError.getMessage());
                    return new WorktreeFinalization(wt.toString(), plan.worktreeBranch(), List.of(),
                        "\n\n[Worktree] 未产生文件改动，自动清理失败，请检查 " + wt + "。");
                }
                return new WorktreeFinalization("", "", List.of(),
                    "\n\n[Worktree] 本次未产生文件改动，已自动清理临时分支 " + plan.worktreeBranch() + "。");
            }
            return new WorktreeFinalization(wt.toString(), plan.worktreeBranch(), preview.files(),
                worktreeReport(runSession, plan.initialRecord(), preview));
        } catch (RuntimeException e) {
            log.warn("检查子代理 Worktree {} 变更失败：{}", wt, e.getMessage());
            return new WorktreeFinalization(wt.toString(), plan.worktreeBranch(), toolChanged,
                "\n\n[Worktree] 无法核实当前差异，文件清单仅来自工具记录。独立检出保留在 " + wt + "。");
        }
    }

    private static String worktreeReport(RunSession runSession, SubagentRecord record, GitWorktrees.Preview preview) {
        runSession.reviewedRevisions.put(record.agentId(), preview.revision());
        StringBuilder note = new StringBuilder("\n\n<worktree>\n");
        note.append("worktree_branch: ").append(record.worktreeBranch()).append('\n');
        note.append("worktree_path: ").append(preview.path()).append('\n');
        note.append("base_commit: ").append(preview.commit()).append('\n');
        note.append("preview_revision: ").append(preview.revision()).append('\n');
        note.append("changed_files: ").append(preview.files()).append('\n');
        note.append(
            "status: preserved_for_review（独立工作区改动尚未合入。审阅后调用 merge_agent_worktree 并传入 expected_revision，合入后在主工作区重新验证。）\n");
        if (preview.diff() != null && !preview.diff().isBlank()) {
            String diff = preview.diff().strip();
            if (diff.length() > MAX_WORKTREE_PREVIEW_CHARS) {
                diff = diff.substring(0, MAX_WORKTREE_PREVIEW_CHARS) + "\n…（Diff 预览已截断）";
            }
            note.append("diff_preview:\n").append(diff).append('\n');
        }
        return note.append("</worktree>").toString();
    }

    private String removeWorktreeAndUpdateRecord(SubagentRecord record, Path wt, String note) {
        String targetWorkspace = record.workspace();
        try {
            Optional<GitWorktrees.Meta> meta = worktrees.findByPath(wt);
            if (meta.isPresent()) {
                targetWorkspace = meta.get().base();
            }
            if (Files.exists(wt) || meta.isPresent()) {
                worktrees.remove(wt, true);
            }
        } catch (RuntimeException e) {
            throw new IllegalStateException("清理 Worktree 失败：" + e.getMessage(), e);
        }
        if (sessions != null && !record.childSessionId().isEmpty()) {
            sessions.moveToWorkspace(record.childSessionId(), targetWorkspace);
        }
        store.save(record.withWorktreeCleared(targetWorkspace, note));
        return note;
    }

    private String createChildSession(RunContext ctx, String displayName, String task, String childWorkspace,
        boolean inheritParentHistory) {
        if (sessions == null) {
            return "";
        }
        String parentProjectId = sessions.find(ctx.parentSessionId()).map(Session::projectId).orElse(null);
        String title =
            displayName != null && !displayName.isBlank() ? "子代理 · " + displayName : "子代理 · " + abbreviate(task, 24);
        Session child = sessions.createSession(title, childWorkspace, parentProjectId, false, ctx.parentSessionId());
        if (inheritParentHistory && conversations != null) {
            List<Message> parentMessages = ctx.parentHistory().get();
            if (parentMessages != null && !parentMessages.isEmpty()) {
                conversations.save(child.id(), parentMessages);
            }
        }
        return child.id();
    }

    private List<Message> loadPriorMessages(String childSessionId) {
        if (conversations == null || childSessionId == null || childSessionId.isBlank()) {
            return List.of();
        }
        return conversations.load(childSessionId);
    }

    private void saveConversation(String childSessionId, List<Message> messages) {
        if (conversations == null || childSessionId == null || childSessionId.isBlank() || messages == null) {
            return;
        }
        try {
            conversations.save(childSessionId, messages);
        } catch (RuntimeException e) {
            log.debug("保存子会话 {} 对话历史失败：{}", childSessionId, e.getMessage());
        }
    }

    static PermissionGate scopedPermissionGate(PermissionGate base, AgentScope scope, String roleName) {
        return SubagentPolicySupport.scopedPermissionGate(base, scope, roleName, false);
    }

    static PermissionGate scopedPermissionGate(PermissionGate base, AgentScope scope, String roleName,
        boolean allowNestedSpawn) {
        return SubagentPolicySupport.scopedPermissionGate(base, scope, roleName, allowNestedSpawn);
    }

    /** 中止并等待整棵后代树退出；必须在父代理释放工作区锁、收口 Worktree 之前完成。 */
    private void cancelDescendants(String parentChildSessionId) {
        cancelLiveAgents(liveSubtree(List.of(parentChildSessionId)), 3_000L);
    }

    /**
     * 按会话树逐层展开在途子代理：从 {@code roots} 里的会话开始，谁的 parentSessionId 命中当前层，
     * 谁的 childSessionId 就进入下一层。层数不设上限，depth-3 的曾孙代同样会出现在结果里。
     */
    private List<LiveAgent> liveSubtree(List<String> roots) {
        Set<String> visited = new LinkedHashSet<>();
        List<LiveAgent> matches = new ArrayList<>();
        List<String> frontier = roots;
        while (!frontier.isEmpty()) {
            List<String> next = new ArrayList<>();
            for (LiveAgent agent : liveAgents.values()) {
                if (agent.completion.isDone() || !visited.add(agent.agentId)
                    || !frontier.contains(agent.parentSessionId)) {
                    continue;
                }
                matches.add(agent);
                next.add(agent.childSessionId);
            }
            frontier = next;
        }
        return matches;
    }

    private static void cancelLiveAgents(List<LiveAgent> agents, long waitMillis) {
        for (LiveAgent agent : agents) {
            agent.cancel();
        }
        for (LiveAgent agent : agents) {
            awaitQuietly(agent, waitMillis);
        }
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

    private ModelSelection resolveModel(RunContext ctx, String requestedModel, String profileModel) {
        String desired = !requestedModel.isEmpty() ? requestedModel : profileModel;
        if (!desired.isEmpty()) {
            ModelClient found = ctx.alternateModels().get(desired);
            if (found == null) {
                found = ctx.routedModels().apply(desired);
            }
            if (found == null) {
                String names = String.join("、", ctx.alternateModels().keySet());
                return new ModelSelection(null,
                    "模型 " + desired + " 未配置（可用：" + (names.isEmpty() ? "仅父模型" : names) + "）");
            }
            return new ModelSelection(found, null);
        }
        try {
            return new ModelSelection(
                SubagentSupport.resolveRoutedClient(ctx.defaultClient(), ctx.childRoute().get(), ctx.routedModels()),
                null);
        } catch (IllegalStateException e) {
            return new ModelSelection(null, e.getMessage());
        }
    }

    private SubagentSummary toSummary(SubagentRecord record) {
        LiveAgent live = liveAgents.get(record.agentId());
        boolean isLive = live != null && !live.completion.isDone();
        boolean hasUnmerged = !record.worktreePath().isEmpty() && Files.isDirectory(Path.of(record.worktreePath()));
        String status = isLive ? "running" : record.status();
        List<PendingSubagentApproval> pending = isLive ? live.pendingApprovalsSnapshot() : List.of();
        String step = isLive ? live.currentStep : "";
        return new SubagentSummary(record.agentId(), record.parentSessionId(), record.childSessionId(), record.name(),
            record.role(), record.mode(), record.isolation(), record.workspace(), record.worktreePath(),
            record.worktreeBranch(), record.task(), status, record.stopReason(), record.summary(),
            record.changedFiles(), record.checks(), record.background(), isLive, hasUnmerged, record.createdAt(),
            record.updatedAt(), record.finishedAt(), record.ownedPaths(), pending, pending.size(), step);
    }

    private static void handleChildEvent(RunContext ctx, RunSession runSession, LiveAgent live, ExecutionState state,
        SessionEvent event) {
        if (event instanceof ToolStarted started) {
            String summary = SubagentSupport.stepSummary(started);
            live.currentStep = summary;
            state.recordToolStep(summary);
        } else if (event instanceof ApprovalRequired req) {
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
        emit(runSession,
            e -> SubagentSupport.forwardChildEvent(ctx.events(), e, live.agentId, state.completion,
                live.forwardApprovals),
            event);
    }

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
                String namespacedCallId = SubagentSupport.namespaceCallId(agentId, callId);
                CompletableFuture<Boolean> future =
                    withSession ? namespaced.register(sessionId, callId, toolName, argsSummary, args)
                        : namespaced.register(callId, toolName, argsSummary, args);
                live.pendingFutures.put(namespacedCallId, future);
                future.whenComplete((approved, error) -> live.pendingFutures.remove(namespacedCallId, future));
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

    private String acquireSharedWriter(String parentSessionId, String agentId, List<String> ownedPaths) {
        synchronized (sharedWriterLock) {
            List<ActiveWriter> active =
                activeSharedWriters.computeIfAbsent(parentSessionId, ignored -> new ArrayList<>());
            for (ActiveWriter existing : active) {
                if (existing.agentId().equals(agentId)) {
                    continue;
                }
                if (ownedPaths.isEmpty() || existing.ownedPaths().isEmpty()
                    || AgentScope.pathsMayOverlap(ownedPaths, existing.ownedPaths())) {
                    String scopeHint =
                        existing.ownedPaths().isEmpty() ? "整个工作区" : String.join("、", existing.ownedPaths());
                    return "当前工作区已有非隔离写子代理 " + existing.agentId() + "（负责范围：" + scopeHint
                        + "）正在运行；请等待其完成、改用 Git Worktree 隔离，或为并行写子代理指定互不重叠的 owned_paths。";
                }
            }
            active.add(new ActiveWriter(agentId, ownedPaths));
            return null;
        }
    }

    private void releaseSharedWriter(String parentSessionId, String agentId) {
        synchronized (sharedWriterLock) {
            List<ActiveWriter> active = activeSharedWriters.get(parentSessionId);
            if (active == null) {
                return;
            }
            active.removeIf(item -> item.agentId().equals(agentId));
            if (active.isEmpty()) {
                activeSharedWriters.remove(parentSessionId);
            }
        }
    }

    private RunSession sessionFor(String parentRunId) {
        String key = parentRunId == null || parentRunId.isBlank() ? "_default" : parentRunId;
        return runSessions.computeIfAbsent(key, ignored -> new RunSession());
    }

    private Semaphore slotsFor(String parentRunId, int depth, boolean writable) {
        String key = parentRunId == null || parentRunId.isBlank() ? "_default" : parentRunId;
        ConcurrentMap<String, ConcurrentMap<Integer, Semaphore>> table = writable ? writeDepthSlots : readDepthSlots;
        int permits =
            writable ? SpawnAgentTool.MAX_PARALLEL_WRITE_SUBAGENTS : SpawnAgentTool.MAX_PARALLEL_READ_SUBAGENTS;
        return table.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>()).computeIfAbsent(Math.max(0, depth),
            ignored -> new Semaphore(permits));
    }

    private CompletableFuture<Void> cancelSignalFor(String parentRunId) {
        if (parentRunId == null || parentRunId.isBlank()) {
            return new CompletableFuture<>();
        }
        return runCancelSignals.computeIfAbsent(parentRunId, ignored -> new CompletableFuture<>());
    }

    private void completeCancelSignal(String parentRunId) {
        if (parentRunId == null || parentRunId.isBlank()) {
            return;
        }
        CompletableFuture<Void> signal = runCancelSignals.remove(parentRunId);
        if (signal != null) {
            signal.complete(null);
        }
    }

    record RecoveryInfo(String agentId, String status, String stopReason, List<String> changedFiles,
        List<String> checks, String completedProgress) {
    }

    static void recordToolStep(List<String> recentSteps, AtomicInteger counter, SessionEvent event) {
        if (!(event instanceof ToolStarted started)) {
            return;
        }
        counter.incrementAndGet();
        String step = SubagentSupport.stepSummary(started);
        if (step.isBlank()) {
            return;
        }
        if (recentSteps.size() >= MAX_RECENT_PROGRESS_STEPS) {
            recentSteps.removeFirst();
        }
        recentSteps.add(step);
    }

    static String formatCompletedProgress(List<String> recentSteps, int totalSteps, List<String> changedFiles,
        List<String> checks) {
        int changedCount = changedFiles == null ? 0 : changedFiles.size();
        int checkCount = checks == null ? 0 : checks.size();
        if (totalSteps > 0) {
            StringBuilder out = new StringBuilder("已执行 ").append(totalSteps).append(" 步工具调用");
            if (changedCount > 0 || checkCount > 0) {
                out.append("（改动 ").append(changedCount).append(" 文件、完成 ").append(checkCount).append(" 项检查）");
            }
            if (recentSteps != null && !recentSteps.isEmpty()) {
                out.append("；最近步骤：").append(String.join("；", recentSteps));
            }
            return out.toString();
        }
        if (changedCount > 0 || checkCount > 0) {
            return "已产生 " + changedCount + " 个文件改动、" + checkCount + " 项检查";
        }
        return "尚无已完成工具步骤，可沿用上下文直接续跑";
    }

    static String recoveryBlock(RecoveryInfo info, String worktreeBranch, String nextAction) {
        StringBuilder out = new StringBuilder("\n\n<subagent_recovery>\n");
        out.append("resumeAgentId: ").append(info.agentId()).append('\n');
        out.append("status: ").append(info.status()).append('\n');
        out.append("stop_reason: ").append(info.stopReason()).append('\n');
        out.append("changed_files: ").append(info.changedFiles() == null ? List.of() : info.changedFiles())
            .append('\n');
        out.append("checks: ").append(info.checks() == null ? List.of() : info.checks()).append('\n');
        out.append("completed_progress: ").append(info.completedProgress()).append('\n');
        if (worktreeBranch != null && !worktreeBranch.isBlank()) {
            out.append("worktree_branch: ").append(worktreeBranch).append('\n');
        }
        out.append("next_action: ").append(nextAction).append('\n');
        return out.append("</subagent_recovery>").toString();
    }

    private static String buildRecovery(ExecutionPlan plan, ExecutionState state, String code) {
        return recoveryBlock(new RecoveryInfo(plan.agentId(), state.finalStatus, code, state.finalChanged,
            state.finalChecks, state.progressSummary()), state.finalWorktreeBranch, runtimeResumeHint(plan.agentId()));
    }

    private static String runtimeResumeHint(String agentId) {
        return "可调用 spawn_agent(resumeAgentId=\"" + agentId + "\", task=\"继续未完成部分\") 或 send_agent_message(agent_id=\""
            + agentId + "\", message=\"...\") 断点续跑，无需从头重来。";
    }

    private record ModelSelection(ModelClient client, String error) {
    }

    private record WorktreeFinalization(String worktreePath, String worktreeBranch, List<String> changedFiles,
        String note) {
    }

    private record CoordinatorBinding(String rootRunId, Consumer<String> notifier) {
    }

    private record ActiveWriter(String agentId, List<String> ownedPaths) {
    }

    private record ChildToolBindings(ToolRegistry tools, PermissionGate gate, ApprovalBroker approvals,
        AgentLoop.Config config, Consumer<SessionEvent> sink, BooleanSupplier cancelled) {
    }

    private record ChildE2eBinding(ToolRegistry tools, AgentScope scope, List<Path> extraRoots,
        BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
    }

    private record ChildRuntime(AgentLoop loop, Consumer<SessionEvent> childSink, BooleanSupplier cancelled,
        boolean isolatedSnapshots, String rootSessionId) {
    }

    private record SettlementContext(String code, String closing, String manifest, String worktreeNote,
        List<String> parentChanged, boolean flag) {
    }

    private record FinishedReport(String text, boolean ok, String stopReason, boolean partial) {
    }

    private record StopHookSummary(String status, String stopReason, String summary, List<String> changedFiles,
        List<String> checks, String workspace, long durationMs) {
    }

    private static final class ExecutionState {
        final long startedAtNanos = System.nanoTime();
        final SubagentSupport.ArtifactCollector artifacts = new SubagentSupport.ArtifactCollector();
        final AtomicReference<RunCompleted> completion = new AtomicReference<>();
        final AtomicInteger completedToolSteps = new AtomicInteger();
        final List<String> recentSteps = new ArrayList<>();
        boolean slotHeld;
        boolean finishedSent;
        String finalStatus = "failed";
        String finalStopReason = "UNKNOWN";
        String finalSummary = "";
        List<String> finalChanged = List.of();
        List<String> finalChecks = List.of();
        String finalWorktreePath;
        String finalWorktreeBranch;
        String finalWorkspace;
        ToolResult toolResult = ToolResult.text("ERROR: 子代理执行中断");
        ToolRegistry childTools;
        ServiceHarness activeServiceHarness;
        String serviceSessionId = "";
        String subagentRunId = "";

        ExecutionState(RunContext ctx, ExecutionPlan plan) {
            this.finalWorktreePath = plan.worktreePath() == null ? "" : plan.worktreePath().toString();
            this.finalWorktreeBranch = plan.worktreeBranch();
            this.finalWorkspace = plan.worktreePath() != null ? plan.worktreePath().toString() : ctx.workspace();
        }

        void applyWorktree(RunContext ctx, WorktreeFinalization wtFinal) {
            this.finalWorktreePath = wtFinal.worktreePath();
            this.finalWorktreeBranch = wtFinal.worktreeBranch();
            this.finalWorkspace = wtFinal.worktreePath().isEmpty() ? ctx.workspace() : wtFinal.worktreePath();
            this.finalChanged = wtFinal.changedFiles();
        }

        synchronized void recordToolStep(String step) {
            completedToolSteps.incrementAndGet();
            if (step == null || step.isBlank()) {
                return;
            }
            if (recentSteps.size() >= MAX_RECENT_PROGRESS_STEPS) {
                recentSteps.removeFirst();
            }
            recentSteps.add(step);
        }

        synchronized String progressSummary() {
            return formatCompletedProgress(List.copyOf(recentSteps), completedToolSteps.get(), finalChanged,
                finalChecks);
        }

        SubagentOutcome toOutcome() {
            return new SubagentOutcome(finalStatus, finalChanged, finalChecks, toolResult);
        }

        StopHookSummary toStopHookSummary() {
            long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos));
            return new StopHookSummary(finalStatus, finalStopReason, finalSummary, finalChanged, finalChecks,
                finalWorkspace, durationMs);
        }
    }

}
