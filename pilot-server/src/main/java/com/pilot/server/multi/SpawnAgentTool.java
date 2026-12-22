package com.pilot.server.multi;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.multi.profile.AgentProfile;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.AgentScope;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ArgsBinder;
import com.pilot.kit.tool.ArgsBindingException;
import com.pilot.kit.tool.ToolMeta;

/**
 * {@code spawn_agent}：统一的单会话子代理派生工具。
 *
 * <p>生产运行时经由 {@link SubagentService} 驱动真实持久化子会话（支持跨轮续跑、后台异步、
 * 按需 Git Worktree 隔离、以及无 Docker 的 {@code verifier} 验证命令）；
 * 未绑定运行时（独立单测）时保留轻量内存执行路径并兼容旧测试回调。
 */
@ToolMeta(name = ToolNames.SPAWN_AGENT, readOnly = true)
public final class SpawnAgentTool extends BoundTool<SpawnAgentTool.Args> {
    public record Args(@Param(desc = "子任务目标、范围与产出要求") String task,
        @Param(desc = "角色名（内置或 .pilot/agents/<name>.md）", required = false) String agent,
        @Param(desc = "简短展示名（可省略）", required = false) String name,
        @Param(desc = "执行模式，默认按角色", required = false, enumValues = {
            "read", "write"}) String mode,
        @Param(desc = "隔离方式，并行写或 worker 用 worktree", required = false,
            enumValues = {"none", "worktree"}) String isolation,
        @Param(desc = "写子代理可改路径 glob 列表", required = false) List<String> owned_paths,
        @Param(desc = "是否后台异步运行（默认 false）", required = false) Boolean background,
        @Param(desc = "none 独立上下文（默认）；all 继承父对话", required = false, enumValues = {"none", "all"}) String fork_turns,
        @Param(desc = "续跑已有子代理 ID", required = false) String resumeAgentId,
        @Param(desc = "可选：覆盖子代理模型", required = false) String model){
    }

    private static final String ISOLATION_PROMPT = SubagentService.READ_ISOLATION_PROMPT;
    /** 大项目跨包目录定位 + 读取多个源文件通常需要 12~16 步；默认给 18 步工作请求 + 1 次阶段收尾。 */
    static final int DEFAULT_MAX_SUBAGENT_STEPS = 18;
    /** 一个父 run 最多派生的子任务数；续跑会创建新 run，但累计 Goal 预算不会清零。 */
    static final int DEFAULT_MAX_SPAWNS_PER_RUN = 6;
    /** 所有子任务共享的模型请求池，不能靠不断更换 task 文案绕过单子任务上限。 */
    static final int DEFAULT_MAX_SUBAGENT_REQUESTS_PER_RUN = 54;
    /** 只读子代理（explorer/verifier/mode="read"）同一轮并发上限，与重型写任务解耦，避免探索被写任务堵死。 */
    static final int MAX_PARALLEL_READ_SUBAGENTS = 6;
    /** 写子代理（worker/worktree/mode="write"）同一轮并发上限。 */
    static final int MAX_PARALLEL_WRITE_SUBAGENTS = 4;
    /** 兼容常量：写子代理并行槽位上限。 */
    static final int MAX_PARALLEL_SUBAGENTS = MAX_PARALLEL_WRITE_SUBAGENTS;
    private static final Set<String> FORBIDDEN_TOOLS = Set.of(ToolNames.SPAWN_AGENT, ToolNames.SEND_AGENT_MESSAGE,
        ToolNames.WAIT_AGENTS, ToolNames.CLOSE_AGENT, ToolNames.MERGE_AGENT_WORKTREE, ToolNames.COORDINATE_SESSION,
        ToolNames.DELEGATE_SESSION, ToolNames.PROMOTE_GOAL, ToolNames.UPDATE_PLAN, ToolNames.STOP_COMMAND,
        ToolNames.WAIT_UNTIL, ToolNames.RECORD_RESEARCH, ToolNames.ASK_USER, ToolNames.BROWSER_AGENT,
        ToolNames.RUN_PIPELINE, ToolNames.MAP_REDUCE);
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();

