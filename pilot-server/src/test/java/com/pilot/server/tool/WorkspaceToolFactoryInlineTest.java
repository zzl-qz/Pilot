package com.pilot.server.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.CoreToolExposure;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.code.CodeSymbolTool;
import com.pilot.core.workspace.AgentScope;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;

import tools.jackson.databind.json.JsonMapper;

/** 验证工具工厂与无界面装配接入内联诊断与 Repo Map 且严守核心工具面约束。 */
class WorkspaceToolFactoryInlineTest {
    @TempDir
    Path workspace;

    @Test
    void headlessAndFactoryExposeRepoMapViaCodeSymbolWithoutAddingNewCoreToolNames() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/Alpha.java"), "public class Alpha {\n    public void run() {}\n}\n");

        ToolRegistry headless = CoreWorkspaceTools.headless(workspace);
        Tool headlessSymbol = headless.find(CodeSymbolTool.NAME).orElseThrow();
        String headlessMap = headlessSymbol.execute(Map.of("mode", "map"));
        assertTrue(headlessMap.contains("src/Alpha.java"), headlessMap);
        assertTrue(headlessMap.contains("public class Alpha"), headlessMap);

        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        WorkspaceToolFactory factory = new WorkspaceToolFactory(properties, new WebSearchProperties(false, "", "", ""),
            SnapshotSink.none(), JsonMapper.builder().build());
        try {
            ToolRegistry main = factory.registryFor(workspace.toString());
            assertTrue(main.find("edit_file").isPresent());
            assertTrue(main.find("write_file").isPresent());
            assertTrue(main.names().contains("write_file"), "write_file 必须在首轮 schema 中");
            assertTrue(main.find("create_file").isPresent());
            assertTrue(main.find("apply_patch").isPresent());
            Tool mainSymbol = main.find(CodeSymbolTool.NAME).orElseThrow();
            assertNotNull(readLspManager(mainSymbol), "主工作区 CodeSymbolTool 必须接入工厂 LspManager 以复用热 LSP");
            String factoryMap = mainSymbol.execute(Map.of("mode", "map"));
            assertTrue(factoryMap.contains("src/Alpha.java"), factoryMap);
            String factoryDef = mainSymbol.execute(Map.of("mode", "definition", "query", "Alpha"));
            assertTrue(factoryDef.contains("src/Alpha.java"), factoryDef);

            AgentScope workerScope = AgentScope.readWrite(List.of("src/**"), List.of());
            ToolRegistry sharedScoped =
                factory.scopedLocalRegistryFor(workspace.toString(), workerScope, List.of(), false);
            assertNotNull(readLspManager(sharedScoped.find(CodeSymbolTool.NAME).orElseThrow()),
                "共享工作区子代理 CodeSymbolTool 应复用已有热 LspManager");

            ToolRegistry scoped = factory.scopedLocalRegistryFor(workspace.toString(), workerScope, List.of(), true);
            assertNull(readLspManager(scoped.find(CodeSymbolTool.NAME).orElseThrow()),
                "隔离 worktree 子代理 CodeSymbolTool 不应绑定工厂级 LspManager");
            assertTrue(scoped.find("edit_file").isPresent());
            assertTrue(scoped.find("write_file").isPresent());
            assertTrue(scoped.find("apply_patch").isPresent());
            assertTrue(scoped.names().contains("edit_file"), "默认 EDIT_AND_CREATE 下子代理应暴露 edit_file");
            assertFalse(scoped.names().contains("apply_patch"), "默认子代理不应同时暴露互斥的 apply_patch");
            assertFalse(scoped.names().contains("anchored_edit"), "默认子代理不应同时暴露互斥的 anchored_edit");

            // 显式白名单要求 apply_patch 时直接暴露
            AgentScope patchScopedView = AgentScope.readWrite(List.of("src/**"), List.of())
                .withTools(List.of("read_file", "apply_patch"), List.of());
            ToolRegistry patchScoped =
                factory.scopedLocalRegistryFor(workspace.toString(), patchScopedView, List.of(), true);
            assertTrue(patchScoped.names().contains("apply_patch"), "显式允许 apply_patch 时应直接暴露");
            assertFalse(patchScoped.names().contains("edit_file"));

            // headless 模式同样遵守互斥编辑工具暴露策略
            assertTrue(headless.names().contains("edit_file"));
            assertFalse(headless.names().contains("apply_patch"), "默认 headless 不应同时暴露冲突双编辑工具");
            assertTrue(headless.find("apply_patch").isPresent(), "headless 仍应保留 apply_patch 延迟可查找");
            ToolRegistry headlessPatch = CoreWorkspaceTools.headless(workspace, CoreToolExposure.EditMode.PATCH_ONLY);
            assertTrue(headlessPatch.names().contains("apply_patch"));
            assertFalse(headlessPatch.names().contains("edit_file"));
            assertFalse(headlessPatch.names().contains("create_file"));

            // 模拟多个临时 worktree 子代理：isolatedSnapshots=true 与 uncachedRegistryFor 绝不向工厂缓存泄漏条目
            int lspBefore = factory.cachedLspManagerCount();
            int stateBefore = factory.cachedInlineStateCount();
            for (int i = 0; i < 5; i++) {
                Path wt = Files.createDirectories(workspace.resolve("wt-" + i));
                factory.scopedLocalRegistryFor(wt.toString(), workerScope, List.of(), true);
                factory.uncachedRegistryFor(wt.toString(), List.of());
            }
            assertEquals(lspBefore, factory.cachedLspManagerCount(), "临时 worktree 绝不能向 lspManagers 泄漏空实例");
            assertEquals(stateBefore, factory.cachedInlineStateCount(), "临时 worktree 绝不能向 inlineDiagnosticStates 泄漏状态");
        } finally {
            factory.closeWebClient();
        }
    }

    private static Object readLspManager(Tool tool) throws Exception {
        Field field = CodeSymbolTool.class.getDeclaredField("lspManager");
        field.setAccessible(true);
        return field.get(tool);
    }
}
