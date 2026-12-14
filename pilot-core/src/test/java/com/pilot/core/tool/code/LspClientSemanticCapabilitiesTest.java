package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.JsonNode;

/**
 * LSP 3.17 协议合规性：workspace/configuration 必须按 items 等长回数组、支持 pull 诊断、
 * 写文件后补发生命周期通知，并暴露高阶语义动作与能力降级提示。
 */
class LspClientSemanticCapabilitiesTest {
    @TempDir
    Path workspace;

    private static Map<String, Object> range(int startLine, int startChar, int endLine, int endChar) {
        return Map.of("start", Map.of("line", startLine, "character", startChar),
            "end", Map.of("line", endLine, "character", endChar));
    }

    @Test
    void answersWorkspaceConfigurationWithOneEntryPerRequestedItem() throws Exception {
        MockLspServer server = new MockLspServer(Map.of()).start();
        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5))) {
            await(() -> server.configurationReply.get() != null);
            JsonNode reply = server.configurationReply.get();
            assertTrue(reply.isArray(), "workspace/configuration 必须回数组而不是裸 null：" + reply);
            assertEquals(2, reply.size(), "数组长度必须与 params.items 一致：" + reply);
            assertTrue(reply.get(0).isNull() && reply.get(1).isNull());
        }
        server.awaitExit();
    }

    @Test
    void pullsDiagnosticsWhenServerDeclaresDiagnosticProvider() throws Exception {
        MockLspServer server = new MockLspServer(
            Map.of("diagnosticProvider", Map.of("interFileDependencies", false, "workspaceDiagnostics", false)));
        server.resultsByMethod.put("textDocument/diagnostic", Map.of("kind", "full", "items",
            List.of(Map.of("range", range(0, 0, 0, 3), "message", "pull 诊断命中", "severity", 1))));
        server.start();
        Path file = Files.writeString(workspace.resolve("app.ts"), "let x = 1;\n");

        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5))) {
            assertTrue(client.supportsPullDiagnostics(), "diagnosticProvider 必须被识别为 pull 诊断能力");
            Optional<List<JsonNode>> diagnostics =
                client.diagnostics(file, "typescript", "let x = ;\n", Duration.ofMillis(2_000));
            assertTrue(diagnostics.isPresent(), "支持 pull 的服务器不应再空等 publishDiagnostics 超时");
            assertEquals(1, diagnostics.get().size());
            assertEquals("pull 诊断命中", diagnostics.get().getFirst().path("message").asString(""));
            assertTrue(server.methods.contains("textDocument/diagnostic"), server.methods.toString());
        }
        server.awaitExit();
    }

    @Test
    void keepsPushDiagnosticsForServersWithoutDiagnosticProvider() throws Exception {
        MockLspServer server = new MockLspServer(Map.of()).start();
        Path file = Files.writeString(workspace.resolve("app.ts"), "let x = 1;\n");
        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5))) {
            assertFalse(client.supportsPullDiagnostics());
            Optional<List<JsonNode>> diagnostics =
                client.diagnostics(file, "typescript", "let x = ;\n", Duration.ofMillis(50));
            assertTrue(diagnostics.isEmpty(), "没有 push 也没有 pull 能力时应明确返回 empty");
            assertFalse(server.methods.contains("textDocument/diagnostic"), server.methods.toString());
        }
        server.awaitExit();
    }

    @Test
    void notifiesDidSaveAndWatchedFileChangesAfterToolWrites() throws Exception {
        MockLspServer server = new MockLspServer(Map.of()).start();
        Path file = Files.writeString(workspace.resolve("app.ts"), "export const x = 1;\n");
        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5))) {
            client.syncDocument(file, "typescript");
            client.didChangeWatchedFiles(file);
            client.didSave(file, "export const x = 2;\n");
            await(() -> server.methods.contains("textDocument/didSave")
                && server.methods.contains("workspace/didChangeWatchedFiles"));
        }
        server.awaitExit();
        assertTrue(server.methods.contains("workspace/didChangeWatchedFiles"), server.methods.toString());
    }

    @Test
    void lspToolExposesSemanticActionsForCapableServer() throws Exception {
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("implementationProvider", Map.of());
        capabilities.put("typeDefinitionProvider", true);
        capabilities.put("callHierarchyProvider", Map.of());
        capabilities.put("workspaceSymbolProvider", true);
        MockLspServer server = new MockLspServer(capabilities);
        Path file = Files.writeString(workspace.resolve("app.ts"), "export function render() {}\n");
        String uri = file.toUri().toString();
        server.resultsByMethod.put("textDocument/implementation",
            List.of(Map.of("uri", uri, "range", range(3, 4, 3, 10))));
        server.resultsByMethod.put("textDocument/typeDefinition",
            List.of(Map.of("uri", uri, "range", range(1, 0, 1, 12))));
        server.resultsByMethod.put("workspace/symbol",
            List.of(Map.of("name", "Widget", "kind", 5, "location", Map.of("uri", uri, "range", range(2, 0, 2, 6)))));
        Map<String, Object> prepared = Map.of("name", "render", "kind", 12, "uri", uri,
            "range", range(0, 0, 0, 27), "selectionRange", range(0, 16, 0, 22));
        server.resultsByMethod.put("textDocument/prepareCallHierarchy", List.of(prepared));
        server.resultsByMethod.put("callHierarchy/incomingCalls", List.of(Map.of("from",
            Map.of("name", "caller", "kind", 12, "uri", uri, "range", range(1, 0, 1, 9), "selectionRange",
                range(1, 0, 1, 9)),
            "fromRanges", List.of(range(1, 0, 1, 5)))));
        server.resultsByMethod.put("callHierarchy/outgoingCalls", List.of(Map.of("to",
            Map.of("name", "callee", "kind", 12, "uri", uri, "range", range(2, 0, 2, 9), "selectionRange",
                range(2, 0, 2, 9)),
            "fromRanges", List.of(range(2, 0, 2, 5)))));
        server.start();

        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5));
            LspManager manager = new LspManager(workspace, lang -> List.of("mock-lsp"), Duration.ofSeconds(5))) {
            manager.registerClientForTest("typescript", client);
            LspTool tool = new LspTool(new PathValidator(workspace), manager);

            String implementation =
                tool.execute(Map.of("action", "implementation", "path", "app.ts", "line", 4, "character", 5));
            assertTrue(implementation.contains("实现位置") && implementation.contains("app.ts"), implementation);

            String typeDefinition =
                tool.execute(Map.of("action", "type_definition", "path", "app.ts", "line", 2, "character", 1));
            assertTrue(typeDefinition.contains("类型定义位置") && typeDefinition.contains("app.ts"), typeDefinition);

            String symbols = tool.execute(Map.of("action", "workspace_symbols", "path", "app.ts", "query", "Widget"));
            assertTrue(symbols.contains("Widget") && symbols.contains("app.ts"), symbols);

            String hierarchy =
                tool.execute(Map.of("action", "call_hierarchy", "path", "app.ts", "line", 1, "character", 17));
            assertTrue(hierarchy.contains("render"), hierarchy);
            assertTrue(hierarchy.contains("caller"), hierarchy);
            assertTrue(hierarchy.contains("callee"), hierarchy);
            assertTrue(hierarchy.contains("被调用（incoming）") && hierarchy.contains("调用了（outgoing）"), hierarchy);
        }
        server.awaitExit();
    }

    @Test
    void managerNotifiesOnlyAlreadyRunningServers() throws Exception {
        MockLspServer server = new MockLspServer(Map.of()).start();
        Path file = Files.writeString(workspace.resolve("app.ts"), "export const x = 1;\n");

        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5));
            LspManager manager = new LspManager(workspace, lang -> List.of("mock-lsp"), Duration.ofSeconds(5))) {
            manager.notifyFileChanged(file);
            assertFalse(server.methods.contains("textDocument/didSave"), "没有活跃服务器时不能冷启动：" + server.methods);

            manager.registerClientForTest("typescript", client);
            client.syncDocument(file, "typescript");
            manager.notifyFileChanged(file);
            await(() -> server.methods.contains("textDocument/didSave")
                && server.methods.contains("workspace/didChangeWatchedFiles"));
        }
        server.awaitExit();
    }

    @Test
    void lspToolDegradesClearlyWhenServerLacksSemanticCapabilities() throws Exception {
        MockLspServer server = new MockLspServer(Map.of()).start();
        Files.writeString(workspace.resolve("app.ts"), "export function render() {}\n");

        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5));
            LspManager manager = new LspManager(workspace, lang -> List.of("mock-lsp"), Duration.ofSeconds(5))) {
            manager.registerClientForTest("typescript", client);
            LspTool tool = new LspTool(new PathValidator(workspace), manager);

            assertDegraded(
                tool.execute(Map.of("action", "implementation", "path", "app.ts", "line", 3, "character", 16)),
                "implementationProvider");
            assertDegraded(
                tool.execute(Map.of("action", "type_definition", "path", "app.ts", "line", 3, "character", 16)),
                "typeDefinitionProvider");
            assertDegraded(tool.execute(Map.of("action", "workspace_symbols", "path", "app.ts", "query", "Widget")),
                "workspaceSymbolProvider");
            assertDegraded(
                tool.execute(Map.of("action", "call_hierarchy", "path", "app.ts", "line", 3, "character", 16)),
                "callHierarchyProvider");
        }
        server.awaitExit();
    }

    @Test
    void managerSavesOnlyOpenDocumentsAndReportsDeletion() throws Exception {
        MockLspServer server = new MockLspServer(Map.of()).start();
        Path file = Files.writeString(workspace.resolve("app.ts"), "export const x = 1;\n");

        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5));
            LspManager manager = new LspManager(workspace, lang -> List.of("mock-lsp"), Duration.ofSeconds(5))) {
            manager.registerClientForTest("typescript", client);

            // 未打开过的文件只报 watched change，不能发 didSave
            manager.notifyFileChanged(file);
            await(() -> server.methods.contains("workspace/didChangeWatchedFiles"));
            assertFalse(server.methods.contains("textDocument/didSave"), server.methods.toString());
            assertEquals(2, server.watchedTypes.getLast(), "存在的文件应按 Changed(2) 上报");

            // 已打开文档：先把磁盘内容 didChange 进去，再 didSave
            client.syncDocument(file, "typescript");
            Files.writeString(file, "export const x = 2;\n");
            manager.notifyFileChanged(file);
            await(() -> server.methods.contains("textDocument/didSave"));
            int changeIdx = server.methods.indexOf("textDocument/didChange");
            int saveIdx = server.methods.indexOf("textDocument/didSave");
            assertTrue(changeIdx >= 0 && saveIdx > changeIdx, "顺序必须是 didChange -> didSave：" + server.methods);

            // 删除：didClose + Deleted(3)
            Files.delete(file);
            manager.notifyFileChanged(file);
            await(() -> server.methods.contains("textDocument/didClose") && server.watchedTypes.size() >= 3);
            assertEquals(3, server.watchedTypes.getLast(), "删除文件必须按 Deleted(3) 上报");
        }
        server.awaitExit();
    }

    @Test
    void pullFullReportIsCachedAndUnchangedKeepsIt() throws Exception {
        MockLspServer server = new MockLspServer(
            Map.of("diagnosticProvider", Map.of("interFileDependencies", false, "workspaceDiagnostics", false)));
        server.resultsByMethod.put("textDocument/diagnostic", Map.of("kind", "full", "resultId", "r1", "items",
            List.of(Map.of("range", range(0, 0, 0, 3), "message", "缓存诊断", "severity", 1))));
        server.start();
        Path file = Files.writeString(workspace.resolve("app.ts"), "let x = 1;\n");

        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5))) {
            Optional<List<JsonNode>> first =
                client.diagnostics(file, "typescript", null, Duration.ofMillis(1_000));
            assertTrue(first.isPresent(), "full 报告必须被返回");
            assertEquals(1, client.cachedDiagnostics(file).size(), "pull 结果必须写回缓存，否则 codeActions 拿不到诊断");

            server.resultsByMethod.put("textDocument/diagnostic",
                Map.of("kind", "unchanged", "resultId", "r1"));
            Optional<List<JsonNode>> second =
                client.diagnostics(file, "typescript", null, Duration.ofMillis(1_000));
            assertTrue(second.isPresent(), "unchanged 不能退化成空列表");
            assertEquals(1, second.get().size());
            assertEquals("r1", server.diagnosticRequests.getLast().path("previousResultId").asString(""),
                "第二次 pull 必须带上 previousResultId");
        }
        server.awaitExit();
    }

    @Test
    void pullUnchangedWithoutCacheReturnsEmptyInsteadOfFakeCleanResult() throws Exception {
        MockLspServer server = new MockLspServer(
            Map.of("diagnosticProvider", Map.of("interFileDependencies", false, "workspaceDiagnostics", false)));
        server.resultsByMethod.put("textDocument/diagnostic", Map.of("kind", "unchanged", "resultId", "r1"));
        server.start();
        Path file = Files.writeString(workspace.resolve("app.ts"), "let x = 1;\n");

        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5))) {
            assertTrue(client.diagnostics(file, "typescript", null, Duration.ofMillis(500)).isEmpty(),
                "没有缓存时 unchanged 只能返回 empty，不能伪造空诊断");
        }
        server.awaitExit();
    }

    @Test
    void pullMethodNotFoundFallsBackToPushWaitWithoutFailing() throws Exception {
        MockLspServer server = new MockLspServer(
            Map.of("diagnosticProvider", Map.of("interFileDependencies", false, "workspaceDiagnostics", false)));
        server.errorsByMethod.put("textDocument/diagnostic",
            Map.of("code", -32601, "message", "method not found"));
        server.start();
        Path file = Files.writeString(workspace.resolve("app.ts"), "let x = 1;\n");

        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5))) {
            assertTrue(client.diagnostics(file, "typescript", null, Duration.ofMillis(50)).isEmpty());
            assertEquals(1, countMethod(server.methods, "textDocument/diagnostic"));
            // 已标记 pull 不可用：同一连接内不再重复尝试
            assertTrue(client.diagnostics(file, "typescript", null, Duration.ofMillis(50)).isEmpty());
            assertEquals(1, countMethod(server.methods, "textDocument/diagnostic"), server.methods.toString());
        }
        server.awaitExit();
    }

    @Test
    void pullHonoursTheCallerWaitBudget() throws Exception {
        MockLspServer server = new MockLspServer(
            Map.of("diagnosticProvider", Map.of("interFileDependencies", false, "workspaceDiagnostics", false)));
        server.delaysByMethod.put("textDocument/diagnostic", 900L);
        server.resultsByMethod.put("textDocument/diagnostic", Map.of("kind", "full", "items", List.of()));
        server.start();
        Path file = Files.writeString(workspace.resolve("app.ts"), "let x = 1;\n");

        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5))) {
            long started = System.nanoTime();
            Optional<List<JsonNode>> result =
                client.diagnostics(file, "typescript", null, Duration.ofMillis(120));
            long elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            assertTrue(result.isEmpty(), "预算内没返回就必须返回 empty");
            assertTrue(elapsedMs < 700, "Pull 必须遵守 waitBudget 而不是硬等默认 10s，实际 " + elapsedMs + "ms");
        }
        server.awaitExit();
    }

    @Test
    void workspaceSymbolsWithoutRangeAndHierarchyDirectionAreHandled() throws Exception {
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("callHierarchyProvider", Map.of());
        capabilities.put("workspaceSymbolProvider", true);
        MockLspServer server = new MockLspServer(capabilities);
        Path file = Files.writeString(workspace.resolve("app.ts"), "export function render() {}\n");
        String uri = file.toUri().toString();
        server.resultsByMethod.put("workspace/symbol",
            List.of(Map.of("name", "Widget", "kind", 5, "location", Map.of("uri", uri))));
        Map<String, Object> prepared = Map.of("name", "render", "kind", 12, "uri", uri, "range", range(0, 0, 0, 27));
        server.resultsByMethod.put("textDocument/prepareCallHierarchy", List.of(prepared));
        server.resultsByMethod.put("callHierarchy/incomingCalls", List.of(Map.of("from", Map.of("name", "caller",
            "kind", 12, "uri", uri, "range", range(1, 0, 1, 9)), "fromRanges", List.of())));
        server.errorsByMethod.put("callHierarchy/outgoingCalls",
            Map.of("code", -32601, "message", "no outgoing support"));
        server.start();

        try (LspClient client =
            LspClient.connectStreams(workspace, server.clientIn, server.clientToServer, Duration.ofSeconds(5));
            LspManager manager = new LspManager(workspace, lang -> List.of("mock-lsp"), Duration.ofSeconds(5))) {
            manager.registerClientForTest("typescript", client);
            LspTool tool = new LspTool(new PathValidator(workspace), manager);

            String symbols = tool.execute(Map.of("action", "workspace_symbols", "path", "app.ts", "query", "Widget"));
            assertTrue(symbols.contains("Widget") && symbols.contains("app.ts"), symbols);
            assertFalse(symbols.contains(":1:1"), "没有 range 的 WorkspaceSymbol 不能伪造 1:1：" + symbols);

            String incomingOnly = tool.execute(
                Map.of("action", "call_hierarchy", "path", "app.ts", "line", 1, "character", 17, "direction",
                    "incoming"));
            assertTrue(incomingOnly.contains("caller"), incomingOnly);
            assertFalse(incomingOnly.contains("调用了（outgoing）"), incomingOnly);

            String both = tool.execute(Map.of("action", "call_hierarchy", "path", "app.ts", "line", 1, "character", 17));
            assertTrue(both.contains("caller"), "单侧报错不能吞掉另一侧：" + both);
            assertTrue(both.contains("查询失败"), "outgoing 失败要明确标注：" + both);
        }
        server.awaitExit();
    }

    private static long countMethod(List<String> methods, String method) {
        return methods.stream().filter(method::equals).count();
    }

    private static void assertDegraded(String output, String capability) {
        assertTrue(output.startsWith("ERROR:"), output);
        assertTrue(output.contains(capability), output);
        assertTrue(output.contains("code_symbol"), "降级提示要给出替代方案：" + output);
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待 mock LSP 服务器时被中断", interrupted);
            }
        }
        throw new IllegalStateException("等待 mock LSP 服务器超时");
    }

    /** 最小 JSON-RPC 服务端：应答 initialize/自定义方法，并主动发一次 workspace/configuration 请求。 */
    private static final class MockLspServer {
        private final PipedOutputStream clientToServer = new PipedOutputStream();
        private final PipedInputStream serverIn;
        private final PipedOutputStream serverToClient = new PipedOutputStream();
        private final PipedInputStream clientIn;
        private final Map<String, Object> capabilities;
        private final Map<String, Object> resultsByMethod = new ConcurrentHashMap<>();
        private final Map<String, Map<String, Object>> errorsByMethod = new ConcurrentHashMap<>();
        private final Map<String, Long> delaysByMethod = new ConcurrentHashMap<>();
        private final List<String> methods = new CopyOnWriteArrayList<>();
        private final List<Integer> watchedTypes = new CopyOnWriteArrayList<>();
        private final List<JsonNode> diagnosticRequests = new CopyOnWriteArrayList<>();
        private final AtomicReference<JsonNode> configurationReply = new AtomicReference<>();
        private Thread thread;

        MockLspServer(Map<String, Object> capabilities) throws IOException {
            this.serverIn = new PipedInputStream(clientToServer, 64 * 1024);
            this.clientIn = new PipedInputStream(serverToClient, 64 * 1024);
            this.capabilities = capabilities;
        }

        MockLspServer start() {
            thread = Thread.ofVirtual().name("mock-lsp-protocol").start(this::serve);
            return this;
        }

        void awaitExit() throws InterruptedException {
            thread.join(5_000);
            assertFalse(thread.isAlive(), "mock LSP 服务器未在客户端退出后结束");
        }

        private void serve() {
            try (BufferedInputStream in = new BufferedInputStream(serverIn)) {
                boolean configurationSent = false;
                while (true) {
                    JsonNode frame = LspClientTest.readFrame(in);
                    if (frame == null) {
                        return;
                    }
                    String method = frame.path("method").asString("");
                    if (method.isEmpty()) {
                        if (frame.path("id").asInt(-1) == 900) {
                            configurationReply.set(frame.get("result"));
                        }
                        continue;
                    }
                    methods.add(method);
                    if ("workspace/didChangeWatchedFiles".equals(method)) {
                        JsonNode changes = frame.path("params").path("changes");
                        if (changes.isArray()) {
                            for (JsonNode change : changes) {
                                watchedTypes.add(change.path("type").asInt(-1));
                            }
                        }
                    }
                    if ("textDocument/diagnostic".equals(method)) {
                        diagnosticRequests.add(frame.path("params"));
                    }
                    Long delay = delaysByMethod.get(method);
                    if (delay != null) {
                        Thread.sleep(delay);
                    }
                    if ("initialize".equals(method)) {
                        LspClientTest.writeFrame(serverToClient, Map.of("jsonrpc", "2.0",
                            "id", frame.get("id").asInt(), "result", Map.of("capabilities", capabilities)));
                    } else if ("initialized".equals(method) && !configurationSent) {
                        configurationSent = true;
                        LspClientTest.writeFrame(serverToClient,
                            Map.of("jsonrpc", "2.0", "id", 900, "method", "workspace/configuration", "params",
                                Map.of("items", List.of(Map.of("section", "typescript"), Map.of("section", "python")))));
                    } else if ("exit".equals(method)) {
                        return;
                    } else if (frame.has("id")) {
                        Map<String, Object> error = errorsByMethod.get(method);
                        if (error != null) {
                            LspClientTest.writeFrame(serverToClient,
                                Map.of("jsonrpc", "2.0", "id", frame.get("id").asInt(), "error", error));
                        } else {
                            Object result = "shutdown".equals(method) ? Map.of()
                                : resultsByMethod.getOrDefault(method, Map.of());
                            LspClientTest.writeFrame(serverToClient,
                                Map.of("jsonrpc", "2.0", "id", frame.get("id").asInt(), "result", result));
                        }
                    }
                }
            } catch (IOException | InterruptedException error) {
                if (error instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                methods.add("server-closed:" + error.getMessage());
            }
        }
    }
}
