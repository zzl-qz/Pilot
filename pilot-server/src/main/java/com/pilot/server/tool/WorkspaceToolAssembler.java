package com.pilot.server.tool;

import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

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
import com.pilot.core.tool.code.LspTool;
import com.pilot.core.tool.code.ReadSymbolTool;
import com.pilot.core.tool.command.CommandChangeTracker;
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
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.capability.LocalResourcesTool;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.PilotDataDir;

/**
 * 工作区工具装配协作者：负责按主会话或子代理 {@link AgentScope} 组装完整的 {@link ToolRegistry}。
 */
class WorkspaceToolAssembler {

    private final AgentProperties properties; // 可选全局运行配置（只读根与编辑模式）
    private final SnapshotSink snapshots; // 可选文件改动快照出口
    private final WorkspaceToolResources resources; // 工作区缓存资源池
    private final CommandRegistrar commandRegistrar; // 子代理命令作用域登记器

    WorkspaceToolAssembler(AgentProperties properties, SnapshotSink snapshots, WorkspaceToolResources resources,
        CommandRegistrar commandRegistrar) {
        this.properties = properties;
        this.snapshots = snapshots;
        this.resources = Checks.isNotNull(resources, "resources 不能为空");
        this.commandRegistrar = Checks.isNotNull(commandRegistrar, "commandRegistrar 不能为空");
    }

