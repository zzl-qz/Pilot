package com.pilot.server.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.session.SessionService;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.server.capability.LocalCapabilityService;
import com.pilot.server.compat.PluginCompatService;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.PilotDataDir;

/** 能力页与升级前体检共用同一份插件判断，页面不另写一套健康度口径。 */
class CapabilitiesControllerTest {
    @TempDir
    Path root;

    @Test
    void capabilitiesPageCarriesTheSamePluginVerdictAsTheUpgradePreview() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Files.createDirectories(workspace.resolve(".pilot"));
        Files.writeString(workspace.resolve(".pilot/settings.json"), """
            {"hooks":{"PostToolUse":[{"matcher":"gone_tool","hooks":[{"type":"command","command":"echo x"}]}]}}
            """);
        SessionService sessions = new SessionService();
        String session = sessions.createSession("能力", workspace.toString()).id();
        AgentProperties properties =
            new AgentProperties(workspace.toString(), PermissionMode.READ_ONLY, 8, 3, 5, 300, 1, 60000, false);
        SkillService skills = new SkillService(new SkillProperties(true, null), properties,
            new PilotDataDir(root.resolve("data").toString()));
        WorkspaceToolFactory factory = mock(WorkspaceToolFactory.class);
        when(factory.resolve(anyString())).thenReturn(workspace);
        when(factory.registryFor(anyString())).thenReturn(new ToolRegistry());
        when(factory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        PluginCompatService plugins = new PluginCompatService(sessions, factory, skills, properties,
            new DefaultListableBeanFactory().getBeanProvider(McpManager.class));
        LocalCapabilityService local = mock(LocalCapabilityService.class);
        when(local.discover()).thenReturn(List.of());
        ModelSettings models = mock(ModelSettings.class);
        when(models.snapshot()).thenReturn(mock(ModelSettings.Snapshot.class));
        PermissionSettings permissions = mock(PermissionSettings.class);
        when(permissions.mode()).thenReturn(PermissionMode.READ_ONLY);

        var controller = new CapabilitiesController(sessions, properties, permissions, models,
            new DefaultListableBeanFactory().getBeanProvider(ToolRegistry.class),
            new DefaultListableBeanFactory().getBeanProvider(WorkspaceToolFactory.class),
            new DefaultListableBeanFactory().getBeanProvider(McpManager.class), local, plugins);

        var response = controller.capabilities(session);
        var expected = plugins.inspect(session);
        assertEquals(expected.items(), response.plugins(), "页面的插件清单必须与升级前体检完全一致");
        assertEquals(expected.counts(), response.pluginCounts());
        assertEquals(expected.markdown(), response.pluginReport());
        assertEquals(1, response.pluginCounts().broken());
        assertTrue(response.plugins().getFirst().reason().contains("静默"));
        assertFalse(response.pluginReport().isBlank());
    }

