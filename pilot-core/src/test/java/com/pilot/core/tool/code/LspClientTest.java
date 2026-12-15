package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** LSP JSON-RPC 2.0 客户端与 LspTool 集成测试：验证 UTF-8 字节帧编解码、全套语义查询与缺失服务器回退提示。 */
class LspClientTest {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    Path workspace;

    @Test
    void supportsInitializeDefinitionReferencesHoverSymbolsAndDiagnosticsOverJsonRpc() throws Exception {
        Path src = Files.createDirectories(workspace.resolve("src"));
        Path file = src.resolve("demo.ts");
        Files.writeString(file, "// 中文注释验证 UTF-8 字节长度\nexport function greet(name: string): string { return name; }\n");
        String fileUri = file.toAbsolutePath().normalize().toUri().toString();

        PipedOutputStream clientToServer = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServer, 65536);
        PipedOutputStream serverToClient = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClient, 65536);

        AtomicReference<String> lastSyncedText = new AtomicReference<>("");
        Thread server = Thread.ofVirtual().name("mock-lsp-server")
            .start(() -> runMockServer(serverIn, serverToClient, fileUri, lastSyncedText));
        try (LspClient client = LspClient.connectStreams(workspace, clientIn, clientToServer, Duration.ofSeconds(5));
            LspManager manager = new LspManager(workspace, lang -> List.of("mock-ts-lsp"), Duration.ofSeconds(5))) {
            manager.registerClientForTest("typescript", client);
            LspTool tool = new LspTool(new PathValidator(workspace), manager);

            String status = tool.execute(Map.of("action", "status"));
            assertTrue(status.contains("typescript: running"), status);

            String def =
                tool.execute(Map.of("action", "definition", "path", "src/demo.ts", "line", 2, "character", 17));
            assertTrue(def.contains("src/demo.ts:2:17"), def);

            String refs =
                tool.execute(Map.of("action", "references", "path", "src/demo.ts", "line", 2, "character", 17));
            assertTrue(refs.contains("共 2 处") && refs.contains("src/demo.ts:2:17") && refs.contains("src/demo.ts:2:54"),
                refs);

            String hover = tool.execute(Map.of("action", "hover", "path", "src/demo.ts", "line", 2, "character", 17));
            assertTrue(hover.contains("function greet(name: string): string"), hover);

            String symbols = tool.execute(Map.of("action", "document_symbols", "path", "src/demo.ts"));
            assertTrue(symbols.contains("L2: [function] greet"), symbols);

            String diag = tool.execute(Map.of("action", "diagnostics", "path", "src/demo.ts"));
            assertTrue(diag.contains("src/demo.ts:2:17: [warning] 示例诊断中文消息"), diag);

            // 验证未保存草稿同步与 Alt+Enter codeAction 协议
            JsonNode actions = client.codeActions(file, "typescript", 1, 16, 1, 21,
                "export function greet(x: number) { return x; }\n");
            assertTrue(actions != null && actions.isArray() && actions.size() == 1);
            assertEquals("Add explicit return type", actions.get(0).path("title").asText());

            // 验证未保存草稿态 definition / references 重载先同步 didChange 再查询
            String draftDefContent = "export function greetDraft(v: string) { return v; }\n";
            JsonNode draftDef = client.definition(file, "typescript", 0, 16, draftDefContent);
            assertTrue(draftDef != null && draftDef.has("uri"));
            assertEquals(draftDefContent, lastSyncedText.get());

            String draftRefsContent = "export function greetRefs(v: string) { return greetRefs(v); }\n";
            JsonNode draftRefs = client.references(file, "typescript", 0, 16, true, draftRefsContent);
            assertTrue(draftRefs != null && draftRefs.isArray() && draftRefs.size() == 2);
            assertEquals(draftRefsContent, lastSyncedText.get());
        } finally {
            server.interrupt();
        }
    }

    @Test
    void reportsClearFallbackWhenLanguageServerIsMissing() throws Exception {
        Path file = workspace.resolve("main.go");
        Files.writeString(file, "package main\nfunc main() {}\n");
        try (LspManager manager = new LspManager(workspace, lang -> List.of(), Duration.ofSeconds(2))) {
            LspTool tool = new LspTool(new PathValidator(workspace), manager);
            String result = tool.execute(Map.of("action", "definition", "path", "main.go", "line", 2, "character", 6));
            assertTrue(result.startsWith("ERROR:") && result.contains("gopls") && result.contains("code_symbol"),
                result);
            assertEquals("go", LspManager.languageKeyForExtension("go"));
            assertEquals("typescript", LspManager.languageKeyForExtension("tsx"));
            assertEquals("cpp", LspManager.languageKeyForExtension("hpp"));
        }
    }

    private static void runMockServer(InputStream in, OutputStream out, String fileUri,
        AtomicReference<String> lastSyncedText) {
        BufferedInputStream bin = new BufferedInputStream(in);
        try {
            while (true) {
                JsonNode req = readFrame(bin);
                if (req == null) {
                    break;
                }
                String method = req.path("method").asText("");
                int id = req.path("id").asInt(-1);
                if ("initialize".equals(method)) {
                    writeFrame(out,
                        Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("capabilities", Map.of("definitionProvider",
                            true, "referencesProvider", true, "hoverProvider", true, "documentSymbolProvider", true))));
                } else if ("textDocument/didOpen".equals(method)) {
                    lastSyncedText.set(req.path("params").path("textDocument").path("text").asText(""));
                    writeFrame(out,
                        Map.of("jsonrpc", "2.0", "method", "textDocument/publishDiagnostics", "params",
                            Map.of("uri", fileUri, "diagnostics",
                                List.of(Map.of("severity", 2, "message", "示例诊断中文消息", "range", Map.of("start",
                                    Map.of("line", 1, "character", 16), "end", Map.of("line", 1, "character", 21)))))));
                } else if ("textDocument/didChange".equals(method)) {
                    JsonNode changes = req.path("params").path("contentChanges");
                    if (changes.isArray() && !changes.isEmpty()) {
                        lastSyncedText.set(changes.get(0).path("text").asText(""));
                    }
                } else if ("textDocument/definition".equals(method)) {
                    writeFrame(out, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("uri", fileUri, "range", Map
                        .of("start", Map.of("line", 1, "character", 16), "end", Map.of("line", 1, "character", 21)))));
                } else if ("textDocument/references".equals(method)) {
                    writeFrame(out,
                        Map.of("jsonrpc", "2.0", "id", id, "result",
                            List.of(
                                Map.of("uri", fileUri, "range",
                                    Map.of("start", Map.of("line", 1, "character", 16), "end",
                                        Map.of("line", 1, "character", 21))),
                                Map.of("uri", fileUri, "range", Map.of("start", Map.of("line", 1, "character", 53),
                                    "end", Map.of("line", 1, "character", 57))))));
                } else if ("textDocument/hover".equals(method)) {
                    writeFrame(out, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("contents",
                        Map.of("kind", "markdown", "value", "```ts\nfunction greet(name: string): string\n```"))));
                } else if ("textDocument/codeAction".equals(method)) {
                    writeFrame(
                        out, Map
                            .of("jsonrpc", "2.0", "id", id, "result",
                                List.of(
                                    Map.of("title", "Add explicit return type", "kind", "quickfix", "isPreferred", true,
                                        "edit",
                                        Map.of("changes",
                                            Map.of(fileUri,
                                                List.of(Map.of("range",
                                                    Map.of("start", Map.of("line", 0, "character", 32), "end",
                                                        Map.of("line", 0, "character", 32)),
                                                    "newText", ": number"))))))));
                } else if ("textDocument/documentSymbol".equals(method)) {
                    writeFrame(out,
                        Map.of("jsonrpc", "2.0", "id", id, "result",
                            List.of(Map.of("name", "greet", "kind", 12, "range",
                                Map.of("start", Map.of("line", 1, "character", 0), "end",
                                    Map.of("line", 1, "character", 60)),
                                "selectionRange", Map.of("start", Map.of("line", 1, "character", 16), "end",
                                    Map.of("line", 1, "character", 21))))));
                } else if ("shutdown".equals(method)) {
                    writeFrame(out, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of()));
                } else if ("exit".equals(method)) {
                    break;
                }
            }
        } catch (IOException ignored) {
            // 测试结束关闭管道
        }
    }

    static JsonNode readFrame(BufferedInputStream in) throws IOException {
        int length = -1;
        while (true) {
            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    break;
                }
                if (b != '\r') {
                    lineBuf.write(b);
                }
            }
            if (b == -1 && lineBuf.size() == 0) {
                return null;
            }
            String line = lineBuf.toString(StandardCharsets.US_ASCII);
            if (line.isEmpty()) {
                if (length >= 0) {
                    break;
                }
                continue;
            }
            int colon = line.indexOf(':');
            if (colon > 0 && "content-length".equals(line.substring(0, colon).strip().toLowerCase(Locale.ROOT))) {
                length = Integer.parseInt(line.substring(colon + 1).strip());
            }
        }
        byte[] body = in.readNBytes(length);
        return body.length < length ? null : MAPPER.readTree(body);
    }

    static void writeFrame(OutputStream out, Object payload) throws IOException {
        byte[] body = MAPPER.writeValueAsBytes(payload);
        byte[] header = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        out.write(header);
        out.write(body);
        out.flush();
    }
}
