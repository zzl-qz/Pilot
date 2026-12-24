package com.pilot.server.tool;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.ExecutionBackends.Selection;
import com.pilot.core.mcp.McpCallTool;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpToolsTool;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.code.LspPool;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentReferences;
import com.pilot.server.attachment.ReadAttachmentTool;
import com.pilot.server.compat.WorkspaceToolLookup;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.ext.ExternalPluginService;
import com.pilot.server.search.LocalSearchRuntime;
import com.pilot.server.search.WebSearchSettings;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

/**
 * 按工作区构建工具注册表的门面组件。
 * 每个会话按规范化工作区根目录隔离 {@link PathValidator}，防止跨工作区越界；
 * 缓存与资源回收委托给 {@link WorkspaceToolResources}，工具装配委托给 {@link WorkspaceToolAssembler}。
 */
@Component
public class WorkspaceToolFactory implements WorkspaceToolLookup, AutoCloseable {

    private final AgentProperties properties; // 可选全局运行配置（默认工作区、只读根与编辑模式）
    private final SnapshotSink snapshots; // 可选文件改动快照出口
    private final WorkspaceToolResources resources; // 工作区 LRU 缓存与共享资源池
    private final CommandRegistrar commandRegistrar = new CommandRegistrar(); // 子代理命令作用域登记器
    private final WorkspaceToolAssembler assembler; // 全量与作用域工具装配协作者

    // 建工具表期间生效的线程局部上下文，用完须通过对应 useXxx(null) 清理
    private final ThreadLocal<Supplier<List<PlanItem>>> plans = ThreadLocal.withInitial(() -> List::of); // 已落库计划读取器
    private final ThreadLocal<String> currentSession = ThreadLocal.withInitial(() -> ""); // 当前会话 ID
    private final ThreadLocal<PathValidator.WriteGuard> currentWriteGuard = new ThreadLocal<>(); // 动态写前路径认领守卫

    // 可选外部运行时能力（单元测试手工构造工厂时不注入则跳过对应工具）
    private McpManager mcp; // 可选 MCP 管理器
    private ExternalPluginService externalPlugins; // 可选外部插件服务
    private Selection execution; // 可选命令执行后端选择
    private ObjectProvider<AttachmentReferences> attachmentReferences; // 可选会话附件引用解析器
    private QuestionBroker questions; // 可选用户交互问答代理
    private PilotDataDir dataDir; // 可选持久化数据目录（启用记忆工具）

    public WorkspaceToolFactory(AgentProperties properties, WebSearchProperties webSearchProperties,
        SnapshotSink snapshots, ObjectMapper mapper) {
        this.properties = properties;
        this.snapshots = snapshots;
        this.resources = new WorkspaceToolResources(Checks.isNotNull(webSearchProperties, "webSearchProperties 不能为空"),
            Checks.isNotNull(mapper, "mapper 不能为空"));
        this.assembler = new WorkspaceToolAssembler(properties, snapshots, resources, commandRegistrar);
    }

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

    /** 记忆工具已经记住了原数据目录，切换后要让下次取工具时重新创建。 */
    @Autowired(required = false)
    public synchronized void setDataDir(PilotDataDir dataDir) {
        this.dataDir = dataDir;
        this.resources.clearRegistryCache();
    }

    @Autowired(required = false)
    public void setAttachmentReferences(ObjectProvider<AttachmentReferences> attachmentReferences) {
        this.attachmentReferences = attachmentReferences;
    }

    @Autowired(required = false)
    public synchronized void setWebSearchSettings(WebSearchSettings webSearchSettings) {
        this.resources.setWebSearchSettings(webSearchSettings);
    }

    @Autowired(required = false)
    public void setLocalSearchRuntime(ObjectProvider<LocalSearchRuntime> localSearchRuntime) {
        this.resources.setLocalSearchRuntime(localSearchRuntime);
    }

    /** 注入全局共享 {@link LspPool}，避免工具工厂与 IDE 各自持有独立语言服务器进程池。 */
    @Autowired(required = false)
    public synchronized void setLspPool(LspPool sharedLspPool) {
        this.resources.setLspPool(sharedLspPool);
    }