    /** 子代理单轮预算：支持大型多模块仓库按需调优（GOAL 与 SWARM 放宽并发与请求池）。 */
    public record Budget(int maxSteps, int maxSpawnsPerRun, int maxRequestsPerRun) {
        public static final Budget DEFAULT =
            new Budget(DEFAULT_MAX_SUBAGENT_STEPS, DEFAULT_MAX_SPAWNS_PER_RUN, DEFAULT_MAX_SUBAGENT_REQUESTS_PER_RUN);
        public static final Budget GOAL = new Budget(28, 12, 180);
        public static final Budget SWARM = new Budget(24, 12, 180);

        public Budget {
            maxSteps = maxSteps < 2 ? DEFAULT_MAX_SUBAGENT_STEPS : Math.min(maxSteps, 60);
            maxSpawnsPerRun = maxSpawnsPerRun < 1 ? DEFAULT_MAX_SPAWNS_PER_RUN : Math.min(maxSpawnsPerRun, 16);
            maxRequestsPerRun = maxRequestsPerRun < maxSteps ? maxSteps * 2 : Math.min(maxRequestsPerRun, 240);
        }
    }

    private final ModelClient client;
    private final ToolRegistry tools;
    private final PermissionGate permissionGate;
    private final ApprovalBroker approvals;
    private final AgentLoop.Config parentConfig;
    private final AgentLoop.Config config;
    private final Supplier<List<Message>> history;
    private final Consumer<SessionEvent> events;
    private final BooleanSupplier cancelled;
    private final UsageSink usageSink;
    /** 本 run 可用的自定义代理目录；空目录时 agent 参数只能引用失败。 */
    private final AgentProfileCatalog profiles;
    private final Budget budget;
    private final AtomicInteger runSpawns = new AtomicInteger();
    private final Semaphore readSlots = new Semaphore(MAX_PARALLEL_READ_SUBAGENTS);
    private final Semaphore writeSlots = new Semaphore(MAX_PARALLEL_WRITE_SUBAGENTS);
    private final AtomicInteger runRequests = new AtomicInteger();
    private Path checkoutWorkspace;
    private SubagentCheckouts checkouts;
    private Function<AgentScope, ToolRegistry> scopedTools;
    private Function<Path, ToolRegistry> rootedTools = path -> null;
    private Function<Path, String> handoff = path -> "";
    /** 已配置的替代模型。空表示只能用父模型或子路由。 */
    private Map<String, ModelClient> alternateModels = Map.of();
    private Supplier<String> childRoute = () -> "";
    private Function<String, ModelClient> routedModels = name -> null;
    /** 独立单测模式下的对话缓存，供 resumeAgentId 接着问。生产路径走 SubagentService 持久化子会话。 */
    private final Map<String, List<Message>> transcripts = new ConcurrentHashMap<>();
    private SubagentService runtime;
    private SubagentService.RunContext runtimeContext;

    public SpawnAgentTool withRuntime(SubagentService runtime, SubagentService.RunContext context) {
        this.runtime = runtime;
        this.runtimeContext = context;
        return this;
    }

    public SpawnAgentTool withModels(Map<String, ModelClient> models) {
        this.alternateModels = models == null || models.isEmpty() ? Map.of() : Map.copyOf(models);
        return this;
    }

    /** 未在本次调用里写模型名时使用子路由。路由和单次名字都用同一个端点构造客户端。 */
    public SpawnAgentTool withChildRoute(Supplier<String> route, Function<String, ModelClient> models) {
        this.childRoute = route == null ? () -> "" : route;
        this.routedModels = models == null ? name -> null : models;
        return this;
    }

    /** 为每次子代理按 AgentScope 现场构造独立工具表（含独立 ReadTracker 与路径/命令作用域硬隔离）。 */
    public SpawnAgentTool withScopedTools(Function<AgentScope, ToolRegistry> factory) {
        this.scopedTools = factory;
        return this;
    }

    /** 写模式的独立检出使用这份按目录重建的工具，结束后可以把差异交回父目录（兼容旧单测）。 */
    public SpawnAgentTool withWorkspaceTools(Function<Path, ToolRegistry> rooted, Function<Path, String> handoff) {
        this.rootedTools = rooted == null ? path -> null : rooted;
        this.handoff = handoff == null ? path -> "" : handoff;
        return this;
    }

