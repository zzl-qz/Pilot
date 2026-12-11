package com.pilot.core.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PluginBundleRegistryTest {

    @TempDir
    Path tempDir;

    private Path createFullBundleSource(String id, boolean enabled) throws IOException {
        Path source = Files.createDirectories(tempDir.resolve("src-" + id));
        Files.writeString(source.resolve("plugin.json"), """
            {
              "id": "%s",
              "name": "Bundle %s",
              "version": "1.2.3",
              "description": "五件套集成测试包",
              "author": "Pilot QA",
              "enabled": %s
            }
            """.formatted(id, id, enabled), StandardCharsets.UTF_8);

        Path skillDir = Files.createDirectories(source.resolve("skills").resolve("audit-skill"));
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: audit-skill\ndescription: 审计\n---\n正文",
            StandardCharsets.UTF_8);

        Path agentsDir = Files.createDirectories(source.resolve("agents"));
        Files.writeString(agentsDir.resolve("reviewer.md"), "---\ndescription: 审查员\n---\n你是代码审查员。",
            StandardCharsets.UTF_8);

        Path rulesDir = Files.createDirectories(source.resolve("rules"));
        Files.writeString(rulesDir.resolve("style.md"), "请保持函数精简。", StandardCharsets.UTF_8);

        Files.writeString(source.resolve("mcp.json"), """
            {"mcpServers":{"bundle-mcp":{"command":"node","args":["server.js"]}}}
            """, StandardCharsets.UTF_8);

        Files.writeString(source.resolve("hooks.json"), """
            {"hooks":{"PostToolUse":[{"matcher":"edit_file","command":"echo ok"}]}}
            """, StandardCharsets.UTF_8);

        Path toolDir = Files.createDirectories(source.resolve("tools").resolve("hello-tool"));
        Files.writeString(toolDir.resolve("manifest.json"), """
            {"id":"hello-tool","version":"0.1.0","command":["node","index.js"]}
            """, StandardCharsets.UTF_8);
        return source;
    }

    @Test
    void installsFullFivePieceBundleAndDiscoversAllActiveComponents() throws IOException {
        Path userRoot = tempDir.resolve("user-plugins");
        Path workspaceRoot = tempDir.resolve("workspace-plugins");
        PluginBundleRegistry registry = new PluginBundleRegistry(userRoot, workspaceRoot);

        Path source = createFullBundleSource("full-pack", true);
        PluginBundle installed = registry.install(source, PluginBundle.SCOPE_WORKSPACE, false);

        assertEquals("full-pack", installed.id());
        assertEquals("Bundle full-pack", installed.manifest().name());
        assertEquals("1.2.3", installed.manifest().version());
        assertEquals(PluginBundle.SCOPE_WORKSPACE, installed.scope());
        assertTrue(installed.enabled());
        assertEquals(1, installed.components().skillCount());
        assertEquals(1, installed.components().agentCount());
        assertEquals(1, installed.components().ruleCount());
        assertEquals(1, installed.components().mcpCount());
        assertEquals(1, installed.components().hookCount());
        assertEquals(1, installed.components().toolCount());

        assertEquals(1, registry.activeSkillDirs().size());
        assertEquals(1, registry.activeAgentDirs().size());
        assertEquals(1, registry.activeAgentFiles().size());
        assertEquals(1, registry.activeRuleFiles().size());
        assertEquals(1, registry.activeMcpConfigFiles().size());
        assertEquals(1, registry.activeHookFiles().size());
        assertEquals(1, registry.activeToolDirs().size());
        assertTrue(registry.inspect("full-pack").isPresent());
    }

    @Test
    void disableRemovesFromActiveDiscoveryAndReenableRestores() throws IOException {
        Path userRoot = tempDir.resolve("user-plugins");
        PluginBundleRegistry registry = new PluginBundleRegistry(userRoot, null);
        registry.install(createFullBundleSource("toggle-pack", true), PluginBundle.SCOPE_USER, false);

        PluginBundle disabled = registry.disable("toggle-pack");
        assertFalse(disabled.enabled());
        assertTrue(Files.exists(disabled.rootDir().resolve(PluginBundleRegistry.DISABLED_MARKER)));
        assertTrue(registry.activeSkillDirs().isEmpty());
        assertTrue(registry.activeAgentFiles().isEmpty());
        assertTrue(registry.activeRuleFiles().isEmpty());
        assertTrue(registry.activeMcpConfigFiles().isEmpty());
        assertTrue(registry.activeHookFiles().isEmpty());
        assertTrue(registry.activeToolDirs().isEmpty());
        assertEquals(1, registry.list().size(), "禁用后仍应在清单中可见");

        PluginBundle restored = registry.enable("toggle-pack");
        assertTrue(restored.enabled());
        assertFalse(Files.exists(restored.rootDir().resolve(PluginBundleRegistry.DISABLED_MARKER)));
        assertEquals(1, registry.activeSkillDirs().size());
        assertEquals(1, registry.activeAgentFiles().size());
        assertEquals(1, registry.activeRuleFiles().size());
        assertEquals(1, registry.activeMcpConfigFiles().size());
        assertEquals(1, registry.activeHookFiles().size());
        assertEquals(1, registry.activeToolDirs().size());
    }

    @Test
    void uninstallDeletesDirectoryAndCleansState() throws IOException {
        Path userRoot = tempDir.resolve("user-plugins");
        PluginBundleRegistry registry = new PluginBundleRegistry(userRoot, null);
        PluginBundle installed =
            registry.install(createFullBundleSource("temp-pack", true), PluginBundle.SCOPE_USER, false);
        assertTrue(Files.isDirectory(installed.rootDir()));

        assertTrue(registry.uninstall("temp-pack"));
        assertFalse(Files.exists(installed.rootDir()));
        assertTrue(registry.list().isEmpty());
        assertFalse(registry.uninstall("temp-pack"));
    }

    @Test
    void rejectsInvalidIdsPathTraversalAndSymlinks() throws IOException {
        Path userRoot = tempDir.resolve("user-plugins");
        PluginBundleRegistry registry = new PluginBundleRegistry(userRoot, null);

        // 1. 路径穿越 id
        Path traversalIdSrc = Files.createDirectories(tempDir.resolve("bad-id"));
        Files.writeString(traversalIdSrc.resolve("plugin.json"), """
            {"id":"../escape","name":"Bad"}
            """, StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class,
            () -> registry.install(traversalIdSrc, PluginBundle.SCOPE_USER, false));

        // 2. 组件路径穿越
        Path traversalCompSrc = Files.createDirectories(tempDir.resolve("bad-comp"));
        Files.writeString(traversalCompSrc.resolve("plugin.json"), """
            {"id":"bad-comp","components":{"rules":"../../etc"}}
            """, StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class,
            () -> registry.install(traversalCompSrc, PluginBundle.SCOPE_USER, false));

        // 3. 卸载接口拒绝非法 id
        assertThrows(IllegalArgumentException.class, () -> registry.uninstall("../escape"));
        assertThrows(IllegalArgumentException.class, () -> registry.disable("Bad_Upper"));

        // 4. 包内符号链接拒绝安装
        Path symlinkSrc = createFullBundleSource("sym-pack", true);
        Path outside = Files.writeString(tempDir.resolve("secret.txt"), "secret", StandardCharsets.UTF_8);
        try {
            Files.createSymbolicLink(symlinkSrc.resolve("rules").resolve("leak.md"), outside);
        } catch (UnsupportedOperationException | FileSystemException e) {
            Assumptions.assumeTrue(false, "当前环境不支持创建符号链接：" + e);
        }
        assertThrows(IllegalArgumentException.class,
            () -> registry.install(symlinkSrc, PluginBundle.SCOPE_USER, false));
        assertFalse(Files.exists(userRoot.resolve("sym-pack")), "失败安装不得残留目标目录");
    }

    @Test
    void workspaceScopeShadowsUserScopeAndIgnoresLegacyExternalDirs() throws IOException {
        Path userRoot = tempDir.resolve("user-plugins");
        Path workspaceRoot = tempDir.resolve("workspace-plugins");
        // 旧版单工具外部插件目录（仅含 manifest.json、无 plugin.json）不得报错或混入插件包清单
        Path legacyDir = Files.createDirectories(userRoot.resolve("legacy-tool"));
        Files.writeString(legacyDir.resolve("manifest.json"), """
            {"id":"legacy-tool","version":"0.1.0","command":["node","index.js"]}
            """, StandardCharsets.UTF_8);

        PluginBundleRegistry registry = new PluginBundleRegistry(userRoot, workspaceRoot);
        registry.install(createFullBundleSource("shared-pack", true), PluginBundle.SCOPE_USER, false);
        registry.install(createFullBundleSource("shared-pack", false), PluginBundle.SCOPE_WORKSPACE, false);

        List<PluginBundle> listed = registry.list();
        assertEquals(1, listed.size());
        assertEquals(PluginBundle.SCOPE_WORKSPACE, listed.getFirst().scope());
        assertFalse(listed.getFirst().enabled(), "工作区级包应遮蔽同名用户级包");
    }
}
