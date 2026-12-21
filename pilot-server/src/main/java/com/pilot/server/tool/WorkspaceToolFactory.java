package com.pilot.server.tool;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.ExecutionBackends.Selection;
import com.pilot.core.index.CodeIndex;
import com.pilot.core.mcp.McpCallTool;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpToolsTool;
import com.pilot.core.memory.MemoryStore;
import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.tool.CoreToolExposure;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.agent.AskUserTool;
import com.pilot.core.tool.agent.EnableToolsTool;
import com.pilot.core.tool.agent.ReadMemoryTool;
import com.pilot.core.tool.agent.RememberTool;
import com.pilot.core.tool.agent.UpdatePlanTool;
import com.pilot.core.tool.code.CodeDiagnosticsTool;
import com.pilot.core.tool.code.CodeSymbolTool;
import com.pilot.core.tool.code.ImpactRadiusTool;
import com.pilot.core.tool.code.InlineCodeDiagnostics;
import com.pilot.core.tool.code.LocalCodeChecker;
import com.pilot.core.tool.code.LspManager;
import com.pilot.core.tool.code.LspPool;
import com.pilot.core.tool.code.LspTool;
import com.pilot.core.tool.code.ReadSymbolTool;
import com.pilot.core.tool.command.CommandChangeTracker;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.PrepareRuntimeTool;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.tool.file.AnchoredEditTool;
import com.pilot.core.tool.file.ApplyPatchTool;
import com.pilot.core.tool.file.CreateFileTool;
import com.pilot.core.tool.file.DeleteFileTool;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.file.GlobFilesTool;
import com.pilot.core.tool.file.ListDirTool;
import com.pilot.core.tool.file.MoveFileTool;
import com.pilot.core.tool.file.PostEditDiagnostics;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.tool.file.WriteFileTool;
import com.pilot.core.tool.git.GitDiffTool;
import com.pilot.core.tool.git.GitLogTool;
import com.pilot.core.tool.git.GitStatusTool;
import com.pilot.core.tool.office.OfficeTool;
import com.pilot.core.tool.process.ProcessListTool;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.tool.search.WebFetchTool;
import com.pilot.core.tool.search.WebSearchConfig;
import com.pilot.core.tool.search.WebSearchProvider;
import com.pilot.core.tool.search.WebSearchTool;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.attachment.AttachmentReferences;
import com.pilot.server.attachment.ReadAttachmentTool;
import com.pilot.server.capability.LocalResourcesTool;
import com.pilot.server.compat.WorkspaceToolLookup;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.ext.ExternalPluginService;
import com.pilot.server.search.LocalSearchRuntime;
import com.pilot.server.search.WebSearchSettings;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

/**
 * 按工作区构建工具集。
 *
 * <p>每个会话可以选择不同的本地目录，因此工具（尤其 {@link PathValidator}）必须按根目录隔离，
 * 不能做成全局单例，否则会话会互相越界。构建结果按规范化路径缓存。
 */
@Component
@RequiredArgsConstructor
public class WorkspaceToolFactory implements WorkspaceToolLookup, AutoCloseable {
    private static final Duration WEB_CONNECT_TIMEOUT = Duration.ofSeconds(5);

