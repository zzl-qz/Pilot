package com.pilot.server.multi;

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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.http.BoundedHttp;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.multi.profile.AgentProfile;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator.WriteGuard;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.provider.WireClient;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.multi.JdbcSubagentStore.SubagentRecord;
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

    private static final Set<String> FORBIDDEN_TOOLS =
        Set.of(ToolNames.SPAWN_AGENT, ToolNames.SEND_AGENT_MESSAGE, ToolNames.WAIT_AGENTS, ToolNames.CLOSE_AGENT,
            ToolNames.MERGE_AGENT_WORKTREE, ToolNames.COORDINATE_SESSION, ToolNames.RUN_PIPELINE, ToolNames.MAP_REDUCE,
            ToolNames.PROMOTE_GOAL, ToolNames.UPDATE_PLAN, ToolNames.STOP_COMMAND, ToolNames.WAIT_UNTIL,
            ToolNames.RECORD_RESEARCH, ToolNames.ASK_USER, ToolNames.BROWSER_AGENT);
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();
    private static final int MAX_WORKTREE_PREVIEW_CHARS = 4_000;

    private final SessionService sessions;
    private final ConversationRepository conversations;
    private final JdbcSubagentStore store;
    private final WorkspaceToolFactory toolFactory;
    /** 子代理命令登记表：worktree 交回/删除前据此判断子代理是否仍有后台命令在跑。 */
    private volatile CommandTaskManager commandTasks;
    private final ExecutorService backgroundPool = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentMap<String, RunSession> runSessions = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, LiveAgent> liveAgents = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CoordinatorBinding> coordinatorNotifiers = new ConcurrentHashMap<>();
    /** 非隔离写子代理同会话写锁表：支持声明互不重叠 owned_paths 的子代理安全并行，未声明或路径重叠时严格互斥（绝不阻塞防死锁）。 */
    private final Object sharedWriterLock = new Object();
    private final Map<String, List<ActiveWriter>> activeSharedWriters = new LinkedHashMap<>();
    private GitWorktrees worktrees;
    private SwarmBoardService swarmBoard;
    private EffectivePermissionResolver effectivePermissions;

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
        for (LiveAgent live : liveAgents.values()) {
            live.cancel();
        }
        backgroundPool.shutdownNow();
    }

    public static final int MAX_SUBAGENT_DEPTH = 3;

    /** 子 Agent 嵌套深度、根会话归属、工作流写门禁与后台完成通知配置（主 Agent 为第 0 层，最多允许 3 层嵌套派生）。 */
    public record Nesting(int depth, int maxDepth, Consumer<String> parentNotifier, String rootSessionId,
        BooleanSupplier writesAllowed, boolean swarmActive) {
        public static final Nesting ROOT = new Nesting(0, MAX_SUBAGENT_DEPTH, null, "", () -> true, false);

        public Nesting(int depth, int maxDepth, Consumer<String> parentNotifier) {
            this(depth, maxDepth, parentNotifier, "", () -> true, false);
        }

        public Nesting {
            depth = Math.max(0, depth);
            maxDepth = maxDepth <= 0 ? MAX_SUBAGENT_DEPTH : Math.min(maxDepth, MAX_SUBAGENT_DEPTH);
            rootSessionId = rootSessionId == null ? "" : rootSessionId.strip();
            writesAllowed = writesAllowed == null ? () -> true : writesAllowed;
        }

        public static Nesting root(Consumer<String> parentNotifier) {
            return new Nesting(0, MAX_SUBAGENT_DEPTH, parentNotifier, "", () -> true, false);
        }

        public static Nesting root(Consumer<String> parentNotifier, String rootSessionId, BooleanSupplier writesAllowed,
            boolean swarmActive) {
            return new Nesting(0, MAX_SUBAGENT_DEPTH, parentNotifier, rootSessionId, writesAllowed, swarmActive);
        }

        public Nesting child(Consumer<String> childParentNotifier, String fallbackRootSessionId) {
            String effectiveRoot = rootSessionId.isEmpty() ? fallbackRootSessionId : rootSessionId;
            return new Nesting(depth + 1, maxDepth, childParentNotifier, effectiveRoot, writesAllowed, swarmActive);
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
        WriteGuard writeGuard, Nesting nesting, Thread parentWorkerThread) {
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
                parentCancelled, usageSink, profiles, budget, writeGuard, Nesting.ROOT, null);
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
                parentCancelled, usageSink, profiles, budget, writeGuard, nesting, null);
        }

        public RunContext(String parentSessionId, String parentRunId, String workspace, List<Path> extraRoots,
            boolean planMode, ModelClient defaultClient, Map<String, ModelClient> alternateModels,
            Supplier<String> childRoute, Function<String, ModelClient> routedModels, ToolRegistry parentTools,
            PermissionGate permissionGate, ApprovalBroker approvals, AgentLoop.Config parentConfig,
            Supplier<List<Message>> parentHistory, Consumer<SessionEvent> events, BooleanSupplier parentCancelled,
            SpawnAgentTool.UsageSink usageSink, AgentProfileCatalog profiles, SpawnAgentTool.Budget budget) {
            this(parentSessionId, parentRunId, workspace, extraRoots, planMode, defaultClient, alternateModels,
                childRoute, routedModels, parentTools, permissionGate, approvals, parentConfig, parentHistory, events,
                parentCancelled, usageSink, profiles, budget, null, Nesting.ROOT, null);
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
                    return ToolResult.text(
                        "已向运行中的子代理 " + agentId + " 发送实时纠偏消息，将在下一步生效。可继续推进或调用 wait_agents 等待结果。");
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
            return ToolResult.text("ERROR: 没有找到属于当前会话的子代理 " + agentId);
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
            return ToolResult.text("ERROR: 未找到以下子代理：" + String.join("、", unknownIds));
        }

        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(clampedTimeout);
        while (!activeTargets.isEmpty()) {
            if (ctx.parentCancelled().getAsBoolean() || Thread.currentThread().isInterrupted()) {
                break;
            }
            boolean done = waitAny ? activeTargets.stream().anyMatch(agent -> agent.completion.isDone())
                : activeTargets.stream().allMatch(agent -> agent.completion.isDone());
            if (done || System.nanoTime() >= deadlineNanos) {
                break;
            }
            try {
                Thread.sleep(150L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        StringBuilder report = new StringBuilder();
        LinkedHashSet<String> allChanged = new LinkedHashSet<>();
        LinkedHashSet<String> allChecks = new LinkedHashSet<>();
        int pendingCount = 0;
        for (String id : targetIds) {
            if (unknownIds.contains(id)) {
                report.append("### ").append(id).append("（不存在）\n\n");
                continue;
            }
            LiveAgent live = tracked.getOrDefault(id, liveAgents.get(id));
            if (live != null && !live.completion.isDone()) {
                pendingCount++;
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
                        report.append(worktreeReport(sessionFor(ctx.parentRunId()), record, preview));
                    }
                }
                report.append("\n\n");
            }
        }
        String header = pendingCount == 0 ? "已回收 " + targetIds.size() + " 个子代理结果：\n\n"
            : "子代理等待返回（仍有 " + pendingCount + " 个在运行）：\n\n";
        return new ToolResult(header + report.toString().strip(), List.copyOf(allChanged), List.copyOf(allChecks));
    }

    /** 旧运行和未成功结束的检查仅保留在子代理历史，不能作为当前主工作区的验收证据。 */
    private static boolean canForwardChecks(RunContext ctx, String parentRunId, String status) {
        return "done".equals(status) && parentRunId != null && !parentRunId.isBlank()
            && parentRunId.equals(ctx.parentRunId());
    }

    /** 停止运行中的子代理或关闭空闲子代理；可选择是否同时丢弃其未合入的 Worktree 分支。 */
    public ToolResult closeAgent(String parentSessionId, String rawAgentId, boolean discardWorktree) {
        String agentId = SubagentSupport.text(rawAgentId);
        if (agentId.isEmpty()) {
            return ToolResult.text("ERROR: agent_id 不能为空");
        }
        SubagentRecord record = store.find(agentId).orElse(null);
        if (record == null || !record.parentSessionId().equals(parentSessionId)) {
            return ToolResult.text("ERROR: 没有找到属于当前会话的子代理 " + agentId);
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
        List<LiveAgent> direct = liveAgents.values().stream()
            .filter(agent -> !agent.completion.isDone()
                && (parentRunId.equals(agent.parentRunId) || pipelineRunId.equals(agent.parentRunId)))
            .toList();
        List<LiveAgent> all = new ArrayList<>(direct);
        // 孙代往往与直接子代理同属一个 parentRunId，子树遍历会再命中一次，去重避免重复 abort 与重复等待。
        for (LiveAgent descendant : liveSubtree(direct.stream().map(agent -> agent.childSessionId).toList())) {
            if (!all.contains(descendant)) {
                all.add(descendant);
            }
        }
        cancelLiveAgents(all, 5_000L);
        runSessions.remove(parentRunId);
        runSessions.remove(pipelineRunId);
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
            .orElseThrow(() -> new NoSuchElementException("没有找到子代理：" + agentId));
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
            .orElseThrow(() -> new NoSuchElementException("没有找到子代理：" + agentId));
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
            .orElseThrow(() -> new NoSuchElementException("没有找到子代理：" + agentId));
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
        String commandSession = sharedMainWorkspace ? ctx.nesting().effectiveRootSessionId(ctx.parentSessionId())
            : plan.agentId();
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

        if (plan.background()) {
            backgroundPool.submit(() -> executeInternal(ctx, runSession, plan, live));
            StringBuilder note = new StringBuilder();
            note.append("子代理已在后台启动。\n");
            note.append("agent_id: ").append(plan.agentId()).append('\n');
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
        SubagentOutcome outcome = executeInternal(ctx, runSession, plan, live);
        return outcome.toolResult();
    }

    private SubagentOutcome executeInternal(RunContext ctx, RunSession runSession, ExecutionPlan plan, LiveAgent live) {
        // 后台子代理拥有独占线程，前台子代理则可能跑在 ToolTurn 的虚拟线程上：两种情况下
        // close_agent/取消都必须能登记到当前执行线程并打断它，但父运行自身的线程绝不登记（会连带打断父 AgentLoop）。
        if (plan.background() || !ctx.parentWorkerThread().equals(Thread.currentThread())) {
            live.workerThread = Thread.currentThread();
        }
        SubagentSupport.ArtifactCollector artifacts = new SubagentSupport.ArtifactCollector();
        AtomicReference<RunCompleted> completion = new AtomicReference<>();
        boolean slotHeld = false;
        boolean finishedSent = false;
        String finalStatus = "failed";
        String finalStopReason = "UNKNOWN";
        String finalSummary = "";
        List<String> finalChanged = List.of();
        List<String> finalChecks = List.of();
        String finalWorktreePath = plan.worktreePath() == null ? "" : plan.worktreePath().toString();
        String finalWorktreeBranch = plan.worktreeBranch();
        String finalWorkspace = plan.worktreePath() != null ? plan.worktreePath().toString() : ctx.workspace();
        ToolResult toolResult = ToolResult.text("ERROR: 子代理执行中断");
        ToolRegistry childTools = null;

        Semaphore depthSlots = runSession.slotsForDepth(ctx.nesting().depth());
        try {
            live.currentStep = "等待并发槽位";
            acquireDepthSlot(depthSlots, live, ctx.parentCancelled());
            slotHeld = true;
            live.currentStep = "思考中";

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
            childTools = withoutRecursion(ctx.parentTools(), scopedChildTools(plan, ctx, new ChildToolScope(
                finalWorkspace, effectiveScope, childExtraRoots, isolatedSnapshots, childWriteGuard,
                sandboxEnabled)));
            if (swarmBoard != null) {
                childTools.register(new SwarmBoardTool(swarmBoard, rootSessionId, plan.agentId()));
                childTools.enable(List.of(ToolNames.SWARM_BOARD));
            }
            PermissionGate baseChildGate =
                scopedPermissionGate(ctx.permissionGate(), effectiveScope, plan.role(), allowNestedSpawn);
            // 当主会话存在 ApprovalBroker 时，前后台子代理均支持按 agentId 归组的可挂起审批；仅无 broker 的 headless 后台场景默认自动拒绝。
            boolean hasBroker = ctx.approvals() != null;
            PermissionGate childGate =
                plan.background() && !hasBroker ? backgroundAutoDenyGate(baseChildGate) : baseChildGate;
            ApprovalBroker childApprovals =
                hasBroker ? trackSubagentApprovals(ctx.approvals(), plan.agentId(), live) : ApprovalBroker.denyAll();
            boolean forwardApprovals = hasBroker;
            live.configureApprovals(childApprovals, forwardApprovals);

            int effectiveMaxSteps = resolveMaxSteps(plan.profile(), ctx.budget());
            AgentLoop.Config childConfig = buildChildConfig(ctx.parentConfig(), effectiveMaxSteps, plan, effectiveScope,
                childDepth, ctx.nesting().maxDepth(), hasBroker);

            BooleanSupplier childCancelled = () -> live.cancelled.get() || ctx.parentCancelled().getAsBoolean();
            ModelClient bounded = SubagentSupport.boundedClient(plan.client(), effectiveMaxSteps + 1,
                "子代理已达到独立模型请求上限 " + (effectiveMaxSteps + 1) + "，返回已有证据给父代理收尾。", runSession.runRequests,
                ctx.budget().maxRequestsPerRun(),
                "本轮所有子代理累计模型请求已达到 " + ctx.budget().maxRequestsPerRun() + "，请由父代理合并已有证据并收尾。", ctx.usageSink());

            Consumer<SessionEvent> childSink = event -> handleChildEvent(ctx, runSession, live, completion, event);
            if (allowNestedSpawn) {
                RunContext nestedCtx = new RunContext(plan.childSessionId(), ctx.parentRunId(), finalWorkspace,
                    childExtraRoots, ctx.planMode() || !"write".equals(plan.mode()), plan.client(),
                    ctx.alternateModels(), ctx.childRoute(), ctx.routedModels(), childTools, childGate, childApprovals,
                    childConfig, () -> loadPriorMessages(plan.childSessionId()), childSink, childCancelled,
                    ctx.usageSink(), ctx.profiles(), ctx.budget(), childWriteGuard,
                    ctx.nesting().child(notice -> live.offerSteering(Message.user(notice)), rootSessionId),
                    ctx.parentWorkerThread());
                SpawnAgentTool nestedSpawn = new SpawnAgentTool(plan.client(), childTools, childGate, childApprovals,
                    childConfig, () -> loadPriorMessages(plan.childSessionId()), childSink, childCancelled,
                    ctx.usageSink(), ctx.profiles(), ctx.budget()).withRuntime(this, nestedCtx);
                childTools.register(nestedSpawn);
                childTools.register(new WaitAgentsTool(this, nestedCtx));
                childTools.register(new CloseAgentTool(this, plan.childSessionId()));
                childTools.enable(List.of(ToolNames.SPAWN_AGENT, ToolNames.WAIT_AGENTS, ToolNames.CLOSE_AGENT));
            }

            AgentLoop loop =
                new AgentLoop(bounded, childTools, childGate, childApprovals, childConfig, childCancelled::getAsBoolean)
                    .withExecutionPolicy(artifacts).withPendingMessages(live.steeringQueue::poll)
                    .withCompletionClaim(live::claimCompletion);
            wireContextShrinkListener(loop, childTools);

            List<Message> prior = loadPriorMessages(plan.childSessionId());
            boolean swarmOn =
                ctx.nesting().swarmActive() || (swarmBoard != null && swarmBoard.hasActivity(rootSessionId));
            String prompt = buildPrompt(plan, swarmOn);
            live.seedMessages(prior, prompt);
            Consumer<List<Message>> checkpoint = msgs -> {
                live.updateMessages(msgs);
                saveConversation(plan.childSessionId(), msgs);
            };

            AgentLoop.Result result;
            // 非隔离写入子代理在主工作区落盘，必须挂到父 run 的撤销快照作用域：快照上下文按线程绑定，
            // 前台子代理跑在 ToolTurn 虚拟线程上，不显式 attach 就会在无上下文线程上写盘从而漏掉撤销快照。
            AutoCloseable snapshotScope = !isolatedSnapshots ? toolFactory.attachSnapshotScope(ctx.snapshotRunId())
                : () -> {
                };
            try (AutoCloseable attachedSnapshot = snapshotScope) {
                result = loop.run(prompt, prior, childSink, checkpoint);
            } catch (Exception scopeCloseError) {
                if (scopeCloseError instanceof RuntimeException runtimeError) {
                    throw runtimeError;
                }
                if (scopeCloseError instanceof InterruptedException interruptedError) {
                    throw interruptedError;
                }
                throw new IllegalStateException("子代理快照作用域关闭失败", scopeCloseError);
            }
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

            // 后代必须先收掉再收口 worktree：嵌套后台子代理可能仍在同一个目录里写盘。
            cancelDescendants(plan.childSessionId());
            // Worktree 后置收口：无改动自动清理；有改动保留分支与真实文件清单，不自动写回主工作区
            WorktreeFinalization wtFinal = finalizeWorktree(ctx, runSession, plan, artifacts.changedPaths());
            finalWorktreePath = wtFinal.worktreePath();
            finalWorktreeBranch = wtFinal.worktreeBranch();
            finalWorkspace = wtFinal.worktreePath().isEmpty() ? ctx.workspace() : wtFinal.worktreePath();
            finalChanged = wtFinal.changedFiles();
            finalChecks = artifacts.checks();
            // 独立 Worktree 中的改动与校验尚未合入主工作区，不能上报为父工作区已改文件，否则会误触发父循环的 CompletionGate/LintGate
            boolean isolatedWorktree = plan.worktreePath() != null;
            List<String> parentChanged = isolatedWorktree ? List.of() : finalChanged;
            String manifest =
                resultManifest(plan, ctx.nesting().depth() + 1, finalChanged, finalChecks, completion.get());
            String closing = SubagentSupport.truncateSummary(result == null ? "" : result.finalText());
            boolean cancelled = childCancelled.getAsBoolean() || Thread.currentThread().isInterrupted();
            if (cancelled || (result != null && result.failed())) {
                String code =
                    cancelled ? RunFailureCode.CANCELLED.name() : Objects.toString(result.failureCode(), "UNKNOWN");
                finalStopReason = code;
                if (RunFailureCode.CANCELLED.is(code)) {
                    finalStatus = "stopped";
                    finalSummary = cancelled || closing.isBlank() ? "子代理已中止，遗留改动需重新核实。" : closing;
                    String text = "[子代理已中止]\n" + finalSummary + manifest + wtFinal.note() + agentLine(plan);
                    emit(runSession, ctx.events(), new SubagentFinished(plan.agentId(), finalSummary, false, code,
                        false, plan.childSessionId(), finalWorktreePath, finalWorktreeBranch, finalChanged));
                    finishedSent = true;
                    toolResult = new ToolResult(text, parentChanged, List.of());
                } else if (SubagentSupport.hasAuthoredConclusion(closing, code)) {
                    finalStatus = "partial";
                    String header = "[子代理阶段结算：" + SubagentSupport.settlementNote(code) + "]";
                    finalSummary = header + "\n\n" + closing;
                    String report = finalSummary + manifest + wtFinal.note() + agentLine(plan);
                    emit(runSession, ctx.events(), new SubagentFinished(plan.agentId(), report, false, code, true,
                        plan.childSessionId(), finalWorktreePath, finalWorktreeBranch, finalChanged));
                    finishedSent = true;
                    toolResult = new ToolResult(report, parentChanged, List.of());
                } else {
                    finalStatus = "failed";
                    finalSummary = "子代理未完成：" + code;
                    String report = "ERROR: " + finalSummary + manifest + wtFinal.note() + agentLine(plan);
                    emit(runSession, ctx.events(), new SubagentFinished(plan.agentId(), report, false, code, false,
                        plan.childSessionId(), finalWorktreePath, finalWorktreeBranch, finalChanged));
                    finishedSent = true;
                    toolResult = new ToolResult(report, parentChanged, List.of());
                }
            } else {
                finalStatus = "done";
                finalStopReason = "COMPLETED";
                finalSummary = closing.isBlank() ? "子代理完成，但没有返回文本结论。" : closing;
                if (isolatedWorktree && finalChanged.isEmpty()) {
                    finalSummary = "[无可合入改动] 本轮仅有核查结论，若任务要求修改文件，仍需补做。\n" + finalSummary;
                }
                String report = finalSummary + manifest;
                emit(runSession, ctx.events(), new SubagentFinished(plan.agentId(), report, true, "COMPLETED", false,
                    plan.childSessionId(), finalWorktreePath, finalWorktreeBranch, finalChanged));
                finishedSent = true;
                toolResult = new ToolResult(report + wtFinal.note() + agentLine(plan), parentChanged,
                    isolatedWorktree ? List.of() : finalChecks);
            }
        } catch (SlotCancelledException e) {
            finalStatus = "stopped";
            finalStopReason = "CANCELLED";
            finalSummary = "子代理等待并发槽位时已取消。";
            String report = "ERROR: " + finalSummary;
            if (!finishedSent) {
                emit(runSession, ctx.events(), new SubagentFinished(plan.agentId(), report, false, "CANCELLED", false,
                    plan.childSessionId(), finalWorktreePath, finalWorktreeBranch, finalChanged));
                finishedSent = true;
            }
            toolResult = ToolResult.text(report);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finalStatus = "stopped";
            finalStopReason = "INTERRUPTED";
            finalSummary = "子代理等待或执行时被中断。";
            String report = "ERROR: " + finalSummary;
            if (!finishedSent) {
                emit(runSession, ctx.events(), new SubagentFinished(plan.agentId(), report, false, "INTERRUPTED", false,
                    plan.childSessionId(), finalWorktreePath, finalWorktreeBranch, finalChanged));
                finishedSent = true;
            }
            toolResult = ToolResult.text(report);
        } catch (RuntimeException e) {
            log.warn("子代理 {} 执行异常", plan.agentId(), e);
            finalStatus = "failed";
            finalStopReason = "RUNTIME_ERROR";
            String reason = "子代理异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            finalSummary = reason;
            finalChanged = artifacts.changedPaths();
            finalChecks = artifacts.checks();
            if (plan.worktreePath() != null) {
                cancelDescendants(plan.childSessionId());
                try {
                    WorktreeFinalization wtFinal = finalizeWorktree(ctx, runSession, plan, finalChanged);
                    finalWorktreePath = wtFinal.worktreePath();
                    finalWorktreeBranch = wtFinal.worktreeBranch();
                    finalWorkspace = wtFinal.worktreePath().isEmpty() ? ctx.workspace() : wtFinal.worktreePath();
                    finalChanged = wtFinal.changedFiles();
                } catch (RuntimeException cleanupError) {
                    log.debug("异常退出后收口 Worktree 失败 {}", plan.worktreePath(), cleanupError);
                }
            }
            boolean isolatedWorktree = plan.worktreePath() != null;
            List<String> parentChanged = isolatedWorktree ? List.of() : finalChanged;
            String report = "ERROR: " + reason
                + resultManifest(plan, ctx.nesting().depth() + 1, finalChanged, finalChecks, completion.get());
            if (!finishedSent) {
                emit(runSession, ctx.events(), new SubagentFinished(plan.agentId(), report, false, "RUNTIME_ERROR",
                    false, plan.childSessionId(), finalWorktreePath, finalWorktreeBranch, finalChanged));
                finishedSent = true;
            }
            toolResult = new ToolResult(report, parentChanged, List.of());
        } finally {
            // 子代理退出前必须先收掉整棵后代树：嵌套后台子代理仍可能在父锁释放后继续写工作区或删 worktree。
            // 无论正常结束、异常还是取消都要执行，因此放在 finally 最前面。
            cancelDescendants(plan.childSessionId());
            if (childTools != null) {
                childTools.close();
            }
            if (slotHeld) {
                depthSlots.release();
            }
            if (plan.sharedWriterAcquired()) {
                releaseSharedWriter(ctx.nesting().effectiveRootSessionId(ctx.parentSessionId()), plan.agentId());
            }
            live.clearPendingApprovals("子代理已结束");
            live.currentStep = "";
            SubagentRecord current = store.find(plan.agentId()).orElse(plan.initialRecord());
            store.save(current.withFinished(finalStatus, finalStopReason, finalSummary, finalChanged, finalChecks,
                finalWorkspace, finalWorktreePath, finalWorktreeBranch));
            SubagentOutcome outcome = new SubagentOutcome(finalStatus, finalChanged, finalChecks, toolResult);
            live.completion.complete(outcome);
            liveAgents.remove(plan.agentId(), live);
            if (plan.background() && ctx.nesting().parentNotifier() != null) {
                try {
                    ctx.nesting().parentNotifier()
                        .accept(buildBackgroundCompletionNotice(plan, ctx.nesting().depth() + 1, finalStatus,
                            finalSummary, finalChanged, finalChecks, finalWorktreeBranch));
                } catch (RuntimeException notifyError) {
                    log.debug("后台子代理 {} 完成通知父代理跳过: {}", plan.agentId(), notifyError.getMessage());
                }
            }
        }
        return live.completion.getNow(new SubagentOutcome(finalStatus, finalChanged, finalChecks, toolResult));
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

    private static AgentScope buildScope(String mode, AgentProfile profile, List<String> ownedPaths) {
        boolean writable = "write".equals(mode);
        AgentScope scope = profile == null
            ? (writable ? AgentScope.readWrite(List.of(), List.of()) : AgentScope.readOnly(List.of(), List.of()))
            : profile.scope().withWritable(writable);
        if (writable && !ownedPaths.isEmpty()) {
            scope = scope.withWritableFiles(ownedPaths);
        }
        return scope;
    }

    private static int resolveMaxSteps(AgentProfile profile, SpawnAgentTool.Budget budget) {
        if (profile != null && profile.maxSteps() >= 2) {
            return profile.maxSteps();
        }
        return budget.maxSteps();
    }

    private static AgentLoop.Config buildChildConfig(AgentLoop.Config parent, int maxSteps, ExecutionPlan plan,
        AgentScope scope, int childDepth, int maxDepth, boolean hasApprovalBroker) {
        String isolationPrompt = "write".equals(plan.mode()) ? WRITE_ISOLATION_PROMPT
            : (!scope.allowCommands().isEmpty() ? VERIFY_ISOLATION_PROMPT : READ_ISOLATION_PROMPT);
        String depthClause = childDepth < maxDepth
            ? " 当前嵌套深度 " + childDepth + "/" + maxDepth + "（必要时可继续派生子代理，受总深度 " + maxDepth + " 层上限约束）。"
            : " 当前已达最大嵌套深度 " + childDepth + "/" + maxDepth + "，严禁再派生子代理。";
        String approvalClause = "";
        if (plan.background()) {
            approvalClause = hasApprovalBroker ? " 你正在后台并行模式下运行：需要确认的工具会挂起到子代理操控台等待用户就地审批，请清晰说明操作意图并避免无谓的高风险调用。"
                : " 你正在后台并行模式下运行：未预审批的工具将被自动拒绝且不会弹窗等待，如遇权限限制请改用只读/已授权工具并在结论中汇报阻塞。";
        }
        AgentLoop.Config base =
            SubagentSupport.subagentConfig(parent, maxSteps, isolationPrompt + depthClause + approvalClause);
        if (plan.profile() == null || plan.profile().prompt().isBlank()) {
            return base;
        }
        return SpawnAgentTool.roleConfig(base, plan.profile());
    }

    private static String buildPrompt(ExecutionPlan plan, boolean swarmActive) {
        String goal = plan.profile() == null ? plan.task() : plan.profile().prefixGoal(plan.task());
        String prompt;
        if (plan.resuming()) {
            prompt = "继续当前子代理任务。对话历史中已保留你先前的结论与工作上下文，不要从头重复读取未变化文件。新的指令：" + goal;
        } else if ("write".equals(plan.mode())) {
            prompt = PROMPTS.render("subagent/task-write", Map.of("task", goal)).strip();
        } else {
            prompt = PROMPTS.render("subagent/task", Map.of("task", goal)).strip();
        }
        if (plan.worktreePath() != null) {
            prompt = prompt + "\n当前工作目录是独立 Git Worktree：" + plan.worktreePath() + "（分支 " + plan.worktreeBranch()
                + "），不要试图访问或修改父工作区。";
        } else if (!plan.downgradeNote().isEmpty()) {
            prompt = prompt + "\n" + plan.downgradeNote();
        }
        if (!plan.ownedPaths().isEmpty()) {
            prompt = prompt + "\n你的负责可写范围（owned_paths）：" + String.join("、", plan.ownedPaths())
                + "（可读全仓作参考，禁止修改范围外的文件，如需改公共文件请在结论中向父代理说明）。";
        }
        if (swarmActive) {
            prompt = prompt
                + "\n[蜂群消息板已启用] 可调用 swarm_board(action=\"status\"|\"claim_task\"|\"post\"|\"complete_task\") 与对等子代理及 @coordinator 协同；你的成员标识为 "
                + plan.agentId() + "。";
        }
        return prompt;
    }

    /**
     * 作用域权限门：
     * - 校验工具白名单、路径白名单；
     * - 只读角色禁止一切写文件工具，但允许声明了 {@code commands} 白名单的角色（如 {@code verifier}）
     *   执行白名单内的验证命令，再交由父会话权限门把关；
     * - 透传 {@link PermissionGate#supportsParallelPrecheck()}，让子代理内部也能并发读文件。
     */
    static PermissionGate scopedPermissionGate(PermissionGate base, AgentScope scope, String roleName) {
        return scopedPermissionGate(base, scope, roleName, false);
    }

    static PermissionGate scopedPermissionGate(PermissionGate base, AgentScope scope, String roleName,
        boolean allowNestedSpawn) {
        String label = roleName == null || roleName.isBlank() ? "子代理" : "代理 " + roleName;
        return new PermissionGate() {
            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                if (ToolNames.SWARM_BOARD.equals(call.name())) {
                    return PermissionResult.allow();
                }
                if (allowNestedSpawn && (ToolNames.SPAWN_AGENT.equals(call.name())
                    || ToolNames.WAIT_AGENTS.equals(call.name()) || ToolNames.CLOSE_AGENT.equals(call.name()))) {
                    return PermissionResult.allow();
                }
                if (!scope.allowsTool(call.name())) {
                    return PermissionResult.deny(label + " 不允许使用工具 " + call.name());
                }
                Map<String, Object> callArgs = call.args();
                if (ToolNames.RUN_COMMAND.equals(call.name())) {
                    String cmd = callArgs == null ? "" : SubagentSupport.text(callArgs.get("command"));
                    if (!scope.writable() && scope.allowCommands().isEmpty()) {
                        return PermissionResult.deny(label + " 为只读角色且未配置命令白名单，禁止执行 run_command");
                    }
                    if (!cmd.isEmpty() && (!scope.allowCommands().isEmpty() || !scope.denyCommands().isEmpty())
                        && !scope.allowsCommand(cmd)) {
                        return PermissionResult.deny(scope.commandHint(cmd));
                    }
                    return base.check(call, tool);
                }
                if (!scope.writable() && !tool.readOnly(callArgs)) {
                    return PermissionResult.deny(label + " 为只读角色，禁止写操作 " + call.name());
                }
                if (callArgs != null && (!scope.allowFiles().isEmpty() || !scope.denyFiles().isEmpty())) {
                    for (String key : List.of("path", "from", "to", "source", "destination")) {
                        String raw = SubagentSupport.text(callArgs.get(key));
                        if (!raw.isEmpty() && !scope.allowsPath(raw) && !scope.allowsDirectory(raw)) {
                            String owner = roleName == null || roleName.isBlank() ? "子代理" : "代理 " + roleName + " ";
                            return PermissionResult.deny("路径 " + raw + " 不在" + owner + "允许范围内");
                        }
                    }
                }
                return base.check(call, tool);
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

    /** 子代理工具表里的独立读取守卫；只有真正维护去重视图的实现才需要监听上下文压缩。 */
    static ReadGuard readGuardOf(ToolRegistry registry) {
        if (registry == null) {
            return null;
        }
        for (Tool tool : registry.tools()) {
            if (tool instanceof ReadFileTool read && read.guard() instanceof ReadTracker tracker) {
                return tracker;
            }
        }
        return null;
    }

    /** 上下文压缩会丢弃已读内容：必须同时失效子代理独立 ReadTracker 的已交付视图，否则重读会被判成 100% 重复而拒读。 */
    static void wireContextShrinkListener(AgentLoop loop, ToolRegistry tools) {
        ReadGuard guard = readGuardOf(tools);
        if (guard != null) {
            loop.withContextShrinkListener(guard::invalidateDeliveredViews);
        }
    }

    /** 后台子代理非交互权限门：凡是需要弹窗询问用户确认（ASK 或 tool.confirm）的未预审批工具，立即自动拒绝。 */
    static PermissionGate backgroundAutoDenyGate(PermissionGate base) {
        return new PermissionGate() {
            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                PermissionResult decision = base.check(call, tool);
                if (decision.decision() == PermissionDecision.ASK) {
                    return PermissionResult.deny("后台子代理运行于非交互模式，未预审批的工具 " + call.name() + " 已自动拒绝（" + decision.reason()
                        + "）；请改用已预审批/只读工具或向父代理汇报阻塞。");
                }
                if (decision.decision() == PermissionDecision.ALLOW && tool != null && tool.confirm(call.args())) {
                    return PermissionResult
                        .deny("后台子代理运行于非交互模式，高敏感或需显式确认的工具 " + call.name() + " 已自动拒绝；请改由前台执行或向父代理汇报等待人工确认。");
                }
                return decision;
            }

            @Override
            public boolean supportsParallelPrecheck() {
                return base.supportsParallelPrecheck();
            }
        };
    }

    private static ToolRegistry withoutRecursion(ToolRegistry parent, ToolRegistry source) {
        ToolRegistry copy = new ToolRegistry(parent);
        source.tools().stream().filter(tool -> !FORBIDDEN_TOOLS.contains(tool.name())).forEach(copy::register);
        // 子工具表关闭时必须一并释放源注册表登记的资源（LSP 管理器、临时会话等），否则每个子代理都漏一份。
        copy.copyCloseHooksFrom(source);
        return copy;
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

    private static void handleChildEvent(RunContext ctx, RunSession runSession, LiveAgent live,
        AtomicReference<RunCompleted> completion, SessionEvent event) {
        if (event instanceof ToolStarted started) {
            live.currentStep = SubagentSupport.stepSummary(started);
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
            e -> SubagentSupport.forwardChildEvent(ctx.events(), e, live.agentId, completion, live.forwardApprovals),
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

    private static boolean isRecoverableNonWorktreeError(String reason) {
        if (reason == null) {
            return false;
        }
        String lower = reason.toLowerCase(Locale.ROOT);
        return lower.contains("不是 git 仓库") || lower.contains("没有提交") || lower.contains("尚未提交")
            || lower.contains("not a git repository") || lower.contains("invalid reference") || lower.contains("unborn")
            || lower.contains("no commit");
    }

    private static List<String> normalizeOwnedPaths(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> cleaned = new LinkedHashSet<>();
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                cleaned.add(item.replace('\\', '/').strip());
            }
        }
        return List.copyOf(cleaned);
    }

    private RunSession sessionFor(String parentRunId) {
        String key = parentRunId == null || parentRunId.isBlank() ? "_default" : parentRunId;
        return runSessions.computeIfAbsent(key, ignored -> new RunSession());
    }

    private static void emit(RunSession runSession, Consumer<SessionEvent> sink, SessionEvent event) {
        synchronized (runSession.eventsLock) {
            sink.accept(event);
        }
    }

    private static SubagentOutcome awaitOne(LiveAgent live, BooleanSupplier cancelled, int timeoutSeconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(1, timeoutSeconds));
        while (!live.completion.isDone() && System.nanoTime() < deadline) {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                return null;
            }
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return live.completion.getNow(null);
    }

    private static void awaitQuietly(LiveAgent live, long millis) {
        try {
            live.completion.get(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // 超时或子 Agent 以异常收尾时结果由调用方统一汇总，这里只做有界等待。
        }
    }

    private static String agentLine(ExecutionPlan plan) {
        StringBuilder out = new StringBuilder("\nagent_id: ").append(plan.agentId());
        if (!plan.childSessionId().isEmpty()) {
            out.append("\nchild_session_id: ").append(plan.childSessionId());
        }
        return out.toString();
    }

    private static String resultManifest(ExecutionPlan plan, int depth, List<String> changed, List<String> checks,
        RunCompleted completed) {
        List<String> openSteps = completed == null ? List.of() : completed.openSteps();
        return "\n\n<subagent_result>\nagent_id: " + plan.agentId() + "\ndepth: " + depth + "\nmode: " + plan.mode()
            + "\nbackground: " + plan.background() + "\nchanged_files: " + changed + "\nchecks: " + checks
            + "\nopen_steps: " + openSteps + "\n</subagent_result>";
    }

    private static String buildBackgroundCompletionNotice(ExecutionPlan plan, int depth, String status, String summary,
        List<String> changed, List<String> checks, String worktreeBranch) {
        StringBuilder out = new StringBuilder("[后台子代理完成通知]\n");
        out.append("agent_id: ").append(plan.agentId()).append(" | name: ").append(plan.displayName())
            .append(" | depth: ").append(depth).append(" | status: ").append(status).append('\n');
        if (!changed.isEmpty()) {
            out.append("changed_files: ").append(changed).append('\n');
        }
        if (!checks.isEmpty()) {
            out.append("checks: ").append(checks).append('\n');
        }
        if (worktreeBranch != null && !worktreeBranch.isEmpty()) {
            out.append("worktree_branch: ").append(worktreeBranch).append('\n');
        }
        out.append("摘要：").append(abbreviate(summary, 500));
        return out.toString();
    }

    private static String abbreviate(String text, int max) {
        String one = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return one.length() <= max ? one : one.substring(0, max - 1) + "…";
    }

    private record ModelSelection(ModelClient client, String error) {
    }

    private record WorktreeFinalization(String worktreePath, String worktreeBranch, List<String> changedFiles,
        String note) {
    }

    private static void acquireDepthSlot(Semaphore depthSlots, LiveAgent live, BooleanSupplier parentCancelled)
        throws InterruptedException, SlotCancelledException {
        while (!live.cancelled.get() && (parentCancelled == null || !parentCancelled.getAsBoolean())) {
            if (depthSlots.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                return;
            }
        }
        throw new SlotCancelledException();
    }

    private record CoordinatorBinding(String rootRunId, Consumer<String> notifier) {
    }

    private static final class SlotCancelledException extends Exception {}

    private record ActiveWriter(String agentId, List<String> ownedPaths) {
    }

    private record ExecutionPlan(String agentId, String childSessionId, String displayName, String role,
        AgentProfile profile, String mode, String isolation, Path worktreePath, String worktreeBranch, String task,
        boolean resuming, boolean background, boolean sharedWriterAcquired, ModelClient client,
        SubagentRecord initialRecord, List<String> ownedPaths, String downgradeNote) {
    }

    private record SubagentOutcome(String status, List<String> changedFiles, List<String> checks,
        ToolResult toolResult) {
    }

    private static final class RunSession {
        private final AtomicInteger runSpawns = new AtomicInteger();
        private final AtomicInteger runRequests = new AtomicInteger();
        private final ConcurrentMap<String, String> reviewedRevisions = new ConcurrentHashMap<>();
        private final ConcurrentMap<Integer, Semaphore> depthParallelSlots = new ConcurrentHashMap<>();
        private final Object eventsLock = new Object();

        private Semaphore slotsForDepth(int depth) {
            return depthParallelSlots.computeIfAbsent(Math.max(0, depth),
                ignored -> new Semaphore(SpawnAgentTool.MAX_PARALLEL_SUBAGENTS));
        }
    }

    private static final class LiveAgent {
        private final String agentId;
        private final String parentSessionId;
        private final String rootSessionId;
        private final String parentRunId;
        private final String childSessionId;
        private final String displayName;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final ConcurrentLinkedQueue<Message> steeringQueue = new ConcurrentLinkedQueue<>();
        /** 纠偏入队与循环收口共用这把锁，保证「投递成功」的纠偏一定会被本轮 poll 到。 */
        private final Object steeringLock = new Object();
        private boolean acceptingSteering = true;
        private final CompletableFuture<SubagentOutcome> completion = new CompletableFuture<>();
        private final Object pendingLock = new Object();
        private final Map<String, PendingSubagentApproval> pendingApprovals = new LinkedHashMap<>();
        private final ConcurrentMap<String, CompletableFuture<Boolean>> pendingFutures = new ConcurrentHashMap<>();
        private volatile ApprovalBroker approvalBroker;
        private volatile boolean forwardApprovals;
        private volatile String currentStep = "启动中";
        private volatile List<Message> latestMessages = List.of();
        private volatile Thread workerThread;

        private LiveAgent(String agentId, String parentSessionId, String rootSessionId, String parentRunId,
            String childSessionId, String displayName) {
            this.agentId = agentId;
            this.parentSessionId = parentSessionId;
            this.rootSessionId = rootSessionId == null || rootSessionId.isBlank() ? parentSessionId : rootSessionId;
            this.parentRunId = parentRunId;
            this.childSessionId = childSessionId;
            this.displayName = displayName == null ? "" : displayName;
        }

        private void configureApprovals(ApprovalBroker broker, boolean forward) {
            this.approvalBroker = broker;
            this.forwardApprovals = forward;
        }

        private void recordPendingApproval(ApprovalRequired enriched) {
            if (cancelled.get()) {
                return;
            }
            PendingSubagentApproval item = new PendingSubagentApproval(enriched.callId(), enriched.name(),
                enriched.argsSummary(), enriched.safetyTier(), enriched.reversibilityNote(), Instant.now().toString());
            synchronized (pendingLock) {
                pendingApprovals.put(enriched.callId(), item);
            }
            currentStep = SubagentSupport.approvalStepSummary(enriched);
        }

        private void removePendingApproval(String namespacedCallId, ApprovalDecision decision) {
            PendingSubagentApproval remaining;
            synchronized (pendingLock) {
                pendingApprovals.remove(namespacedCallId);
                remaining = pendingApprovals.values().stream().findFirst().orElse(null);
            }
            if (remaining != null) {
                currentStep = "等待审批：" + remaining.toolName();
            } else if (decision == ApprovalDecision.APPROVED) {
                currentStep = "审批通过，继续执行";
            } else {
                currentStep = "审批已拒绝，等待调整";
            }
        }

        private boolean resolveApproval(String namespacedCallId, boolean approved, String reason) {
            ApprovalBroker broker = approvalBroker;
            boolean resolved = broker != null && broker.resolve(namespacedCallId, approved, reason);
            if (!resolved) {
                CompletableFuture<Boolean> tracked = pendingFutures.remove(namespacedCallId);
                if (tracked != null && !tracked.isDone()) {
                    resolved = tracked.complete(approved);
                }
            }
            if (resolved) {
                pendingFutures.remove(namespacedCallId);
                removePendingApproval(namespacedCallId, approved ? ApprovalDecision.APPROVED : ApprovalDecision.DENIED);
            }
            return resolved;
        }

        private void clearPendingApprovals(String reason) {
            Set<String> ids = new LinkedHashSet<>();
            synchronized (pendingLock) {
                ids.addAll(pendingApprovals.keySet());
                pendingApprovals.clear();
            }
            ids.addAll(pendingFutures.keySet());
            ApprovalBroker broker = approvalBroker;
            for (String callId : ids) {
                if (broker != null) {
                    try {
                        broker.resolve(callId, false, reason);
                    } catch (RuntimeException e) {
                        log.debug("清理子代理 {} 待审批项 {} 失败：{}", agentId, callId, e.getMessage());
                    }
                }
                CompletableFuture<Boolean> tracked = pendingFutures.remove(callId);
                if (tracked != null && !tracked.isDone()) {
                    tracked.complete(false);
                }
            }
        }

        private List<PendingSubagentApproval> pendingApprovalsSnapshot() {
            synchronized (pendingLock) {
                return List.copyOf(pendingApprovals.values());
            }
        }

        private void onToolCompleted() {
            boolean hasPending;
            synchronized (pendingLock) {
                hasPending = !pendingApprovals.isEmpty();
            }
            if (!hasPending) {
                currentStep = "整理结果中";
            }
        }

        private void seedMessages(List<Message> prior, String prompt) {
            List<Message> combined = new ArrayList<>();
            if (prior != null) {
                combined.addAll(prior);
            }
            if (prompt != null && !prompt.isBlank()) {
                combined.add(Message.user(prompt));
            }
            latestMessages = List.copyOf(combined);
        }

        private void updateMessages(List<Message> messages) {
            if (messages != null && !messages.isEmpty()) {
                latestMessages = List.copyOf(messages);
            }
        }

        private List<Message> latestMessagesSnapshot() {
            return latestMessages;
        }

        private void cancel() {
            cancelled.set(true);
            clearPendingApprovals("子代理已中止");
            Thread thread = workerThread;
            if (thread != null) {
                // 阻塞在模型 HTTP 流上的线程对 interrupt 不敏感，必须显式打断底层连接，否则取消要等到下一次读超时。
                BoundedHttp.abortThread(thread);
                WireClient.abortThread(thread);
                thread.interrupt();
            }
        }

        /**
         * 循环准备收口时调用：队列里还有没被 poll 到的纠偏就返回 false，让循环继续把它消费掉；
         * 只有确认队列为空才停止接收，此后 {@link #offerSteering} 一律返回 false，调用方改走恢复分支。
         */
        private boolean claimCompletion() {
            synchronized (steeringLock) {
                if (cancelled.get() || !steeringQueue.isEmpty()) {
                    return false;
                }
                acceptingSteering = false;
                return true;
            }
        }

        /** 原子投递实时纠偏；返回 false 表示本轮循环已收口，调用方必须改走持久化恢复分支。 */
        private boolean offerSteering(Message message) {
            synchronized (steeringLock) {
                if (!acceptingSteering) {
                    return false;
                }
                steeringQueue.add(message);
                return true;
            }
        }

        /** 循环被步数/预算上限强制停下时取出没被 poll 到的纠偏，交给子会话持久化，下一次续跑必然读到。 */
        private List<Message> drainSteering() {
            synchronized (steeringLock) {
                acceptingSteering = false;
                List<Message> rest = new ArrayList<>(steeringQueue);
                steeringQueue.clear();
                return rest;
            }
        }
    }

}