    /** 按会话与工作区动态挂载的外部能力：MCP、外部插件与会话授权附件读取。 */
    public List<Tool> sessionExtras(String sessionId, String workspace) {
        List<Tool> extras = new ArrayList<>();
        Path root = resolve(workspace);
        if (mcp != null) {
            extras.add(new McpToolsTool(mcp, root));
            extras.add(new McpCallTool(mcp, root));
            // 这里直接列出的只包括正在运行的服务已经提供的工具。
            extras.addAll(mcp.runningNativeTools(root));
        }
        if (externalPlugins != null) {
            extras.addAll(externalPlugins.toolsForWorkspace(root));
        }
        // 读取附件时按当前会话查授权，不能只凭一个文件路径打开。
        if (attachmentReferences != null) {
            extras.add(new ReadAttachmentTool(path -> attachmentReferences.getObject().resolvePath(sessionId, path)));
        }
        return extras;
    }

    /** 获取或创建指定工作区的缓存工具注册表；workspace 为空时回退默认工作区。 */
    public synchronized ToolRegistry registryFor(String workspace) {
        Path root = resolve(workspace);
        return resources.getOrCreateRegistry(root, () -> create(root, null, List.of(), "", null, true));
    }

    /** 独立非缓存工具集：供子代理临时 worktree 使用，每次分配独立 ReadTracker 且不污染全局缓存。 */
    public ToolRegistry uncachedRegistryFor(String workspace, List<Path> extraRoots) {
        return create(resolve(workspace), null, extraRoots == null ? List.of() : extraRoots, "", null, false);
    }

    /** 会话级非缓存工具集：挂载本次运行的 {@link PlanSink} 事件出口。 */
    public ToolRegistry registryFor(String workspace, PlanSink planSink) {
        return create(resolve(workspace), planSink, List.of(), "", null, true);
    }

    /** 带项目关联附加目录的会话级工具集。 */
    public ToolRegistry registryFor(String workspace, List<Path> extraRoots, PlanSink planSink) {
        return create(resolve(workspace), planSink, extraRoots, currentSession.get(), currentWriteGuard.get(), true);
    }

    /** 带会话 ID 的工具集，让 ask_user 等交互等待与具体会话绑定。 */
    public ToolRegistry registryFor(String workspace, List<Path> extraRoots, PlanSink planSink, String sessionId) {
        return create(resolve(workspace), planSink, extraRoots, sessionId, null, true);
    }

    /** 带动态写前守卫（跨会话协同路径认领校验）的会话级工具集。 */
    public ToolRegistry registryFor(String workspace, List<Path> extraRoots, PlanSink planSink, String sessionId,
        PathValidator.WriteGuard writeGuard) {
        return create(resolve(workspace), planSink, extraRoots, sessionId, writeGuard, true);
    }

    /** 构建受 {@link AgentScope} 约束的真实本地工具集（供子代理直接操作工作区或独立 Worktree）。 */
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
        return assembler.buildScopedLocalRegistry(resolve(workspace), scope, extraRoots, isolatedSnapshots, writeGuard,
            sandboxEnabled);
    }

    /** 后台线程绑定父 run 的快照上下文，避免共享工作区写入漏备份。 */
    public AutoCloseable attachSnapshotScope(String runId) {
        return (snapshots == null ? SnapshotSink.none() : snapshots).attachToRun(runId);
    }

    /** 只在构建本次工具表时有效，用完后传 null 清理。 */
    public void usePlan(Supplier<List<PlanItem>> current) {
        if (current == null) {
            plans.remove();
        } else {
            plans.set(current);
        }
    }

    /** 只在构建本次工具表时有效，用完后传 null 清理以防线程复用残留。 */
    public void useSession(String sessionId) {
        String bound = commandRegistrar.bindSession(sessionId);
        currentSession.remove();
        if (!bound.isEmpty()) {
            currentSession.set(bound);
        }
    }

    /** 线程可能被复用，没传检查规则时也要把上一轮留下的清掉。 */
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

    /** 当前工作区已注册的工具名集合，供诊断判断钩子 matcher 命中范围；异常时降级返回空集。 */
    @Override
    public Set<String> toolNames(String workspace) {
        try {
            return Set.copyOf(registryFor(workspace).names());
        } catch (RuntimeException e) {
            return Set.of();
        }
    }

    @PreDestroy
    public void closeWebClient() {
        close();
    }

    @Override
    public synchronized void close() {
        resources.close();
    }

    int cachedLspManagerCount() {
        return resources.cachedLspManagerCount();
    }

    int cachedInlineStateCount() {
        return resources.cachedInlineStateCount();
    }

    private ToolRegistry create(Path root, PlanSink planSink, List<Path> extraRoots, String sessionId,
        PathValidator.WriteGuard writeGuard, boolean cacheWorkspaceResources) {
        return assembler.buildFullRegistry(root, planSink, extraRoots, sessionId, writeGuard, cacheWorkspaceResources,
            dataDir, questions, plans.get());
    }
}
