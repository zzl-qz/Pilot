package com.pilot.server.acp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.util.HostOs;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class AcpAgentExecutionTest {
    private static final ObjectMapper MAPPER = AcpProtocol.createMapper();

    @Test
    void executesRealAgentLoopToolCallsStreamsUpdatesAndMaintainsSessionHistory(@TempDir Path workspace)
        throws Exception {
        AtomicInteger callCount = new AtomicInteger();
        List<List<Message>> observedConversations = new ArrayList<>();
        ModelClient modelClient = new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return chat(messages, tools, chunk -> {
                }, reasoning -> {
                });
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text,
                Consumer<String> reasoning) {
                observedConversations.add(List.copyOf(messages));
                int step = callCount.incrementAndGet();
                if (step == 1) {
                    return new ModelResponse("",
                        List.of(new ToolCall("call-create-1", "create_file",
                            Map.of("path", "note.txt", "content", "hello from acp\n"))),
                        null, ModelResponse.FinishReason.TOOL_CALLS);
                }
                if (step == 2) {
                    text.accept("已创建 ");
                    text.accept("note.txt");
                    return new ModelResponse("已创建 note.txt", List.of());
                }
                text.accept("第二轮已记住上文");
                return new ModelResponse("第二轮已记住上文", List.of());
            }
        };

        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        try (AcpAgentPromptExecutor executor =
            new AcpAgentPromptExecutor(modelClient, new PrintStream(errBuf, true, StandardCharsets.UTF_8))) {
            AcpSessionBridge bridge =
                AcpSessionBridge.local(new PrintStream(errBuf, true, StandardCharsets.UTF_8), executor);
            List<JsonNode> output = runStdioSession(workspace, bridge, List.of(
                Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of("protocolVersion", 1)),
                Map.of("jsonrpc", "2.0", "id", 2, "method", "session/new", "params",
                    Map.of("cwd", workspace.toString())),
                Map.of("jsonrpc", "2.0", "id", 3, "method", "session/prompt", "params",
                    Map.of("sessionId", "$SESSION", "prompt", List.of(Map.of("type", "text", "text", "请创建 note.txt")))),
                Map.of("jsonrpc", "2.0", "id", 4, "method", "session/prompt", "params",
                    Map.of("sessionId", "$SESSION", "prompt", List.of(Map.of("type", "text", "text", "继续第二轮"))))),
                errBuf);

            assertEquals("hello from acp\n", Files.readString(workspace.resolve("note.txt")));

            List<JsonNode> updates =
                output.stream().filter(n -> "session/update".equals(n.path("method").asText())).toList();
            assertTrue(updates.stream()
                .anyMatch(n -> "tool_call".equals(n.path("params").path("update").path("sessionUpdate").asText())
                    && "edit".equals(n.path("params").path("update").path("kind").asText())
                    && "in_progress".equals(n.path("params").path("update").path("status").asText())));
            assertTrue(updates.stream()
                .anyMatch(n -> "tool_call_update".equals(n.path("params").path("update").path("sessionUpdate").asText())
                    && "completed".equals(n.path("params").path("update").path("status").asText())));

            String streamedText = updates.stream()
                .filter(
                    n -> "agent_message_chunk".equals(n.path("params").path("update").path("sessionUpdate").asText()))
                .map(n -> n.path("params").path("update").path("content").path("text").asText())
                .reduce("", String::concat);
            assertTrue(streamedText.contains("已创建 note.txt"), () -> "actual streamed=" + streamedText);
            assertTrue(streamedText.contains("第二轮已记住上文"), () -> "actual streamed=" + streamedText);

            assertEquals(3, observedConversations.size());
            assertTrue(observedConversations.get(2).stream()
                .anyMatch(m -> "assistant".equals(m.role()) && m.content().contains("已创建 note.txt")));
            assertTrue(output.stream().filter(n -> n.has("id") && n.get("id").asInt() == 3)
                .anyMatch(n -> "end_turn".equals(n.path("result").path("stopReason").asText())));
            assertTrue(output.stream().filter(n -> n.has("id") && n.get("id").asInt() == 4)
                .anyMatch(n -> "end_turn".equals(n.path("result").path("stopReason").asText())));
        }
    }

    @Test
    void permissionAskBridgesBidirectionalRequestPermissionAllowAlwaysAndReject(@TempDir Path workspace)
        throws Exception {
        AtomicInteger callCount = new AtomicInteger();
        ModelClient modelClient = (messages, tools) -> {
            int step = callCount.incrementAndGet();
            return switch (step) {
                case 1 -> new ModelResponse("",
                    List.of(new ToolCall("perm-1", "create_file", Map.of("path", "a.txt", "content", "alpha"))), null,
                    ModelResponse.FinishReason.TOOL_CALLS);
                case 2 -> new ModelResponse("",
                    List.of(new ToolCall("perm-2", "create_file", Map.of("path", "b.txt", "content", "beta"))), null,
                    ModelResponse.FinishReason.TOOL_CALLS);
                case 3 -> new ModelResponse("", List.of(new ToolCall("perm-3", "delete_file", Map.of("path", "a.txt"))),
                    null, ModelResponse.FinishReason.TOOL_CALLS);
                default -> new ModelResponse("权限处理完成", List.of());
            };
        };

        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream err = new PrintStream(errBuf, true, StandardCharsets.UTF_8);
        try (WorkspaceToolFactory toolFactory = createToolFactory(workspace, PermissionMode.ASK);
            AcpAgentPromptExecutor executor =
                new AcpAgentPromptExecutor(modelClient, toolFactory, PermissionMode.ASK, false, err);
            AcpSessionBridge bridge = AcpSessionBridge.local(err, executor);
            AcpServer server = new AcpServer(workspace, bridge, err, 5_000L); StdioPipe io = new StdioPipe(server)) {

            send(io.clientOut,
                Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of("protocolVersion", 1)));
            assertNotNull(readFrame(io.clientIn));

            send(io.clientOut, Map.of("jsonrpc", "2.0", "id", 2, "method", "session/new", "params",
                Map.of("cwd", workspace.toString())));
            String sessionId = readFrame(io.clientIn).path("result").path("sessionId").asText();

            send(io.clientOut, Map.of("jsonrpc", "2.0", "id", 3, "method", "session/prompt", "params",
                Map.of("sessionId", sessionId, "prompt", List.of(Map.of("type", "text", "text", "执行受控写入")))));

            List<String> permissionTools = new ArrayList<>();
            List<JsonNode> frames = new ArrayList<>();
            JsonNode promptResponse = null;
            while (promptResponse == null) {
                JsonNode msg = readFrame(io.clientIn);
                assertNotNull(msg);
                frames.add(msg);
                if ("session/request_permission".equals(msg.path("method").asText())) {
                    String title = msg.path("params").path("toolCall").path("title").asText();
                    permissionTools.add(title);
                    String optionId = permissionTools.size() == 1 ? "allow_always" : "reject_once";
                    send(io.clientOut, Map.of("jsonrpc", "2.0", "id", msg.get("id"), "result",
                        Map.of("outcome", Map.of("outcome", "selected", "optionId", optionId))));
                } else if (msg.has("id") && msg.get("id").asInt() == 3) {
                    promptResponse = msg;
                }
            }

            assertEquals("end_turn", promptResponse.path("result").path("stopReason").asText());
            assertEquals(2, permissionTools.size(), () -> "Expected 2 permission prompts, got: " + permissionTools);
            assertTrue(permissionTools.get(0).contains("create_file"));
            assertTrue(permissionTools.get(1).contains("delete_file"));
            assertTrue(Files.exists(workspace.resolve("a.txt")));
            assertTrue(Files.exists(workspace.resolve("b.txt")));
            assertTrue(frames.stream()
                .anyMatch(n -> "tool_call_update".equals(n.path("params").path("update").path("sessionUpdate").asText())
                    && "failed".equals(n.path("params").path("update").path("status").asText())));

            send(io.clientOut, Map.of("jsonrpc", "2.0", "id", 4, "method", "shutdown"));
            assertNotNull(readFrame(io.clientIn));
            io.finish();
        }
    }

    @Test
    void sessionCancelInterruptsInFlightAgentLoopPrompt(@TempDir Path workspace) throws Exception {
        CountDownLatch permissionArrived = new CountDownLatch(1);
        ModelClient modelClient = (messages, tools) -> new ModelResponse("",
            List.of(new ToolCall("cancel-1", "create_file", Map.of("path", "never.txt", "content", "nope"))), null,
            ModelResponse.FinishReason.TOOL_CALLS);

        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream err = new PrintStream(errBuf, true, StandardCharsets.UTF_8);
        try (WorkspaceToolFactory toolFactory = createToolFactory(workspace, PermissionMode.ASK);
            AcpAgentPromptExecutor executor =
                new AcpAgentPromptExecutor(modelClient, toolFactory, PermissionMode.ASK, false, err);
            AcpSessionBridge bridge = AcpSessionBridge.local(err, executor);
            AcpServer server = new AcpServer(workspace, bridge, err, 5_000L); StdioPipe io = new StdioPipe(server)) {

            send(io.clientOut,
                Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of("protocolVersion", 1)));
            assertNotNull(readFrame(io.clientIn));
            send(io.clientOut, Map.of("jsonrpc", "2.0", "id", 2, "method", "session/new", "params",
                Map.of("cwd", workspace.toString())));
            String sessionId = readFrame(io.clientIn).path("result").path("sessionId").asText();

            send(io.clientOut, Map.of("jsonrpc", "2.0", "id", 3, "method", "session/prompt", "params",
                Map.of("sessionId", sessionId, "prompt", List.of(Map.of("type", "text", "text", "取消测试")))));

            JsonNode promptResponse = null;
            while (promptResponse == null) {
                JsonNode msg = readFrame(io.clientIn);
                assertNotNull(msg);
                if ("session/request_permission".equals(msg.path("method").asText())) {
                    permissionArrived.countDown();
                    send(io.clientOut,
                        Map.of("jsonrpc", "2.0", "method", "session/cancel", "params", Map.of("sessionId", sessionId)));
                } else if (msg.has("id") && msg.get("id").asInt() == 3) {
                    promptResponse = msg;
                }
            }

            assertTrue(permissionArrived.await(2, TimeUnit.SECONDS));
            assertEquals(AcpSessionBridge.STOP_CANCELLED, promptResponse.path("result").path("stopReason").asText());
            assertFalse(Files.exists(workspace.resolve("never.txt")));

            io.finish();
        }
    }

    @Test
    void acpCliWiresRealExecutorFromCliAndMockHttpServerAndPreservesStubFallback(@TempDir Path workspace)
        throws Exception {
        AtomicReference<String> seenModel = new AtomicReference<>();
        HttpServer mockLlm = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mockLlm.createContext("/v1/chat/completions", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            JsonNode reqJson = MAPPER.readTree(reqBytes);
            seenModel.set(reqJson.path("model").asText());
            String sse =
                """
                    data: {"id":"cmpl-1","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":"mock-"}}]}

                    data: {"id":"cmpl-1","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"http-ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":4,"completion_tokens":3,"total_tokens":7}}

                    data: [DONE]

                    """;
            byte[] payload = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        mockLlm.start();
        try {
            String endpoint = "http://127.0.0.1:" + mockLlm.getAddress().getPort() + "/v1/chat/completions";

            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            List<JsonNode> realFrames =
                runCliSession(
                    new String[] {"acp", "--workspace", workspace.toString(), "--endpoint", endpoint, "--model",
                        "gpt-test", "--protocol", "chat-completions"},
                    workspace, Map.of("PILOT_STORE", "memory"), errBuf);
            assertEquals("", errBuf.toString(StandardCharsets.UTF_8));
            assertEquals("gpt-test", seenModel.get());

            String streamed = realFrames.stream()
                .filter(
                    n -> "agent_message_chunk".equals(n.path("params").path("update").path("sessionUpdate").asText()))
                .map(n -> n.path("params").path("update").path("content").path("text").asText())
                .reduce("", String::concat);
            assertTrue(streamed.contains("mock-http-ok"), () -> "streamed=" + streamed);
            assertTrue(realFrames.stream().filter(n -> n.has("id") && n.get("id").asInt() == 3)
                .anyMatch(n -> "end_turn".equals(n.path("result").path("stopReason").asText())));

            ByteArrayOutputStream stubErr = new ByteArrayOutputStream();
            List<JsonNode> stubFrames = runCliSession(new String[] {"--acp", "--workspace", workspace.toString()},
                workspace, Map.of("PILOT_STORE", "memory"), stubErr);
            assertEquals("", stubErr.toString(StandardCharsets.UTF_8));
            assertTrue(stubFrames.stream()
                .filter(
                    n -> "agent_message_chunk".equals(n.path("params").path("update").path("sessionUpdate").asText()))
                .map(n -> n.path("params").path("update").path("content").path("text").asText())
                .anyMatch(t -> t.contains("Pilot ACP session [") && t.contains("received prompt in")
                    && t.contains(": ping")));

            int badCode =
                AcpCli.run(new String[] {"acp", "--workspace", workspace.toString(), "--endpoint", "ftp://invalid"},
                    new ByteArrayInputStream(new byte[0]),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    Map.of("PILOT_STORE", "memory"));
            assertEquals(AcpCli.EXIT_INVALID_ARGS, badCode);
        } finally {
            mockLlm.stop(0);
        }
    }

    @Test
    void localBridgeTerminalEnforcesCommandPolicyEnvSanitizationAndSandbox(@TempDir Path workspace) throws Exception {
        Files.writeString(workspace.resolve(".env"), "SECRET=abc\n");
        AtomicBoolean sandboxFlag = new AtomicBoolean(false);
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        try (AcpSessionBridge bridge =
            AcpSessionBridge.local(new PrintStream(errBuf, true, StandardCharsets.UTF_8), null, sandboxFlag::get)) {

            assertThrows(AcpProtocol.RpcException.class, () -> bridge.createTerminal("s1", workspace,
                new AcpSessionBridge.TerminalCreateRequest("sudo", List.of("id"), null, Map.of(), 0)));
            assertThrows(AcpProtocol.RpcException.class, () -> bridge.createTerminal("s1", workspace,
                new AcpSessionBridge.TerminalCreateRequest("cat", List.of("../outside.txt"), null, Map.of(), 0)));
            assertThrows(AcpProtocol.RpcException.class, () -> bridge.createTerminal("s1", workspace,
                new AcpSessionBridge.TerminalCreateRequest("cat", List.of(".env"), null, Map.of(), 0)));
            assertThrows(AcpProtocol.RpcException.class,
                () -> bridge.createTerminal("s1", workspace, new AcpSessionBridge.TerminalCreateRequest("echo ok",
                    List.of(), null, Map.of("LD_PRELOAD", "/tmp/evil.so"), 0)));

            Map<String,
                String> sanitized = EnvironmentSanitizer.defaults()
                    .inherit(Map.of("PATH", "/usr/bin:/bin", "PILOT_SAFE_ENV", "ok", "DATABASE_URL",
                        "postgres://localhost/db", "OPENAI_API_KEY", "sk-secret", "LD_PRELOAD", "/tmp/evil.so",
                        "PILOT_DATA_DIR", "/tmp/.pilot"));
            assertFalse(sanitized.containsKey("OPENAI_API_KEY"));
            assertFalse(sanitized.containsKey("LD_PRELOAD"));
            assertFalse(sanitized.containsKey("PILOT_DATA_DIR"));
            assertEquals("postgres://localhost/db", sanitized.get("DATABASE_URL"));
            assertEquals("ok", sanitized.get("PILOT_SAFE_ENV"));
            assertEquals("/usr/bin:/bin", sanitized.get("PATH"));

            String echoCustomCmd = HostOs.isWindows() ? "echo %ACP_CUSTOM%" : "echo $ACP_CUSTOM";
            sandboxFlag.set(true);
            if (HostOs.isWindows() && !OsSandbox.windowsRunnerPresent()) {
                // Windows 未找到 pilot-sandbox.exe 时按 fail-closed 拒绝裸跑
                AcpProtocol.RpcException refused = assertThrows(AcpProtocol.RpcException.class,
                    () -> bridge.createTerminal("s1", workspace, new AcpSessionBridge.TerminalCreateRequest(
                        echoCustomCmd, List.of(), null, Map.of("ACP_CUSTOM", "sandbox-ready"), 0)));
                assertEquals(AcpProtocol.ERR_WORKSPACE_VIOLATION, refused.code());
                // 关闭沙箱覆写后验证跨平台自定义环境变量传递与退出码采集
                sandboxFlag.set(false);
            }
            String termId =
                bridge.createTerminal("s1", workspace, new AcpSessionBridge.TerminalCreateRequest(echoCustomCmd,
                    List.of(), null, Map.of("ACP_CUSTOM", "sandbox-ready"), 0));
            AcpSessionBridge.TerminalExitStatus exit = bridge.waitForTerminalExit("s1", termId, 5_000L);
            AcpSessionBridge.TerminalOutput output = bridge.terminalOutput("s1", termId);
            assertEquals(0, exit.exitCode());
            assertTrue(output.output().contains("sandbox-ready"), () -> output.output());
            bridge.releaseTerminal("s1", termId);
        }
    }

    @Test
    void cliOptionParsingAndConstructorChecksEnforceBoundaries(@TempDir Path workspace) {
        AcpCli.Options parsed = AcpCli.parseOptions(new String[] {"acp", "-C", workspace.toString(),
            "--model=gpt-test", "--endpoint", "http://127.0.0.1:8080/v1/chat/completions", "--api-key", "k1",
            "--protocol", "responses", "--permission-mode", "auto-edit"});
        assertEquals(workspace.toAbsolutePath().normalize(), parsed.getWorkspace());
        assertEquals("gpt-test", parsed.getModel());
        assertEquals("http://127.0.0.1:8080/v1/chat/completions", parsed.getEndpoint());
        assertEquals("k1", parsed.getApiKey());
        assertEquals("openai-responses", parsed.getProtocol());
        assertEquals(PermissionMode.AUTO_EDIT, parsed.getPermissionMode());
        assertFalse(parsed.isHelp());

        assertThrows(IllegalArgumentException.class, () -> AcpCli.parseOptions(new String[] {"acp", "--workspace"}));
        assertThrows(IllegalArgumentException.class, () -> AcpCli.normalizeProtocol("unknown-proto"));
        assertThrows(IllegalArgumentException.class, () -> AcpCli.parsePermissionMode("invalid-mode"));

        PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> new AcpServer(null, err));
        assertThrows(IllegalArgumentException.class, () -> new AcpServer(workspace, null, err));
        assertThrows(IllegalArgumentException.class, () -> new AcpAgentPromptExecutor(null, err));
        assertThrows(IllegalArgumentException.class,
            () -> AcpAgentPromptExecutor.fromSettings(null, null, workspace, PermissionMode.AUTO, err));
        assertEquals("read", AcpAgentPromptExecutor.toolKind("read_file"));
        assertEquals("edit", AcpAgentPromptExecutor.toolKind("create_file"));
        assertEquals("execute", AcpAgentPromptExecutor.toolKind("run_command"));
        assertEquals("fetch", AcpAgentPromptExecutor.toolKind("web_fetch"));
        assertEquals("other", AcpAgentPromptExecutor.toolKind("custom_tool"));
    }

    private static WorkspaceToolFactory createToolFactory(Path workspace, PermissionMode mode) {
        AgentProperties props = new AgentProperties(workspace.toString(), mode, 40, 3, 5, 300, 4, null, false);
        WebSearchProperties web = new WebSearchProperties(false, null, null, null);
        return new WorkspaceToolFactory(props, web, SnapshotSink.none(), MAPPER);
    }

    private static List<JsonNode> runCliSession(String[] args, Path workspace, Map<String, String> env,
        ByteArrayOutputStream errBuf) throws Exception {
        Pipe toServer = Pipe.open();
        Pipe fromServer = Pipe.open();
        try (OutputStream clientOut = Channels.newOutputStream(toServer.sink());
            InputStream serverIn = Channels.newInputStream(toServer.source());
            PrintStream serverOut =
                new PrintStream(Channels.newOutputStream(fromServer.sink()), true, StandardCharsets.UTF_8);
            BufferedInputStream reader = new BufferedInputStream(Channels.newInputStream(fromServer.source()))) {
            CompletableFuture<Integer> cliExit = CompletableFuture.supplyAsync(() -> {
                try {
                    return AcpCli.run(args, serverIn, serverOut, new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                        env);
                } finally {
                    serverOut.close();
                }
            });
            List<JsonNode> frames = new ArrayList<>();
            send(clientOut,
                Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of("protocolVersion", 1)));
            readUntilId(reader, 1, frames);
            send(clientOut, Map.of("jsonrpc", "2.0", "id", 2, "method", "session/new", "params",
                Map.of("cwd", workspace.toString())));
            JsonNode newResp = readUntilId(reader, 2, frames);
            String sessionId = newResp.path("result").path("sessionId").asText();
            send(clientOut, Map.of("jsonrpc", "2.0", "id", 3, "method", "session/prompt", "params",
                Map.of("sessionId", sessionId, "prompt", List.of(Map.of("type", "text", "text", "ping")))));
            readUntilId(reader, 3, frames);
            send(clientOut, Map.of("jsonrpc", "2.0", "id", 4, "method", "shutdown"));
            readUntilId(reader, 4, frames);
            clientOut.close();
            assertEquals(AcpCli.EXIT_OK, cliExit.get(5, TimeUnit.SECONDS));
            return frames;
        }
    }

    private static List<JsonNode> runStdioSession(Path workspace, AcpSessionBridge bridge,
        List<Map<String, Object>> requests, ByteArrayOutputStream errBuf) throws Exception {
        PrintStream err = new PrintStream(errBuf, true, StandardCharsets.UTF_8);
        try (AcpServer server = new AcpServer(workspace, bridge, err, 5_000L); StdioPipe io = new StdioPipe(server)) {
            List<JsonNode> responses = new ArrayList<>();
            String sessionId = "";
            for (Map<String, Object> req : requests) {
                Map<String, Object> outbound = replaceSessionId(req, sessionId);
                send(io.clientOut, outbound);
                int reqId = ((Number)outbound.get("id")).intValue();
                JsonNode frame = readUntilId(io.clientIn, reqId, responses);
                if ("session/new".equals(outbound.get("method"))) {
                    sessionId = frame.path("result").path("sessionId").asText();
                }
            }
            send(io.clientOut, Map.of("jsonrpc", "2.0", "id", 999, "method", "shutdown"));
            JsonNode shutdown = readFrame(io.clientIn);
            if (shutdown != null) {
                responses.add(shutdown);
            }
            io.finish();
            return responses;
        }
    }

    private static JsonNode readUntilId(BufferedInputStream reader, int expectedId, List<JsonNode> collected)
        throws IOException {
        while (true) {
            JsonNode frame = readFrame(reader);
            assertNotNull(frame, "Missing response for id=" + expectedId);
            collected.add(frame);
            if (frame.has("id") && frame.get("id").asInt() == expectedId) {
                return frame;
            }
        }
    }

    private static final class StdioPipe implements AutoCloseable {
        final OutputStream clientOut;
        final BufferedInputStream clientIn;
        private final InputStream serverIn;
        private final OutputStream serverOut;
        private final CompletableFuture<Void> serverTask;

        private StdioPipe(AcpServer server) throws IOException {
            Pipe toServer = Pipe.open();
            Pipe fromServer = Pipe.open();
            this.clientOut = Channels.newOutputStream(toServer.sink());
            this.serverIn = Channels.newInputStream(toServer.source());
            this.serverOut = Channels.newOutputStream(fromServer.sink());
            this.clientIn = new BufferedInputStream(Channels.newInputStream(fromServer.source()));
            this.serverTask = CompletableFuture.runAsync(() -> {
                try {
                    server.serve(serverIn, serverOut);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                } finally {
                    try {
                        serverOut.close();
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
            });
        }

        void finish() throws Exception {
            clientOut.close();
            serverTask.get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws IOException {
            clientOut.close();
            clientIn.close();
            serverIn.close();
            serverOut.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> replaceSessionId(Map<String, Object> req, String sessionId) {
        Object paramsObj = req.get("params");
        if (!(paramsObj instanceof Map<?, ?> rawParams) || !"$SESSION".equals(rawParams.get("sessionId"))) {
            return req;
        }
        Map<String, Object> updatedParams = new LinkedHashMap<>((Map<String, Object>)rawParams);
        updatedParams.put("sessionId", sessionId);
        Map<String, Object> copy = new LinkedHashMap<>(req);
        copy.put("params", updatedParams);
        return copy;
    }

    private static void send(OutputStream out, Object payload) throws IOException {
        AcpProtocol.writeMessage(out, MAPPER, payload, AcpProtocol.Framing.NDJSON);
    }

    private static JsonNode readFrame(BufferedInputStream in) throws IOException {
        AcpProtocol.Frame frame = AcpProtocol.readFrame(in);
        return frame == null ? null : AcpProtocol.parsePayload(MAPPER, frame.payload());
    }
}
