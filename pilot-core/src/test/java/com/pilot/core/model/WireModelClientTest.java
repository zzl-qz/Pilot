package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.kit.test.SseFixtureServer;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 验证 WireModelClient + GeminiGenerateContentAdapter 完整接入 ModelClient 契约。 */
class WireModelClientTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Test
    void streamsThinkingToolCallsMultiTurnFunctionResponsesAndUsage() throws Exception {
        List<JsonNode> receivedBodies = new CopyOnWriteArrayList<>();
        List<String> receivedPaths = new CopyOnWriteArrayList<>();
        HttpServer server = startGeminiMockServer(receivedBodies, receivedPaths);
        try {
            // 故意传入完整模型路径，验证 baseUri 规范化逻辑
            URI pastedEndpoint =
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta/models/old:generateContent");
            ModelProfile profile = ModelProfile.resolve(pastedEndpoint, "gemini-2.5-pro", ModelProfile.PROVIDER_GEMINI,
                ModelProfile.AUTO, "", null, null, ModelProfile.COMPACTION_SHORT, null);
            WireModelClient client = WireModelClient
                .gemini(HTTP, MAPPER, pastedEndpoint, "gm-secret", "gemini-2.5-pro", Duration.ofSeconds(5))
                .withProfile(profile);

            StringBuilder streamedText = new StringBuilder();
            StringBuilder streamedReasoning = new StringBuilder();
            List<ToolDefinition> tools =
                List.of(new ToolDefinition("read_file", "读取文件", Map.of("type", "object", "properties", Map.of())));

            ModelResponse turn1 = client.chat(List.of(Message.system("系统指引"), Message.user("检查 README")), tools,
                streamedText::append, streamedReasoning::append);
            assertEquals("先读文件。", streamedReasoning.toString());
            assertEquals("正在查看：", streamedText.toString());
            assertEquals(ModelResponse.FinishReason.TOOL_CALLS, turn1.finishReason());
            assertEquals(1, turn1.toolCalls().size());
            assertEquals("fc_1", turn1.toolCalls().getFirst().callId());
            assertEquals("read_file", turn1.toolCalls().getFirst().name());
            assertEquals(20L, turn1.usage().inputTokens());
            assertEquals(10L, turn1.usage().outputTokens());
            assertEquals(5L, turn1.usage().cachedInputTokens());
            assertEquals("/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse", receivedPaths.getFirst());

            // 第二轮把 assistant toolCalls + tool 结果原样传回，验证多轮 functionCall/functionResponse 编码
            ModelResponse turn2 = client.chat(List.of(Message.system("系统指引"), Message.user("检查 README"),
                Message.assistant("正在查看：", List.of(new ToolCall("fc_1", "read_file", Map.of("path", "README.md")))),
                Message.tool("fc_1", "# Pilot README")), tools);
            assertEquals("已完成阅读", turn2.content());
            assertEquals(ModelResponse.FinishReason.STOP, turn2.finishReason());
            assertEquals("/v1beta/models/gemini-2.5-pro:generateContent", receivedPaths.get(1));

            JsonNode secondReq = receivedBodies.get(1);
            assertEquals("系统指引", secondReq.path("systemInstruction").path("parts").get(0).path("text").asString());
            JsonNode contents = secondReq.path("contents");
            assertEquals(3, contents.size());
            assertEquals("model", contents.get(1).path("role").asString());
            assertEquals("read_file",
                contents.get(1).path("parts").get(1).path("functionCall").path("name").asString());
            assertEquals("user", contents.get(2).path("role").asString());
            assertEquals("read_file",
                contents.get(2).path("parts").get(0).path("functionResponse").path("name").asString());
            assertEquals("# Pilot README", contents.get(2).path("parts").get(0).path("functionResponse")
                .path("response").path("output").asString());
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer startGeminiMockServer(List<JsonNode> receivedBodies, List<String> receivedPaths)
        throws IOException {
        AtomicInteger callCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta", exchange -> {
            receivedPaths.add(exchange.getRequestURI().toString());
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            receivedBodies.add(MAPPER.readTree(raw));
            if (callCount.incrementAndGet() == 1) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    String sse =
                        "data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"先读文件。\"}]}}]}\n\n"
                            + "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"正在查看：\"},"
                            + "{\"functionCall\":{\"id\":\"fc_1\",\"name\":\"read_file\",\"args\":{\"path\":\"README.md\"}}}]},"
                            + "\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":20,"
                            + "\"candidatesTokenCount\":10,\"cachedContentTokenCount\":5}}\n\n";
                    out.write(sse.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } else {
                byte[] json = ("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"已完成阅读\"}]},"
                    + "\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":35,"
                    + "\"candidatesTokenCount\":6}}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, json.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(json);
                }
            }
        });
        server.start();
        return server;
    }

    @Test
    void mapsHttpErrorsAndEnforcesIdleTimeout() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/err429", exchange -> {
            byte[] body = "{\"error\":{\"message\":\"quota burst\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Retry-After", "2");
            exchange.sendResponseHeaders(429, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/hang", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // 客户端空闲超时主动断流
            }
        });
        server.start();
        try {
            URI errUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/err429");
            WireModelClient errClient =
                WireModelClient.gemini(HTTP, MAPPER, errUri, "k", "gemini-2.5-pro", Duration.ofSeconds(5));
            ModelClientException rateLimited =
                assertThrows(ModelClientException.class, () -> errClient.chat(List.of(Message.user("hi")), List.of()));
            assertEquals(ModelFailureKind.TRANSIENT, rateLimited.kind());
            assertEquals(429, rateLimited.statusCode());
            assertEquals(2000L, rateLimited.retryAfterMs());
            assertTrue(rateLimited.getMessage().contains("quota burst"), rateLimited.getMessage());

            URI hangUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/hang");
            WireModelClient hangClient =
                WireModelClient.gemini(HTTP, MAPPER, hangUri, "k", "gemini-2.5-pro", Duration.ofSeconds(5))
                    .withIdleTimeout(Duration.ofMillis(250));
            ModelClientException idleErr = assertThrows(ModelClientException.class,
                () -> hangClient.chat(List.of(Message.user("hi")), List.of(), s -> {
                }, s -> {
                }));
            assertEquals(ModelFailureKind.NETWORK, idleErr.kind());
            assertTrue(idleErr.getMessage().contains("空闲超时"), idleErr.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void isolatesSignedAndUnsignedThoughtsAcrossGeminiCredentialsAndOtherProtocols() throws Exception {
        try (var server = SseFixtureServer.start()) {
            URI endpoint = URI.create(server.url("/v1beta"));
            String model = "gemini-2.5-pro";
            var client = WireModelClient.gemini(HTTP, MAPPER, endpoint, "key-A", model, Duration.ofSeconds(5));
            server.enqueueJson(200,
                """
                    {"candidates":[{"content":{"parts":[{"thought":true,"text":"内部摘要"},
                      {"functionCall":{"id":"c","name":"read_file","args":{"path":"p"}},"thoughtSignature":"opaque-signature"}]},
                      "finishReason":"STOP"}]}
                    """);
            server.enqueueJson(200,
                """
                    {"candidates":[{"content":{"parts":[{"thought":true,"text":"无签名推理"},{"text":"结果"}]},"finishReason":"STOP"}]}
                    """);
            var first = client.chat(List.of(Message.user("查看")), List.of());
            var saved = Message.assistant("", first.toolCalls(), first.reasoningContent());
            var history = List.of(Message.user("查看"), saved, Message.tool("c", "ok"));
            var second = client.chat(history, List.of());
            assertEquals("内部摘要", ReasoningEnvelope.displayText(first.reasoningContent()));
            assertEquals("无签名推理", ReasoningEnvelope.displayText(second.reasoningContent()));
            assertTrue(server.requests().getLast().body().contains("opaque-signature"));
            for (String key : List.of("key-A", "key-B")) {
                var other = WireModelClient.gemini(HTTP, MAPPER, endpoint, key, model, Duration.ofSeconds(5));
                String wire = MAPPER.writeValueAsString(other.toWireRequest(history, List.of()));
                assertEquals("key-A".equals(key), wire.contains("opaque-signature"));
                assertEquals("key-A".equals(key), wire.contains("内部摘要"));
            }
            var chat = new OpenAiCompatibleModelClient(HTTP, MAPPER, endpoint, "key-A", model);
            var unsigned = Message.assistant(second.content(), List.of(), second.reasoningContent());
            String input =
                MAPPER.writeValueAsString(chat.requestBody(List.of(Message.user("问题"), unsigned), List.of(), false));
            assertFalse(input.contains("无签名推理"));
            assertTrue(input.contains("结果"));
        }
    }

    @Test
    void geminiSeparatesMissingCacheUsageFromReportedMissesAndHits() throws Exception {
        try (var server = SseFixtureServer.start()) {
            var client = WireModelClient.gemini(HTTP, MAPPER, URI.create(server.url("/v1beta")), "test",
                "gemini-2.5-pro", Duration.ofSeconds(5));
            for (int value : List.of(-1, 0, 35)) {
                String cached = value < 0 ? "" : ",\"cachedContentTokenCount\":" + value;
                server.enqueueJson(200, """
                    {"candidates":[{"content":{"parts":[{"text":"结果"}]},"finishReason":"STOP"}],
                     "usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":7%s}}
                    """.formatted(cached));
                var usage = client.chat(List.of(Message.user("提问")), List.of()).usage();
                assertEquals(value >= 0, usage.cacheReadObserved());
                assertEquals(Math.max(0, value), usage.cachedInputTokens());
                assertEquals(100, usage.inputTokens());
            }
        }
    }

    @Test
    void roundTripsGeminiThoughtSignatureImageAttachmentsAndDowngradesRejectedThinking() throws Exception {
        List<JsonNode> receivedBodies = new CopyOnWriteArrayList<>();
        AtomicInteger callCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            receivedBodies.add(MAPPER.readTree(raw));
            int n = callCount.incrementAndGet();
            if (n == 1) {
                byte[] json = ("{\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"分析截图\"},"
                    + "{\"functionCall\":{\"id\":\"fc_9\",\"name\":\"read_file\",\"args\":{\"path\":\"A.java\"}},"
                    + "\"thoughtSignature\":\"opaque-sig-9\"}]},\"finishReason\":\"STOP\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, json.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(json);
                }
            } else {
                byte[] json =
                    ("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"已修好\"}]}," + "\"finishReason\":\"STOP\"}]}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, json.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(json);
                }
            }
        });
        server.start();
        Path img = Files.createTempFile("pilot-gem-", ".png");
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB), "png", img.toFile());
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta");
            WireModelClient client =
                WireModelClient.gemini(HTTP, MAPPER, base, "k", "gemini-2.5-pro", Duration.ofSeconds(5))
                    .withThinking("auto", 0, "medium");

            Message userWithImg = Message.user("看这张图", List.of(new Attachment("ui.png", "image/png", img.toString())));
            ModelResponse turn1 = client.chat(List.of(userWithImg), List.of());
            assertEquals("分析截图", ReasoningEnvelope.displayText(turn1.reasoningContent()),
                "displayText 必须剥离 thoughtSignature 信封头");
            assertEquals("image/png", receivedBodies.getFirst().path("contents").get(0).path("parts").get(1)
                .path("inlineData").path("mimeType").asString());

            client.chat(
                List.of(userWithImg, Message.assistant(turn1.content(), turn1.toolCalls(), turn1.reasoningContent()),
                    Message.tool("fc_9", "class A {}")),
                List.of());
            assertEquals("opaque-sig-9",
                receivedBodies.get(1).path("contents").get(1).path("parts").get(0).path("thoughtSignature").asString(),
                "多轮必须原样回传 thoughtSignature");

            ModelClientException rejected =
                ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, 0, "Unknown name \"thinkingConfig\"");
            assertTrue(client.disableRejectedCache(rejected), "400 拒绝 thinkingConfig 时应自动降级");
        } finally {
            Files.deleteIfExists(img);
            server.stop(0);
        }
    }

    @Test
    void mapsThoughtsTokenCountGeneratesUniqueCallIdsAndFlagsMissingFinishReasonAsIncomplete() throws Exception {
        AtomicInteger callCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta", exchange -> {
            int n = callCount.incrementAndGet();
            String body = switch (n) {
                case 1 ->
                    "{\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"read_file\",\"args\":{\"path\":\"A.java\"}}}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":12,\"candidatesTokenCount\":5,\"thoughtsTokenCount\":77}}";
                case 2 ->
                    "{\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"read_file\",\"args\":{\"path\":\"B.java\"}}}]},\"finishReason\":\"STOP\"}]}";
                default -> "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"半截回答\"}]}}]}";
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta");
            WireModelClient client =
                WireModelClient.gemini(HTTP, MAPPER, base, "k", "gemini-2.5-pro", Duration.ofSeconds(5));
            ModelResponse turn1 = client.chat(List.of(Message.user("step1")), List.of());
            ModelResponse turn2 = client.chat(List.of(Message.user("step2")), List.of());
            ModelResponse missingFinish = client.chat(List.of(Message.user("step3")), List.of());

            assertEquals(77L, turn1.usage().reasoningTokens(), "Gemini thoughtsTokenCount 必须映射为 reasoningTokens");
            assertTrue(turn1.toolCalls().getFirst().callId().startsWith("gem_"));
            assertTrue(turn2.toolCalls().getFirst().callId().startsWith("gem_"));
            assertTrue(!turn1.toolCalls().getFirst().callId().equals(turn2.toolCalls().getFirst().callId()),
                "缺失 id 的 Gemini functionCall 跨轮必须生成全局唯一 ID");
            assertEquals(ModelResponse.FinishReason.UNKNOWN, missingFinish.finishReason(),
                "缺失 finishReason 且无 toolCalls 时必须返回 UNKNOWN/incomplete 而非伪造 STOP");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void usesGeminiProviderProfileAndSanitizesCrossProviderIdsWithThoughtSignatures() {
        URI endpoint = URI.create("https://generativelanguage.googleapis.com/v1beta");
        WireModelClient client =
            WireModelClient.gemini(HTTP, MAPPER, endpoint, "k", "gemini-2.5-pro", Duration.ofSeconds(5));
        assertEquals(ModelProfile.PROVIDER_GEMINI, client.profile().provider());

        String compoundId = "call_gem_9|fc_9";
        String source = ReasoningEnvelope.source(endpoint, "gemini-generate-content", ModelProfile.PROVIDER_GEMINI,
            "gemini-2.5-pro", "k");
        String storedReasoning = ReasoningEnvelope
            .bind(ReasoningEnvelope.encodeGeminiThought(MAPPER, "推理", Map.of(compoundId, "sig-cross-9")), source);
        var wireReq = client.toWireRequest(List.of(
            Message.user("go"), Message.assistant("",
                List.of(new ToolCall(compoundId, "read_file", Map.of("path", "A.java"))), storedReasoning),
            Message.tool(compoundId, "ok")), List.of());
        assertEquals("call_gem_9", wireReq.getMessages().get(1).getToolCalls().getFirst().getCallId());
        assertEquals("sig-cross-9", wireReq.getMessages().get(1).getToolCalls().getFirst().getThoughtSignature());
        assertFalse(wireReq.getMessages().get(2).getToolCallId().contains("|"));
        assertEquals("call_gem_9", wireReq.getMessages().get(2).getToolCallId());
    }
}
