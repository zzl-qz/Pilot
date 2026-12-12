package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.JsonNode;

class LspClientProtocolLifecycleTest {
    @TempDir
    Path workspace;

    @Test
    void sendsDidSaveDidCloseAndShutdownBeforeExit() throws Exception {
        Path file = Files.writeString(workspace.resolve("app.ts"), "export const x = 1;\n");
        PipedOutputStream clientToServer = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServer, 64 * 1024);
        PipedOutputStream serverToClient = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClient, 64 * 1024);
        List<String> observedMethods = new CopyOnWriteArrayList<>();

        Thread server = Thread.ofVirtual().start(() -> {
            try (BufferedInputStream in = new BufferedInputStream(serverIn)) {
                while (true) {
                    JsonNode frame = LspClientTest.readFrame(in);
                    if (frame == null) {
                        break;
                    }
                    String method = frame.path("method").asString("");
                    if (!method.isEmpty()) {
                        observedMethods.add(method);
                    }
                    if ("initialize".equals(method) || "shutdown".equals(method)) {
                        LspClientTest.writeFrame(serverToClient,
                            Map.of("jsonrpc", "2.0", "id", frame.get("id").asInt(), "result", Map.of()));
                    } else if ("exit".equals(method)) {
                        break;
                    }
                }
            } catch (IOException error) {
                observedMethods.add("server-closed:" + error.getMessage());
            }
        });

        try (LspClient client = LspClient.connectStreams(workspace, clientIn, clientToServer, Duration.ofSeconds(3))) {
            client.syncDocument(file, "typescript");
            client.didSave(file, "export const x = 2;\n");
            client.didClose(file);

            Optional<List<JsonNode>> timedOut =
                client.diagnostics(file, "typescript", "export const x = 3;\n", Duration.ofMillis(50));
            assertTrue(timedOut.isEmpty(), "未收到 publishDiagnostics 推送时应明确返回 empty 而非空诊断列表");
            assertTrue(LspTool.formatDiagnostics("app.ts", timedOut).contains("等待诊断超时"));
            assertTrue(LspTool.formatDiagnostics("app.ts", Optional.of(List.of())).contains("无 LSP 诊断错误"));
        }
        server.join(2000);
        assertTrue(observedMethods.contains("textDocument/didSave"));
        assertTrue(observedMethods.contains("textDocument/didClose"));
        int shutdownIdx = observedMethods.indexOf("shutdown");
        int exitIdx = observedMethods.indexOf("exit");
        assertTrue(shutdownIdx >= 0 && exitIdx > shutdownIdx, "关闭顺序必须为 shutdown -> exit: " + observedMethods);
    }
}