    private final AgentProperties properties;
    private final WebSearchProperties webSearchProperties;
    private final SnapshotSink snapshots;
    private final ObjectMapper mapper;
    private final HttpClient webClient =
        HttpClient.newBuilder().connectTimeout(WEB_CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    private static final int CACHE_LIMIT = 64;
    private final Map<String, ToolRegistry> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ToolRegistry> eldest) {
            return size() > CACHE_LIMIT;
        }
    };
    private volatile LspPool lspPool = new LspPool();
    private boolean ownsLspPool = true;
    private final LinkedHashMap<String, InlineCodeDiagnostics.SharedState> inlineDiagnosticStates =
        new LinkedHashMap<>(16, 0.75f, true);
    private final LinkedHashMap<String, CodeIndex> codeIndexes = new LinkedHashMap<>(16, 0.75f, true);
    /** 可选能力：测试里手工构造本工厂时不注入，对应工具就不存在。 */
    private McpManager mcp;
    private ExternalPluginService externalPlugins;
    private Selection execution;
    private ObjectProvider<AttachmentReferences> attachmentReferences;
    private QuestionBroker questions;
    private PilotDataDir dataDir;
    private WebSearchSettings webSearchSettings;
    private ObjectProvider<LocalSearchRuntime> localSearchRuntime;
    private volatile WebSearchTool sharedSearchTool;
    private final CommandRegistrar commandRegistrar = new CommandRegistrar();
    /** 建工具表时读取已经落库的计划，避免把完成的步骤退回去。 */
    private final ThreadLocal<Supplier<List<PlanItem>>> plans = ThreadLocal.withInitial(() -> List::of);
    /** 建工具表时绑定当前会话，让 ask_user 记录等待归属。 */
    private final ThreadLocal<String> currentSession = ThreadLocal.withInitial(() -> "");
    /** 建工具表时绑定动态写前守卫（用于并发会话文件级原子认领）。 */
    private final ThreadLocal<PathValidator.WriteGuard> currentWriteGuard = new ThreadLocal<>();

    @Autowired(required = false)
    public void setExecution(Selection execution) {
        this.execution = execution;
    }

    @Autowired(required = false)
    public void setCommandTasks(CommandTaskManager commandTasks) {
        commandRegistrar.useManager(commandTasks);
    }

    public Selection executionSelection() {
        return execution;
    }

    @Autowired(required = false)
    public void setMcp(McpManager mcp) {
        this.mcp = mcp;
    }

    @Autowired(required = false)
    public void setExternalPlugins(ExternalPluginService externalPlugins) {
        this.externalPlugins = externalPlugins;
    }

    @Autowired(required = false)
    public void setQuestions(QuestionBroker questions) {
        this.questions = questions;
    }

    @Autowired(required = false)
    public synchronized void setDataDir(PilotDataDir dataDir) {
        this.dataDir = dataDir;
        this.cache.clear();
    }

    @Autowired(required = false)
    public void setAttachmentReferences(ObjectProvider<AttachmentReferences> attachmentReferences) {
        this.attachmentReferences = attachmentReferences;
    }

    @Autowired(required = false)
    public synchronized void setWebSearchSettings(WebSearchSettings webSearchSettings) {
        this.webSearchSettings = webSearchSettings;
        this.sharedSearchTool = webSearchSettings == null ? null : new WebSearchTool(webSearchSettings::httpClient,
            mapper, () -> ensureLocalSearchIfNeeded(webSearchSettings.toConfig()));
        this.cache.clear();
    }

    @Autowired(required = false)
    public void setLocalSearchRuntime(ObjectProvider<LocalSearchRuntime> localSearchRuntime) {
        this.localSearchRuntime = localSearchRuntime;
    }

    /** 注入全局共享 {@link LspPool}，避免工具工厂与 IDE 各自持有独立语言服务器进程池。 */
    @Autowired(required = false)
    public synchronized void setLspPool(LspPool sharedLspPool) {
        if (sharedLspPool == null || sharedLspPool == this.lspPool) {
            return;
        }
        LspPool previous = this.lspPool;
        boolean previousOwned = this.ownsLspPool;
        this.lspPool = sharedLspPool;
        this.ownsLspPool = false;
        this.cache.clear();
        if (previousOwned && previous != null) {
            previous.close();
        }
    }

    private WebSearchConfig ensureLocalSearchIfNeeded(WebSearchConfig config) {
        if (config != null && localSearchRuntime != null && (config.provider() == WebSearchProvider.SEARXNG
            || (config.provider() == WebSearchProvider.AUTO && config.configuredApiProviders().isEmpty()))) {
            LocalSearchRuntime runtime = localSearchRuntime.getIfAvailable();
            if (runtime != null) {
                runtime.ensureStarted();
            }
        }
        return config;
    }

    /**
     * 只在「某个会话的某次运行」里才有意义的外部能力：MCP 与插件按工作区查配置，附件按会话授权。
     * 浏览器能力完全封装在独立子代理 {@code browser_agent} 内部，不再作为裸工具直接暴露给主代理。
     */
    public List<Tool> sessionExtras(String sessionId, String workspace) {
        return sessionExtras(sessionId, workspace, null);
    }

    /**
     * 同 {@link #sessionExtras(String, String)}，并把运行时 {@link McpToolsTool} 新发现的 MCP 工具
     * 动态延迟注册进 {@code targetRegistry}（尾部追加，不破坏核心工具 KV Cache 前缀）。
     */
    public List<Tool> sessionExtras(String sessionId, String workspace, ToolRegistry targetRegistry) {
        List<Tool> extras = new ArrayList<>();
        Path root = resolve(workspace);
        if (mcp != null) {
            extras.add(new McpToolsTool(mcp, root, targetRegistry));
            extras.add(new McpCallTool(mcp, root));
            extras.addAll(mcp.runningNativeTools(root));
        }
        if (externalPlugins != null) {
            extras.addAll(externalPlugins.toolsForWorkspace(root));
        }
        // 运行中可能首次追加附件，分叉会话也可能仅引用父会话文件；授权在每次读取时检查。
        if (attachmentReferences != null) {
            extras.add(new ReadAttachmentTool(path -> attachmentReferences.getObject().resolvePath(sessionId, path)));
        }
        return extras;
    }

    /** @param workspace 会话工作区；为空时回退到配置中的默认工作区 */
    public synchronized ToolRegistry registryFor(String workspace) {
        Path root = resolve(workspace);
        return cache.computeIfAbsent(workspaceCacheKey(root), ignored -> create(root, null));
    }

    @PreDestroy
    public void closeWebClient() {
        close();
    }

    @Override
    public synchronized void close() {
        webClient.close();
        if (ownsLspPool) {
            lspPool.close();
        }
        List<CodeIndex> toClose;
        synchronized (codeIndexes) {
            inlineDiagnosticStates.clear();
            toClose = List.copyOf(codeIndexes.values());
            codeIndexes.clear();
        }
        toClose.forEach(CodeIndex::close);
    }

    /** 后台线程（含前台子代理跑的 ToolTurn 虚拟线程）绑定父 run 的快照上下文，避免共享工作区写入漏备份。 */
    public AutoCloseable attachSnapshotScope(String runId) {
        return (snapshots == null ? SnapshotSink.none() : snapshots).attachToRun(runId);
    }

    private LspManager lspManagerFor(Path root) {
        return lspPool.acquireCachedManager(root);
    }

    private LspManager existingLspManagerFor(Path root) {
        return lspPool.findCachedManager(root);
    }

    private InlineCodeDiagnostics.SharedState inlineDiagnosticStateFor(Path root) {
        synchronized (codeIndexes) {
            var state = inlineDiagnosticStates.computeIfAbsent(workspaceCacheKey(root),
                ignored -> new InlineCodeDiagnostics.SharedState());
            if (inlineDiagnosticStates.size() > CACHE_LIMIT) {
                inlineDiagnosticStates.pollFirstEntry();
            }
            return state;
        }
    }

    private CodeIndex codeIndexFor(Path root, boolean cacheWorkspaceResources) {
        if (!cacheWorkspaceResources) {
            return new CodeIndex(root);
        }
        CodeIndex evicted;
        CodeIndex index;
        synchronized (codeIndexes) {
            index = codeIndexes.computeIfAbsent(workspaceCacheKey(root), ignored -> new CodeIndex(root));
            evicted = codeIndexes.size() > CACHE_LIMIT ? codeIndexes.pollFirstEntry().getValue() : null;
        }
        if (evicted != null) {
            evicted.close();
        }
        return index;
    }

    int cachedLspManagerCount() {
        return lspPool.countCachedManagers();
    }

    int cachedInlineStateCount() {
        synchronized (codeIndexes) {
            return inlineDiagnosticStates.size();
        }
    }

    private static String workspaceCacheKey(Path root) {
        return HostOs.isWindows() ? root.toString().toLowerCase(Locale.ROOT) : root.toString();
    }

    /** 独立非缓存工具集：供子代理临时 worktree 使用，每次分配独立 ReadTracker 且不污染全局缓存。 */
    public ToolRegistry uncachedRegistryFor(String workspace, List<Path> extraRoots) {
        return create(resolve(workspace), null, extraRoots == null ? List.of() : extraRoots, "", null, false);
    }

    /**
     * 会话级工具集：额外注册 {@code update_plan}（以及调用方随后追加的 spawn_agent）。
     *
     * <p>刻意不缓存：工具实例会捕获本次 run 的事件出口，复用上一轮的工具会把事件发到旧的 run 上。
     * 每次运行新建若干无状态对象，开销可以忽略。
     */
    public ToolRegistry registryFor(String workspace, PlanSink planSink) {
        return create(resolve(workspace), planSink, List.of(), "");
    }

    /** @param extraRoots 项目关联的其他文件夹：绝对路径可读写，相对路径仍按默认工作区 */
    public ToolRegistry registryFor(String workspace, List<Path> extraRoots, PlanSink planSink) {
        return create(resolve(workspace), planSink, extraRoots, currentSession.get(), currentWriteGuard.get(), true);
    }

    /** 带会话 ID 的工具集，让 ask_user 等交互等待与具体会话绑定。 */
    public ToolRegistry registryFor(String workspace, List<Path> extraRoots, PlanSink planSink, String sessionId) {
        return create(resolve(workspace), planSink, extraRoots, sessionId, null, true);
    }

    /** 带动态写前守卫（用于跨会话协同路径认领校验）的会话级工具集。 */
    public ToolRegistry registryFor(String workspace, List<Path> extraRoots, PlanSink planSink, String sessionId,
        PathValidator.WriteGuard writeGuard) {
        return create(resolve(workspace), planSink, extraRoots, sessionId, writeGuard, true);
    }

    /** 只在构建这一次工具表时有效，用完要清掉。 */
    public void usePlan(Supplier<List<PlanItem>> current) {
        if (current == null) {
            plans.remove();
        } else {
            plans.set(current);
        }
    }

    /** 只在构建这一次工具表时有效，用完要清掉；会话值同样必须 remove，线程复用时不残留上一轮。 */
    public void useSession(String sessionId) {
        String bound = commandRegistrar.bindSession(sessionId);
        currentSession.remove();
        if (!bound.isEmpty()) {
            currentSession.set(bound);
        }
    }

    public void useWriteGuard(PathValidator.WriteGuard writeGuard) {
        currentWriteGuard.remove();
        if (writeGuard != null) {
            currentWriteGuard.set(writeGuard);
        }
    }

    public void useCommandRegistration(CommandTaskManager manager, String sessionId) {
        commandRegistrar.bindScope(manager, sessionId);
    }

    public ToolRegistry defaultRegistry() {
        return registryFor(properties.workspace());
    }

    public Path resolve(String workspace) {
        String target = workspace == null || workspace.isBlank() ? properties.workspace() : workspace;
        return Path.of(target).toAbsolutePath().normalize();
    }

    /**
     * 当前工作区已注册的工具名，供诊断判断「钩子的 matcher 还命中得了谁」。
     *
     * <p>取不到就返回空集：诊断宁可显示「无法判断」，也不能因为这里抛异常把整次体检打挂。
     */
    @Override
    public java.util.Set<String> toolNames(String workspace) {
        try {
            return java.util.Set.copyOf(registryFor(workspace).names());
        } catch (RuntimeException e) {
            return java.util.Set.of();
        }
    }

    private void registerScopedReadTools(ToolRegistry registry, PathValidator validator, AgentScope view,
        boolean cacheWorkspaceResources) {
        if (view.allowsTool(ToolNames.LIST_DIR)) {
            registry.register(new ListDirTool(validator));
        }
        if (view.allowsTool(ToolNames.GLOB_FILES)) {
            registry.register(new GlobFilesTool(validator));
        }
        if (view.allowsTool(ToolNames.SEARCH_TEXT)) {
            registry.register(new SearchTool(validator));
        }
        if (view.allowsTool(CodeSymbolTool.NAME)) {
            LspManager scopedLsp = cacheWorkspaceResources ? existingLspManagerFor(validator.root()) : null;
            registry.register(new CodeSymbolTool(validator, scopedLsp));
        }
        if (view.allowsTool(ImpactRadiusTool.NAME)) {
            registry.register(new ImpactRadiusTool(validator, codeIndexFor(validator.root(), cacheWorkspaceResources)));
        }
        if (view.allowsTool(GitStatusTool.NAME)) {
            registry.register(new GitStatusTool(validator, view));
        }
        if (view.allowsTool(GitDiffTool.NAME)) {
            registry.register(new GitDiffTool(validator, view));
        }
        if (view.allowsTool(GitLogTool.NAME)) {
            registry.register(new GitLogTool(validator, view));
        }
        if (view.allowsTool(ToolNames.WEB_SEARCH)) {
            registry.register(searchTool());
        }
        if (view.allowsTool(ToolNames.WEB_FETCH)) {
            registry.register(fetchTool());
        }
    }

    /**
     * 统一子代理的真实本地工具集：按 {@link AgentScope} 裁剪文件、工具与命令，但直接工作在真实目录
     * （当前工作区或独立 Git Worktree），不经过内存虚拟沙箱。
     *
     * <p>与旧 {@link #registryForScope} 的关键区别：
     * <ul>
     *   <li>只读验证角色（如 {@code verifier}，声明了 {@code commands} 白名单）拿到受 {@link AgentScope} 约束的真实
     *       {@link RunCommandTool}，无需强制 Docker 也能在本机跑定向测试与构建；</li>
     *   <li>可写角色（如 {@code worker} 在独立 Worktree 中）拿到完整真实文件工具（编辑、创建、删除、移动、补丁、诊断、命令）。</li>
     * </ul>
     *
     * @param isolatedSnapshots 为 {@code true} 时使用 {@link SnapshotSink#none()}，避免独立 Worktree 或只读运行污染父运行快照
     */
    public ToolRegistry scopedLocalRegistryFor(String workspace, AgentScope scope, List<Path> extraRoots,
        boolean isolatedSnapshots) {
        return scopedLocalRegistryFor(workspace, scope, extraRoots, isolatedSnapshots, null);
    }

    public ToolRegistry scopedLocalRegistryFor(String workspace, AgentScope scope, List<Path> extraRoots,
        boolean isolatedSnapshots, PathValidator.WriteGuard writeGuard) {
        return scopedLocalRegistryFor(workspace, scope, extraRoots, isolatedSnapshots, writeGuard, null);
    }

    public ToolRegistry scopedLocalRegistryFor(String workspace, AgentScope scope, List<Path> extraRoots,
        boolean isolatedSnapshots, PathValidator.WriteGuard writeGuard, BooleanSupplier sandboxEnabled) {
        AgentScope view = scope == null ? AgentScope.readOnly(List.of(), List.of()) : scope;
        Path root = resolve(workspace);
        PathValidator validator = new PathValidator(root, extraRoots == null ? List.of() : extraRoots, view)
            .withReadOnlyRoots(properties == null ? List.of() : properties.readOnlyRootPaths());
        if (writeGuard != null) {
            validator = validator.withWriteGuard(writeGuard);
        }
        SnapshotSink writeSnapshots = isolatedSnapshots ? SnapshotSink.none() : snapshots;
        ToolRegistry registry = new ToolRegistry();
        ReadTracker reads = new ReadTracker();
        if (view.allowsTool(ToolNames.READ_FILE)) {
            registry.register(new ReadFileTool(validator, reads));
        }
        if (view.allowsTool(ReadSymbolTool.NAME)) {
            registry.register(new ReadSymbolTool(validator, codeIndexFor(validator.root(), !isolatedSnapshots), reads));
        }
        registerScopedReadTools(registry, validator, view, !isolatedSnapshots);
        LocalCodeChecker code =
            (view.allowsTool(CodeDiagnosticsTool.NAME) || view.writable()) ? LocalCodeChecker.installed(root) : null;
        if (view.allowsTool(CodeDiagnosticsTool.NAME) && code != null) {
            registry.register(new CodeDiagnosticsTool(() -> code.available() ? "ready" : "", code::diagnose));
        }
        // 只读验证角色（声明了 commands 白名单）或可写子代理均可运行受 AgentScope + CommandPolicy 约束的本地命令
        if ((view.writable() || !view.allowCommands().isEmpty()) && view.allowsTool(ToolNames.RUN_COMMAND)) {
            registry.register(commandRegistrar.runCommandTool(validator, reads,
                isolatedSnapshots ? CommandChangeTracker.none() : commandChanges(), sandboxEnabled));
        }
        if (view.writable()) {
            // 独立临时 worktree 绝不污染工厂级缓存；共享工作区子代理仅复用已有热 LSP，不新建空 LspManager。
            LspManager scopedLsp = isolatedSnapshots ? null : existingLspManagerFor(validator.root());
            InlineCodeDiagnostics.SharedState scopedState = isolatedSnapshots ? new InlineCodeDiagnostics.SharedState()
                : inlineDiagnosticStateFor(validator.root());
            PostEditDiagnostics inlineDiagnostics = new InlineCodeDiagnostics(validator, code, scopedLsp, scopedState);
            CoreToolExposure.EditMode editMode =
                CoreToolExposure.resolveEditMode(null, properties == null ? "auto" : properties.editToolMode());
            List<Tool> writeTools = List.of(new EditFileTool(validator, writeSnapshots, reads, inlineDiagnostics),
                new CreateFileTool(validator, writeSnapshots, reads, inlineDiagnostics),
                new DeleteFileTool(validator, writeSnapshots, reads),
                new MoveFileTool(validator, writeSnapshots, reads),
                new WriteFileTool(validator, writeSnapshots, reads, inlineDiagnostics),
                new ApplyPatchTool(validator, writeSnapshots, reads, inlineDiagnostics),
                new AnchoredEditTool(validator, writeSnapshots, reads, inlineDiagnostics));
            for (Tool tool : writeTools) {
                if (!view.allowsTool(tool.name())) {
                    continue;
                }
                if (CoreToolExposure.isSessionDeferred(tool.name(), editMode)
                    && !view.allowTools().contains(tool.name())) {
                    registry.registerDeferred(tool);
                } else {
                    registry.register(tool);
                }
            }
        }
        registry.enable(registry.tools().stream().map(Tool::name)
            .filter(name -> !CoreToolExposure.isEditTool(name) || !registry.isDeferred(name)).toList());
        return registry;
    }

    private WebSearchTool searchTool() {
        WebSearchTool shared = sharedSearchTool;
        if (shared != null) {
            return shared;
        }
        return new WebSearchTool(webClient, mapper, webSearchProperties.toConfig());
    }

    private WebFetchTool fetchTool() {
        WebSearchSettings settings = webSearchSettings;
        return settings == null ? new WebFetchTool(webClient) : new WebFetchTool(settings::httpClient);
    }

    private ToolRegistry create(Path root, PlanSink planSink) {
        return create(root, planSink, List.of(), "", null, true);
    }

    private ToolRegistry create(Path root, PlanSink planSink, List<Path> extraRoots, String sessionId) {
        return create(root, planSink, extraRoots, sessionId, null, true);
    }

    private ToolRegistry create(Path root, PlanSink planSink, List<Path> extraRoots, String sessionId,
        PathValidator.WriteGuard writeGuard, boolean cacheWorkspaceResources) {
        PathValidator validator = new PathValidator(root, extraRoots)
            .withReadOnlyRoots(properties == null ? List.of() : properties.readOnlyRootPaths());
        if (writeGuard != null) {
            validator = validator.withWriteGuard(writeGuard);
        }
        ToolRegistry registry = new ToolRegistry();
        // 每次 run 一份「先读后改」记录：read_file 登记过的文件才允许 edit_file
        // （刚创建或刚编辑过的文件同样登记，连续编辑不受影响）
        ReadTracker reads = new ReadTracker();
        LocalCodeChecker code = LocalCodeChecker.installed(root);
        LspManager lsp = cacheWorkspaceResources ? lspManagerFor(validator.root())
            : lspPool.createTransientManager(validator.root());
        if (!cacheWorkspaceResources && lsp != null) {
            registry.onClose(() -> lspPool.releaseTransientManager(lsp));
        }
        InlineCodeDiagnostics.SharedState diagState = cacheWorkspaceResources
            ? inlineDiagnosticStateFor(validator.root()) : new InlineCodeDiagnostics.SharedState();
        PostEditDiagnostics inlineDiagnostics = new InlineCodeDiagnostics(validator, code, lsp, diagState);
        CoreWorkspaceTools.registerReadTools(registry, validator, reads);
        registry.register(searchTool());
        registry.register(fetchTool());
        CoreWorkspaceTools.registerWriteTools(registry, validator, snapshots, reads, inlineDiagnostics);
        if (dataDir != null) {
            MemoryStore memoryStore = new MemoryStore(dataDir.file("memory"));
            registry.register(new RememberTool(memoryStore, root));
            registry.register(new ReadMemoryTool(memoryStore, root));
        }
        registry.register(new OfficeTool(validator, snapshots));
        registry.register(new PrepareRuntimeTool(validator));
        registry.register(new LocalResourcesTool());
        registry.register(new RunCommandTool(validator, commandChanges()).withDedicatedToolEnforcement(true));
        registry.register(new ProcessListTool());
        if (planSink != null) {
            registry.register(new UpdatePlanTool(planSink, plans.get()));
        }
        registry.register(new CodeDiagnosticsTool(() -> code.available() ? "ready" : "", code::diagnose));
        registry.register(new CodeSymbolTool(validator, lsp));
        CoreWorkspaceTools.registerCodeIndexTools(registry, validator,
            codeIndexFor(validator.root(), cacheWorkspaceResources), reads);
        registry.register(new LspTool(validator, lsp));
        CoreWorkspaceTools.registerGitTools(registry, validator);
        if (questions != null) {
            registry.register(new AskUserTool(questions, sessionId));
        }
        registry.register(new EnableToolsTool(registry));
        return registry;
    }

    private CommandChangeTracker commandChanges() {
        return snapshots instanceof CommandChangeTracker tracker ? tracker : CommandChangeTracker.none();
    }
}
