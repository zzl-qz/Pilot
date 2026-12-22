package com.pilot.server.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.pilot.core.mcp.ExternalMcpDiscovery;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpTrustStore;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.session.SessionService;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.mcp.ExternalMcpDiscoveryController.DiscoveryResponse;

class ExternalMcpDiscoveryControllerTest {

    @Test
    void exposesReadOnlyExternalCandidatesEndpointWithRedactedEnvAndConfiguredStatus(@TempDir Path tempDir)
        throws Exception {
        Path fakeHome = tempDir.resolve("home");
        Path workspace = tempDir.resolve("workspace");
        Files.createDirectories(fakeHome.resolve(".cursor"));
        Files.createDirectories(workspace);

        Files.writeString(fakeHome.resolve(".cursor").resolve("mcp.json"), """
            {
              "mcpServers": {
                "existing": {
                  "command": "npx",
                  "args": ["-y", "demo-existing"],
                  "env": {"API_KEY": "sk-secret1234567890"}
                },
                "fresh": {
                  "command": "uvx",
                  "args": ["mcp-fresh"],
                  "env": {"TOKEN": "tok_secret987654321"}
                }
              }
            }
            """, StandardCharsets.UTF_8);

        Files.writeString(workspace.resolve(".mcp.json"), """
            {
              "mcpServers": {
                "existing": {
                  "command": "npx",
                  "args": ["-y", "demo-existing"]
                }
              }
            }
            """, StandardCharsets.UTF_8);

        McpTrustStore trustStore = new McpTrustStore(Jsons.mapper(), tempDir.resolve("mcp-trust.json"));
        try (McpManager manager =
            new McpManager(Jsons.mapper(), tempDir.resolve("user-mcp.json"), null, () -> "", trustStore)) {
            StaticListableBeanFactory factory = new StaticListableBeanFactory();
            factory.addBean("mcpManager", manager);
            AgentProperties properties =
                new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60000, false);

            SessionService sessions = new SessionService();
            String sessionId = sessions.createSession("外部 MCP 发现", workspace.toString()).id();
            ExternalMcpDiscoveryController controller = new ExternalMcpDiscoveryController(sessions, properties,
                factory.getBeanProvider(McpManager.class), ExternalMcpDiscovery.forUserHome(fakeHome));

            DiscoveryResponse response = controller.listGlobalCandidates();
            assertTrue(response.isReadOnly());
            assertFalse(response.isAutoTrusted());
            assertEquals(2, response.candidates().size());
            assertTrue(response.candidates().get(0).isAlreadyConfigured());
            assertFalse(response.candidates().get(1).isAlreadyConfigured());
            assertFalse(response.candidates().get(0).isTrusted());
            assertEquals("***", response.candidates().get(0).env().get("API_KEY"));
            assertTrue(trustStore.record(workspace, "fresh").isEmpty(), "只读发现绝不能写入任何信任记录");

            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
            mockMvc.perform(get("/api/mcp/external-candidates")).andExpect(status().isOk())
                .andExpect(jsonPath("$.isReadOnly").value(true)).andExpect(jsonPath("$.isAutoTrusted").value(false))
                .andExpect(jsonPath("$.candidates.length()").value(2))
                .andExpect(jsonPath("$.candidates[0].name").value("existing"))
                .andExpect(jsonPath("$.candidates[0].env.API_KEY").value("***"))
                .andExpect(jsonPath("$.candidates[1].name").value("fresh"))
                .andExpect(jsonPath("$.candidates[1].isTrusted").value(false));

            mockMvc.perform(get("/api/sessions/" + sessionId + "/mcp/external-candidates")).andExpect(status().isOk())
                .andExpect(jsonPath("$.isReadOnly").value(true))
                .andExpect(jsonPath("$.candidates[0].isAlreadyConfigured").value(true))
                .andExpect(jsonPath("$.candidates[1].isAlreadyConfigured").value(false));
        }
    }
}