    public SpawnAgentTool withCheckouts(Path workspace, SubagentCheckouts checkouts) {
        this.checkoutWorkspace = workspace;
        this.checkouts = checkouts;
        return this;
    }

    /** 把子请求计入父任务累计事故熔断；Goal 关闭时使用 no-op，run 级池仍然生效。 */
    public interface UsageSink {
        void beforeRequest();

        void afterRequest(long activeMillis, ModelUsage usage);

        static UsageSink none() {
            return new UsageSink() {
                @Override
                public void beforeRequest() {
                }

                @Override
                public void afterRequest(long activeMillis, ModelUsage usage) {
                }
            };
        }
    }

    public SpawnAgentTool(ModelClient client, ToolRegistry tools, PermissionGate permissionGate,
        ApprovalBroker approvals, AgentLoop.Config config, Supplier<List<Message>> history,
        Consumer<SessionEvent> events, BooleanSupplier cancelled) {
        this(client, tools, permissionGate, approvals, config, history, events, cancelled, UsageSink.none());
    }

    SpawnAgentTool(ModelClient client, ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals,
        AgentLoop.Config config, Supplier<List<Message>> history, Consumer<SessionEvent> events,
        BooleanSupplier cancelled, UsageSink usageSink) {
        this(client, tools, permissionGate, approvals, config, history, events, cancelled, usageSink,
            AgentProfileCatalog.EMPTY);
    }

    public SpawnAgentTool(ModelClient client, ToolRegistry tools, PermissionGate permissionGate,
        ApprovalBroker approvals, AgentLoop.Config config, Supplier<List<Message>> history,
        Consumer<SessionEvent> events, BooleanSupplier cancelled, UsageSink usageSink, AgentProfileCatalog profiles) {
        this(client, tools, permissionGate, approvals, config, history, events, cancelled, usageSink, profiles,
            Budget.DEFAULT);
    }

    public SpawnAgentTool(ModelClient client, ToolRegistry tools, PermissionGate permissionGate,
        ApprovalBroker approvals, AgentLoop.Config config, Supplier<List<Message>> history,
        Consumer<SessionEvent> events, BooleanSupplier cancelled, UsageSink usageSink, AgentProfileCatalog profiles,
        Budget budget) {
        super(Args.class);
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.tools = isolatedTools(Objects.requireNonNull(tools, "tools must not be null"));
        this.permissionGate = Objects.requireNonNull(permissionGate, "permissionGate must not be null");
        this.approvals = Objects.requireNonNull(approvals, "approvals must not be null");
        this.budget = budget == null ? Budget.DEFAULT : budget;
        this.parentConfig = Objects.requireNonNull(config, "config must not be null");
        this.config = SubagentSupport.subagentConfig(this.parentConfig, this.budget.maxSteps(), ISOLATION_PROMPT);
        this.history = Objects.requireNonNull(history, "history must not be null");
        this.events = Objects.requireNonNull(events, "events must not be null");
        this.cancelled = Objects.requireNonNull(cancelled, "cancelled must not be null");
        this.usageSink = Objects.requireNonNull(usageSink, "usageSink must not be null");
        this.profiles = profiles == null ? AgentProfileCatalog.EMPTY : profiles;
    }

    @Override
    protected Map<String, String> parameterDescriptions() {
        String names = profiles.nameListText();
        return Map.of("agent", "角色名（内置或 .pilot/agents/<name>.md）" + (names.isEmpty() ? "" : "；可用：" + names));
    }

    private static Args bind(Map<String, Object> raw) {
        try {
            return ArgsBinder.bind(Args.class, raw);
        } catch (ArgsBindingException e) {
            return null;
        }
    }

    private static Args bindPolicy(Map<String, Object> raw) {
        if (raw == null) {
            return null;
        }
        Map<String, Object> normalized = new java.util.LinkedHashMap<>(raw);
        normalized.putIfAbsent("task", "policy");
        normalized.putIfAbsent("resumeAgentId", normalized.get("resume_agent_id"));
        normalized.computeIfPresent("mode", (k, v) -> v instanceof String s ? normalizeMode(s) : v);
        for (String key : List.of("agent", "isolation", "fork_turns")) {
            normalized.computeIfPresent(key, (k, v) -> v instanceof String s ? lower(s) : v);
        }
        return bind(normalized);
    }

