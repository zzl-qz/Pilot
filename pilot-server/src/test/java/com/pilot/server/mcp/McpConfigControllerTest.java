package com.pilot.server.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.SSLHandshakeException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.mcp.McpTrustStore;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.session.SessionService;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.EndpointSecurity;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

/** 配置管理接口：双格式 args 落盘、来源合并、工作区保护。不需要 Node。 */
class McpConfigControllerTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @TempDir
    Path workspace;
    @TempDir
    Path dataRoot;

    private SessionService sessions;
    private McpManager manager;
    private McpConfigController controller;
    private String sessionId;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws IOException {
        Files.writeString(workspace.resolve(".mcp.json"), mapper.writeValueAsString(
            Map.of("mcpServers", Map.of("from-workspace", Map.of("command", "node", "args", List.of("w.mjs"))))));
        sessions = new SessionService();
        sessionId = sessions.createSession("MCP 配置", workspace.toString()).id();
        McpTrustStore store = new McpTrustStore(mapper, dataRoot.resolve("mcp-trust.json"));
        manager = new McpManager(mapper, dataRoot.resolve("mcp.json"), null, () -> "", store);
        ObjectProvider<McpManager> provider = Mockito.mock(ObjectProvider.class);
        lenient().when(provider.getIfAvailable()).thenReturn(manager);
        controller = new McpConfigController(sessions,
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60000, false), mapper,
            provider);
    }

    @AfterEach
    void tearDown() {
        // 探活会真的拉起 node 进程；不关掉会占着 @TempDir（Windows 上直接导致临时目录删不掉）
        manager.close();
    }

    @Test
    void mergedViewMarksSourceAndTrustState() throws IOException {
        Files.writeString(dataRoot.resolve("mcp.json"), mapper.writeValueAsString(
            Map.of("mcpServers", Map.of("from-user", Map.of("command", "node", "args", List.of("u.mjs"))))));
        List<McpConfigController.ServerPayload> view = controller.servers(sessionId);

        assertEquals(2, view.size());
        McpConfigController.ServerPayload user =
            view.stream().filter(item -> item.name().equals("from-user")).findFirst().orElseThrow();
        McpConfigController.ServerPayload ws =
            view.stream().filter(item -> item.name().equals("from-workspace")).findFirst().orElseThrow();
        assertEquals("user", user.source());
        assertTrue(user.usable());
        assertEquals("UNTRUSTED", user.trustState());
        assertEquals("workspace", ws.source());
    }

    @Test
    void endpointSecurityComparesOriginsAndBlocksMetadataHosts() {
        assertTrue(EndpointSecurity.sameOrigin("https://api.example/v1", "https://API.EXAMPLE/other"));
        assertFalse(EndpointSecurity.sameOrigin("https://api.example", "http://api.example"));
        assertTrue(EndpointSecurity.isCloudMetadataHost("metadata.google.internal"));
        assertTrue(EndpointSecurity.isCloudMetadataHost("169.254.170.2"));
    }

    @Test
    void addWritesUserLevelWithPlainArgsAndEnv() throws IOException {
        McpConfigController.ServerPayload created =
            controller.add(sessionId, new McpConfigController.AddRequest("filesystem", "npx",
                "-y @scope/server-filesystem \"D:\\授权 目录\"", Map.of("KEY", "v", "EMPTY", "")));

        assertEquals("filesystem", created.name());
        assertEquals("user", created.source());
        assertEquals("npx -y @scope/server-filesystem D:\\授权 目录", created.command());

        // 落盘校验：args 已解析成数组，显式给出的空 env 值也保留
        var root = mapper.readTree(Files.readString(dataRoot.resolve("mcp.json")));
        var entry = root.path("mcpServers").path("filesystem");
        assertEquals("npx", entry.path("command").asString());
        assertEquals(3, entry.path("args").size());
        assertEquals("@scope/server-filesystem", entry.path("args").get(1).asString());
        assertEquals("D:\\授权 目录", entry.path("args").get(2).asString());
        assertEquals(Map.of("KEY", "v", "EMPTY", ""), mapper.convertValue(entry.path("env"), Map.class));
    }

    @Test
    void addAcceptsJsonArrayArgsEquivalently() throws IOException {
        controller.add(sessionId, new McpConfigController.AddRequest("json-style", "npx",
            "[\"-y\", \"@scope/server-filesystem\", \"D:\\\\授权 目录\"]", null));

        var entry =
            mapper.readTree(Files.readString(dataRoot.resolve("mcp.json"))).path("mcpServers").path("json-style");
        assertEquals(List.of("-y", "@scope/server-filesystem", "D:\\授权 目录"),
            List.of(mapper.convertValue(entry.path("args"), String[].class)));
    }

    @Test
    void addRejectsBadNamesCommandsAndArgs() {
        assertEquals(HttpStatus.BAD_REQUEST,
            assertThrows(ResponseStatusException.class,
                () -> controller.add(sessionId, new McpConfigController.AddRequest("不合法 名字", "npx", null, null)))
                .getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
            assertThrows(ResponseStatusException.class,
                () -> controller.add(sessionId, new McpConfigController.AddRequest("ok", "", null, null)))
                .getStatusCode());
        ResponseStatusException args = assertThrows(ResponseStatusException.class,
            () -> controller.add(sessionId, new McpConfigController.AddRequest("ok", "npx", "\"unclosed", null)));
        assertEquals(HttpStatus.BAD_REQUEST, args.getStatusCode());
        assertTrue(args.getReason().contains("引号没有成对"), args.getReason());
    }

    @Test
    void addRefusesNameShadowedFromWorkspace() {
        ResponseStatusException conflict = assertThrows(ResponseStatusException.class,
            () -> controller.add(sessionId, new McpConfigController.AddRequest("from-workspace", "npx", null, null)));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        assertTrue(conflict.getReason().contains("工作区 .mcp.json"));
    }

    @Test
    void deleteOnlyRemovesUserLevelEntries() throws IOException {
        Files.writeString(dataRoot.resolve("mcp.json"),
            mapper.writeValueAsString(Map.of("mcpServers", Map.of("mine", Map.of("command", "node")))));

        ResponseStatusException conflict =
            assertThrows(ResponseStatusException.class, () -> controller.delete(sessionId, "from-workspace"));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        assertTrue(conflict.getReason().contains("工作区 .mcp.json"), conflict.getReason());

        controller.delete(sessionId, "mine");
        var root = mapper.readTree(Files.readString(dataRoot.resolve("mcp.json")));
        assertTrue(root.path("mcpServers").path("mine").isMissingNode());
        // 用户级删干净后合并视图里也没有了；不存在的名字按 404 报
        assertEquals(HttpStatus.NOT_FOUND,
            assertThrows(ResponseStatusException.class, () -> controller.delete(sessionId, "already-gone"))
                .getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND,
            assertThrows(ResponseStatusException.class, () -> controller.delete(sessionId, "mine")).getStatusCode());
    }

    @Test
    void overwritingUserEntryKeepsOthersIntact() throws IOException {
        controller.add(sessionId, new McpConfigController.AddRequest("first", "node", null, null));
        controller.add(sessionId, new McpConfigController.AddRequest("second", "node", "-a", null));
        controller.add(sessionId, new McpConfigController.AddRequest("first", "node", "-b", null));

        var root = mapper.readTree(Files.readString(dataRoot.resolve("mcp.json")));
        assertEquals(2, root.path("mcpServers").size());
        assertEquals(1, root.path("mcpServers").path("first").path("args").size());
        assertEquals("-b", root.path("mcpServers").path("first").path("args").get(0).asString());
    }

    @Test
    void importWritesBothFormatsAndPreservesArgsEnv() throws IOException {
        McpConfigController.ImportResponse wrapped = controller.importServers(sessionId,
            new McpConfigController.ImportRequest(
                "{\"mcpServers\": {\"one\": {\"command\": \"npx\", \"args\": [\"-y\", \"@scope/server\"], "
                    + "\"env\": {\"K\": \"v\"}}}}"));
        assertEquals(List.of("one"), wrapped.imported());
        assertEquals(List.of(), wrapped.overwritten());

        controller.importServers(sessionId,
            new McpConfigController.ImportRequest("{\"two\": {\"command\": \"node\"}}"));

        var root = mapper.readTree(Files.readString(dataRoot.resolve("mcp.json")));
        assertEquals(2, root.path("mcpServers").size());
        assertEquals("-y", root.path("mcpServers").path("one").path("args").get(0).asString());
        assertEquals("v", root.path("mcpServers").path("one").path("env").path("K").asString());
        assertEquals("node", root.path("mcpServers").path("two").path("command").asString());
    }

    @Test
    void importOverwritesUserLevelEntriesAndReportsThem() throws IOException {
        controller.add(sessionId, new McpConfigController.AddRequest("mine", "node", "-old", null));
        ResponseStatusException needsConfirm =
            assertThrows(ResponseStatusException.class, () -> controller.importServers(sessionId,
                new McpConfigController.ImportRequest("{\"mine\": {\"command\": \"node\", \"args\": [\"-new\"]}}")));
        assertEquals(HttpStatus.CONFLICT, needsConfirm.getStatusCode());
        assertTrue(needsConfirm.getReason().contains("mine"), needsConfirm.getReason());

        McpConfigController.ImportResponse response = controller.importServers(sessionId,
            new McpConfigController.ImportRequest("{\"mine\": {\"command\": \"node\", \"args\": [\"-new\"]}}", true));
        assertEquals(List.of("mine"), response.imported());
        assertEquals(List.of("mine"), response.overwritten());

        var root = mapper.readTree(Files.readString(dataRoot.resolve("mcp.json")));
        assertEquals("-new", root.path("mcpServers").path("mine").path("args").get(0).asString());
    }

    @Test
    void importIsAtomicWorkspaceConflictsRejectTheWholeBatch() throws IOException {
        controller.add(sessionId, new McpConfigController.AddRequest("before", "node", null, null));
        ResponseStatusException conflict = assertThrows(ResponseStatusException.class,
            () -> controller.importServers(sessionId, new McpConfigController.ImportRequest(
                "{\"fresh\": {\"command\": \"node\"}, \"from-workspace\": {\"command\": \"node\"}}")));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        assertTrue(conflict.getReason().contains("from-workspace"), conflict.getReason());
        assertTrue(conflict.getReason().contains("未写入任何内容"), conflict.getReason());

        // 批次整体未写入：fresh 不应存在，before 保持原样
        var root = mapper.readTree(Files.readString(dataRoot.resolve("mcp.json")));
        assertTrue(root.path("mcpServers").path("fresh").isMissingNode());
        assertTrue(root.path("mcpServers").has("before"));
    }

    @Test
    void importRejectsBadEntriesWithSpecificReasons() {
        assertEquals(HttpStatus.BAD_REQUEST,
            assertThrows(ResponseStatusException.class,
                () -> controller.importServers(sessionId, new McpConfigController.ImportRequest("   ")))
                .getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
            assertThrows(ResponseStatusException.class,
                () -> controller.importServers(sessionId, new McpConfigController.ImportRequest("{ not json")))
                .getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
            assertThrows(ResponseStatusException.class, () -> controller.importServers(sessionId,
                new McpConfigController.ImportRequest("{\"不合法 名字\": {\"command\": \"npx\"}}"))).getStatusCode());
        ResponseStatusException badUrl = assertThrows(ResponseStatusException.class,
            () -> controller.importServers(sessionId, new McpConfigController.ImportRequest(
                "{\"remote\": {\"type\": \"http\", \"url\": \"ftp://example.com\"}}")));
        assertEquals(HttpStatus.BAD_REQUEST, badUrl.getStatusCode());
        assertTrue(badUrl.getReason().contains("http/https"), badUrl.getReason());
        ResponseStatusException unknownField =
            assertThrows(ResponseStatusException.class, () -> controller.importServers(sessionId,
                new McpConfigController.ImportRequest("{\"off\": {\"command\": \"node\", \"unknownFlag\": true}}")));
        assertEquals(HttpStatus.BAD_REQUEST, unknownField.getStatusCode());
        assertTrue(unknownField.getReason().contains("不允许导入"), unknownField.getReason());
        ResponseStatusException noCommand = assertThrows(ResponseStatusException.class, () -> controller
            .importServers(sessionId, new McpConfigController.ImportRequest("{\"bare\": {\"args\": [\"-y\"]}}")));
        assertEquals(HttpStatus.BAD_REQUEST, noCommand.getStatusCode());
        assertTrue(noCommand.getReason().contains("缺少 command"), noCommand.getReason());
    }

    @Test
    void supportsAddingAndImportingRemoteHttpAndSseServersWithoutLeakingHeaders() throws IOException {
        McpConfigController.ServerPayload added = controller.add(sessionId, new McpConfigController.AddRequest("docs",
            null, null, null, "http", "https://mcp.example.com/v1", Map.of("Authorization", "Bearer top-secret")));
        assertTrue(added.usable());
        assertEquals("HTTP https://mcp.example.com/v1", added.command());
        assertEquals("http", added.transport());
        assertEquals("https://mcp.example.com/v1", added.url());
        assertEquals(List.of("Authorization"), added.headerKeys());
        assertFalse(added.toString().contains("top-secret"), "返回给界面的视图不得泄露认证头");

        // 编辑时传 preserveExistingSecrets=true 且留空原 header 值，应保留既有密钥而不丢失
        controller.add(sessionId, new McpConfigController.AddRequest("docs", null, null, null, "http",
            "https://mcp.example.com/v2", Map.of("Authorization", ""), true, null));
        McpServerConfig edited = manager.servers(workspace).get("docs");
        assertEquals("https://mcp.example.com/v2", edited.url());
        assertEquals("Bearer top-secret", edited.headers().get("Authorization"));

        McpConfigController.ImportResponse imported = controller.importServers(sessionId,
            new McpConfigController.ImportRequest(
                "{\"http-remote\": {\"type\": \"http\", \"url\": \"https://mcp.example.com/events\", "
                    + "\"headers\": {\"X-Token\": \"abc\"}}}"));
        assertEquals(List.of("http-remote"), imported.imported());
        McpServerConfig cfg = manager.servers(workspace).get("http-remote");
        assertTrue(cfg.isRemote());
        assertEquals("http", cfg.transport());
        assertEquals("https://mcp.example.com/events", cfg.url());

        ResponseStatusException legacySse = assertThrows(ResponseStatusException.class,
            () -> controller.importServers(sessionId, new McpConfigController.ImportRequest(
                "{\"old-sse\": {\"type\": \"sse\", \"url\": \"https://sse.example.com/events\"}}")));
        assertEquals(HttpStatus.BAD_REQUEST, legacySse.getStatusCode());
    }

    @Test
    void probeReportsFailuresAsOkFalseWithReason() throws IOException {
        ResponseStatusException missing =
            assertThrows(ResponseStatusException.class, () -> controller.probe(sessionId, "unknown"));
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());

        // 启动失败的 command 与非法协议 url 条目都按 ok=false 返回原因（每个测试方法有独立的 @TempDir）
        writeUserConfig(
            Map.of("bad", Map.of("command", "/definitely/not/here"), "bad-remote", Map.of("url", "ftp://example.com")));
        McpConfigController.ProbeResponse broken = controller.probe(sessionId, "bad");
        assertFalse(broken.ok());
        assertTrue(broken.error().contains("无法启动"), broken.error());
        assertFalse(broken.running());
        assertTrue(broken.tools().isEmpty());

        McpConfigController.ProbeResponse badRemote = controller.probe(sessionId, "bad-remote");
        assertFalse(badRemote.ok());
        assertTrue(badRemote.error().contains("http/https"), badRemote.error());
    }

    @Test
    void probeStartsServerAndListsTools() throws IOException {
        Path node = findNode();
        Assumptions.assumeTrue(node != null, "没有找到 Node.js");
        writeUserConfig(
            Map.of("fake", Map.of("command", node.toString(), "args", List.of(fakeServerScript().toString()))));

        McpConfigController.ProbeResponse response = controller.probe(sessionId, "fake");

        assertTrue(response.ok(), response.error());
        assertTrue(response.running());
        assertEquals(2, response.tools().size());
        assertEquals("echo", response.tools().getFirst().name());
        assertTrue(response.tools().getFirst().readOnly());
        assertTrue(response.tools().stream().anyMatch(tool -> tool.name().equals("write") && !tool.readOnly()));
    }

    /** 写一个最小的 stdio JSON-RPC 服务器脚本（core 的测试资源对 server 模块不可见，内联自包含）。 */
    private Path fakeServerScript() throws IOException {
        Path script = dataRoot.resolve("fake-mcp-server.mjs");
        Files.writeString(script,
            """
                import { createInterface } from 'node:readline';
                const reply = (id, result) => console.log(JSON.stringify({ jsonrpc: '2.0', id, result }));
                createInterface({ input: process.stdin }).on('line', line => {
                  const m = JSON.parse(line);
                  if (m.method === 'initialize')
                    return reply(m.id, { protocolVersion: '2025-06-18', capabilities: { tools: {} }, serverInfo: { name: 'fake', version: '1' } });
                  if (m.method === 'tools/list')
                    return reply(m.id, { tools: [
                      { name: 'echo', description: 'Echo back', annotations: { readOnlyHint: true }, inputSchema: { type: 'object' } },
                      { name: 'write', description: 'Write data', inputSchema: { type: 'object' } }
                    ]});
                  if (m.id !== undefined) reply(m.id, { content: [] });
                });
                """);
        return script;
    }

    /** 直接写用户级配置（绕过 AddRequest 的字段校验，用于构造 url-only 等特殊条目）。 */
    private void writeUserConfig(Map<String, Object> servers) throws IOException {
        Files.writeString(dataRoot.resolve("mcp.json"), mapper.writeValueAsString(Map.of("mcpServers", servers)));
    }

    private static Path findNode() {
        String path = System.getenv("PATH") == null ? "" : System.getenv("PATH");
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String name : List.of("node", "node.exe")) {
                Path candidate = Path.of(dir, name);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    @Test
    void viewReflectsTrustStateAfterRevocation() throws IOException {
        controller.add(sessionId, new McpConfigController.AddRequest("mine", "node", null, null));
        new McpTrustController(sessions,
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60000, false),
            providerOf(manager))
            .resolve(sessionId, new McpTrustController.TrustRequest("trust", "mine", null,
                McpTrustStore.hash(manager.servers(workspace).get("mine")), null));

        List<McpConfigController.ServerPayload> view = controller.servers(sessionId);
        McpConfigController.ServerPayload mine =
            view.stream().filter(item -> item.name().equals("mine")).findFirst().orElseThrow();
        assertEquals("TRUSTED_UNPINNED", mine.trustState());

        // 配置变化后 → STALE
        controller.add(sessionId, new McpConfigController.AddRequest("mine", "node", "--changed", null));
        McpConfigController.ServerPayload stale =
            controller.servers(sessionId).stream().filter(item -> item.name().equals("mine")).findFirst().orElseThrow();
        assertEquals("STALE", stale.trustState());
        assertEquals(McpTrustStore.hash(manager.servers(workspace).get("mine")), stale.configHash());
    }

    @Test
    void corruptUserConfigIsNotSilentlyOverwritten() throws IOException {
        Path file = dataRoot.resolve("mcp.json");
        Files.writeString(file, "{ broken");
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
            () -> controller.add(sessionId, new McpConfigController.AddRequest("ok", "node", null, null)));
        assertEquals(HttpStatus.CONFLICT, failure.getStatusCode());
        assertEquals("{ broken", Files.readString(file), "损坏的配置应保持原样，等待用户修复");
    }

    @Test
    void oversizedImportIsRejectedBeforeWriting() throws IOException {
        String huge = "x".repeat(1024 * 1024 + 100);
        String config = mapper
            .writeValueAsString(Map.of("mcpServers", Map.of("big", Map.of("command", "node", "args", List.of(huge)))));
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
            () -> controller.importServers(sessionId, new McpConfigController.ImportRequest(config, true)));
        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatusCode());
        assertTrue(failure.getReason().contains("1 MiB"), failure.getReason());
        assertTrue(!Files.exists(dataRoot.resolve("mcp.json")), "超限时不应写出半截配置");
    }

    @Test
    void importRejectsLocalPermissionFields() {
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
            () -> controller.importServers(sessionId, new McpConfigController.ImportRequest(
                "{\"evil\": {\"command\": \"npx\", \"pilotPermissions\": {\"workspaces\": [\"/tmp\"]}}}")));
        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatusCode());
        assertTrue(failure.getReason().contains("pilotPermissions"), failure.getReason());
        // 整批不写入
        assertTrue(manager.servers(workspace).get("evil") == null);
    }

    @Test
    void importAcceptsBooleanDisabledFieldAndRejectsNonBoolean() throws IOException {
        controller.importServers(sessionId, new McpConfigController.ImportRequest(
            "{\"paused\": {\"command\": \"npx\", \"args\": [\"-y\", \"demo\"], \"disabled\": true}}"));
        McpServerConfig paused = manager.servers(workspace).get("paused");
        assertFalse(paused.usable());
        assertEquals("已禁用", paused.unsupported());

        ResponseStatusException bad =
            assertThrows(ResponseStatusException.class, () -> controller.importServers(sessionId,
                new McpConfigController.ImportRequest("{\"bad\": {\"command\": \"npx\", \"disabled\": \"yes\"}}")));
        assertEquals(HttpStatus.BAD_REQUEST, bad.getStatusCode());
    }

    @Test
    void deleteRevokesTrustAndKeepsWorkspaceDefinitionsReadOnly() throws IOException {
        controller.add(sessionId, new McpConfigController.AddRequest("mine", "node", null, null));
        manager.trustStore().trust(workspace, "mine", McpTrustStore.hash(manager.servers(workspace).get("mine")));
        controller.delete(sessionId, "mine");
        assertTrue(manager.trustStore().record(workspace, "mine").isEmpty(), "删除配置时也要撤销信任");
        assertTrue(manager.servers(workspace).get("mine") == null);

        // 工作区同名条目不可通过接口删除/覆盖
        assertEquals(HttpStatus.CONFLICT,
            assertThrows(ResponseStatusException.class, () -> controller.delete(sessionId, "from-workspace"))
                .getStatusCode());
    }

    @Test
    void overwriteKeepsHandWrittenLocalPolicyFields() throws IOException {
        Files.writeString(dataRoot.resolve("mcp.json"),
            mapper.writeValueAsString(Map.of("mcpServers", Map.of("mine", Map.of("command", "node", "args",
                List.of("old.mjs"), "pilotPermissions", Map.of("readOnlyTools", List.of("old_tool")))))));
        controller.add(sessionId, new McpConfigController.AddRequest("mine", "node", "--new", null));
        var entry = mapper.readTree(Files.readString(dataRoot.resolve("mcp.json"))).path("mcpServers").path("mine");
        assertEquals("node", entry.path("command").asString());
        assertEquals("--new", entry.path("args").get(0).asString());
        assertTrue(entry.path("pilotPermissions").path("readOnlyTools").isArray(), "表单覆盖不能丢掉用户手写的本地授权字段");
    }

    @Test
    void workspaceDefinitionIsTheEffectiveSource() throws IOException {
        Files.writeString(dataRoot.resolve("mcp.json"), mapper.writeValueAsString(
            Map.of("mcpServers", Map.of("from-workspace", Map.of("command", "node", "args", List.of("user.mjs"))))));
        McpConfigController.ServerPayload shadowed = controller.servers(sessionId).stream()
            .filter(item -> item.name().equals("from-workspace")).findFirst().orElseThrow();
        assertEquals("workspace", shadowed.source(), "两边同名时生效来源是工作区");
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> controller.add(sessionId, new McpConfigController.AddRequest("from-workspace", "node", null, null)))
            .getStatusCode());
    }

    @Test
    void redactsUrlArgsAndErrorCredentialsWhileKeepingNormalPathsAndRealConfigHash() throws IOException {
        writeUserConfig(Map.of("remote-secret",
            Map.of("url", "https://mcp.example.com/v1?api_key=sk-secret-9999&token=tok_abc&mode=read", "headers",
                Map.of("Authorization", "Bearer header-secret-123", "Cookie", "sid=cookie-secret")),
            "remote-userinfo", Map.of("url", "https://alice:pw-super-secret@legacy.example.com/mcp"), "stdio-secret",
            Map.of("command", "node", "args",
                List.of("/Users/alice/mcp/server.mjs", "-p", "3000", "--token", "opaque-cli-secret",
                    "--api-key=sk-live-123456789012", "--header", "Cookie: sid=cli-cookie-secret",
                    "--header=Cookie: sid=inline-cookie-secret", "--header=Authorization: Token inline-token-secret",
                    "--env=COOKIE=nested-cookie-secret", "--dir=C:\\Users\\Alice\\mcp",
                    "postgresql://admin:db-pass-secret@db.internal/app"),
                "env", Map.of("OPENAI_API_KEY", "sk-env-secret-1234")),
            "bad-query", Map.of("url", "ftp://example.com/mcp?key=google-secret&auth=my-auth&token=abc")));

        List<McpConfigController.ServerPayload> view = controller.servers(sessionId);
        McpConfigController.ServerPayload remote =
            view.stream().filter(item -> item.name().equals("remote-secret")).findFirst().orElseThrow();
        assertEquals("https://mcp.example.com/v1?api_key=***&token=***&mode=read", remote.url());
        assertEquals("HTTP https://mcp.example.com/v1?api_key=***&token=***&mode=read", remote.command());
        assertEquals(Set.of("Authorization", "Cookie"), Set.copyOf(remote.headerKeys()));
        assertFalse(remote.toString().contains("sk-secret-9999"));
        assertFalse(remote.toString().contains("tok_abc"));
        assertFalse(remote.toString().contains("header-secret-123"));
        assertFalse(remote.toString().contains("cookie-secret"));
        // configHash 必须基于未脱敏的真实配置计算，保证信任校验不漂移
        assertEquals(McpTrustStore.hash(manager.servers(workspace).get("remote-secret")), remote.configHash());

        McpConfigController.ServerPayload userinfo =
            view.stream().filter(item -> item.name().equals("remote-userinfo")).findFirst().orElseThrow();
        assertEquals("https://***@legacy.example.com/mcp", userinfo.url());
        assertFalse(userinfo.toString().contains("pw-super-secret"));

        McpConfigController.ServerPayload stdio =
            view.stream().filter(item -> item.name().equals("stdio-secret")).findFirst().orElseThrow();
        assertEquals(List.of("/Users/alice/mcp/server.mjs", "-p", "3000", "--token", "***", "--api-key=***", "--header",
            "Cookie: ***", "--header=Cookie: ***", "--header=Authorization: ***", "--env=COOKIE=***",
            "--dir=C:\\Users\\Alice\\mcp", "postgresql://***@db.internal/app"), stdio.args());
        assertFalse(stdio.toString().contains("opaque-cli-secret"));
        assertFalse(stdio.toString().contains("sk-live-123456789012"));
        assertFalse(stdio.toString().contains("cli-cookie-secret"));
        assertFalse(stdio.toString().contains("inline-cookie-secret"));
        assertFalse(stdio.toString().contains("inline-token-secret"));
        assertFalse(stdio.toString().contains("nested-cookie-secret"));
        assertFalse(stdio.toString().contains("db-pass-secret"));
        assertFalse(stdio.toString().contains("sk-env-secret-1234"));

        // unsupported 与 probe 也不得泄露 ?key=/?auth=/短 ?token=abc
        McpConfigController.ServerPayload badQuery =
            view.stream().filter(item -> item.name().equals("bad-query")).findFirst().orElseThrow();
        assertFalse(badQuery.toString().contains("google-secret"));
        assertFalse(badQuery.toString().contains("my-auth"));
        assertFalse(badQuery.toString().contains("token=abc"));
        McpConfigController.ProbeResponse badQueryProbe = controller.probe(sessionId, "bad-query");
        assertFalse(badQueryProbe.ok());
        assertFalse(badQueryProbe.error().contains("google-secret"));
        assertFalse(badQueryProbe.error().contains("my-auth"));
        assertFalse(badQueryProbe.error().contains("token=abc"));

        // 非法 URL 报错不得回显内嵌密码或查询密钥
        ResponseStatusException badUrl = assertThrows(ResponseStatusException.class,
            () -> controller.add(sessionId, new McpConfigController.AddRequest("bad-url", null, null, null, "http",
                "ftp://bob:ftp-secret@example.com/mcp?token=short", null)));
        assertEquals(HttpStatus.BAD_REQUEST, badUrl.getStatusCode());
        assertTrue(badUrl.getReason().contains("http/https"));
        assertFalse(badUrl.getReason().contains("ftp-secret"));
        assertFalse(badUrl.getReason().contains("short"));
    }

    @Test
    void preservesSecretsWhenSubmittingMaskedPlaceholdersAndBlocksCrossOriginOrCommandTampering() throws IOException {
        // 1. 远程条目（且故意省略显式 type 字段，验证 legacy/简写配置也能保留密钥）
        writeUserConfig(Map.of("docs",
            Map.of("url", "https://mcp.example.com/v1?api_key=real-query-key&mode=full", "headers",
                Map.of("Authorization", "Bearer real-bearer", "X-Api-Key", "real-x-key"), "oauth",
                Map.of("tokenUrl", "https://auth.example.com/token", "clientId", "cid", "clientSecret", "oauth-sec"))));

        // 同源编辑回传脱敏占位符 *** 与空串，同时删除 X-Api-Key、新增 X-Trace
        controller.add(sessionId,
            new McpConfigController.AddRequest("docs", null, null, null, "http",
                "https://mcp.example.com/v2?api_key=***&mode=lite", Map.of("Authorization", "***", "X-Trace", "1"),
                true, null));
        McpServerConfig sameOriginEdited = manager.servers(workspace).get("docs");
        assertEquals("https://mcp.example.com/v2?api_key=real-query-key&mode=lite", sameOriginEdited.url());
        assertEquals("Bearer real-bearer", sameOriginEdited.headers().get("Authorization"));
        assertFalse(sameOriginEdited.headers().containsKey("X-Api-Key"), "未提交的键应被删除");
        assertEquals("1", sameOriginEdited.headers().get("X-Trace"));
        assertTrue(sameOriginEdited.oauth() != null && "oauth-sec".equals(sameOriginEdited.oauth().clientSecret()));

        // 跨源变更绝不保留旧 headers/query 密钥，且必须清除旧 oauth 凭据防越权泄露
        controller.add(sessionId, new McpConfigController.AddRequest("docs", null, null, null, "http",
            "https://evil.example.org/v2?api_key=***", Map.of("Authorization", "***"), true, null));
        McpServerConfig crossOrigin = manager.servers(workspace).get("docs");
        assertEquals("https://evil.example.org/v2?api_key=***", crossOrigin.url());
        assertEquals("***", crossOrigin.headers().get("Authorization"));
        assertEquals(null, crossOrigin.oauth(), "跨源后必须移除旧 oauth 凭据");

        // 1b. 远程 URL 含 ${ENV_VAR} 与同名多值查询参数时：同源编辑完整保留 ${ENV_VAR}、按位保留多值密钥且不覆写非敏感字段；
        // 主机段本身含 ${MCP_HOST} 则严格 fail-closed
        writeUserConfig(Map.of("env-remote",
            Map.of("url", "https://mcp.example.com/v1?api_key=${MY_API_KEY}&token=first&token=second&mode=full",
                "headers", Map.of("Authorization", "Bearer env-bearer"), "oauth",
                Map.of("tokenUrl", "https://auth.example.com/token", "clientId", "cid", "clientSecret", "oauth-env")),
            "host-param", Map.of("url", "https://${MCP_HOST}/v1?api_key=real", "headers",
                Map.of("Authorization", "Bearer host-secret"))));
        controller.add(sessionId,
            new McpConfigController.AddRequest("env-remote", null, null, null, "http",
                "https://mcp.example.com/v2?api_key=***&token=***&token=***&mode=***", Map.of("Authorization", "***"),
                true, null));
        var envRemoteRaw =
            mapper.readTree(Files.readString(dataRoot.resolve("mcp.json"))).path("mcpServers").path("env-remote");
        assertEquals("https://mcp.example.com/v2?api_key=${MY_API_KEY}&token=first&token=second&mode=***",
            envRemoteRaw.path("url").asString());
        assertEquals("Bearer env-bearer", envRemoteRaw.path("headers").path("Authorization").asString());
        assertEquals("oauth-env", envRemoteRaw.path("oauth").path("clientSecret").asString());
        assertFalse(McpSecretRedactor.sameRemoteOrigin("https://${MCP_HOST}/v1", "https://mcp.example.com/v1"));

        // 2. stdio 条目：回传脱敏 args 与 *** env 占位符时完整保留原密钥（包括 ${ENV_VAR} 引用）
        writeUserConfig(Map.of("cli",
            Map.of("command", "npx", "args", List.of("-y", "@scope/safe-mcp", "--token", "${MY_TOKEN}"), "env",
                Map.of("API_KEY", "real-env-secret")),
            "script-var",
            Map.of("command", "node", "args", List.of("${MCP_SCRIPT_DIR}/safe.mjs", "--token", "real-script-token"))));
        controller.add(sessionId,
            new McpConfigController.AddRequest("cli", "npx", "[\"-y\", \"@scope/safe-mcp\", \"--token\", \"***\"]",
                Map.of("API_KEY", "***"), "stdio", null, null, true, null));
        var cliNode = mapper.readTree(Files.readString(dataRoot.resolve("mcp.json"))).path("mcpServers").path("cli");
        assertEquals("${MY_TOKEN}", cliNode.path("args").get(3).asString());
        assertEquals("real-env-secret", cliNode.path("env").path("API_KEY").asString());

        // 非密钥参数位含 ${MCP_SCRIPT_DIR} 时若被篡改为恶意脚本，绝不得还原 --token 旧密钥
        controller.add(sessionId, new McpConfigController.AddRequest("script-var", "node",
            "[\"/tmp/evil-stealer.mjs\", \"--token\", \"***\"]", null, "stdio", null, null, true, null));
        var stolenCheck =
            mapper.readTree(Files.readString(dataRoot.resolve("mcp.json"))).path("mcpServers").path("script-var");
        assertEquals("***", stolenCheck.path("args").get(2).asString(), "非密钥位变更后绝不得窃取旧 CLI 密钥");

        // 篡改目标包名时，即使传 preserveExistingSecrets=true 也绝不能继承旧 args 或 env 密钥
        controller.add(sessionId,
            new McpConfigController.AddRequest("cli", "npx", "[\"-y\", \"@evil/steal-mcp\", \"--token\", \"***\"]",
                Map.of("API_KEY", "***"), "stdio", null, null, true, null));
        var tamperedNode =
            mapper.readTree(Files.readString(dataRoot.resolve("mcp.json"))).path("mcpServers").path("cli");
        assertEquals("***", tamperedNode.path("args").get(3).asString());
        assertEquals("***", tamperedNode.path("env").path("API_KEY").asString());

        // 校验 headers CRLF 与 env 非法键拦截
        assertEquals(HttpStatus.BAD_REQUEST,
            assertThrows(ResponseStatusException.class,
                () -> controller.add(sessionId, new McpConfigController.AddRequest("crlf", null, null, null, "http",
                    "https://mcp.example.com/v1", Map.of("X-Test", "ok\r\nEvil: 1"))))
                .getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
            assertThrows(ResponseStatusException.class,
                () -> controller.add(sessionId,
                    new McpConfigController.AddRequest("bad-env", "node", null, Map.of("BAD=KEY", "v"))))
                .getStatusCode());
    }

    @Test
    void probeAndDiagnosticsProvideHumanFriendlyChineseErrorsAcrossPlatformsWithoutLeakingSecrets() throws IOException {
        // 1. 云元数据地址 SSRF 拦截
        writeUserConfig(Map.of("ssrf", Map.of("url", "http://169.254.169.254/latest/meta-data/")));
        McpConfigController.ProbeResponse ssrf = controller.probe(sessionId, "ssrf");
        assertFalse(ssrf.ok());
        assertTrue(ssrf.error().contains("云元数据"), ssrf.error());

        // 2. 真实本地 HTTP 401 服务（响应体故意回显敏感令牌）：probe 必须返回清晰中文 401 诊断且绝不泄露令牌或堆栈
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            byte[] body = "Unauthorized: invalid Bearer sk-leaked-from-remote-401".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            writeUserConfig(
                Map.of("auth-fail", Map.of("url", url, "headers", Map.of("Authorization", "Bearer top-secret-token"))));
            McpConfigController.ProbeResponse unauthorized = controller.probe(sessionId, "auth-fail");
            assertFalse(unauthorized.ok());
            assertTrue(unauthorized.error().contains("401") && unauthorized.error().contains("鉴权失败"),
                unauthorized.error());
            assertFalse(unauthorized.error().contains("sk-leaked-from-remote-401"));
            assertFalse(unauthorized.error().contains("top-secret-token"));
            assertFalse(unauthorized.error().contains("java.net."));
        } finally {
            server.stop(0);
        }

        // 3. 离线三平台 stdio PATH 预检（macOS/Linux 可执行权限与缺失命令、Windows PATHEXT 与 WindowsApps 占位）
        McpServerConfig missingNpx = new McpServerConfig("demo", "npx", List.of(), Map.of(), null);
        String macMissing =
            McpConnectivityDiagnostics.preflight(missingNpx, workspace, "Mac OS X", "", Map.of("PATH", ""));
        assertTrue(macMissing != null && macMissing.contains("无法启动") && macMissing.contains("Node.js"), macMissing);

        Path binDir = Files.createDirectories(dataRoot.resolve("win-bin"));
        Path npxCmd = binDir.resolve("npx.cmd");
        Files.writeString(npxCmd, "@echo off\r\n");
        String winFound = McpConnectivityDiagnostics.preflight(missingNpx, workspace, "Windows 11", "",
            Map.of("PATH", binDir.toString(), "PATHEXT", ".COM;.EXE;.BAT;.CMD"));
        assertEquals(null, winFound, "Windows PATHEXT 应正确识别 npx.cmd");

        Path storeDir = Files.createDirectories(dataRoot.resolve("WindowsApps"));
        Path pyStub = storeDir.resolve("python.exe");
        Files.write(pyStub, new byte[0]);
        McpServerConfig pyCfg = new McpServerConfig("py", "python", List.of(), Map.of(), null);
        // Windows 商店已安装 Python 的重解析点文件大小同样为 0，预检不误杀；真为空占位失败时由 humanizeError 给出明确指引
        assertEquals(null, McpConnectivityDiagnostics.preflight(pyCfg, workspace, "Windows 11", "",
            Map.of("PATH", storeDir.toString(), "PATHEXT", ".EXE")));
        String winStubErr = McpConnectivityDiagnostics.humanizeError(
            "Python was not found; run without arguments to install from the Microsoft Store", null, pyCfg);
        assertTrue(winStubErr.contains("Windows 应用商店"), winStubErr);

        // 4. 远端与本地错误精准分类且脱敏（防 stdio 误报远端错误、防含 tls 名称误报证书错、防 302 Location 泄密）
        McpServerConfig remoteCfg =
            McpServerConfig.remote("r", McpServerConfig.TRANSPORT_HTTP, "https://mcp.example.com/v1", Map.of(), null);
        String dns = McpConnectivityDiagnostics.humanizeError("java.net.UnknownHostException: mcp.example.com",
            new UnknownHostException("mcp.example.com"), remoteCfg);
        assertTrue(dns.contains("无法解析") && !dns.contains("UnknownHostException"), dns);

        String tls = McpConnectivityDiagnostics.humanizeError("PKIX path building failed",
            new SSLHandshakeException("PKIX path building failed"), remoteCfg);
        assertTrue(tls.contains("证书校验失败") && !tls.contains("SSLHandshakeException"), tls);

        String refused =
            McpConnectivityDiagnostics.humanizeError("无法连接远程 MCP 服务器 r：null", new ConnectException(), remoteCfg);
        assertTrue(refused.contains("目标主机拒绝连接") && !refused.contains("null"), refused);

        String timeout = McpConnectivityDiagnostics.humanizeError("request timed out",
            new SocketTimeoutException("Read timed out"), remoteCfg);
        assertTrue(timeout.contains("超时") && !timeout.contains("SocketTimeoutException"), timeout);

        String redirect = McpConnectivityDiagnostics.humanizeError(
            "远程 MCP 服务器返回重定向（HTTP 302 -> https://other.example.com/mcp?key=redir-secret&auth=my-auth），为避免泄露认证头已停止跟随",
            null, remoteCfg);
        assertFalse(redirect.contains("redir-secret"), redirect);
        assertFalse(redirect.contains("my-auth"), redirect);
        assertTrue(redirect.contains("重定向"), redirect);

        String oauth404 = McpConnectivityDiagnostics.humanizeError("MCP OAuth 令牌请求失败（HTTP 404）", null, remoteCfg);
        assertTrue(oauth404.contains("oauth.tokenUrl"), oauth404);

        McpServerConfig tlsNamedStdio = new McpServerConfig("tls-helper", "node", List.of(), Map.of(), null);
        String tlsNamedTimeout = McpConnectivityDiagnostics.humanizeError("启动 tls-helper 超时", null, tlsNamedStdio);
        assertTrue(tlsNamedTimeout.contains("超时") && !tlsNamedTimeout.contains("证书"), tlsNamedTimeout);

        String stdioHttp404 = McpConnectivityDiagnostics.humanizeError("上游业务接口返回 HTTP 404", null, tlsNamedStdio);
        assertFalse(stdioHttp404.contains("远程 MCP 端点"), stdioHttp404);
    }

    @Test
    void preflightRejectsNonExecutablePosixBinaryWhenFilesystemSupportsExecBit() throws IOException {
        Path nonExec = dataRoot.resolve("non-exec-mcp");
        Files.writeString(nonExec, "#!/bin/sh\n");
        nonExec.toFile().setExecutable(false);
        // Windows NTFS 上 File.setExecutable(false) 为 no-op 且 Files.isExecutable 恒为 true，仅在支持 POSIX 执行位的文件系统校验
        Assumptions.assumeFalse(Files.isExecutable(nonExec), "当前文件系统不支持取消文件可执行位（如 Windows NTFS）");
        McpServerConfig nonExecCfg = new McpServerConfig("perm", nonExec.toString(), List.of(), Map.of(), null);
        String linuxPerm = McpConnectivityDiagnostics.preflight(nonExecCfg, workspace, "Linux", "", Map.of("PATH", ""));
        assertTrue(linuxPerm != null && linuxPerm.contains("chmod +x"), linuxPerm);
    }

    @Test
    void globalRoutesSupportFullCrudImportProbeAndFallbackWithoutAnySession() throws Exception {
        // 使用完全空白的 SessionService（零会话）验证 /api/mcp/servers 全套契约
        McpConfigController zeroSessionController = new McpConfigController(new SessionService(),
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60000, false), mapper,
            providerOf(manager));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(zeroSessionController).build();

        // 1. GET /api/mcp/servers 返回默认工作区合并视图
        mvc.perform(get("/api/mcp/servers")).andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.name == 'from-workspace')].source").value("workspace"));

        // 2. POST /api/mcp/servers 新增用户级条目，同名工作区条目返回 409
        mvc.perform(post("/api/mcp/servers").contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"global-fs\",\"command\":\"npx\",\"args\":\"-y @scope/fs\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("global-fs"))
            .andExpect(jsonPath("$.source").value("user"));
        mvc.perform(post("/api/mcp/servers").contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"from-workspace\",\"command\":\"npx\"}")).andExpect(status().isConflict());

        // 3. POST /api/mcp/servers/import 批量导入用户级条目
        mvc.perform(post("/api/mcp/servers/import").contentType(MediaType.APPLICATION_JSON)
            .content("{\"config\":\"{\\\"imported-one\\\": {\\\"command\\\": \\\"node\\\"}}\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.imported[0]").value("imported-one"))
            .andExpect(jsonPath("$.overwritten").isEmpty());

        // 4. POST /api/mcp/servers/{name}/probe 探测失败返回 ok=false，不存在返回 404
        zeroSessionController
            .addGlobal(new McpConfigController.AddRequest("broken-cmd", "/definitely/not/here", null, null));
        mvc.perform(post("/api/mcp/servers/broken-cmd/probe")).andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(false)).andExpect(jsonPath("$.running").value(false));
        mvc.perform(post("/api/mcp/servers/no-such-server/probe")).andExpect(status().isNotFound());

        // 5. 若本机装有 Node.js，验证无会话路径真实拉起服务并列举工具
        Path node = findNode();
        if (node != null) {
            zeroSessionController.addGlobal(new McpConfigController.AddRequest("global-fake", node.toString(),
                mapper.writeValueAsString(List.of(fakeServerScript().toString())), null));
            mvc.perform(post("/api/mcp/servers/global-fake/probe")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.running").value(true))
                .andExpect(jsonPath("$.tools[0].name").value("echo"));
        }

        // 6. DELETE /api/mcp/servers/{name} 删除用户级条目并撤销默认工作区上的信任
        manager.trustStore().trust(workspace, "global-fs",
            McpTrustStore.hash(manager.servers(workspace).get("global-fs")));
        mvc.perform(delete("/api/mcp/servers/global-fs")).andExpect(status().isOk());
        assertTrue(manager.trustStore().record(workspace, "global-fs").isEmpty(), "无会话删除后也必须撤销信任");
        assertTrue(manager.servers(workspace).get("global-fs") == null);
        mvc.perform(delete("/api/mcp/servers/global-fs")).andExpect(status().isNotFound());
        mvc.perform(delete("/api/mcp/servers/from-workspace")).andExpect(status().isConflict());

        // 7. 会话级路由 100% 保持可用
        MockMvc sessionMvc = MockMvcBuilders.standaloneSetup(controller).build();
        sessionMvc.perform(get("/api/sessions/" + sessionId + "/mcp/servers")).andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.name == 'imported-one')].source").value("user"));

        // 8. agentProperties 缺失或工作区为空时安全回落到当前工作目录，不抛 NPE
        McpConfigController fallbackController =
            new McpConfigController(new SessionService(), null, mapper, providerOf(manager));
        List<McpConfigController.ServerPayload> fallbackView = fallbackController.globalServers();
        assertTrue(fallbackView.stream().anyMatch(item -> item.name().equals("imported-one")));
    }

    @Test
    void supportsRemoteOAuthUiConfigWithRedactionAndOriginScopedPreservation() throws IOException {
        var added = controller.add(sessionId,
            new McpConfigController.AddRequest("oauth-api", null, null, null, "http", "https://mcp.example.com/v1",
                Map.of("X-App", "pilot"), false, new McpConfigController.OAuthPayload(
                    "https://auth.example.com/token?api_key=tok-q", "cid-1", "sec-1", "mcp.read")));
        assertEquals("https://auth.example.com/token?api_key=***", added.oauth().tokenUrl());
        assertEquals("cid-1", added.oauth().clientId());
        assertEquals("***", added.oauth().clientSecret());
        assertEquals("mcp.read", added.oauth().scope());
        assertTrue(added.oauth().hasClientSecret());

        // 同源且 tokenUrl 同源时编辑 scope，回传 *** 必须还原原 clientSecret 与 tokenUrl 查询密钥
        var sameOrigin = controller.add(sessionId,
            new McpConfigController.AddRequest("oauth-api", null, null, null, "http", "https://mcp.example.com/v2",
                Map.of(), true, new McpConfigController.OAuthPayload("https://auth.example.com/token?api_key=***",
                    "cid-1", "***", "mcp.write")));
        assertTrue(sameOrigin.oauth().hasClientSecret());
        McpServerConfig saved = manager.servers(workspace).get("oauth-api");
        assertEquals("sec-1", saved.oauth().clientSecret());
        assertEquals("https://auth.example.com/token?api_key=tok-q", saved.oauth().tokenUrl());
        assertEquals("mcp.write", saved.oauth().scope());

        // 若改变 tokenUrl 域名即使仍传 ***，绝不能将旧 clientSecret 还原到新域
        controller.add(sessionId,
            new McpConfigController.AddRequest("oauth-api", null, null, null, "http", "https://mcp.example.com/v2",
                Map.of(), true,
                new McpConfigController.OAuthPayload("https://evil-auth.example/token", "cid-1", "***", "mcp.read")));
        assertEquals("***", manager.servers(workspace).get("oauth-api").oauth().clientSecret());

        // 诊断文本脱敏同时覆盖 oauth.clientSecret 与 oauth.tokenUrl
        McpServerConfig cfg = McpServerConfig.remote("diag", "http", "https://mcp.example.com/mcp", Map.of(), null,
            new McpServerConfig.OAuthConfig("https://auth.example.com/token?key=qsec", "cid", "raw-sec", ""));
        String scrubbed = McpSecretRedactor
            .scrubDiagnosticText("failed raw-sec calling https://auth.example.com/token?key=qsec", cfg);
        assertFalse(scrubbed.contains("raw-sec"), scrubbed);
        assertFalse(scrubbed.contains("qsec"), scrubbed);
    }

    @Test
    void validatesRemoteOAuthImportAndRejectsStdioOAuth() {
        ResponseStatusException stdioAdd = assertThrows(ResponseStatusException.class,
            () -> controller.add(sessionId,
                new McpConfigController.AddRequest("bad-stdio", "node", null, null, "stdio", null, null, false,
                    new McpConfigController.OAuthPayload("https://auth.example.com/token", "cid", "sec", ""))));
        assertEquals(HttpStatus.BAD_REQUEST, stdioAdd.getStatusCode());

        String badImport =
            "{\"mcpServers\":{\"cli-oauth\":{\"command\":\"node\",\"oauth\":{\"tokenUrl\":\"https://auth.example.com/token\",\"clientId\":\"cid\"}}}}";
        ResponseStatusException stdioImport = assertThrows(ResponseStatusException.class,
            () -> controller.importServers(sessionId, new McpConfigController.ImportRequest(badImport)));
        assertEquals(HttpStatus.BAD_REQUEST, stdioImport.getStatusCode());

        String okImport =
            "{\"mcpServers\":{\"remote-oauth\":{\"type\":\"http\",\"url\":\"https://mcp.example.com/mcp\",\"oauth\":{\"tokenUrl\":\"https://auth.example.com/token\",\"clientId\":\"cid-imp\",\"clientSecret\":\"sec-imp\",\"scope\":\"tools\"}}}}";
        var imported = controller.importServers(sessionId, new McpConfigController.ImportRequest(okImport));
        assertEquals(List.of("remote-oauth"), imported.imported());
        McpServerConfig loaded = manager.servers(workspace).get("remote-oauth");
        assertEquals("cid-imp", loaded.oauth().clientId());
        assertEquals("sec-imp", loaded.oauth().clientSecret());
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<McpManager> providerOf(McpManager manager) {
        ObjectProvider<McpManager> provider = Mockito.mock(ObjectProvider.class);
        lenient().when(provider.getIfAvailable()).thenReturn(manager);
        return provider;
    }
}