    @Test
    void capabilitiesRedactsMcpCommandArgsUrlsFailuresAndUnsupportedReasons() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-redact"));
        SessionService sessions = new SessionService();
        String session = sessions.createSession("脱敏", workspace.toString()).id();
        AgentProperties properties =
            new AgentProperties(workspace.toString(), PermissionMode.READ_ONLY, 8, 3, 5, 300, 1, 60000, false);
        SkillService skills = new SkillService(new SkillProperties(true, null), properties,
            new PilotDataDir(root.resolve("data-redact").toString()));
        WorkspaceToolFactory factory = mock(WorkspaceToolFactory.class);
        when(factory.resolve(anyString())).thenReturn(workspace);
        when(factory.registryFor(anyString())).thenReturn(new ToolRegistry());
        when(factory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        McpManager manager = mock(McpManager.class);

        McpServerConfig stdio = new McpServerConfig("local-mcp", "/Users/alice/bin/mcp-server",
            List.of("C:\\Users\\Alice\\mcp\\server.js", "--token", "s3cr3t-stdio-tok", "--api-key=sk-proj-secret123456",
                "--header=Authorization: Bearer eyJhbGciOiSecretJwt", "--header=Cookie: sid=cookie-arg-secret"),
            Map.of(), null);
        McpServerConfig remote = McpServerConfig.remote("remote-mcp", "http",
            "https://alice:top-secret-pw@mcp.example.com/sse?api_key=ak-999&key=shortk&token=tok-888&env=prod",
            Map.of(), null);
        String badUrl = "ftp://baduser:badpass@mcp.example.com/sse?key=bad-key&token=bad-tok";
        McpServerConfig unsupported =
            McpServerConfig.remote("bad-mcp", "http", badUrl, Map.of(), McpServerConfig.validateRemoteUrl(badUrl));
        String badOauthTokenUrl =
            "https://auth.example.com/oauth token?key=oauth-secret-k&auth=oauth-secret-a&sig=1234";
        McpServerConfig badOauth = McpServerConfig.remote("oauth-mcp", "http", "https://mcp.example.com/v1", Map.of(),
            "OAuth tokenUrl 无效：" + McpServerConfig.validateRemoteUrl(badOauthTokenUrl),
            new McpServerConfig.OAuthConfig(badOauthTokenUrl, "cid", "csec", "read"));
        McpServerConfig healthy = new McpServerConfig("clean-mcp", "npx", List.of("-y", "@demo/mcp"), Map.of(), null);

        Map<String, McpServerConfig> configured = new LinkedHashMap<>();
        configured.put(stdio.name(), stdio);
        configured.put(remote.name(), remote);
        configured.put(unsupported.name(), unsupported);
        configured.put(badOauth.name(), badOauth);
        configured.put(healthy.name(), healthy);
        when(manager.servers(workspace)).thenReturn(configured);
        when(manager.knownTools(workspace, "local-mcp")).thenReturn(List.of());
        when(manager.knownTools(workspace, "remote-mcp")).thenReturn(List.of());
        when(manager.knownTools(workspace, "bad-mcp")).thenReturn(List.of());
        when(manager.knownTools(workspace, "oauth-mcp")).thenReturn(List.of());
        when(manager.knownTools(workspace, "clean-mcp")).thenReturn(List.of());
        when(manager.failure(workspace, "local-mcp"))
            .thenReturn("连接失败\nAuthorization: Bearer live-bearer-secret\nCookie: sid=live-cookie-val\n"
                + "password=my-db-pass https://u:p@api.example.com/v1?key=url-key&token=url-tok\n"
                + "log=/Users/alice/project/mcp.log win=C:\\Users\\Bob\\mcp\\err.log");
        when(manager.failure(workspace, "remote-mcp")).thenReturn("请求失败：" + remote.url());
        when(manager.failure(workspace, "bad-mcp")).thenReturn(null);
        when(manager.failure(workspace, "oauth-mcp")).thenReturn("OAuth 令牌端点非法：" + badOauthTokenUrl);
        when(manager.failure(workspace, "clean-mcp")).thenReturn(null);
        when(manager.trustState(workspace, "local-mcp")).thenReturn("TRUSTED");
        when(manager.trustState(workspace, "remote-mcp")).thenReturn("TRUSTED");
        when(manager.trustState(workspace, "bad-mcp")).thenReturn("UNTRUSTED");
        when(manager.trustState(workspace, "oauth-mcp")).thenReturn("TRUSTED");
        when(manager.trustState(workspace, "clean-mcp")).thenReturn("TRUSTED");

        @SuppressWarnings("unchecked")
        ObjectProvider<McpManager> mcpProvider = mock(ObjectProvider.class);
        when(mcpProvider.getIfAvailable()).thenReturn(manager);
        PluginCompatService plugins = new PluginCompatService(sessions, factory, skills, properties, mcpProvider);
        LocalCapabilityService local = mock(LocalCapabilityService.class);
        when(local.discover()).thenReturn(List.of());
        ModelSettings models = mock(ModelSettings.class);
        when(models.snapshot()).thenReturn(mock(ModelSettings.Snapshot.class));
        PermissionSettings permissions = mock(PermissionSettings.class);
        when(permissions.mode()).thenReturn(PermissionMode.READ_ONLY);

        var controller = new CapabilitiesController(sessions, properties, permissions, models,
            new DefaultListableBeanFactory().getBeanProvider(ToolRegistry.class),
            new DefaultListableBeanFactory().getBeanProvider(WorkspaceToolFactory.class), mcpProvider, local, plugins);

        var response = controller.capabilities(session);
        assertEquals(workspace.toString(), response.workspace(), "正常业务 workspace 展示路径不得被脱敏改写");
        Map<String, CapabilitiesController.McpServerPayload> byName = new LinkedHashMap<>();
        for (var item : response.mcpServers()) {
            byName.put(item.name(), item);
        }

        // 1. stdio 命令参数脱敏 + 本地可执行与脚本路径保持可读
        var localPayload = byName.get("local-mcp");
        assertTrue(localPayload.command().contains("/Users/alice/bin/mcp-server"), localPayload.command());
        assertTrue(localPayload.command().contains("C:\\Users\\Alice\\mcp\\server.js"), localPayload.command());
        assertTrue(localPayload.command().contains("--token ***"), localPayload.command());
        assertTrue(localPayload.command().contains("--api-key=***"), localPayload.command());
        for (String leaked : List.of("s3cr3t-stdio-tok", "sk-proj-secret123456", "eyJhbGciOiSecretJwt",
            "cookie-arg-secret")) {
            assertFalse(localPayload.command().contains(leaked), "stdio 命令泄露敏感参数：" + localPayload.command());
        }
        // 2. failure 诊断文本全方位脱敏（含 Bearer / Cookie / password / URL 凭据与主目录路径）
        for (String leaked : List.of("live-bearer-secret", "live-cookie-val", "my-db-pass", "u:p@", "url-key",
            "url-tok", "/Users/alice", "Users\\Bob")) {
            assertFalse(localPayload.failure().contains(leaked), "failure 泄露敏感信息：" + localPayload.failure());
        }
        assertTrue(localPayload.failure().contains("***"), localPayload.failure());

        // 3. remote URL userinfo 与敏感 query 脱敏，非敏感查询保留
        var remotePayload = byName.get("remote-mcp");
        assertTrue(remotePayload.command().startsWith("HTTP https://***@mcp.example.com/sse?"),
            remotePayload.command());
        assertTrue(remotePayload.command().contains("env=prod"), remotePayload.command());
        for (String leaked : List.of("alice", "top-secret-pw", "ak-999", "shortk", "tok-888")) {
            assertFalse(remotePayload.command().contains(leaked), "remote command 泄露凭据：" + remotePayload.command());
            assertFalse(remotePayload.failure().contains(leaked), "remote failure 泄露凭据：" + remotePayload.failure());
        }

        // 4. unsupported 原因中的非法 URL 与畸形 OAuth tokenUrl 凭据均脱敏
        var badPayload = byName.get("bad-mcp");
        for (String leaked : List.of("baduser", "badpass", "bad-key", "bad-tok")) {
            assertFalse(badPayload.command().contains(leaked), "unsupported command 泄露凭据：" + badPayload.command());
            assertFalse(badPayload.unsupported().contains(leaked), "unsupported 原因泄露凭据：" + badPayload.unsupported());
        }
        var oauthPayload = byName.get("oauth-mcp");
        for (String leaked : List.of("oauth-secret-k", "oauth-secret-a", "1234")) {
            assertFalse(oauthPayload.unsupported().contains(leaked),
                "oauth tokenUrl 在 unsupported 中泄露凭据：" + oauthPayload.unsupported());
            assertFalse(oauthPayload.failure().contains(leaked),
                "oauth tokenUrl 在 failure 中泄露凭据：" + oauthPayload.failure());
        }
        assertTrue(oauthPayload.unsupported().contains("key=***"), oauthPayload.unsupported());
        assertTrue(oauthPayload.failure().contains("sig=***"), oauthPayload.failure());

        // 5. 健康条目保留 null 语义，不被转成空串
        var cleanPayload = byName.get("clean-mcp");
        assertEquals("npx -y @demo/mcp", cleanPayload.command());
        assertNull(cleanPayload.failure());
        assertNull(cleanPayload.unsupported());
    }
}
