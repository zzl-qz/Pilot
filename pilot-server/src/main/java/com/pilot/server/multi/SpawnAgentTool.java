package com.pilot.server.multi;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.multi.profile.AgentProfile;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.AgentScope;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ArgsBinder;
import com.pilot.kit.tool.ArgsBindingException;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Copies;

/**
 * {@code spawn_agent}：统一的单会话子代理派生工具。
 *
 * <p>生产运行时经由 {@link SubagentService} 驱动持久化子会话，未绑定运行时由 {@link SpawnAgentStandaloneRunner}
 * 执行轻量内存路径。
 */
@ToolMeta(name = ToolNames.SPAWN_AGENT, readOnly = true)
public class SpawnAgentTool extends BoundTool<SpawnAgentTool.Args> {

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
        @Param(desc = "可选：覆盖子代理模型", required = false) String model) {
    }

    static final int DEFAULT_MAX_SUBAGENT_STEPS = 18; // 单子代理默认步数上限（含跨包定位与多文件读取）
    static final int DEFAULT_MAX_SPAWNS_PER_RUN = 6; // 单父 run 默认最大派生次数
    static final int DEFAULT_MAX_SUBAGENT_REQUESTS_PER_RUN = 54; // 单父 run 共享模型请求池上限
    static final int MAX_PARALLEL_READ_SUBAGENTS = 6; // 只读子代理并发上限（与写任务解耦）
    static final int MAX_PARALLEL_WRITE_SUBAGENTS = 4; // 写子代理并发上限
    static final int MAX_PARALLEL_SUBAGENTS = MAX_PARALLEL_WRITE_SUBAGENTS; // 兼容常量：写子代理并行槽位上限

    private static final Set<String> READ_MODE_ALIASES = Set.of("readonly", "read_only", "read-only");

    /** 子代理单轮预算：支持大型多模块仓库按需调优（GOAL 与 SWARM 放宽并发与请求池）。 */
    public record Budget(int maxSteps, int maxSpawnsPerRun, int maxRequestsPerRun) {
        public static final Budget DEFAULT =
            new Budget(DEFAULT_MAX_SUBAGENT_STEPS, DEFAULT_MAX_SPAWNS_PER_RUN, DEFAULT_MAX_SUBAGENT_REQUESTS_PER_RUN);
        public static final Budget GOAL = new Budget(28, 12, 180);
        public static final Budget SWARM = new Budget(24, 12, 180);

        /** 子代理步数、每轮派发次数和总请求数分别限额，避免总额度连一轮任务都不够用。 */
        public Budget {
            maxSteps = maxSteps < 2 ? DEFAULT_MAX_SUBAGENT_STEPS : Math.min(maxSteps, 60);
            maxSpawnsPerRun = maxSpawnsPerRun < 1 ? DEFAULT_MAX_SPAWNS_PER_RUN : Math.min(maxSpawnsPerRun, 16);
            maxRequestsPerRun = maxRequestsPerRun < maxSteps ? maxSteps * 2 : Math.min(maxRequestsPerRun, 240);
        }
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

    private final AgentProfileCatalog profiles; // 本 run 可用的自定义代理目录
    private final SpawnAgentStandaloneRunner standalone; // 未绑定持久化运行时时的内存执行器
    private SubagentService runtime; // 生产持久化子代理服务
    private SubagentService.RunContext runtimeContext; // 父运行上下文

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
        this.profiles = profiles == null ? AgentProfileCatalog.EMPTY : profiles;
        this.standalone = new SpawnAgentStandaloneRunner(client, tools, permissionGate, approvals, config, history,
            events, cancelled, usageSink, this.profiles, budget);
    }

    public SpawnAgentTool withRuntime(SubagentService runtime, SubagentService.RunContext context) {
        this.runtime = runtime;
        this.runtimeContext = context;
        return this;
    }

    public SpawnAgentTool withModels(Map<String, ModelClient> models) {
        standalone.setAlternateModels(models);
        return this;
    }

    /** 未在本次调用里写模型名时使用子路由，路由和单次名字共用同一端点工厂。 */
    public SpawnAgentTool withChildRoute(Supplier<String> route, Function<String, ModelClient> models) {
        standalone.setChildRoute(route, models);
        return this;
    }

    /** 为每次子代理按 AgentScope 现场构造独立工具表（含独立 ReadTracker 与路径/命令作用域硬隔离）。 */
    public SpawnAgentTool withScopedTools(Function<AgentScope, ToolRegistry> factory) {
        standalone.setScopedTools(factory);
        return this;
    }

    /** 写模式的独立检出使用按目录重建的工具，结束后可将差异交回父目录（兼容旧单测）。 */
    public SpawnAgentTool withWorkspaceTools(Function<Path, ToolRegistry> rooted, Function<Path, String> handoff) {
        standalone.setWorkspaceTools(rooted, handoff);
        return this;
    }

    public SpawnAgentTool withCheckouts(Path workspace, SubagentCheckouts checkouts) {
        standalone.setCheckouts(workspace, checkouts);
        return this;
    }

    @Override
    protected Map<String, String> parameterDescriptions() {
        String names = profiles.nameListText();
        return Map.of("agent", "角色名（内置或 .pilot/agents/<name>.md）" + (names.isEmpty() ? "" : "；可用：" + names));
    }

    /** 续跑可能只传了编号，还得查原子代理是否有写权限。 */
    @Override
    public boolean readOnly(Map<String, Object> args) {
        Args bound = bindPolicy(args);
        if (bound == null) return true;
        String resumeId = Copies.trimmed(bound.resumeAgentId());
        if (!resumeId.isEmpty() && runtime != null && runtimeContext != null
            && "write".equals(runtime.findMode(runtimeContext.parentSessionId(), resumeId))) {
            return false;
        }
        return !"write".equals(resolveMode(bound));
    }

    /** 前台任务直接写主工作区时，只有声明了负责的路径才允许并行派发。 */
    @Override
    public boolean parallelSafe(Map<String, Object> args) {
        Args bound = bindPolicy(args);
        if (bound == null) {
            return false;
        }
        if (!"write".equals(resolveMode(bound)) || Boolean.TRUE.equals(bound.background())
            || "worktree".equals(resolveIsolation(bound))) {
            return true;
        }
        return bound.owned_paths() != null && !bound.owned_paths().isEmpty();
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    /** 有父会话就交给会话服务管理，独立运行时只给写任务安排隔离目录。 */
    @Override
    public ToolResult executeResult(Args args) {
        if (runtime != null && runtimeContext != null) {
            SubagentService.SpawnRequest req = new SubagentService.SpawnRequest(Copies.trimmed(args.task()),
                lower(args.agent()), Copies.trimmed(args.name()), normalizeMode(args.mode()), lower(args.isolation()),
                Boolean.TRUE.equals(args.background()), lower(args.fork_turns()), Copies.trimmed(args.resumeAgentId()),
                Copies.trimmed(args.model()), args.owned_paths() == null ? List.of() : args.owned_paths());
            return runtime.spawn(runtimeContext, req);
        }
        String mode = resolveMode(args);
        String isolation = "read".equals(mode) ? "none" : resolveIsolation(args);
        return standalone.execute(args, mode, isolation);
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

    static String lower(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    /** 本次明确指定的模式优先，没指定才按角色判断，未知角色默认只读。 */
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

    /** 显式传入 none 可以关闭角色默认要求的独立工作树。 */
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

    private static Args bind(Map<String, Object> raw) {
        try {
            return ArgsBinder.bind(Args.class, raw);
        } catch (ArgsBindingException e) {
            return null;
        }
    }

    /** 工具执行前可能只拿到部分参数，先补上占位任务并兼容旧的参数名，供权限判断。 */
    private static Args bindPolicy(Map<String, Object> raw) {
        if (raw == null) {
            return null;
        }
        Map<String, Object> normalized = new LinkedHashMap<>(raw);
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
        return READ_MODE_ALIASES.contains(value) ? "read" : value;
    }
}
