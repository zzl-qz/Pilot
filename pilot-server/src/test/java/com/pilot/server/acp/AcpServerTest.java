package com.pilot.server.acp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class AcpServerTest {
    private static final ObjectMapper MAPPER = AcpProtocol.createMapper();

    @Test
    void initializeNewLoadAndPromptStreamsUpdatesAndReturnsEndTurn(@TempDir Path workspace) throws Exception {
        String sessionId;
        try (PipedOutputStream clientOut = new PipedOutputStream();
            PipedInputStream serverIn = new PipedInputStream(clientOut, 64 * 1024);
            PipedOutputStream serverOut = new PipedOutputStream();
            PipedInputStream clientIn = new PipedInputStream(serverOut, 64 * 1024)) {

            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            PrintStream err = new PrintStream(errBuf, true, StandardCharsets.UTF_8);
            AcpServer server = new AcpServer(workspace, err);
            CompletableFuture<Void> serverFuture = startServer(server, serverIn, serverOut);
            BufferedInputStream reader = new BufferedInputStream(clientIn);

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params",
                Map.of("protocolVersion", 1, "clientInfo", Map.of("name", "zed", "version", "0.180"))));
            JsonNode initResp = readJson(reader);
            assertEquals(1, initResp.get("id").asInt());
            JsonNode initResult = initResp.get("result");
            assertEquals(1, initResult.get("protocolVersion").asInt());
            assertEquals("pilot", initResult.get("serverInfo").get("name").asText());
            assertTrue(initResult.get("agentCapabilities").get("loadSession").asBoolean());
            assertTrue(initResult.get("agentCapabilities").get("terminal").asBoolean());
            assertTrue(initResult.get("agentCapabilities").get("fs").get("readTextFile").asBoolean());
            assertTrue(initResult.get("agentCapabilities").get("fs").get("writeTextFile").asBoolean());
            assertTrue(initResult.get("agentCapabilities").get("fs").get("listDirectory").asBoolean());
            assertTrue(initResult.get("agentCapabilities").has("promptCapabilities"));

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 2, "method", "session/new", "params",
                Map.of("cwd", workspace.toString())));
            JsonNode newResp = readJson(reader);
            sessionId = newResp.get("result").get("sessionId").asText();
            assertFalse(sessionId.isBlank());

            sendNdjson(clientOut,
                Map.of("jsonrpc", "2.0", "id", 3, "method", "session/load", "params", Map.of("sessionId", sessionId)));
            JsonNode loadResp = readJson(reader);
            assertTrue(loadResp.get("result").get("loaded").asBoolean());

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 4, "method", "session/prompt", "params",
                Map.of("sessionId", sessionId, "prompt", List.of(Map.of("type", "text", "text", "hello acp")))));

            List<JsonNode> updates = new ArrayList<>();
            JsonNode promptResp = null;
            for (int i = 0; i < 10; i++) {
                JsonNode msg = readJson(reader);
                if ("session/update".equals(msg.path("method").asText(""))) {
                    updates.add(msg);
                } else if (msg.has("id") && msg.get("id").asInt() == 4) {
                    promptResp = msg;
                    break;
                }
            }

            assertNotNull(promptResp);
            assertEquals("end_turn", promptResp.get("result").get("stopReason").asText());
            List<String> updateKinds =
                updates.stream().map(node -> node.get("params").get("update").get("sessionUpdate").asText()).toList();
            assertTrue(updateKinds.contains("tool_call"));
            assertTrue(updateKinds.contains("tool_call_update"));
            assertTrue(updateKinds.contains("agent_message_chunk"));
            boolean mentionsPrompt = updates.stream().filter(
                node -> "agent_message_chunk".equals(node.get("params").get("update").get("sessionUpdate").asText()))
                .anyMatch(
                    node -> node.get("params").get("update").get("content").get("text").asText().contains("hello acp"));
            assertTrue(mentionsPrompt);

            clientOut.close();
            serverFuture.get(5, TimeUnit.SECONDS);
            assertEquals("", errBuf.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void sessionRequestPermissionRoundTripSupportsApproveAndReject(@TempDir Path workspace) throws Exception {
        runPermissionFlow(workspace, "allow_once", true, "end_turn");
        runPermissionFlow(workspace, "reject_once", false, "cancelled");
    }

    private void runPermissionFlow(Path workspace, String clientOptionId, boolean expectedApproved,
        String expectedStopReason) throws Exception {
        AtomicReference<AcpSessionBridge.PermissionDecision> observedDecision = new AtomicReference<>();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream err = new PrintStream(errBuf, true, StandardCharsets.UTF_8);

        AcpSessionBridge bridge = AcpSessionBridge.local(err, context -> {
            context.updates().toolCall("call-rm", "Run guarded command", "execute", "in_progress",
                Map.of("command", "deploy"));
            AcpSessionBridge.PermissionDecision decision = context.permissions()
                .request(new AcpSessionBridge.PermissionRequest("call-rm", "Run guarded command", "execute",
                    List.of(new AcpSessionBridge.PermissionOption("allow_once", "Allow once", "allow_once"),
                        new AcpSessionBridge.PermissionOption("reject_once", "Reject", "reject_once"))));
            observedDecision.set(decision);
            if (!decision.approved()) {
                context.updates().toolCallUpdate("call-rm", "failed", "Permission rejected by client");
                return new AcpSessionBridge.PromptResult(AcpSessionBridge.STOP_CANCELLED);
            }
            context.updates().toolCallUpdate("call-rm", "completed", "Command executed");
            context.updates().messageChunk("Approved and completed");
            return new AcpSessionBridge.PromptResult(AcpSessionBridge.STOP_END_TURN);
        });

        try (PipedOutputStream clientOut = new PipedOutputStream();
            PipedInputStream serverIn = new PipedInputStream(clientOut, 64 * 1024);
            PipedOutputStream serverOut = new PipedOutputStream();
            PipedInputStream clientIn = new PipedInputStream(serverOut, 64 * 1024)) {

            AcpServer server = new AcpServer(workspace, bridge, err, 5_000L);
            CompletableFuture<Void> serverFuture = startServer(server, serverIn, serverOut);
            BufferedInputStream reader = new BufferedInputStream(clientIn);

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 1, "method", "session/new", "params", Map.of()));
            String sessionId = readJson(reader).get("result").get("sessionId").asText();

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 2, "method", "session/prompt", "params",
                Map.of("sessionId", sessionId, "prompt", "deploy now")));

            JsonNode promptResp = null;
            boolean sawPermissionRequest = false;
            for (int i = 0; i < 12; i++) {
                JsonNode msg = readJson(reader);
                String method = msg.path("method").asText("");
                if ("session/request_permission".equals(method)) {
                    sawPermissionRequest = true;
                    assertEquals(sessionId, msg.get("params").get("sessionId").asText());
                    assertEquals("call-rm", msg.get("params").get("toolCall").get("toolCallId").asText());
                    sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", msg.get("id"), "result",
                        Map.of("outcome", Map.of("outcome", "selected", "optionId", clientOptionId))));
                } else if (msg.has("id") && msg.get("id").asInt() == 2) {
                    promptResp = msg;
                    break;
                }
            }

            assertTrue(sawPermissionRequest);
            assertNotNull(promptResp);
            assertEquals(expectedStopReason, promptResp.get("result").get("stopReason").asText());
            assertNotNull(observedDecision.get());
            assertEquals(expectedApproved, observedDecision.get().approved());
            assertEquals(clientOptionId, observedDecision.get().optionId());

            clientOut.close();
            serverFuture.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void sessionCancelStopsInFlightPrompt(@TempDir Path workspace) throws Exception {
        CountDownLatch promptStarted = new CountDownLatch(1);
        PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        AcpSessionBridge bridge = AcpSessionBridge.local(err, context -> {
            promptStarted.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!context.cancelled().getAsBoolean() && System.nanoTime() < deadline) {
                Thread.sleep(20L);
            }
            return new AcpSessionBridge.PromptResult(
                context.cancelled().getAsBoolean() ? AcpSessionBridge.STOP_CANCELLED : AcpSessionBridge.STOP_END_TURN);
        });

        try (PipedOutputStream clientOut = new PipedOutputStream();
            PipedInputStream serverIn = new PipedInputStream(clientOut, 64 * 1024);
            PipedOutputStream serverOut = new PipedOutputStream();
            PipedInputStream clientIn = new PipedInputStream(serverOut, 64 * 1024)) {

            AcpServer server = new AcpServer(workspace, bridge, err);
            CompletableFuture<Void> serverFuture = startServer(server, serverIn, serverOut);
            BufferedInputStream reader = new BufferedInputStream(clientIn);

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 1, "method", "session/new", "params", Map.of()));
            String sessionId = readJson(reader).get("result").get("sessionId").asText();

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 2, "method", "session/prompt", "params",
                Map.of("sessionId", sessionId, "prompt", "wait until cancelled")));
            assertTrue(promptStarted.await(3, TimeUnit.SECONDS));

            sendNdjson(clientOut,
                Map.of("jsonrpc", "2.0", "method", "session/cancel", "params", Map.of("sessionId", sessionId)));

            JsonNode promptResp = readJson(reader);
            assertEquals(2, promptResp.get("id").asInt());
            assertEquals("cancelled", promptResp.get("result").get("stopReason").asText());

            clientOut.close();
            serverFuture.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void fsOperationsRespectWorkspaceBoundaryAndBlockPathTraversal(@TempDir Path workspace) throws Exception {
        List<JsonNode> responses = runBatch(workspace, List.of(
            Map.of("jsonrpc", "2.0", "id", 1, "method", "fs/write_text_file", "params",
                Map.of("path", "src/hello.txt", "content", "line1\nline2\nline3")),
            Map.of("jsonrpc", "2.0", "id", 2, "method", "fs/read_text_file", "params", Map.of("path", "src/hello.txt")),
            Map.of("jsonrpc", "2.0", "id", 3, "method", "fs/read_text_file", "params",
                Map.of("path", "src/hello.txt", "line", 2, "limit", 1)),
            Map.of("jsonrpc", "2.0", "id", 4, "method", "fs/list_directory", "params", Map.of("path", "src")),
            Map.of("jsonrpc", "2.0", "id", 5, "method", "fs/read_text_file", "params", Map.of("path", "../etc/passwd")),
            Map.of("jsonrpc", "2.0", "id", 6, "method", "fs/write_text_file", "params",
                Map.of("path", "../escape.txt", "content", "blocked")),
            Map.of("jsonrpc", "2.0", "id", 7, "method", "fs/list_directory", "params", Map.of("path", ".."))));

        assertEquals(7, responses.size());
        assertEquals(17, responses.get(0).get("result").get("writtenBytes").asInt());
        assertEquals("line1\nline2\nline3", responses.get(1).get("result").get("content").asText());
        assertEquals("line2", responses.get(2).get("result").get("content").asText());

        JsonNode entries = responses.get(3).get("result").get("entries");
        assertEquals(1, entries.size());
        assertEquals("hello.txt", entries.get(0).get("name").asText());
        assertEquals("src/hello.txt", entries.get(0).get("path").asText());
        assertEquals("file", entries.get(0).get("type").asText());

        assertEquals(AcpProtocol.ERR_WORKSPACE_VIOLATION, responses.get(4).get("error").get("code").asInt());
        assertEquals(AcpProtocol.ERR_WORKSPACE_VIOLATION, responses.get(5).get("error").get("code").asInt());
        assertEquals(AcpProtocol.ERR_WORKSPACE_VIOLATION, responses.get(6).get("error").get("code").asInt());
        assertFalse(Files.exists(workspace.getParent().resolve("escape.txt")));
    }

    @Test
    void terminalLifecycleRunsCrossPlatformEchoAndCleansUpOnReleaseAndShutdown(@TempDir Path workspace)
        throws Exception {
        try (PipedOutputStream clientOut = new PipedOutputStream();
            PipedInputStream serverIn = new PipedInputStream(clientOut, 64 * 1024);
            PipedOutputStream serverOut = new PipedOutputStream();
            PipedInputStream clientIn = new PipedInputStream(serverOut, 64 * 1024)) {

            PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
            AcpServer server = new AcpServer(workspace, err);
            CompletableFuture<Void> serverFuture = startServer(server, serverIn, serverOut);
            BufferedInputStream reader = new BufferedInputStream(clientIn);

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 1, "method", "session/new", "params", Map.of()));
            String sessionId = readJson(reader).get("result").get("sessionId").asText();

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 2, "method", "terminal/create", "params",
                Map.of("sessionId", sessionId, "command", "echo pilot-acp-ok")));
            String termId = readJson(reader).get("result").get("terminalId").asText();
            assertFalse(termId.isBlank());

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 3, "method", "terminal/wait_for_exit", "params",
                Map.of("sessionId", sessionId, "terminalId", termId, "timeoutMs", 5000)));
            JsonNode waitResp = readJson(reader);
            assertEquals(0, waitResp.get("result").get("exitCode").asInt());

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 4, "method", "terminal/output", "params",
                Map.of("sessionId", sessionId, "terminalId", termId)));
            JsonNode outResp = readJson(reader);
            assertTrue(outResp.get("result").get("output").asText().contains("pilot-acp-ok"));
            assertFalse(outResp.get("result").get("truncated").asBoolean());
            assertEquals(0, outResp.get("result").get("exitStatus").get("exitCode").asInt());

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 5, "method", "terminal/release", "params",
                Map.of("sessionId", sessionId, "terminalId", termId)));
            assertFalse(readJson(reader).has("error"));

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 6, "method", "terminal/output", "params",
                Map.of("sessionId", sessionId, "terminalId", termId)));
            assertEquals(AcpProtocol.ERR_RESOURCE_NOT_FOUND, readJson(reader).get("error").get("code").asInt());

            // 额外启动一个长驻子进程，验证 shutdown/EOF 彻底清理不会泄漏。
            String sleepCmd = HostOs.isWindows() ? "ping -n 30 127.0.0.1 >nul" : "sleep 30";
            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 7, "method", "terminal/create", "params",
                Map.of("sessionId", sessionId, "command", sleepCmd)));
            String bgTermId = readJson(reader).get("result").get("terminalId").asText();
            assertFalse(bgTermId.isBlank());

            sendNdjson(clientOut, Map.of("jsonrpc", "2.0", "id", 8, "method", "shutdown", "params", Map.of()));
            assertFalse(readJson(reader).has("error"));

            clientOut.close();
            serverFuture.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void protocolErrorsAndContentLengthFramingWorkCleanly(@TempDir Path workspace) throws Exception {
        String rawInput = "{not valid json\n"
            + MAPPER.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 10, "method", "unknown/method")) + "\n"
            + MAPPER.writeValueAsString(Map.of("jsonrpc", "1.0", "id", 11, "method", "initialize")) + "\n";

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        try (AcpServer server = new AcpServer(workspace, new PrintStream(errBuf, true, StandardCharsets.UTF_8))) {
            server.serve(new ByteArrayInputStream(rawInput.getBytes(StandardCharsets.UTF_8)), outBuf);
        }
        String[] lines = outBuf.toString(StandardCharsets.UTF_8).strip().split("\\R");
        assertEquals(3, lines.length);
        JsonNode parseErr = MAPPER.readTree(lines[0]);
        assertEquals(AcpProtocol.ERR_PARSE, parseErr.get("error").get("code").asInt());
        assertTrue(parseErr.get("id").isNull());

        JsonNode notFoundErr = MAPPER.readTree(lines[1]);
        assertEquals(10, notFoundErr.get("id").asInt());
        assertEquals(AcpProtocol.ERR_METHOD_NOT_FOUND, notFoundErr.get("error").get("code").asInt());

        JsonNode invalidReqErr = MAPPER.readTree(lines[2]);
        assertEquals(11, invalidReqErr.get("id").asInt());
        assertEquals(AcpProtocol.ERR_INVALID_REQUEST, invalidReqErr.get("error").get("code").asInt());

        // 验证 Content-Length 帧头读写兼容。
        byte[] body = MAPPER.writeValueAsBytes(
            Map.of("jsonrpc", "2.0", "id", 99, "method", "initialize", "params", Map.of("protocolVersion", 1)));
        String framedReq = "Content-Length: " + body.length + "\r\n\r\n" + new String(body, StandardCharsets.UTF_8);
        ByteArrayOutputStream framedOut = new ByteArrayOutputStream();
        try (AcpServer server = new AcpServer(workspace, new PrintStream(errBuf, true, StandardCharsets.UTF_8))) {
            server.serve(new ByteArrayInputStream(framedReq.getBytes(StandardCharsets.UTF_8)), framedOut);
        }
        BufferedInputStream framedReader = new BufferedInputStream(new ByteArrayInputStream(framedOut.toByteArray()));
        AcpProtocol.Frame frame = AcpProtocol.readFrame(framedReader);
        assertNotNull(frame);
        assertEquals(AcpProtocol.Framing.CONTENT_LENGTH, frame.framing());
        JsonNode framedJson = AcpProtocol.parsePayload(MAPPER, frame.payload());
        assertEquals(99, framedJson.get("id").asInt());
        assertEquals("pilot", framedJson.get("result").get("serverInfo").get("name").asText());
        assertNull(AcpProtocol.readFrame(framedReader));
    }

    @Test
    void acpCliMatchesFlagsHelpAndRunsCleanlyOverStdio(@TempDir Path workspace) throws Exception {
        assertTrue(AcpCli.matches(new String[] {"acp"}));
        assertTrue(AcpCli.matches(new String[] {"acp", "--workspace", workspace.toString()}));
        assertTrue(AcpCli.matches(new String[] {"--acp"}));
        assertTrue(AcpCli.matches(new String[] {"--workspace", workspace.toString(), "--acp"}));
        assertFalse(AcpCli.matches(null));
        assertFalse(AcpCli.matches(new String[0]));
        assertFalse(AcpCli.matches(new String[] {"exec", "hello"}));
        assertFalse(AcpCli.matches(new String[] {"--", "--acp"}));
        assertFalse(AcpCli.matches(new String[] {"--server.port=8080"}));

        ByteArrayOutputStream helpOut = new ByteArrayOutputStream();
        ByteArrayOutputStream helpErr = new ByteArrayOutputStream();
        int helpCode = AcpCli.run(new String[] {"acp", "--help"}, new ByteArrayInputStream(new byte[0]),
            new PrintStream(helpOut, true, StandardCharsets.UTF_8),
            new PrintStream(helpErr, true, StandardCharsets.UTF_8));
        assertEquals(AcpCli.EXIT_OK, helpCode);
        assertTrue(helpOut.toString(StandardCharsets.UTF_8).contains("Pilot ACP Server"));
        assertEquals("", helpErr.toString(StandardCharsets.UTF_8));

        ByteArrayOutputStream badOut = new ByteArrayOutputStream();
        ByteArrayOutputStream badErr = new ByteArrayOutputStream();
        int badCode = AcpCli.run(new String[] {"acp", "--unknown-flag"}, new ByteArrayInputStream(new byte[0]),
            new PrintStream(badOut, true, StandardCharsets.UTF_8),
            new PrintStream(badErr, true, StandardCharsets.UTF_8));
        assertEquals(AcpCli.EXIT_INVALID_ARGS, badCode);
        assertEquals("", badOut.toString(StandardCharsets.UTF_8));
        assertFalse(badErr.toString(StandardCharsets.UTF_8).isBlank());

        String input = MAPPER.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize")) + "\n";
        ByteArrayOutputStream runOut = new ByteArrayOutputStream();
        ByteArrayOutputStream runErr = new ByteArrayOutputStream();
        int runCode = AcpCli.run(new String[] {"--acp", "--workspace", workspace.toString()},
            new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
            new PrintStream(runOut, true, StandardCharsets.UTF_8),
            new PrintStream(runErr, true, StandardCharsets.UTF_8));
        assertEquals(AcpCli.EXIT_OK, runCode);
        JsonNode resp = MAPPER.readTree(runOut.toString(StandardCharsets.UTF_8).strip());
        assertEquals("pilot", resp.get("result").get("serverInfo").get("name").asText());
        assertEquals("", runErr.toString(StandardCharsets.UTF_8));
    }

    private static CompletableFuture<Void> startServer(AcpServer server, PipedInputStream serverIn,
        PipedOutputStream serverOut) {
        return CompletableFuture.runAsync(() -> {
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

    private static List<JsonNode> runBatch(Path workspace, List<Map<String, Object>> messages) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> msg : messages) {
            sb.append(MAPPER.writeValueAsString(msg)).append('\n');
        }
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        try (AcpServer server = new AcpServer(workspace, new PrintStream(errBuf, true, StandardCharsets.UTF_8))) {
            server.serve(new ByteArrayInputStream(sb.toString().getBytes(StandardCharsets.UTF_8)), outBuf);
        }
        String raw = outBuf.toString(StandardCharsets.UTF_8).strip();
        if (raw.isEmpty()) {
            return List.of();
        }
        List<JsonNode> results = new ArrayList<>();
        for (String line : raw.split("\\R")) {
            results.add(MAPPER.readTree(line));
        }
        return results;
    }

    private static void sendNdjson(PipedOutputStream out, Object payload) throws IOException {
        AcpProtocol.writeMessage(out, MAPPER, payload, AcpProtocol.Framing.NDJSON);
    }

    private static JsonNode readJson(BufferedInputStream in) throws IOException {
        AcpProtocol.Frame frame = AcpProtocol.readFrame(in);
        assertNotNull(frame, "Expected JSON-RPC frame before EOF");
        return AcpProtocol.parsePayload(MAPPER, frame.payload());
    }
}
