package com.pilot.server.tool;

import java.nio.file.Path;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.code.CodeDiagnosticsTool;
import com.pilot.core.tool.code.CodeSymbolTool;
import com.pilot.core.tool.code.InlineCodeDiagnostics;
import com.pilot.core.tool.code.LocalCodeChecker;
import com.pilot.core.tool.command.RunCommandTool;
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
import com.pilot.core.tool.git.GitDiffTool;
import com.pilot.core.tool.git.GitLogTool;
import com.pilot.core.tool.git.GitStatusTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

/**
 * 不依赖 Spring 的核心工作区工具装配。
 *
 * <p>运行时注册表与无界面的 {@code pilot exec} 共用同一组构造：新增文件工具或修改构造参数时只改这里，
 * 两条入口不会出现“界面有、CI 没有”的能力差。
 */
public final class CoreWorkspaceTools {
    private CoreWorkspaceTools() {
    }

    /** 只读文件工具：读取、列目录、按模式找文件、全文搜索。 */
    public static void registerReadTools(ToolRegistry registry, PathValidator paths, ReadTracker reads) {
        registry.register(new ReadFileTool(paths, reads));
        registry.register(new ListDirTool(paths));
        registry.register(new GlobFilesTool(paths));
        registry.register(new SearchTool(paths));
    }

    /** 写文件工具：编辑、创建、删除、移动与补丁。 */
    public static void registerWriteTools(ToolRegistry registry, PathValidator paths, SnapshotSink snapshots,
        ReadTracker reads) {
        registerWriteTools(registry, paths, snapshots, reads, PostEditDiagnostics.none());
    }

    /** 写文件工具：编辑、创建、删除、移动与补丁，并为写盘工具接入可选内联诊断钩子。 */
    public static void registerWriteTools(ToolRegistry registry, PathValidator paths, SnapshotSink snapshots,
        ReadTracker reads, PostEditDiagnostics diagnostics) {
        PostEditDiagnostics hook = diagnostics == null ? PostEditDiagnostics.none() : diagnostics;
        registry.register(new EditFileTool(paths, snapshots, reads, hook));
        registry.register(new CreateFileTool(paths, snapshots, reads, hook));
        registry.register(new DeleteFileTool(paths, snapshots, reads));
        registry.register(new MoveFileTool(paths, snapshots, reads));
        registry.register(new ApplyPatchTool(paths, snapshots, reads, hook));
    }

    /** Git 只读工具。 */
    public static void registerGitTools(ToolRegistry registry, PathValidator paths) {
        registry.register(new GitStatusTool(paths));
        registry.register(new GitDiffTool(paths));
        registry.register(new GitLogTool(paths));
    }

    /** {@code pilot exec} 使用的核心工具集：无 Web、MCP、浏览器与记忆等需要运行时配置的能力。 */
    public static ToolRegistry headless(Path workspace) {
        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ToolRegistry registry = new ToolRegistry();
        LocalCodeChecker checker = LocalCodeChecker.installed(workspace);
        PostEditDiagnostics inlineDiagnostics = new InlineCodeDiagnostics(paths, checker, null);
        registerReadTools(registry, paths, reads);
        registerWriteTools(registry, paths, SnapshotSink.none(), reads, inlineDiagnostics);
        registry.register(new RunCommandTool(paths).withReads(reads));
        registerGitTools(registry, paths);
        registry.register(new CodeSymbolTool(paths));
        registry.register(new CodeDiagnosticsTool(() -> checker.available() ? "local" : "", checker::diagnose));
        return registry;
    }
}