    /** 构建主工作区工具集（含文件、搜索、记忆、办公、命令、代码智能与 Git 工具）。 */
    ToolRegistry buildFullRegistry(Path root, PlanSink planSink, List<Path> extraRoots, String sessionId,
        PathValidator.WriteGuard writeGuard, boolean cacheWorkspaceResources, PilotDataDir dataDir,
        QuestionBroker questions, Supplier<List<PlanItem>> existingPlans) {
        PathValidator validator = new PathValidator(root, extraRoots)
            .withReadOnlyRoots(properties == null ? List.of() : properties.readOnlyRootPaths());
        if (writeGuard != null) {
            validator = validator.withWriteGuard(writeGuard);
        }

        ToolRegistry registry = new ToolRegistry();
        // 每次 run 独立维护「先读后改」追踪，避免跨会话污染
        ReadTracker reads = new ReadTracker();
        LocalCodeChecker code = LocalCodeChecker.installed(root);
        LspManager lsp = cacheWorkspaceResources ? resources.lspManagerFor(validator.root())
            : resources.createTransientLspManager(validator.root());
        // 临时目录单独启动的语言服务，跟这份工具表一起释放。
        if (!cacheWorkspaceResources && lsp != null) {
            registry.onClose(() -> resources.releaseTransientLspManager(lsp));
        }

        InlineCodeDiagnostics.SharedState diagState = cacheWorkspaceResources
            ? resources.inlineDiagnosticStateFor(validator.root()) : new InlineCodeDiagnostics.SharedState();
        PostEditDiagnostics inlineDiagnostics = new InlineCodeDiagnostics(validator, code, lsp, diagState);

        CoreWorkspaceTools.registerReadTools(registry, validator, reads);
        registry.register(resources.searchTool());
        registry.register(resources.fetchTool());
        CoreWorkspaceTools.registerWriteTools(registry, validator, snapshots, reads, inlineDiagnostics);
        // 有了存放记忆的目录才提供读写记忆的工具。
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
            registry.register(new UpdatePlanTool(planSink, existingPlans));
        }
        registry.register(new CodeDiagnosticsTool(() -> code.available() ? "ready" : "", code::diagnose));
        registry.register(new CodeSymbolTool(validator, lsp));
        CoreWorkspaceTools.registerCodeIndexTools(registry, validator,
            resources.codeIndexFor(validator.root(), cacheWorkspaceResources), reads, lsp);
        registry.register(new LspTool(validator, lsp));
        CoreWorkspaceTools.registerGitTools(registry, validator);
        // 只有能把问题送到用户那边，才允许模型停下来提问。
        if (questions != null) {
            registry.register(new AskUserTool(questions, sessionId));
        }
        registry.register(new EnableToolsTool(registry));
        return registry;
    }

    /** 按 {@link AgentScope} 构建子代理真实本地工具集，支持独立 worktree 隔离与编辑工具互斥延迟加载。 */
    ToolRegistry buildScopedLocalRegistry(Path root, AgentScope scope, List<Path> extraRoots, boolean isolatedSnapshots,
        PathValidator.WriteGuard writeGuard, BooleanSupplier sandboxEnabled) {
        AgentScope view = scope == null ? AgentScope.readOnly(List.of(), List.of()) : scope;
        PathValidator validator = new PathValidator(root, extraRoots == null ? List.of() : extraRoots, view)
            .withReadOnlyRoots(properties == null ? List.of() : properties.readOnlyRootPaths());
        if (writeGuard != null) {
            validator = validator.withWriteGuard(writeGuard);
        }

        // 隔离工作树的改动不要写进主工作区的撤销记录。
        SnapshotSink writeSnapshots = isolatedSnapshots ? SnapshotSink.none() : snapshots;
        ToolRegistry registry = new ToolRegistry();
        ReadTracker reads = new ReadTracker();
        boolean cacheResources = !isolatedSnapshots;
        if (view.allowsTool(ToolNames.READ_FILE)) {
            registry.register(new ReadFileTool(validator, reads));
        }
        if (view.allowsTool(ReadSymbolTool.NAME)) {
            registry.register(new ReadSymbolTool(validator, resources.codeIndexFor(validator.root(), cacheResources),
                reads));
        }
        registerScopedReadTools(registry, validator, view, cacheResources);

        LocalCodeChecker code =
            (view.allowsTool(CodeDiagnosticsTool.NAME) || view.writable()) ? LocalCodeChecker.installed(root) : null;
        if (view.allowsTool(CodeDiagnosticsTool.NAME) && code != null) {
            registry.register(new CodeDiagnosticsTool(() -> code.available() ? "ready" : "", code::diagnose));
        }
        // 只读验证角色（声明了 commands 白名单）或可写子代理均可运行受约束的本地命令
        if ((view.writable() || !view.allowCommands().isEmpty()) && view.allowsTool(ToolNames.RUN_COMMAND)) {
            registry.register(commandRegistrar.runCommandTool(validator, reads,
                isolatedSnapshots ? CommandChangeTracker.none() : commandChanges(), sandboxEnabled));
        }
        if (view.writable()) {
            registerScopedWriteTools(registry, validator, view, writeSnapshots, reads, code, isolatedSnapshots);
        }

        // 已登记的编辑工具里还有等用户启用的，不能在这一步全部打开。
        registry.enable(registry.tools().stream().map(Tool::name)
            .filter(name -> !CoreToolExposure.isEditTool(name) || !registry.isDeferred(name)).toList());
        return registry;
    }

    /** 逐项核对允许使用的工具，能列目录不代表也能读 Git 历史或上网。 */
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
        // 只借用已经启动的语言服务，临时工作树不借用主目录的进程。
        LspManager scopedLsp =
            (view.allowsTool(CodeSymbolTool.NAME) || view.allowsTool(ImpactRadiusTool.NAME)) && cacheWorkspaceResources
                ? resources.existingLspManagerFor(validator.root()) : null;
        if (view.allowsTool(CodeSymbolTool.NAME)) {
            registry.register(new CodeSymbolTool(validator, scopedLsp));
        }
        if (view.allowsTool(ImpactRadiusTool.NAME)) {
            registry.register(new ImpactRadiusTool(validator,
                resources.codeIndexFor(validator.root(), cacheWorkspaceResources), scopedLsp));
        }
        // Git 可以读到文件历史，所以除了看工具名，还要把允许的范围交给它。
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
            registry.register(resources.searchTool());
        }
        if (view.allowsTool(ToolNames.WEB_FETCH)) {
            registry.register(resources.fetchTool());
        }
    }

    /** 在允许写入的前提下，进一步选择这个角色能用的编辑方式。 */
    private void registerScopedWriteTools(ToolRegistry registry, PathValidator validator, AgentScope view,
        SnapshotSink writeSnapshots, ReadTracker reads, LocalCodeChecker code, boolean isolatedSnapshots) {
        // 独立临时 worktree 绝不污染工厂级缓存；共享工作区子代理仅复用已有热 LSP，不新建空实例
        LspManager scopedLsp = isolatedSnapshots ? null : resources.existingLspManagerFor(validator.root());
        InlineCodeDiagnostics.SharedState scopedState = isolatedSnapshots ? new InlineCodeDiagnostics.SharedState()
            : resources.inlineDiagnosticStateFor(validator.root());
        PostEditDiagnostics inlineDiagnostics = new InlineCodeDiagnostics(validator, code, scopedLsp, scopedState);
        CoreToolExposure.EditMode editMode =
            CoreToolExposure.resolveEditMode(null, properties == null ? "auto" : properties.editToolMode());

        List<Tool> writeTools = List.of(new EditFileTool(validator, writeSnapshots, reads, inlineDiagnostics),
            new CreateFileTool(validator, writeSnapshots, reads, inlineDiagnostics),
            new DeleteFileTool(validator, writeSnapshots, reads), new MoveFileTool(validator, writeSnapshots, reads),
            new WriteFileTool(validator, writeSnapshots, reads, inlineDiagnostics),
            new ApplyPatchTool(validator, writeSnapshots, reads, inlineDiagnostics),
            new AnchoredEditTool(validator, writeSnapshots, reads, inlineDiagnostics));
        for (Tool tool : writeTools) {
            if (!view.allowsTool(tool.name())) {
                continue;
            }
            // 角色明确点名要用的工具可以直接启用，其余沿用会话的延迟启用规则。
            if (CoreToolExposure.isSessionDeferred(tool.name(), editMode)
                && !view.allowTools().contains(tool.name())) {
                registry.registerDeferred(tool);
            } else {
                registry.register(tool);
            }
        }
    }

    private CommandChangeTracker commandChanges() {
        return snapshots instanceof CommandChangeTracker tracker ? tracker : CommandChangeTracker.none();
    }
}
