package com.pilot.server.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.hook.Hooks;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.plugin.PluginBundle;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.kit.test.FixedClock;
import com.pilot.server.agent.AgentProfileService;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

class PluginBundleServiceTest {

    @TempDir
    Path tempDir;

    private Path workspace;
    private Path userPlugins;
    private Path dataRoot;
    private AgentProperties agentProperties;
    private PluginBundleService service;
    private PluginBundleController controller;

    @BeforeEach
    void setUp() throws IOException {
        workspace = Files.createDirectories(tempDir.resolve("workspace"));
        userPlugins = Files.createDirectories(tempDir.resolve("user-plugins"));
        dataRoot = Files.createDirectories(tempDir.resolve("data"));
        agentProperties =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60_000, false);
        service = new PluginBundleService(userPlugins, agentProperties);
        SessionService sessions =
            new SessionService(FixedClock.utc(Instant.parse("2026-12-11T09:00:00Z")), new InMemorySessionRepository());
        controller = new PluginBundleController(service, sessions);
    }

    private Path createSampleBundle(String id) throws IOException {
        Path src = Files.createDirectories(tempDir.resolve("bundle-src-" + id));
        Files.writeString(src.resolve("plugin.json"), """
            {
              "id": "%s",
              "name": "Dev Pack",
              "version": "2.0.0",
              "description": "开发工具五件套",
              "author": "Pilot"
            }
            """.formatted(id), StandardCharsets.UTF_8);
        Path skillDir = Files.createDirectories(src.resolve("skills").resolve("bundle-lint"));
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: bundle-lint\ndescription: 插件检查技能\n---\n检查正文",
            StandardCharsets.UTF_8);
        Path agentsDir = Files.createDirectories(src.resolve("agents"));
        Files.writeString(agentsDir.resolve("bundle-auditor.md"), "---\ndescription: 插件审计子代理\n---\n你是审计员。",
            StandardCharsets.UTF_8);
        Path rulesDir = Files.createDirectories(src.resolve("rules"));
        Files.writeString(rulesDir.resolve("bundle-rule.md"), "插件规则：所有变更必须附带单测。", StandardCharsets.UTF_8);
        Files.writeString(src.resolve("mcp.json"), """
            {"mcpServers":{"bundle-fs":{"command":"node","args":["fs.js"]}}}
            """, StandardCharsets.UTF_8);
        Files.writeString(src.resolve("hooks.json"), """
            {"hooks":{"PostToolUse":[{"matcher":"edit_file","command":"echo bundle-hook"}]}}
            """, StandardCharsets.UTF_8);
        return src;
    }

    @Test
    void controllerLifecycleInstallListToggleAndUninstall() throws IOException {
        Path source = createSampleBundle("dev-kit");

        PluginBundleController.PluginPayload installed = controller.install(
            new PluginBundleController.InstallRequest(source.toString(), PluginBundle.SCOPE_WORKSPACE, false, null));
        assertEquals("dev-kit", installed.id());
        assertEquals("Dev Pack", installed.manifest().name());
        assertEquals("2.0.0", installed.manifest().version());
        assertTrue(installed.enabled());
        assertEquals(1, installed.components().skills());
        assertEquals(1, installed.components().agents());
        assertEquals(1, installed.components().rules());
        assertEquals(1, installed.components().mcp());
        assertEquals(1, installed.components().hooks());

        PluginBundleController.PluginsResponse listed = controller.list(null);
        assertEquals(1, listed.plugins().size());
        assertEquals("dev-kit", listed.plugins().getFirst().id());

        PluginBundleController.PluginPayload disabled = controller.disable("dev-kit", null);
        assertFalse(disabled.enabled());
        assertTrue(service.activeSkillDirs(workspace.toString()).isEmpty());

        PluginBundleController.PluginPayload enabled = controller.enable("dev-kit", null);
        assertTrue(enabled.enabled());
        assertEquals(1, service.activeSkillDirs(workspace.toString()).size());

        PluginBundleController.UninstallResponse removed = controller.uninstall("dev-kit", null, null);
        assertTrue(removed.removed());
        assertTrue(controller.list(null).plugins().isEmpty());

        ResponseStatusException notFound =
            assertThrows(ResponseStatusException.class, () -> controller.inspect("dev-kit", null));
        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatusCode());
    }

    @Test
    void rejectsBlankOrInvalidInstallRequests() {
        ResponseStatusException blank = assertThrows(ResponseStatusException.class,
            () -> controller.install(new PluginBundleController.InstallRequest("   ", null, false, null)));
        assertEquals(HttpStatus.BAD_REQUEST, blank.getStatusCode());

        ResponseStatusException badId =
            assertThrows(ResponseStatusException.class, () -> controller.disable("../evil", null));
        assertEquals(HttpStatus.BAD_REQUEST, badId.getStatusCode());
    }

    @Test
    void rejectsNullConstructorDependenciesWithChineseMessage() {
        IllegalArgumentException missingRoot =
            assertThrows(IllegalArgumentException.class, () -> new PluginBundleService((Path)null, agentProperties));
        assertTrue(missingRoot.getMessage().contains("用户插件根目录不能为空"));

        IllegalArgumentException missingProps =
            assertThrows(IllegalArgumentException.class, () -> new PluginBundleService(userPlugins, null));
        assertTrue(missingProps.getMessage().contains("AgentProperties 不能为空"));

        IllegalArgumentException missingService =
            assertThrows(IllegalArgumentException.class, () -> new PluginBundleController(null, null));
        assertTrue(missingService.getMessage().contains("PluginBundleService 不能为空"));
    }

    @Test
    void activeBundleDiscoversAcrossSkillsAgentsHooksAndMcp() throws IOException {
        Path source = createSampleBundle("full-discovery");
        service.install(workspace.toString(), source, PluginBundle.SCOPE_WORKSPACE, false);

        PilotDataDir dataDir = new PilotDataDir(dataRoot.toString());

        // 1. SkillService 发现插件技能
        SkillService skills = new SkillService(new SkillProperties(true, null, false), agentProperties, dataDir);
        skills.setPluginBundles(service);
        assertTrue(skills.catalogFor(workspace.toString()).find("bundle-lint").isPresent());

        // 2. AgentProfileService 发现插件代理
        AgentProfileService profiles = new AgentProfileService(agentProperties, dataDir);
        profiles.setPluginBundles(service);
        assertTrue(profiles.catalogFor(workspace.toString()).find("bundle-auditor").isPresent());

        // 3. Hooks 发现插件 hooks.json
        Hooks hooks =
            Hooks.load(workspace, tempDir.resolve("fake-home"), service.activeHookFiles(workspace.toString()));
        assertTrue(hooks.hasHooks(Hooks.Event.POST_TOOL_USE));

        // 4. McpManager 发现插件 mcp.json
        try (McpManager mcp = new McpManager(new ObjectMapper(), null, null, () -> "")
            .withExtraConfigs(ws -> service.activeMcpConfigFiles(ws))) {
            assertTrue(mcp.servers(workspace).containsKey("bundle-fs"));

            // 5. 禁用后四类子系统同步不可见
            service.disable(workspace.toString(), "full-discovery");
            assertTrue(skills.catalogFor(workspace.toString()).find("bundle-lint").isEmpty());
            assertTrue(profiles.catalogFor(workspace.toString()).find("bundle-auditor").isEmpty());
            assertFalse(
                Hooks.load(workspace, tempDir.resolve("fake-home"), List.of()).hasHooks(Hooks.Event.POST_TOOL_USE));
            assertFalse(mcp.servers(workspace).containsKey("bundle-fs"));
        }
    }
}
