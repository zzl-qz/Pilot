package com.pilot.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class McpEnhancementTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    @Test
    void expandsEnvVariablesWithDefaultsWithoutLeakingSecretsAndIsolatesBrokenUserConfig() throws Exception {
        Path userConfig = workspace.resolve("broken-user-mcp.json");
        Files.writeString(userConfig, "{ broken json");
        Files.writeString(workspace.resolve(".mcp.json"),
            MAPPER.writeValueAsString(Map.of("mcpServers",
                Map.of("svc", Map.of("type", "http", "url", "https://${MCP_HOST:-api.example.com}/mcp", "headers",
                    Map.of("Authorization", "Bearer ${MCP_TOKEN}", "X-Env", "${MISSING_VAR:-fallback}"))))));

        Map<String, String> env = Map.of("MCP_TOKEN", "s3cr3t-value");
        try (McpManager manager = new McpManager(MAPPER, userConfig, null, null, null, env::get)) {
            McpServerConfig cfg = manager.selection(workspace, "svc").config();
            assertTrue(cfg.usable(), "用户级配置损坏不应阻断合法工作区 MCP 条目");
            assertEquals("https://api.example.com/mcp", cfg.url());
            assertEquals("Bearer s3cr3t-value", cfg.headers().get("Authorization"));
            assertEquals("fallback", cfg.headers().get("X-Env"));
            assertFalse(cfg.toString().contains("s3cr3t-value"), "toString 不得泄露展开后的敏感令牌");
        }
    }

    @Test
    void supportsOAuthLastEventIdServerPingResourcesPromptsAndNativeAdapter() throws Exception {
        AtomicInteger tokenHits = new AtomicInteger();
        AtomicReference<String> lastAuth = new AtomicReference<>();
        AtomicReference<String> seenLastEventId = new AtomicReference<>();
        CountDownLatch pingAnswered = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth/token", exchange -> {
            tokenHits.incrementAndGet();
            writeJson(exchange, Map.of("access_token", "oauth-tok-99", "token_type", "Bearer", "expires_in", 3600));
        });
        server.createContext("/mcp", exchange -> {
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String eventHeader = exchange.getRequestHeaders().getFirst("Last-Event-ID");
            if (eventHeader != null) {
                seenLastEventId.set(eventHeader);
            }
            JsonNode msg = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            if (!msg.has("method") && msg.has("id") && "srv-ping-1".equals(msg.path("id").asString(""))) {
                pingAnswered.countDown();
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            String method = msg.path("method").asString("");
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            long id = msg.path("id").asLong();
            switch (method) {
                case "initialize" -> {
                    exchange.getResponseHeaders().set("Mcp-Session-Id", "s-oauth");
                    writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                        Map.of("protocolVersion", McpClient.PROTOCOL_VERSION, "capabilities", Map.of())));
                }
                case "tools/list" -> {
                    // SSE 中夹带服务端主动 ping 请求与 id 字段，验证 Last-Event-ID 追踪与 ping 应答
                    String sse =
                        "id: ev-77\ndata: "
                            + MAPPER.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "srv-ping-1", "method", "ping"))
                            + "\n\n" + "id: ev-78\ndata: "
                            + MAPPER
                                .writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "result",
                                    Map.of("tools", List.of(Map.of("name", "lookup_issue", "description",
                                        "Lookup issue by key", "annotations", Map.of("readOnlyHint", true),
                                        "inputSchema", Map.of("type", "object", "properties",
                                            Map.of("key", Map.of("type", "string")), "required", List.of("key")))))))
                            + "\n\n";
                    byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(bytes);
                    }
                }
                case "tools/call" -> {
                    String key = msg.path("params").path("arguments").path("key").asString("");
                    writeJson(exchange,
                        Map.of("jsonrpc", "2.0", "id", id, "result",
                            Map.of("content", List.of(Map.of("type", "text", "text", "Issue " + key)),
                                "structuredContent", Map.of("key", key, "status", "OPEN"))));
                }
                case "resources/list" ->
                    writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("resources",
                        List.of(Map.of("uri", "file:///spec.md", "name", "spec", "description", "API Spec")))));
                case "resources/read" -> writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                    Map.of("contents", List.of(Map.of("uri", "file:///spec.md", "text", "# API Spec Body")))));
                case "prompts/list" -> writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                    Map.of("prompts", List.of(Map.of("name", "triage", "description", "Triage a bug")))));
                case "prompts/get" -> writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of(
                    "description", "Triage prompt", "messages",
                    List.of(Map.of("role", "user", "content", Map.of("type", "text", "text", "Investigate issue"))))));
                default -> writeJson(exchange,
                    Map.of("jsonrpc", "2.0", "id", id, "error", Map.of("code", -32601, "message", "unsupported")));
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            Files.writeString(workspace.resolve(".mcp.json"),
                MAPPER.writeValueAsString(Map.of("mcpServers",
                    Map.of("tracker",
                        Map.of("type", "http", "url", "http://127.0.0.1:" + port + "/mcp", "oauth",
                            Map.of("tokenUrl", "http://127.0.0.1:" + port + "/oauth/token", "clientId", "cid",
                                "clientSecret", "${OAUTH_SECRET:-sec}", "scope", "read"))))));

            try (McpManager manager = new McpManager(MAPPER, null, null, null)) {
                McpToolsTool toolsTool = new McpToolsTool(manager, workspace);
                // 先走 manager.tools 建立连接并验证 OAuth + SSE ping + Last-Event-ID
                List<McpToolInfo> tools = manager.tools(workspace, "tracker");
                assertEquals(1, tools.size());
                assertTrue(pingAnswered.await(3, TimeUnit.SECONDS), "远端 SSE 主动 ping 应被客户端应答");

                String resList = toolsTool.execute(Map.of("server", "tracker", "kind", "resources"));
                assertTrue(resList.contains("file:///spec.md"), resList);
                assertEquals("ev-78", seenLastEventId.get(), "后续请求应携带最新 SSE Last-Event-ID");

                String resBody =
                    toolsTool.execute(Map.of("server", "tracker", "kind", "resources", "uri", "file:///spec.md"));
                assertTrue(resBody.contains("# API Spec Body"), resBody);

                String promptList = toolsTool.execute(Map.of("server", "tracker", "kind", "prompts"));
                assertTrue(promptList.contains("- triage"), promptList);
                String promptBody =
                    toolsTool.execute(Map.of("server", "tracker", "kind", "prompts", "prompt", "triage"));
                assertTrue(promptBody.contains("Investigate issue"), promptBody);

                // 原生类型化工具适配器：保留真实 JSON Schema，且同时保留 content 文本与 structuredContent
                List<McpNativeToolAdapter> nativeTools = manager.runningNativeTools(workspace);
                assertEquals(1, nativeTools.size());
                McpNativeToolAdapter adapter = nativeTools.getFirst();
                assertEquals("mcp__tracker__lookup_issue", adapter.name());
                assertTrue(adapter.parameters().toString().contains("key"), adapter.parameters().toString());
                ToolRegistry registry = new ToolRegistry();
                registry.registerDeferred(adapter);
                assertEquals(List.of("mcp__tracker__lookup_issue"), registry.enable(List.of(adapter.name())));

                ToolResult callResult = adapter.executeResult(Map.of("key", "BUG-12"));
                assertTrue(callResult.text().contains("Issue BUG-12"), callResult.text());
                assertTrue(callResult.text().contains("\"status\":\"OPEN\""), "同时存在 content 时不应丢弃 structuredContent");
                assertEquals("Bearer oauth-tok-99", lastAuth.get());
                assertEquals(1, tokenHits.get(), "OAuth 令牌在有效期内应缓存复用");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rendersBinaryResourceAndRichResourceLinkInMcpCall() {
        try (McpManager manager = new McpManager(MAPPER, null, null, null)) {
            McpCallTool callTool = new McpCallTool(manager, workspace);
            JsonNode payload = MAPPER.valueToTree(Map.of("content",
                List.of(
                    Map.of("type", "resource", "resource",
                        Map.of("uri", "file:///a.bin", "mimeType", "application/pdf", "blob", "AQIDBA==")),
                    Map.of("type", "resource_link", "uri", "https://docs.example/spec", "name", "Spec", "mimeType",
                        "text/markdown", "description", "Design doc"))));
            ToolResult result = callTool.render("svc", "fetch", payload);
            assertTrue(result.text().contains("二进制资源 file:///a.bin (application/pdf)，约 4 字节"), result.text());
            assertTrue(result.text().contains("[资源链接 https://docs.example/spec | Spec (text/markdown)：Design doc]"),
                result.text());
        }
    }

    @Test
    void mcpToolsToolCachesToolListByServerRevisionUntilInvalidated() throws Exception {
        AtomicInteger listCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asString("");
            long id = req.path("id").asLong(-1);
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("tools/list".equals(method)) {
                int seq = listCalls.incrementAndGet();
                String toolName = seq >= 2 ? "v2_tool" : "v1_tool";
                writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("tools", List.of(
                    Map.of("name", toolName, "description", "tool " + seq, "inputSchema", Map.of("type", "object"))))));
                return;
            }
            if ("tools/call".equals(method)) {
                String sse = "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n"
                    + "data: {\"jsonrpc\":\"2.0\",\"id\":" + id
                    + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"changed\"}]}}\n\n";
                byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
                return;
            }
            writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("capabilities", Map.of())));
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            Files.writeString(workspace.resolve(".mcp.json"),
                MAPPER.writeValueAsString(Map.of("mcpServers", Map.of("rev", Map.of("type", "http", "url", url)))));
            try (McpManager manager = new McpManager(MAPPER, null, null, null)) {
                McpToolsTool toolsTool = new McpToolsTool(manager, workspace);
                Map<String, Object> listArgs = Map.of("server", "rev");
                assertFalse(toolsTool.hasCachedRevision("rev", 0L));
                toolsTool.readOnly(listArgs);
                assertTrue(toolsTool.execute(listArgs).contains("v1_tool"));
                assertEquals(1, listCalls.get(), "首次 mcp_tools 发现仅拉取 1 次 tools/list");
                assertTrue(toolsTool.hasCachedRevision("rev", 0L));

                // 同一 revision 下重复 list / query / schema，应直接命中 McpToolsTool 缓存，不再重新拉取 tools/list
                assertTrue(toolsTool.execute(listArgs).contains("v1_tool"));
                assertTrue(toolsTool.execute(Map.of("server", "rev", "query", "v1")).contains("v1_tool"));
                assertTrue(toolsTool.execute(Map.of("server", "rev", "tool", "v1_tool")).contains("参数 schema："));
                assertEquals(1, listCalls.get());
                assertTrue(toolsTool.hasCachedRevision("rev", 0L));

                // tools/call 附带 notifications/tools/list_changed 后 revision 递增，缓存失效
                manager.call(workspace, "rev", "v1_tool", Map.of());
                assertEquals(1L, manager.selection(workspace, "rev").client().catalogRevision());
                assertFalse(toolsTool.hasCachedRevision("rev", 1L));
                assertTrue(toolsTool.execute(listArgs).contains("v2_tool"));
                assertEquals(2, listCalls.get(), "revision 变更后必须按新版本重新发现工具");
                assertTrue(toolsTool.hasCachedRevision("rev", 1L));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void crashedStdioServerReconnectsAutomaticallyOnNextInvocation() throws Exception {
        Path javaBin = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        Path marker = workspace.resolve("fixture.pid");
        Files.writeString(workspace.resolve(".mcp.json"),
            MAPPER.writeValueAsString(Map.of("mcpServers",
                Map.of("proc",
                    Map.of("command", javaBin.toString(), "args", List.of("-cp", System.getProperty("java.class.path"),
                        McpProcessFixture.class.getName(), "permissions", marker.toString()))))));
        Map<String, Object> perm = Map.of("workspaces", List.of(workspace.toString()), "trustReadOnlyHints", true,
            "readOnlyTools", List.of("first"));
        Files.writeString(workspace.resolve("user-mcp.json"),
            MAPPER.writeValueAsString(Map.of("mcpServers",
                Map.of("proc",
                    Map.of(
                        "command", javaBin.toString(), "args", List.of("-cp", System.getProperty("java.class.path"),
                            McpProcessFixture.class.getName(), "permissions", marker.toString()),
                        "pilotPermissions", perm)))));

        McpTrustStore trustStore = new McpTrustStore(MAPPER, workspace.resolve("trust.json"));
        try (McpManager manager =
            new McpManager(MAPPER, workspace.resolve("user-mcp.json"), null, () -> "", trustStore)) {
            McpToolsTool toolsTool = new McpToolsTool(manager, workspace);
            Map<String, Object> listArgs = Map.of("server", "proc");
            toolsTool.readOnly(listArgs);
            assertTrue(toolsTool.execute(listArgs).contains("first"));

            McpClient firstClient = manager.selection(workspace, "proc").client();
            ProcessHandle firstProc = firstClient.handle();
            assertEquals("ok",
                manager.call(workspace, "proc", "first", Map.of()).path("content").get(0).path("text").asString());

            // 模拟 stdio 子进程异常崩溃（非主动 close）
            firstProc.destroyForcibly();
            firstProc.onExit().get(5, TimeUnit.SECONDS);
            long waitDead = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (firstClient.running() && System.nanoTime() < waitDead) {
                Thread.sleep(20);
            }
            assertFalse(manager.running(workspace, "proc"));
            assertTrue(firstClient.crashed());

            // 崩溃后 McpNativeToolAdapter.availability() 与 McpCallTool.readOnly() 仍就绪，且下次调用自动拉起新进程
            List<McpNativeToolAdapter> adapters = manager.runningNativeTools(workspace);
            McpNativeToolAdapter firstAdapter =
                adapters.stream().filter(a -> a.name().endsWith("__first")).findFirst().orElseThrow();
            assertEquals(Availability.ready(), firstAdapter.availability());
            assertTrue(firstAdapter.readOnly(Map.of()));
            ToolResult afterCrash = firstAdapter.executeResult(Map.of());
            assertTrue(afterCrash.text().contains("ok"), afterCrash.text());

            McpClient reconnected = manager.selection(workspace, "proc").client();
            assertNotSame(firstClient, reconnected);
            assertTrue(reconnected.running());
            assertNotEquals(firstProc.pid(), reconnected.handle().pid());
        }
    }

    @Test
    void disambiguatesNativeToolNameCollisionsDeterministically() throws Exception {
        String prefix = "x".repeat(60);
        assertEquals(64, McpNativeToolAdapter.nativeName("srv", prefix + "alpha").length());
        assertNotEquals(McpNativeToolAdapter.nativeName("srv", prefix + "alpha"),
            McpNativeToolAdapter.nativeName("srv", prefix + "beta"), "超长重名前缀必须附带短哈希消歧");

        try (McpManager manager = new McpManager(MAPPER, null, null, null)) {
            McpToolInfo a1 = new McpToolInfo("read.item", "dot", MAPPER.createObjectNode(), true, null, null);
            McpToolInfo a2 = new McpToolInfo("read_item", "underscore", MAPPER.createObjectNode(), true, null, null);
            McpToolInfo cross1 = new McpToolInfo("c", "from a__b", MAPPER.createObjectNode(), true, null, null);
            McpToolInfo cross2 = new McpToolInfo("b__c", "from a", MAPPER.createObjectNode(), true, null, null);
            McpToolInfo unique = new McpToolInfo("unique_tool", "unique", MAPPER.createObjectNode(), true, null, null);

            List<McpNativeToolAdapter> input = List.of(new McpNativeToolAdapter(manager, workspace, "srv", a1),
                new McpNativeToolAdapter(manager, workspace, "srv", a2),
                new McpNativeToolAdapter(manager, workspace, "a__b", cross1),
                new McpNativeToolAdapter(manager, workspace, "a", cross2),
                new McpNativeToolAdapter(manager, workspace, "srv", unique));
            List<McpNativeToolAdapter> out = McpNativeToolAdapter.disambiguate(input);
            assertEquals(5, out.size());
            Set<String> names = out.stream().map(McpNativeToolAdapter::name).collect(Collectors.toSet());
            assertEquals(5, names.size(), "全部重名冲突必须消歧为互异名称：" + out.stream().map(McpNativeToolAdapter::name).toList());
            assertTrue(names.stream().allMatch(n -> n.length() <= 64), names.toString());
            assertEquals("mcp__srv__unique_tool", out.get(4).name(), "无冲突工具名不得被改写");
            // 同一输入两次调用结果必须完全一致（确定性）
            assertEquals(out.stream().map(McpNativeToolAdapter::name).toList(),
                McpNativeToolAdapter.disambiguate(input).stream().map(McpNativeToolAdapter::name).toList());
        }
    }

    @Test
    void dynamicallyRegistersDeferredNativeToolsAndSearchesAcrossRunningServers() throws Exception {
        HttpServer serverA = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverA.createContext("/mcp", exchange -> {
            if ("DELETE".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asString("");
            long id = req.path("id").asLong(-1);
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("tools/list".equals(method)) {
                writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result",
                    Map.of("tools",
                        List.of(Map.of("name", "search_docs", "description", "Search API documentation", "inputSchema",
                            Map.of("type", "object", "properties", Map.of("q", Map.of("type", "string"))))))));
                return;
            }
            writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("capabilities", Map.of())));
        });
        HttpServer serverB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverB.createContext("/mcp", exchange -> {
            if ("DELETE".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asString("");
            long id = req.path("id").asLong(-1);
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("tools/list".equals(method)) {
                writeJson(exchange,
                    Map.of("jsonrpc", "2.0", "id", id, "result",
                        Map.of("tools", List.of(Map.of("name", "query_metrics", "description",
                            "Search service latency metrics", "inputSchema",
                            Map.of("type", "object", "properties", Map.of("service", Map.of("type", "string"))))))));
                return;
            }
            writeJson(exchange, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("capabilities", Map.of())));
        });
        serverA.start();
        serverB.start();
        try {
            Files.writeString(workspace.resolve(".mcp.json"),
                MAPPER.writeValueAsString(Map.of("mcpServers", Map.of("docs",
                    Map.of("type", "http", "url", "http://127.0.0.1:" + serverA.getAddress().getPort() + "/mcp"), "obs",
                    Map.of("type", "http", "url", "http://127.0.0.1:" + serverB.getAddress().getPort() + "/mcp")))));
            try (McpManager manager = new McpManager(MAPPER, null, null, null)) {
                ToolRegistry registry = new ToolRegistry();
                McpToolsTool toolsTool = new McpToolsTool(manager, workspace, registry);
                registry.register(toolsTool);

                // 无已运行服务器时跨服搜索给出清晰引导
                String beforeStart = toolsTool.execute(Map.of("query", "search"));
                assertTrue(beforeStart.contains("当前没有已运行的 MCP 服务器"), beforeStart);

                // 运行中途拉起 docs 与 obs，自动尾部延迟注册原生工具而不污染核心列表
                Map<String, Object> docsArgs = Map.of("server", "docs");
                toolsTool.readOnly(docsArgs);
                String docsOut = toolsTool.execute(docsArgs);
                assertTrue(docsOut.contains("mcp__docs__search_docs"), docsOut);
                assertTrue(registry.isDeferred("mcp__docs__search_docs"), "新发现工具应注册为延迟工具保护 KV 前缀");
                assertFalse(registry.names().contains("mcp__docs__search_docs"), "未启用前不进入核心活跃列表");

                Map<String, Object> obsArgs = Map.of("server", "obs");
                toolsTool.readOnly(obsArgs);
                toolsTool.execute(obsArgs);
                assertTrue(registry.isDeferred("mcp__obs__query_metrics"));

                // 无 server 参数的跨服联合搜索
                String cross = toolsTool.execute(Map.of("query", "search"));
                assertTrue(cross.contains("docs.search_docs"), cross);
                assertTrue(cross.contains("obs.query_metrics"), cross);
                assertTrue(cross.contains("mcp__docs__search_docs"), cross);

                // 启用后才尾部追加进入活跃列表
                assertEquals(List.of("mcp__docs__search_docs"), registry.enable(List.of("mcp__docs__search_docs")));
                assertTrue(registry.names().contains("mcp__docs__search_docs"));
            }
        } finally {
            serverA.stop(0);
            serverB.stop(0);
        }
    }

    @Test
    void slimsHeavyMcpInputSchemasAndInlinesLocalRefsWithinFourKilobytes() throws Exception {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", Map.of("$ref", "#/$defs/IdType", "description", "主标识"));
        for (int i = 0; i < 60; i++) {
            props.put("field_" + i, Map.of("type", "string", "description", "超长字段描述 ".repeat(35), "examples",
                List.of("ex1", "ex2"), "enum", IntStream.range(0, 40).mapToObj(n -> "v" + n).toList()));
        }
        JsonNode heavy = MAPPER.valueToTree(Map.of("$schema", "https://json-schema.org/draft/2020-12/schema", "$defs",
            Map.of("IdType", Map.of("type", "string", "description", "展开后的ID描述 " + "x".repeat(220))), "type", "object",
            "examples", List.of(Map.of("id", "123")), "required", List.of("id"), "properties", props));

        Map<String, Object> slimmed = McpNativeToolAdapter.normalizeSchema(heavy);
        String json = MAPPER.writeValueAsString(slimmed);
        assertTrue(json.getBytes(StandardCharsets.UTF_8).length <= McpNativeToolAdapter.MAX_SCHEMA_BYTES,
            "瘦身后 schema 必须 ≤ 4KB，实际：" + json.getBytes(StandardCharsets.UTF_8).length);
        assertFalse(slimmed.containsKey("$schema"));
        assertFalse(slimmed.containsKey("examples"));
        assertFalse(slimmed.containsKey("$defs"));
        assertFalse(json.contains("\"$ref\""), "浅层本地 $ref 应被内联：" + json);
        assertTrue(json.contains("\"id\""), "必填属性必须保留：" + json);

        // 单字段描述裁剪 ≤ 160 字
        JsonNode small = MAPPER.valueToTree(Map.of("type", "object", "$schema", "http://example", "examples",
            List.of("a"), "properties", Map.of("note", Map.of("type", "string", "description", "说明".repeat(120)))));
        Map<String, Object> smallNorm = McpNativeToolAdapter.normalizeSchema(small);
        @SuppressWarnings("unchecked")
        Map<String, Object> noteProp =
            (Map<String, Object>)((Map<String, Object>)smallNorm.get("properties")).get("note");
        String noteDesc = noteProp.get("description").toString();
        assertTrue(noteDesc.length() <= McpNativeToolAdapter.MAX_SCHEMA_DESCRIPTION_CHARS,
            "单字段描述应 ≤ 160 字，实际：" + noteDesc.length());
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
