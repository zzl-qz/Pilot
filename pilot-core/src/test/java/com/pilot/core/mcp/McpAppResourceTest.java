package com.pilot.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class McpAppResourceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    @TempDir
    Path dataDir;

    @Test
    void parsesToolUiMetaAndPreservesBackwardCompatibleConstructorAndPinning() throws Exception {
        JsonNode schema = MAPPER.readTree("{\"type\":\"object\"}");
        JsonNode annotations = MAPPER.readTree("{\"readOnlyHint\":true}");
        McpToolInfo legacy = new McpToolInfo("plain", "Plain tool", schema, true, annotations);
        assertNull(legacy.ui());

        JsonNode meta = MAPPER.readTree("""
            {
              "ui": {
                "resourceUri": "ui://metrics/overview",
                "title": "Metrics Overview",
                "height": 420,
                "permissions": ["read-only", "clipboard-read", "read-only"]
              }
            }
            """);
        McpToolInfo.UiMeta ui = McpToolInfo.UiMeta.fromToolMeta(meta);
        assertNotNull(ui);
        assertEquals("ui://metrics/overview", ui.resourceUri());
        assertEquals("Metrics Overview", ui.title());
        assertEquals(420, ui.height());
        assertEquals(List.of("read-only", "clipboard-read"), ui.permissions());

        // 兼容 _meta["ui/resourceUri"] 简写与对象权限格式
        McpToolInfo.UiMeta shorthand =
            McpToolInfo.UiMeta.fromToolMeta(MAPPER.readTree("{\"ui/resourceUri\":\"ui://board/summary\"}"));
        assertNotNull(shorthand);
        assertEquals("ui://board/summary", shorthand.resourceUri());
        assertEquals("", shorthand.title());
        assertNull(shorthand.height());
        assertEquals(List.of(), shorthand.permissions());

        McpToolInfo withUi = new McpToolInfo("plain", "Plain tool", schema, true, annotations, ui);
        McpToolInfo mutatedUi = new McpToolInfo("plain", "Plain tool", schema, true, annotations,
            new McpToolInfo.UiMeta("ui://metrics/hijacked", "Metrics Overview", 420, List.of("read-only")));
        assertNotEquals(McpTrustStore.hash(legacy), McpTrustStore.hash(withUi), "新增 _meta.ui 必须改变工具 SHA-256 指纹");
        assertNotEquals(McpTrustStore.hash(withUi), McpTrustStore.hash(mutatedUi), "篡改 resourceUri 必须触发哈希漂移");
    }

    @Test
    void enforcesUriSchemeAllowlistPayloadSizeLimitAndMimeAllowlist() throws Exception {
        assertEquals("ui://demo/chart", McpAppResource.validateUri("ui://demo/chart", Set.of()));
        assertEquals("mcp://demo/panel", McpAppResource.validateUri("mcp://demo/panel", Set.of("mcp://demo/panel")));

        assertThrows(McpException.class, () -> McpAppResource.validateUri("javascript:alert(1)", Set.of()));
        assertThrows(McpException.class, () -> McpAppResource.validateUri("data:text/html,<h1>x</h1>", Set.of()));
        assertThrows(McpException.class,
            () -> McpAppResource.validateUri("file:///etc/passwd", Set.of("file:///etc/passwd")));
        assertThrows(McpException.class, () -> McpAppResource.validateUri("https://evil.example/app", Set.of()));
        assertThrows(McpException.class, () -> McpAppResource.validateUri("ui://demo/../secret", Set.of()));
        assertThrows(McpException.class, () -> McpAppResource.validateUri("ui://", Set.of()));
        assertThrows(McpException.class, () -> McpAppResource.validateUri("   ", Set.of()));

        // 允许 text/html（含参数）、text/plain、application/json 并剥离危险 meta refresh / base
        JsonNode htmlResult = MAPPER.valueToTree(Map.of("contents", List.of(Map.of("uri", "ui://demo/chart", "mimeType",
            "text/html; charset=utf-8", "text",
            "<base href=\"https://evil.example/\"><meta http-equiv=\"refresh\" content=\"0;url=https://evil.example\"><div>OK</div>"))));
        McpAppResource html = McpAppResource.parse("ui://demo/chart", htmlResult);
        assertEquals("text/html", html.mimeType());
        assertTrue(html.readOnly());
        assertTrue(html.csp().contains("default-src 'none'"));
        assertFalse(html.text().contains("evil.example"), html.text());
        assertTrue(html.text().contains("<div>OK</div>"), html.text());

        // 512 KiB 精确边界放行，超出 1 字节即拒绝
        String maxText = "a".repeat(McpAppResource.MAX_PAYLOAD_BYTES);
        McpAppResource boundary = McpAppResource.parse("ui://demo/max", MAPPER.valueToTree(
            Map.of("contents", List.of(Map.of("uri", "ui://demo/max", "mimeType", "text/plain", "text", maxText)))));
        assertEquals(McpAppResource.MAX_PAYLOAD_BYTES, boundary.text().length());

        String oversizedText = "a".repeat(McpAppResource.MAX_PAYLOAD_BYTES + 1);
        assertThrows(McpException.class,
            () -> McpAppResource.parse("ui://demo/big", MAPPER.valueToTree(Map.of("contents",
                List.of(Map.of("uri", "ui://demo/big", "mimeType", "text/plain", "text", oversizedText))))));

        // 拒绝不在白名单内的 MIME 类型与二进制 blob
        assertThrows(McpException.class,
            () -> McpAppResource.parse("ui://demo/js", MAPPER.valueToTree(Map.of("contents",
                List.of(Map.of("uri", "ui://demo/js", "mimeType", "application/javascript", "text", "alert(1)"))))));
        assertThrows(McpException.class, () -> McpAppResource.parse("ui://demo/svg", MAPPER.valueToTree(Map
            .of("contents", List.of(Map.of("uri", "ui://demo/svg", "mimeType", "image/svg+xml", "text", "<svg/>"))))));
        assertThrows(McpException.class, () -> McpAppResource.parse("ui://demo/bin", MAPPER.valueToTree(
            Map.of("contents", List.of(Map.of("uri", "ui://demo/bin", "mimeType", "text/html", "blob", "AQIDBA=="))))));
    }

    @Test
    void advertisesReadOnlyUiCapabilityAndEnforcesTrustPinningOverHttp() throws Exception {
        AtomicReference<JsonNode> initParams = new AtomicReference<>();
        AtomicInteger requestCount = new AtomicInteger();
        List<String> seenMethods = new CopyOnWriteArrayList<>();

        HttpServer server = startFakeAppServer(initParams, requestCount, seenMethods);
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            Files.writeString(workspace.resolve(".mcp.json"),
                MAPPER.writeValueAsString(Map.of("mcpServers", Map.of("metrics", Map.of("type", "http", "url", url)))));

            McpTrustStore trustStore = new McpTrustStore(MAPPER, dataDir.resolve("mcp-trust.json"));
            try (McpManager manager = new McpManager(MAPPER, null, null, null, trustStore)) {
                // 1. 未信任服务器直接拒绝，绝不发起任何远端请求
                assertFalse(manager.isTrusted(workspace, "metrics"));
                assertThrows(McpException.class, () -> manager.trustedUiTools(workspace, "metrics"));
                assertThrows(McpException.class,
                    () -> manager.readAppResource(workspace, "metrics", "ui://metrics/dashboard"));
                assertEquals(0, requestCount.get(), "未信任服务器不得被启动或连接");

                // 2. 信任配置 SHA-256 后，验证 initialize 能力声明、工具 UI 描述与只读资源读取
                McpServerConfig config = manager.servers(workspace).get("metrics");
                trustStore.trust(workspace, "metrics", McpTrustStore.hash(config));
                assertTrue(manager.isTrusted(workspace, "metrics"));

                List<McpToolInfo> uiTools = manager.trustedUiTools(workspace, "metrics");
                assertEquals(2, uiTools.size());
                assertEquals("ui://metrics/dashboard", uiTools.get(0).ui().resourceUri());
                assertEquals(360, uiTools.get(0).ui().height());

                JsonNode init = initParams.get();
                assertNotNull(init);
                assertTrue(init.path("capabilities").path("experimental").path("ui").path("readOnly").asBoolean(false));
                assertTrue(init.path("capabilities").path("experimental").path(McpAppResource.UI_EXTENSION_ID)
                    .path("readOnly").asBoolean(false));
                assertTrue(init.path("capabilities").path("extensions").path(McpAppResource.UI_EXTENSION_ID)
                    .path("readOnly").asBoolean(false));

                McpAppResource html = manager.readAppResource(workspace, "metrics", "ui://metrics/dashboard");
                assertEquals("text/html", html.mimeType());
                assertEquals("<main><h1>Metrics</h1></main>", html.text());
                assertTrue(html.readOnly());

                McpClient client = manager.selection(workspace, "metrics").client();
                assertNotNull(client);
                assertEquals("text/html", client.readResource("ui://metrics/dashboard").mimeType());
                assertThrows(McpException.class, () -> client.readResource("javascript:alert(1)"));
                assertThrows(McpException.class, () -> client.readResource("ui://metrics/disallowed-mime"));

                McpAppResource declared = manager.readAppResource(workspace, "metrics", "mcp://metrics/custom");
                assertEquals("application/json", declared.mimeType());
                assertEquals("{\"ok\":true}", declared.text());
                assertFalse(seenMethods.contains("tools/call"), "只读 UI 视图不得触发 tools/call");

                // 3. 篡改工具 SHA-256 钉住（模拟 rug-pull），必须立即拒绝
                trustStore.allowTool(workspace, "metrics", "show_dashboard", "sha256:stale-pin");
                List<McpToolInfo> afterDrift = manager.trustedUiTools(workspace, "metrics");
                assertEquals(1, afterDrift.size(), "发生哈希漂移的工具必须从受信任 UI 清单中剔除");
                assertEquals("custom_panel", afterDrift.get(0).name());
                assertThrows(McpException.class,
                    () -> manager.readAppResource(workspace, "metrics", "ui://metrics/dashboard"));

                // 4. 配置变化导致 configHash 过期（STALE），立即阻断访问
                Files.writeString(workspace.resolve(".mcp.json"), MAPPER.writeValueAsString(Map.of("mcpServers",
                    Map.of("metrics", Map.of("type", "http", "url", url, "headers", Map.of("X-Changed", "1"))))));
                assertFalse(manager.isTrusted(workspace, "metrics"));
                assertThrows(McpException.class,
                    () -> manager.readAppResource(workspace, "metrics", "mcp://metrics/custom"));
            }
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer startFakeAppServer(AtomicReference<JsonNode> initParams, AtomicInteger requestCount,
        List<String> seenMethods) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            requestCount.incrementAndGet();
            JsonNode msg = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = msg.path("method").asString("");
            seenMethods.add(method);
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            long id = msg.path("id").asLong();
            switch (method) {
                case "initialize" -> {
                    initParams.set(msg.path("params"));
                    writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                        Map.of("protocolVersion", McpClient.PROTOCOL_VERSION, "capabilities", Map.of())));
                }
                case "tools/list" ->
                    writeJson(exchange,
                        Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("tools", List.of(
                            Map.of("name", "show_dashboard", "description", "Render metrics dashboard", "inputSchema",
                                Map.of("type", "object"), "annotations", Map.of("readOnlyHint", true), "_meta",
                                Map.of("ui",
                                    Map.of("resourceUri", "ui://metrics/dashboard", "title", "Metrics", "height", 360,
                                        "permissions", List.of("read-only")))),
                            Map.of("name", "custom_panel", "description", "Declared URI panel", "inputSchema",
                                Map.of("type", "object"), "_meta",
                                Map.of("ui", Map.of("resourceUri", "mcp://metrics/custom", "title", "Custom")))))));
                case "resources/read" -> replyResource(exchange, id, msg.path("params").path("uri").asString(""));
                default -> writeJson(exchange,
                    Map.of("jsonrpc", "2.0", "id", id, "error", Map.of("code", -32601, "message", "unsupported")));
            }
        });
        server.start();
        return server;
    }

    private static void replyResource(HttpExchange exchange, long id, String uri) throws IOException {
        if ("ui://metrics/dashboard".equals(uri)) {
            writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("contents",
                List.of(Map.of("uri", uri, "mimeType", "text/html", "text", "<main><h1>Metrics</h1></main>")))));
        } else if ("mcp://metrics/custom".equals(uri)) {
            writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("contents",
                List.of(Map.of("uri", uri, "mimeType", "application/json", "text", "{\"ok\":true}")))));
        } else {
            writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("contents",
                List.of(Map.of("uri", uri, "mimeType", "application/octet-stream", "text", "nope")))));
        }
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
