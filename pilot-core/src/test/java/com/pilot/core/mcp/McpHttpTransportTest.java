package com.pilot.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class McpHttpTransportTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    @Test
    void streamableHttpJsonAndSseResponsesWithSessionIdAndDeleteCleanup() throws Exception {
        AtomicReference<String> seenAuth = new AtomicReference<>();
        AtomicReference<String> seenSessionOnCall = new AtomicReference<>();
        CountDownLatch deleted = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equals(exchange.getRequestMethod())) {
                if ("sess-42".equals(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))) {
                    deleted.countDown();
                }
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode msg = MAPPER.readTree(reqBody);
            String method = msg.path("method").asString("");
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            long id = msg.path("id").asLong();
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "sess-42");
                writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                    Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of("tools", Map.of()))));
                return;
            }
            if ("tools/list".equals(method)) {
                // 使用 text/event-stream 流式返回工具清单
                String sse = "event: message\ndata: "
                    + MAPPER.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "result",
                        Map.of("tools", List.of(Map.of("name", "ping_remote", "description", "Remote ping",
                            "annotations", Map.of("readOnlyHint", true), "inputSchema", Map.of("type", "object"))))))
                    + "\n\n";
                byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
                return;
            }
            if ("tools/call".equals(method)) {
                seenSessionOnCall.set(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                String arg = msg.path("params").path("arguments").path("msg").asString("");
                writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                    Map.of("content", List.of(Map.of("type", "text", "text", "pong:" + arg)))));
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            Files.writeString(workspace.resolve(".mcp.json"),
                MAPPER.writeValueAsString(Map.of("mcpServers", Map.of("remote",
                    Map.of("type", "http", "url", url, "headers", Map.of("Authorization", "Bearer top-secret"))))));

            try (McpManager manager = new McpManager(MAPPER, null, null, null)) {
                McpServerConfig cfg = manager.servers(workspace).get("remote");
                assertTrue(cfg.isRemote());
                assertTrue(cfg.usable());
                assertFalse(cfg.toString().contains("top-secret"), "toString 不得泄露请求头令牌");

                List<McpToolInfo> tools = manager.tools(workspace, "remote");
                assertEquals(1, tools.size());
                assertEquals("ping_remote", tools.getFirst().name());
                assertTrue(tools.getFirst().readOnlyHint());
                assertTrue(manager.running(workspace, "remote"));

                JsonNode result = manager.call(workspace, "remote", "ping_remote", Map.of("msg", "hello"));
                assertEquals("pong:hello", result.path("content").get(0).path("text").asString());
                assertEquals("Bearer top-secret", seenAuth.get());
                assertEquals("sess-42", seenSessionOnCall.get());
            }
            assertTrue(deleted.await(3, TimeUnit.SECONDS), "关闭时应发送 DELETE 清理远端 MCP 会话");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void expiredSessionIsReinitializedAndOriginalRequestRetriedOnce() throws Exception {
        AtomicBoolean expired = new AtomicBoolean();
        List<String> methods = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            JsonNode message = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = message.path("method").asString();
            methods.add(method);
            long id = message.path("id").asLong();
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "session-" + methods.size());
                writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                    Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of())));
            } else if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
            } else if ("tools/list".equals(method)) {
                writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                    Map.of("tools", List.of(Map.of("name", "ping_remote", "inputSchema", Map.of("type", "object"))))));
            } else if ("tools/call".equals(method)) {
                if (!expired.getAndSet(true)) {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                } else {
                    writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                        Map.of("content", List.of(Map.of("type", "text", "text", "ok")))));
                }
            } else {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            Files.writeString(workspace.resolve(".mcp.json"),
                MAPPER.writeValueAsString(Map.of("mcpServers", Map.of("remote", Map.of("type", "http", "url", url)))));
            try (McpManager manager = new McpManager(MAPPER, null, null, null)) {
                assertEquals(1, manager.tools(workspace, "remote").size());
                assertEquals("ok", manager.call(workspace, "remote", "ping_remote", Map.of()).path("content").get(0)
                    .path("text").asString());
                assertEquals(List.of("initialize", "notifications/initialized", "tools/list", "tools/call",
                    "initialize", "notifications/initialized", "tools/call"), methods);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsLegacy405WithoutFallingBackToDeprecatedSse() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sse", exchange -> {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/sse";
            Files.writeString(workspace.resolve(".mcp.json"),
                MAPPER.writeValueAsString(Map.of("mcpServers", Map.of("legacy", Map.of("url", url)))));
            try (McpManager manager = new McpManager(MAPPER, null, null, null)) {
                McpException ex = assertThrows(McpException.class, () -> manager.tools(workspace, "legacy"));
                assertTrue(ex.getMessage().contains("405"), ex.getMessage());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsUnsafeUrlsRedirectsAndTracksTrustHashDrift() throws Exception {
        assertTrue(McpServerConfig.validateRemoteUrl("file:///etc/passwd").contains("http/https"));
        assertTrue(McpServerConfig.validateRemoteUrl("https://user:pass@example.com/mcp").contains("账号密码"));

        McpServerConfig a = McpServerConfig.remote("r", "http", "https://a.test/mcp", Map.of("X-Key", "1"), null);
        McpServerConfig b = McpServerConfig.remote("r", "http", "https://a.test/mcp", Map.of("X-Key", "2"), null);
        McpServerConfig c = McpServerConfig.remote("r", "http", "https://b.test/mcp", Map.of("X-Key", "1"), null);
        assertNotEquals(McpTrustStore.hash(a), McpTrustStore.hash(b), "请求头变化必须改变配置指纹");
        assertNotEquals(McpTrustStore.hash(a), McpTrustStore.hash(c), "地址变化必须改变配置指纹");

        HttpServer redirectServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirectServer.createContext("/mcp", exchange -> {
            exchange.getResponseHeaders().set("Location", "https://evil.example/steal");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        redirectServer.start();
        try {
            String url = "http://127.0.0.1:" + redirectServer.getAddress().getPort() + "/mcp";
            Files.writeString(workspace.resolve(".mcp.json"),
                MAPPER.writeValueAsString(Map.of("mcpServers", Map.of("redir", Map.of("url", url)))));
            try (McpManager manager = new McpManager(MAPPER, null, null, null)) {
                McpException ex = assertThrows(McpException.class, () -> manager.tools(workspace, "redir"));
                assertTrue(ex.getMessage().contains("重定向"), ex.getMessage());
            }
        } finally {
            redirectServer.stop(0);
        }
    }

    private static void writeJson(HttpExchange exchange, Object body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
