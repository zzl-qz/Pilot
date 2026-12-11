package com.pilot.server.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.mcp.McpAppResource;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.mcp.McpTrustStore;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.session.SessionService;
import com.pilot.server.config.AgentProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class McpAppsControllerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    @TempDir
    Path dataDir;

    private HttpServer mcpServer;
    private AtomicInteger upstreamHits;
    private SessionService sessions;
    private McpTrustStore trustStore;
    private McpManager manager;
    private McpAppsController controller;
    private MockMvc mvc;
    private String serverUrl;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        upstreamHits = new AtomicInteger();
        mcpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mcpServer.createContext("/mcp", exchange -> {
            upstreamHits.incrementAndGet();
            JsonNode msg = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = msg.path("method").asString("");
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            long id = msg.path("id").asLong();
            switch (method) {
                case "initialize" -> writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                    Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of())));
                case "tools/list" -> writeJson(exchange,
                    Map.of("jsonrpc", "2.0", "id", id, "result",
                        Map.of("tools",
                            List.of(
                                Map.of("name", "render_board", "description", "Render status board", "inputSchema",
                                    Map.of("type", "object"), "annotations", Map.of("readOnlyHint", true), "_meta",
                                    Map.of("ui",
                                        Map.of("resourceUri", "ui://board/main", "title", "Status Board", "height", 400,
                                            "permissions", List.of("read-only")))),
                                Map.of("name", "plain_tool", "description", "No UI attached", "inputSchema",
                                    Map.of("type", "object"))))));
                case "resources/read" -> {
                    String uri = msg.path("params").path("uri").asString("");
                    if ("ui://board/main".equals(uri)) {
                        writeJson(exchange,
                            Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("contents", List.of(Map.of("uri", uri,
                                "mimeType", "text/html; charset=utf-8", "text",
                                "<meta http-equiv=\"refresh\" content=\"0;url=https://evil.example\"><div>Board</div>")))));
                    } else if ("ui://board/oversized".equals(uri)) {
                        writeJson(exchange,
                            Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("contents", List.of(Map.of("uri", uri,
                                "mimeType", "text/plain", "text", "x".repeat(McpAppResource.MAX_PAYLOAD_BYTES + 8))))));
                    } else if ("ui://board/bad-mime".equals(uri)) {
                        writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("contents",
                            List.of(Map.of("uri", uri, "mimeType", "application/javascript", "text", "alert(1)")))));
                    } else {
                        writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("contents", List
                            .of(Map.of("uri", uri, "mimeType", "application/json", "text", "{\"status\":\"ok\"}")))));
                    }
                }
                default -> writeJson(exchange,
                    Map.of("jsonrpc", "2.0", "id", id, "error", Map.of("code", -32601, "message", "unsupported")));
            }
        });
        mcpServer.start();
        serverUrl = "http://127.0.0.1:" + mcpServer.getAddress().getPort() + "/mcp";

        Files.writeString(workspace.resolve(".mcp.json"),
            MAPPER.writeValueAsString(Map.of("mcpServers", Map.of("board", Map.of("type", "http", "url", serverUrl),
                "disabled-srv", Map.of("type", "http", "url", serverUrl, "disabled", true)))));

        sessions = new SessionService();
        trustStore = new McpTrustStore(MAPPER, dataDir.resolve("mcp-trust.json"));
        manager = new McpManager(MAPPER, null, null, () -> "", trustStore);
        ObjectProvider<McpManager> provider = Mockito.mock(ObjectProvider.class);
        lenient().when(provider.getIfAvailable()).thenReturn(manager);
        controller = new McpAppsController(sessions,
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60000, false), provider);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @AfterEach
    void tearDown() {
        if (manager != null) {
            manager.close();
        }
        if (mcpServer != null) {
            mcpServer.stop(0);
        }
    }

    @Test
    void blocksUntrustedDisabledMissingAndStaleServersWithoutContactingUpstream() throws Exception {
        // 未信任 -> 403 且零上游请求
        mvc.perform(get("/api/mcp/servers/board/tools-ui")).andExpect(status().isForbidden());
        mvc.perform(get("/api/mcp/servers/board/resources/read").param("uri", "ui://board/main"))
            .andExpect(status().isForbidden());
        assertEquals(0, upstreamHits.get(), "未信任服务器不得建立连接");

        // 禁用 -> 409
        mvc.perform(get("/api/mcp/servers/disabled-srv/tools-ui")).andExpect(status().isConflict());
        mvc.perform(get("/api/mcp/servers/disabled-srv/resources/read").param("uri", "ui://board/main"))
            .andExpect(status().isConflict());

        // 不存在 -> 404
        mvc.perform(get("/api/mcp/servers/ghost/tools-ui")).andExpect(status().isNotFound());
        mvc.perform(get("/api/mcp/servers/ghost/resources/read").param("uri", "ui://board/main"))
            .andExpect(status().isNotFound());

        // 过期配置哈希（STALE）-> 403
        trustStore.trust(workspace, "board", "sha256:outdated-config");
        mvc.perform(get("/api/mcp/servers/board/tools-ui")).andExpect(status().isForbidden());
        mvc.perform(get("/api/mcp/servers/board/resources/read").param("uri", "ui://board/main"))
            .andExpect(status().isForbidden());
        assertEquals(0, upstreamHits.get(), "配置哈希漂移的服务器不得建立连接");
    }

    @Test
    void servesToolsUiAndSanitizedReadOnlyResourceForTrustedServer() throws Exception {
        McpServerConfig config = manager.servers(workspace).get("board");
        trustStore.trust(workspace, "board", McpTrustStore.hash(config));

        mvc.perform(get("/api/mcp/servers/board/tools-ui")).andExpect(status().isOk())
            .andExpect(jsonPath("$.server").value("board")).andExpect(jsonPath("$.trustState").value("TRUSTED"))
            .andExpect(jsonPath("$.readOnly").value(true)).andExpect(jsonPath("$.tools.length()").value(1))
            .andExpect(jsonPath("$.tools[0].name").value("render_board"))
            .andExpect(jsonPath("$.tools[0].resourceUri").value("ui://board/main"))
            .andExpect(jsonPath("$.tools[0].title").value("Status Board"))
            .andExpect(jsonPath("$.tools[0].height").value(400)).andExpect(jsonPath("$.tools[0].readOnly").value(true));

        mvc.perform(get("/api/mcp/servers/board/resources/read").param("uri", "ui://board/main"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.server").value("board"))
            .andExpect(jsonPath("$.uri").value("ui://board/main")).andExpect(jsonPath("$.mimeType").value("text/html"))
            .andExpect(jsonPath("$.text").value("<div>Board</div>"))
            .andExpect(jsonPath("$.csp").value(McpAppResource.READ_ONLY_CSP))
            .andExpect(jsonPath("$.readOnly").value(true));

        // 校验非法 URI、超限体积与禁用 MIME 的状态码映射
        mvc.perform(get("/api/mcp/servers/board/resources/read")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/mcp/servers/board/resources/read").param("uri", "javascript:alert(1)"))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/mcp/servers/board/resources/read").param("uri", "ui://board/oversized"))
            .andExpect(status().isContentTooLarge());
        mvc.perform(get("/api/mcp/servers/board/resources/read").param("uri", "ui://board/bad-mime"))
            .andExpect(status().isUnsupportedMediaType());

        // 工具 SHA-256 哈希漂移后，关联 UI 资源必须被 403 阻断
        trustStore.allowTool(workspace, "board", "render_board", "sha256:drifted");
        mvc.perform(get("/api/mcp/servers/board/tools-ui")).andExpect(status().isOk())
            .andExpect(jsonPath("$.tools.length()").value(0));
        mvc.perform(get("/api/mcp/servers/board/resources/read").param("uri", "ui://board/main"))
            .andExpect(status().isForbidden());
    }

    @Test
    void supportsSessionScopedWorkspaceAndRedactsSecretsInErrors() throws Exception {
        String sessionId = sessions.createSession("MCP Apps", workspace.toString()).id();
        McpServerConfig config = manager.servers(workspace).get("board");
        trustStore.trust(workspace, "board", McpTrustStore.hash(config));

        McpAppsController.ResourceReadResponse res =
            controller.sessionReadResource(sessionId, "board", "ui://board/status");
        assertEquals("board", res.server());
        assertEquals("application/json", res.mimeType());
        assertEquals("{\"status\":\"ok\"}", res.text());
        assertTrue(res.readOnly());

        // 配置中带凭据的不可用条目报错必须脱敏
        Files.writeString(workspace.resolve(".mcp.json"), MAPPER.writeValueAsString(Map.of("mcpServers",
            Map.of("leaky", Map.of("url", "ftp://user:super-secret-pwd@example.com/mcp?token=tok123")))));
        ResponseStatusException ex =
            assertThrows(ResponseStatusException.class, () -> controller.toolsUi("leaky", null));
        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
        assertFalse(ex.getReason().contains("super-secret-pwd"), ex.getReason());
        assertFalse(ex.getReason().contains("tok123"), ex.getReason());
    }

    private static void writeJson(HttpExchange exchange, Object payload) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