    private static String normalizeMode(String rawMode) {
        String value = lower(rawMode);
        return Set.of("readonly", "read_only", "read-only").contains(value) ? "read" : value;
    }

    private static String lower(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        Args bound = bindPolicy(args);
        if (bound == null) {
            return true;
        }
        String resumeId = text(bound.resumeAgentId());
        if (!resumeId.isEmpty() && runtime != null && runtimeContext != null) {
            String persistedMode = runtime.findMode(runtimeContext.parentSessionId(), resumeId);
            if ("write".equals(persistedMode)) {
                return false;
            }
        }
        return !"write".equals(resolveMode(bound));
    }

    @Override
    public boolean parallelSafe(Map<String, Object> args) {
        Args bound = bindPolicy(args);
        if (bound == null) {
            return false;
        }
        if (!"write".equals(resolveMode(bound))) {
            return true;
        }
        if (Boolean.TRUE.equals(bound.background())) {
            return true;
        }
        if ("worktree".equals(resolveIsolation(bound))) {
            return true;
        }
        return bound.owned_paths() != null && !bound.owned_paths().isEmpty();
    }

    private String resolveMode(Args args) {
        if (args == null) {
            return "read";
        }
        String explicit = normalizeMode(args.mode());
        if (!explicit.isEmpty()) {
            return explicit;
        }
        AgentProfile profile = findProfile(args.agent());
        return profile != null && profile.writable() ? "write" : "read";
    }

    private String resolveIsolation(Args args) {
        if (args == null) {
            return "none";
        }
        String explicit = lower(args.isolation());
        if (!explicit.isEmpty()) {
            return explicit;
        }
        AgentProfile profile = findProfile(args.agent());
        return profile != null && profile.wantsWorktree() ? "worktree" : "none";
    }

    private AgentProfile findProfile(String rawAgent) {
        String agentName = lower(rawAgent);
        return agentName.isEmpty() ? null : profiles.find(agentName).orElse(null);
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Args args) {
        if (runtime != null && runtimeContext != null) {
            SubagentService.SpawnRequest req = new SubagentService.SpawnRequest(text(args.task()), lower(args.agent()),
                text(args.name()), normalizeMode(args.mode()), lower(args.isolation()),
                Boolean.TRUE.equals(args.background()), lower(args.fork_turns()), text(args.resumeAgentId()),
                text(args.model()), args.owned_paths() == null ? List.of() : args.owned_paths());
            return runtime.spawn(runtimeContext, req);
        }
        return executeStandalone(args);
    }

