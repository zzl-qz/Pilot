package com.pilot.server.tool;

import java.nio.file.Path;
import java.util.List;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.tool.CoreToolExposure;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.code.CodeDiagnosticsTool;
import com.pilot.core.tool.code.CodeSymbolTool;
import com.pilot.core.tool.code.ImpactRadiusTool;
import com.pilot.core.tool.code.InlineCodeDiagnostics;
import com.pilot.core.tool.code.LocalCodeChecker;
import com.pilot.core.tool.code.LspManager;
import com.pilot.core.tool.code.ReadSymbolTool;
import com.pilot.core.tool.command.CommandChangeTracker;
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
import com.pilot.core.tool.git.GitBranchTool;
import com.pilot.core.tool.git.GitCommitTool;
import com.pilot.core.tool.git.GitDiffTool;
import com.pilot.core.tool.git.GitLogTool;
import com.pilot.core.tool.git.GitStashTool;
import com.pilot.core.tool.git.GitStatusTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

/**
 * 不依赖 Spring 的核心工作区工具装配工具。
 * 运行时注册表与无界面 {@code pilot exec} 共用同一套工具构造，保证两条入口能力口径一致。
 */
public final class CoreWorkspaceTools {

    private CoreWorkspaceTools() {
    }

    /** 只读文件工具：读取、列目录、按模式找文件、全文搜索。 */
    public static void registerReadTools(ToolRegistry registry, PathValidator paths, ReadTracker reads) {
        Checks.isNotNull(registry, "registry 不能为空");
        Checks.isNotNull(paths, "paths 不能为空");
        registry.register(new ReadFileTool(paths, reads));
        registry.register(new ListDirTool(paths));
        registry.register(new GlobFilesTool(paths));
        registry.register(new SearchTool(paths, reads));
    }

    /** 写文件工具：编辑、创建、删除、移动与补丁。 */
    public static void registerWriteTools(ToolRegistry registry, PathValidator paths, SnapshotSink snapshots,
        ReadTracker reads) {
        registerWriteTools(registry, paths, snapshots, reads, PostEditDiagnostics.none());
    }

    /** 写文件工具：编辑、创建、删除、移动与补丁，并为写盘工具接入可选内联诊断钩子。 */
    public static void registerWriteTools(ToolRegistry registry, PathValidator paths, SnapshotSink snapshots,
        ReadTracker reads, PostEditDiagnostics diagnostics) {
        registerWriteTools(registry, paths, snapshots, reads, diagnostics, null);
    }

    /** 按可选编辑工具模式注册写文件工具；指定模式时将非规范编辑工具登记为延迟加载。 */
    public static void registerWriteTools(ToolRegistry registry, PathValidator paths, SnapshotSink snapshots,
        ReadTracker reads, PostEditDiagnostics diagnostics, CoreToolExposure.EditMode editMode) {
        Checks.isNotNull(registry, "registry 不能为空");
        Checks.isNotNull(paths, "paths 不能为空");
        PostEditDiagnostics hook = diagnostics == null ? PostEditDiagnostics.none() : diagnostics;
        List<Tool> writeTools = List.of(new EditFileTool(paths, snapshots, reads, hook),
            new WriteFileTool(paths, snapshots, reads, hook), new CreateFileTool(paths, snapshots, reads, hook),
            new DeleteFileTool(paths, snapshots, reads), new MoveFileTool(paths, snapshots, reads),
            new ApplyPatchTool(paths, snapshots, reads, hook), new AnchoredEditTool(paths, snapshots, reads, hook));
        // 有些编辑方式要等会话明确启用，先登记，别一开始就全交给模型。
        for (Tool tool : writeTools) {
            if (editMode != null && CoreToolExposure.isSessionDeferred(tool.name(), editMode)) {
                registry.registerDeferred(tool);
            } else {
                registry.register(tool);
            }
        }
    }

    /** Git 读写工作流工具（破坏性操作自带 confirm 门禁）。 */
    public static void registerGitTools(ToolRegistry registry, PathValidator paths) {
        Checks.isNotNull(registry, "registry 不能为空");
        Checks.isNotNull(paths, "paths 不能为空");
        registry.register(new GitStatusTool(paths));
        registry.register(new GitDiffTool(paths));
        registry.register(new GitLogTool(paths));
        registry.register(new GitBranchTool(paths));
        registry.register(new GitCommitTool(paths));
        registry.register(new GitStashTool(paths));
    }

    /** 代码索引与影响半径工具（与指定增量索引共享缓存）。 */
    public static void registerCodeIndexTools(ToolRegistry registry, PathValidator paths, CodeIndex codeIndex,
        ReadTracker reads) {
        registerCodeIndexTools(registry, paths, codeIndex, reads, null);
    }

    /** 代码索引与影响半径工具（复用增量索引与热 LSP 引用）。 */
    public static void registerCodeIndexTools(ToolRegistry registry, PathValidator paths, CodeIndex codeIndex,
        ReadTracker reads, LspManager lsp) {
        Checks.isNotNull(registry, "registry 不能为空");
        Checks.isNotNull(paths, "paths 不能为空");
        registry.register(new ReadSymbolTool(paths, codeIndex, reads));
        registry.register(new ImpactRadiusTool(paths, codeIndex, lsp));
    }

    /** {@code pilot exec} 使用的核心工具集：无 Web、MCP、浏览器与记忆等需要运行时配置的能力。 */
    public static ToolRegistry headless(Path workspace) {
        String configured = System.getProperty(CoreToolExposure.EDIT_MODE_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(CoreToolExposure.EDIT_MODE_ENV);
        }
        return headless(workspace, CoreToolExposure.resolveEditMode(null, configured));
    }

    /** 按指定编辑工具模式构建无界面核心工具集，防止同时暴露互斥的 edit_file 与 apply_patch。 */
    public static ToolRegistry headless(Path workspace, CoreToolExposure.EditMode editMode) {
        Checks.isNotNull(workspace, "workspace 不能为空");
        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ToolRegistry registry = new ToolRegistry();
        CodeIndex codeIndex = new CodeIndex(paths.root());
        LocalCodeChecker checker = LocalCodeChecker.installed(workspace);
        PostEditDiagnostics inlineDiagnostics = new InlineCodeDiagnostics(paths, checker, null);

        // 命令行没有服务端会话，读文件和改文件仍要共用一份读取记录。
        registerReadTools(registry, paths, reads);
        registerWriteTools(registry, paths, SnapshotSink.none(), reads, inlineDiagnostics, editMode);
        registry.register(new RunCommandTool(paths, CommandChangeTracker.fileStats()).withReads(reads)
            .withDedicatedToolEnforcement(true));
        registerGitTools(registry, paths);
        registerCodeIndexTools(registry, paths, codeIndex, reads);
        registry.register(new CodeSymbolTool(paths));
        registry.register(new CodeDiagnosticsTool(() -> checker.available() ? "local" : "", checker::diagnose));
        return registry;
    }
}