    private ToolResult executeStandalone(Args args) {
        if (args == null || text(args.task()).isBlank()) {
            return ToolResult.text("ERROR: task 不能为空");
        }
        String task = text(args.task());
        String mode = resolveMode(args);
        String isolation = "read".equals(mode) ? "none" : resolveIsolation(args);
        boolean inherit = "all".equals(text(args.fork_turns()));
        String resumeId = text(args.resumeAgentId());
        if (!resumeId.isEmpty() && "write".equals(mode)) {
            return ToolResult.text("ERROR: 续跑只支持只读子代理");
        }
        List<Message> prior = List.of();
        if (!resumeId.isEmpty()) {
            prior = transcripts.get(resumeId);
            if (prior == null) {
                return ToolResult.text("ERROR: 没有找到子代理 " + resumeId + " 的已有结论，无法继续");
            }
        }
        String agentName = lower(args.agent());
        AgentProfile profile = null;
        if (!agentName.isEmpty()) {
            profile = profiles.find(agentName).orElse(null);
            if (profile == null) {
                String available = profiles.nameListText();
                return ToolResult
                    .text("ERROR: 引用的代理 " + agentName + " 不存在（可用：" + (available.isEmpty() ? "无" : available) + "）");
            }
            if (!profile.writable() && "write".equals(mode)) {
                return ToolResult.text("ERROR: 代理 " + agentName + " 配置为只读（writable=false），禁止以 write 模式运行");
            }
        }
        String desiredModel =
            !text(args.model()).isEmpty() ? text(args.model()) : (profile == null ? "" : profile.model());
        ModelClient chosen = client;
        if (!desiredModel.isEmpty()) {
            ModelClient found = alternateModels.get(desiredModel);
            if (found == null) {
                found = routedModels.apply(desiredModel);
            }
            if (found == null) {
                String names = String.join("、", alternateModels.keySet());
                return ToolResult
                    .text("ERROR: 模型 " + desiredModel + " 未配置（可用：" + (names.isEmpty() ? "仅父模型" : names) + "）");
            }
            chosen = found;
        } else {
            try {
                chosen = SubagentSupport.resolveRoutedClient(client, childRoute.get(), routedModels);
            } catch (IllegalStateException e) {
                return ToolResult.text("ERROR: " + e.getMessage());
            }
        }
        String displayName = text(args.name()).isEmpty() ? agentName : text(args.name());
        String checkoutNote = "";
        Path checkoutPath = null;
        if ("worktree".equals(isolation) && "write".equals(mode)) {
            if (checkouts == null || checkoutWorkspace == null) {
                return ToolResult.text("ERROR: 无法创建独立检出。未修改父工作区。");
            }
            SubagentCheckouts.Opened opened = checkouts.acquire(checkoutWorkspace);
            if (!opened.ok()) {
                return ToolResult.text("ERROR: " + opened.error());
            }
            checkoutPath = opened.path();
            checkoutNote = "\n\n独立检出：" + opened.path()
                + (opened.diff() == null || opened.diff().isBlank() ? "" : "\n" + opened.diff());
        }
        try {
            if (resumeId.isEmpty() && runSpawns.incrementAndGet() > budget.maxSpawnsPerRun()) {
                return ToolResult
                    .text("ERROR: 本轮子代理派生次数已达到 " + budget.maxSpawnsPerRun() + " 次；请先合并已有结果，由父代理继续执行或阶段交付。");
            }
            String agentId = resumeId.isEmpty() ? "agent_" + UUID.randomUUID().toString().substring(0, 8) : resumeId;
            events.accept(new SubagentStarted(agentId, profile == null ? task : profile.prefixGoal(task), displayName));
            SubagentSupport.ArtifactCollector artifacts = new SubagentSupport.ArtifactCollector();
            AtomicReference<RunCompleted> completion = new AtomicReference<>();
            AtomicInteger toolSteps = new AtomicInteger();
            List<String> recentSteps = new java.util.ArrayList<>();
            boolean writable = "write".equals(mode);
            Semaphore slotPool = writable ? writeSlots : readSlots;
            boolean slotHeld = false;
            boolean finishedSent = false;
            ToolRegistry effectiveTools = null;
            try {
                slotPool.acquire();
                slotHeld = true;
                AgentScope effectiveScope = profile == null ? (writable ? AgentScope.readWrite(List.of(), List.of())
                    : AgentScope.readOnly(List.of(), List.of())) : profile.scope().withWritable(writable);
                effectiveTools = buildChildTools(checkoutPath, profile, effectiveScope);
                PermissionGate effectiveGate = profile == null ? permissionGate
                    : SubagentService.scopedPermissionGate(permissionGate, effectiveScope, profile.name());
                AgentLoop.Config baseConfig = buildStandaloneConfig(profile, writable, effectiveScope);
                AgentLoop.Config effectiveConfig = profile == null ? baseConfig : roleConfig(baseConfig, profile);
                int stepLimit = profile != null && profile.maxSteps() >= 2 ? profile.maxSteps() : budget.maxSteps();
                AgentLoop loop = new AgentLoop(boundedClient(chosen, stepLimit), effectiveTools, effectiveGate,
                    approvals, effectiveConfig, cancelled::getAsBoolean).withExecutionPolicy(artifacts);
                SubagentService.wireContextShrinkListener(loop, effectiveTools);
                List<Message> context = resumeId.isEmpty() ? (inherit ? history.get() : List.of()) : prior;
                String goal = profile == null ? task : profile.prefixGoal(task);
                String prompt = resumeId.isEmpty()
                    ? PROMPTS.render(writable ? "subagent/task-write" : "subagent/task", Map.of("task", goal)).strip()
                    : "继续同一个子任务。历史里已有结论，不要从头重读。新问题：" + goal;
                if (checkoutPath != null) {
                    prompt = prompt + "\n工作目录是独立检出 " + checkoutPath + "，不要改父目录。";
                }
                AgentLoop.Result result = loop.run(prompt, context, event -> {
                    SubagentService.recordToolStep(recentSteps, toolSteps, event);
                    SubagentSupport.forwardChildEvent(events, event, agentId, completion, true);
                });
                remember(agentId, result);
                String manifest = resultManifest(artifacts, completion.get());
                String closing = SubagentSupport.truncateSummary(result.finalText());
                if (result.failed()) {
                    String code = result.failureCode() == null ? "UNKNOWN" : result.failureCode();
                    boolean authored = SubagentSupport.hasAuthoredConclusion(closing, code);
                    String recovery = standaloneRecovery(agentId, authored ? "partial" : "failed", code, artifacts,
                        recentSteps, toolSteps.get(), writable);
                    String report =
                        authored
                            ? "[子代理阶段结算：" + SubagentSupport.settlementNote(code) + "]\n\n" + closing + manifest
                                + recovery + agentLine(agentId)
                            : "ERROR: 子代理未完成：" + code + manifest + recovery + agentLine(agentId);
                    events.accept(new SubagentFinished(agentId, report, false, code, authored));
                    finishedSent = true;
                    return new ToolResult(report, artifacts.changedPaths(), artifacts.checks());
                }
                String summary = closing + manifest;
                String report = closing.isBlank() ? "子代理完成，但没有返回文本结论。" + manifest : summary;
                if (checkoutPath != null) {
                    String handed = handoff.apply(checkoutPath);
                    if (handed != null && !handed.isBlank()) {
                        checkoutNote = checkoutNote + "\n" + handed;
                    }
                }
                events.accept(new SubagentFinished(agentId, summary, true, "COMPLETED", false));
                finishedSent = true;
                return new ToolResult(report + agentLine(agentId) + checkoutNote, artifacts.changedPaths(),
                    artifacts.checks());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                String report = "ERROR: 等待子代理空位时被中断";
                if (!finishedSent) {
                    events.accept(new SubagentFinished(agentId, report, false, "INTERRUPTED", false));
                    finishedSent = true;
                }
                return ToolResult.text(report);
            } catch (RuntimeException e) {
                String reason = "子代理异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                String recovery = standaloneRecovery(agentId, "failed", "RUNTIME_ERROR", artifacts, recentSteps,
                    toolSteps.get(), writable);
                String report =
                    "ERROR: " + reason + resultManifest(artifacts, completion.get()) + recovery + agentLine(agentId);
                if (!finishedSent) {
                    events.accept(new SubagentFinished(agentId, report, false, "RUNTIME_ERROR", false));
                }
                return new ToolResult(report, artifacts.changedPaths(), artifacts.checks());
            } finally {
                if (effectiveTools != null && effectiveTools != this.tools) {
                    effectiveTools.close();
                }
                if (slotHeld) {
                    slotPool.release();
                }
            }
        } finally {
            if (checkoutPath != null) {
                checkouts.release(checkoutPath);
            }
        }
    }

    private static String standaloneRecovery(String agentId, String status, String code,
        SubagentSupport.ArtifactCollector artifacts, List<String> recentSteps, int totalSteps, boolean writable) {
        String progress = SubagentService.formatCompletedProgress(recentSteps, totalSteps, artifacts.changedPaths(),
            artifacts.checks());
        String hint = writable ? "已保留本轮改动与检查进度，请基于上述产物继续收尾。"
            : "可调用 spawn_agent(resumeAgentId=\"" + agentId + "\", task=\"继续未完成部分\") 断点续跑，无需从头重来。";
        return SubagentService.recoveryBlock(new SubagentService.RecoveryInfo(agentId, status, code,
            artifacts.changedPaths(), artifacts.checks(), progress), "", hint);
    }

    private AgentLoop.Config buildStandaloneConfig(AgentProfile profile, boolean writable, AgentScope scope) {
        int stepLimit = profile != null && profile.maxSteps() >= 2 ? profile.maxSteps() : budget.maxSteps();
        String addition = writable ? SubagentService.WRITE_ISOLATION_PROMPT
            : (!scope.allowCommands().isEmpty() ? SubagentService.VERIFY_ISOLATION_PROMPT : ISOLATION_PROMPT);
        if (!writable && scope.allowCommands().isEmpty() && stepLimit == budget.maxSteps()) {
            return this.config;
        }
        return SubagentSupport.subagentConfig(this.parentConfig, stepLimit, addition);
    }

    private void remember(String agentId, AgentLoop.Result result) {
        if (result == null || result.conversation() == null || result.conversation().isEmpty()) {
            return;
        }
        transcripts.put(agentId, List.copyOf(result.conversation()));
    }

    private static String agentLine(String agentId) {
        return "\nagent_id: " + agentId;
    }

    private ModelClient boundedClient(ModelClient delegate, int maxSteps) {
        int maxRequests = maxSteps + 1;
        return SubagentSupport.boundedClient(delegate, maxRequests, "子代理已达到独立模型请求上限 " + maxRequests + "，返回已有证据给父代理收尾。",
            runRequests, budget.maxRequestsPerRun(),
            "本轮所有子代理累计模型请求已达到 " + budget.maxRequestsPerRun() + "，请由父代理合并已有证据并收尾。", usageSink);
    }

    private ToolRegistry buildChildTools(Path checkoutPath, AgentProfile profile, AgentScope scope) {
        if (checkoutPath != null) {
            ToolRegistry rooted = rootedTools.apply(checkoutPath);
            ToolRegistry base = rooted == null ? this.tools : SubagentPolicySupport.withoutRecursion(tools, rooted);
            return profile == null ? base : filterTools(base, profile);
        }
        if (scopedTools != null) {
            ToolRegistry built = scopedTools.apply(scope);
            if (built != null) {
                return SubagentPolicySupport.withoutRecursion(tools, built);
            }
        }
        return profile == null ? this.tools : filterTools(this.tools, profile);
    }

    /** 在父工具注册表继续变化前就冻结一份能力快照，并移除所有派生/目标控制工具。 */
    private static ToolRegistry isolatedTools(ToolRegistry source) {
        ToolRegistry isolated = new ToolRegistry(source);
        source.tools().stream().filter(tool -> tool.readOnly() && !FORBIDDEN_TOOLS.contains(tool.name()))
            .forEach(isolated::register);
        return isolated;
    }

    /** 自定义代理的工具裁剪：在已隔离的表上按 profile 名单再过滤，名单外的工具不存在。 */
    static ToolRegistry filterTools(ToolRegistry source, AgentProfile profile) {
        ToolRegistry filtered = new ToolRegistry(source);
        source.tools().stream().filter(tool -> profile.scope().allowsTool(tool.name())).forEach(filtered::register);
        filtered.copyCloseHooksFrom(source);
        return filtered;
    }

    /** 角色提示词注入子代理系统提示词（隔离段保留，只加身份设定）。 */
    static AgentLoop.Config roleConfig(AgentLoop.Config config, AgentProfile profile) {
        return new AgentLoop.Config(config.maxSteps(), config.repeatRemindAt(), config.repeatAbortAt(),
            config.systemPrompt() + "\n\n[角色设定]\n" + profile.prompt(), config.plan(), config.contextLimit(),
            config.completionChecks());
    }

    /** 让父模型拿到可合并的结果清单；生命周期状态仍由父 run 自己决定。 */
    private static String resultManifest(SubagentSupport.ArtifactCollector artifacts, RunCompleted completed) {
        List<String> openSteps = completed == null ? List.of() : completed.openSteps();
        return "\n\n<subagent_result>\n" + "changed_files: " + artifacts.changedPaths() + "\n" + "checks: "
            + artifacts.checks() + "\n" + "open_steps: " + openSteps + "\n" + "</subagent_result>";
    }
}
