package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import com.pilot.core.WindowsJdkLoopbackSensitive;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@WindowsJdkLoopbackSensitive
class OpenAiResponsesModelClientTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void convertsChatHistoryAndLocalToolsToResponsesWireFormatAndAddsNativeSearch() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = server(requestBody,
            """
                {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Found it.","annotations":[{"type":"url_citation","title":"Example","url":"https://example.com"}]}]}],"usage":{"input_tokens":20,"output_tokens":5}}
                """);
        server.start();
        try {
            OpenAiResponsesModelClient client = client(server);
            ModelResponse response = client.chat(List.of(Message.system("system prompt"), Message.user("find source")),
                List.of(new ToolDefinition("read_file", "Read file", Map.of("type", "object")),
                    new ToolDefinition("web_search", "Local search", Map.of("type", "object"))));

            JsonNode body = mapper.readTree(requestBody.get());
            assertEquals(ModelCapacity.configured().outputTokens(), body.path("max_output_tokens").asInt());
            assertEquals("test-model", body.path("model").asString());
            assertEquals("system", body.path("input").get(0).path("role").asString());
            assertEquals("web_search", body.path("tools").get(1).path("type").asString());
            assertTrue(body.path("tools").toString().contains("read_file"));
            assertFalse(body.path("tools").toString().contains("Local search"));
            assertTrue(response.content().contains("Found it."));
            assertTrue(response.content().contains("https://example.com"));
            assertEquals(new ModelUsage(20, 5, 0, true), response.usage());
            assertEquals(NativeCapability.WEB_SEARCH, client.nativeCapabilities().iterator().next());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mapsFunctionCallsAndResultsAcrossResponsesTurns() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = server(requestBody,
            """
                {"status":"completed","output":[{"type":"function_call","call_id":"call-1","name":"read_file","arguments":"{\\"path\\":\\"pom.xml\\"}"}]}
                """);
        server.start();
        try {
            ModelResponse response = client(server).chat(
                List.of(Message.user("read"),
                    Message.assistant("", List.of(new ToolCall("call-0", "list_dir", Map.of("path", ".")))),
                    Message.tool("call-0", "pom.xml")),
                List.of(new ToolDefinition("read_file", "Read", Map.of("type", "object"))));

            JsonNode body = mapper.readTree(requestBody.get());
            assertEquals(ModelCapacity.configured().outputTokens(), body.path("max_output_tokens").asInt());
            assertEquals("function_call", body.path("input").get(1).path("type").asString());
            assertEquals("function_call_output", body.path("input").get(2).path("type").asString());
            assertEquals("pom.xml", response.toolCalls().getFirst().args().get("path"));
            assertEquals(ModelResponse.FinishReason.TOOL_CALLS, response.finishReason());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void resolvesCommonOpenAiChatEndpointsToResponses() {
        assertEquals(URI.create("https://api.openai.com/v1/responses"),
            OpenAiResponsesModelClient.resolveEndpoint(URI.create("https://api.openai.com/v1/chat/completions")));
        assertEquals(URI.create("https://gateway.test/api/llm/v1/responses"),
            OpenAiResponsesModelClient.resolveEndpoint(URI.create("https://gateway.test/api/llm/v1")));
    }

    @Test
    void malformedToolArgumentsClassifyAsRetryableMalformedToolCall() throws IOException {
        HttpServer server = server(new AtomicReference<>(), """
            {"status":"completed","output":[
              {"type":"function_call","call_id":"fc_bad","name":"edit_file","arguments":"{\\"path\\":\\"a.java\\""}
            ]}
            """);
        server.start();
        try {
            ModelClientException error = Assertions.assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("edit")), List.of()));
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, error.kind());
            assertTrue(error.kind().retryable());
            assertTrue(error.getMessage().contains("工具调用参数"), error.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void blankToolArgumentsDefaultToEmptyMapAndNonObjectArgumentsFailAsMalformed() throws Exception {
        HttpServer blankServer = server(new AtomicReference<>(), """
            {"status":"completed","output":[
              {"type":"function_call","call_id":"fc_empty","name":"git_status","arguments":"   "}
            ]}
            """);
        blankServer.start();
        try {
            ModelResponse response = client(blankServer).chat(List.of(Message.user("status")), List.of());
            assertEquals(Map.of(), response.toolCalls().getFirst().args());
        } finally {
            blankServer.stop(0);
        }

        HttpServer arrayServer = server(new AtomicReference<>(), """
            {"status":"completed","output":[
              {"type":"function_call","call_id":"fc_arr","name":"edit_file","arguments":"[1,2]"}
            ]}
            """);
        arrayServer.start();
        try {
            ModelClientException error = Assertions.assertThrows(ModelClientException.class,
                () -> client(arrayServer).chat(List.of(Message.user("edit")), List.of()));
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, error.kind());
        } finally {
            arrayServer.stop(0);
        }
    }

    @Test
    void sendsStablePromptCacheKeyPreservesPrefixToolsDuringCompactionAndDowngradesOn400() throws Exception {
        ModelProfile openai = ModelProfile.resolve(URI.create("https://api.openai.com/v1"), "gpt-5.1", "auto", "auto",
            "", null, null, "short", null);
        OpenAiResponsesModelClient client = new OpenAiResponsesModelClient(HttpClient.newHttpClient(), mapper,
            URI.create("https://api.openai.com/v1/responses"), "key", "gpt-5.1", Duration.ofSeconds(10), openai);
        List<ToolDefinition> definitions = List.of(new ToolDefinition("read_file", "Read", Map.of("type", "object")));

        String keyA1 = ModelRequestScope.within("main", "session-a", false,
            () -> String.valueOf(client.requestBody(List.of(Message.user("hi")), definitions).get("prompt_cache_key")));
        String keyA2 = ModelRequestScope.within("compaction", "session-a", true,
            () -> String.valueOf(client.requestBody(List.of(Message.user("hi")), definitions).get("prompt_cache_key")));
        String keyB = ModelRequestScope.within("main", "session-b", false,
            () -> String.valueOf(client.requestBody(List.of(Message.user("hi")), definitions).get("prompt_cache_key")));
        assertEquals(keyA1, keyA2);
        assertFalse(keyA1.equals(keyB));
        assertFalse(keyA1.contains("session-a"));

        Map<String, Object> prefixCompact = ModelRequestScope.within("compaction", "session-a", true,
            () -> client.requestBody(List.of(Message.user("hi")), definitions));
        assertEquals("none", prefixCompact.get("tool_choice"));
        assertTrue(prefixCompact.containsKey("tools"), "前缀压缩必须保留 tools 维持缓存前缀");

        Map<String, Object> shortCompact = ModelRequestScope.within("compaction", "session-a", true,
            () -> client.requestBody(List.of(Message.user("hi")), List.of()));
        assertEquals("none", shortCompact.get("tool_choice"));
        assertFalse(shortCompact.containsKey("tools"));

        List<String> bodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(raw);
            boolean rejected = raw.contains("prompt_cache_key");
            String payload = rejected ? "{\"error\":{\"message\":\"Unknown parameter: 'prompt_cache_key'\"}}"
                : "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}],\"usage\":{\"input_tokens\":10,\"output_tokens\":2}}";
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(rejected ? 400 : 200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses");
            OpenAiResponsesModelClient retrying = new OpenAiResponsesModelClient(HttpClient.newHttpClient(), mapper,
                endpoint, "key", "gpt-5.1", Duration.ofSeconds(10), openai);
            MeteredModelClient metered = new MeteredModelClient(retrying, "ses-retry", "main", List.of(), report -> {
            });
            assertEquals("ok", metered.chat(List.of(Message.user("hello")), List.of()).content());
            assertEquals(2, bodies.size());
            assertTrue(bodies.get(0).contains("prompt_cache_key"));
            assertFalse(bodies.get(1).contains("prompt_cache_key"));
            assertFalse(retrying.profile().cacheKey());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void gpt6SolSendsStablePromptCacheKeyOnBothOfficialAndResponsesRelayAndDegradesOn400() throws Exception {
        ModelProfile official = ModelProfile.resolve(URI.create("https://api.openai.com/v1"), "gpt-6-sol", "auto",
            "auto", "", null, null, "short", null);
        ModelProfile relay = ModelProfile.resolve(URI.create("https://relay.example.test/v1"), "gpt-6-sol", "auto",
            "auto", "", null, null, "short", null);
        ModelProfile cacheDisabled = ModelProfile.resolve(URI.create("https://relay.example.test/v1"), "gpt-6-sol",
            "auto", ModelProfile.CACHE_NONE, "", null, null, "short", null);
        List<ToolDefinition> defs = List.of(new ToolDefinition("read_file", "Read", Map.of("type", "object")));

        OpenAiResponsesModelClient officialClient = new OpenAiResponsesModelClient(HttpClient.newHttpClient(), mapper,
            URI.create("https://api.openai.com/v1/responses"), "key", "gpt-6-sol", Duration.ofSeconds(10), official);
        OpenAiResponsesModelClient relayClient = new OpenAiResponsesModelClient(HttpClient.newHttpClient(), mapper,
            URI.create("https://relay.example.test/v1/responses"), "key", "gpt-6-sol", Duration.ofSeconds(10), relay);
        OpenAiResponsesModelClient disabledClient = new OpenAiResponsesModelClient(HttpClient.newHttpClient(), mapper,
            URI.create("https://relay.example.test/v1/responses"), "key", "gpt-6-sol", Duration.ofSeconds(10),
            cacheDisabled);

        String officialKey = ModelRequestScope.within("main", "ses-gpt6", false, () -> String
            .valueOf(officialClient.requestBody(List.of(Message.user("hi")), defs).get("prompt_cache_key")));
        String relayKey = ModelRequestScope.within("main", "ses-gpt6", false,
            () -> String.valueOf(relayClient.requestBody(List.of(Message.user("hi")), defs).get("prompt_cache_key")));
        Map<String, Object> disabledBody = ModelRequestScope.within("main", "ses-gpt6", false,
            () -> disabledClient.requestBody(List.of(Message.user("hi")), defs));

        assertTrue(officialKey.startsWith("pilot-"), officialKey);
        assertEquals(officialKey, relayKey, "gpt-6-sol 经由 Responses 中转也必须发送一致的 prompt_cache_key");
        assertFalse(disabledBody.containsKey("prompt_cache_key"), "显式禁用缓存时不得发送 prompt_cache_key");

        List<String> bodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(raw);
            boolean rejected = raw.contains("prompt_cache_key");
            String payload = rejected ? "{\"error\":{\"message\":\"Unknown parameter: 'prompt_cache_key'\"}}"
                : "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}],\"usage\":{\"input_tokens\":10,\"output_tokens\":2}}";
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(rejected ? 400 : 200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses");
            OpenAiResponsesModelClient retryingRelay = new OpenAiResponsesModelClient(HttpClient.newHttpClient(),
                mapper, endpoint, "key", "gpt-6-sol", Duration.ofSeconds(10), relay);
            MeteredModelClient metered = new MeteredModelClient(retryingRelay, "ses-relay", "main", List.of(), r -> {
            });
            assertEquals("ok", metered.chat(List.of(Message.user("hello")), defs).content());
            assertEquals(2, bodies.size());
            assertTrue(bodies.get(0).contains("prompt_cache_key"));
            assertFalse(bodies.get(1).contains("prompt_cache_key"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void streamsSseTextReasoningEncryptedItemsToolCallsAndReplaysReasoningInCurrentTurn() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        String sse =
            """
                event: response.reasoning_summary_text.delta
                data: {"type":"response.reasoning_summary_text.delta","delta":"分析依赖"}

                event: response.output_item.done
                data: {"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"rs_1","summary":[{"type":"summary_text","text":"分析依赖"}],"encrypted_content":"enc_blob_1"}}

                event: response.output_text.delta
                data: {"type":"response.output_text.delta","delta":"开始读取"}

                event: response.output_item.added
                data: {"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"read_file","arguments":""}}

                event: response.function_call_arguments.delta
                data: {"type":"response.function_call_arguments.delta","item_id":"fc_1","output_index":1,"delta":"{\\"path\\":\\"pom.xml\\"}"}

                event: response.completed
                data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":40,"output_tokens":12}}}

                """;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] payload = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (var out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        try {
            OpenAiResponsesModelClient client = new OpenAiResponsesModelClient(HttpClient.newHttpClient(), mapper,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses"), "key", "o3-mini",
                Duration.ofSeconds(10), ModelProfile.generic()).withReasoningEffort("high");
            StringBuilder liveText = new StringBuilder();
            StringBuilder liveReasoning = new StringBuilder();
            ModelResponse response = client.chat(List.of(Message.user("检查 pom")),
                List.of(new ToolDefinition("read_file", "Read", Map.of("type", "object"))), liveText::append,
                liveReasoning::append);

            JsonNode req = mapper.readTree(requestBody.get());
            assertTrue(req.path("stream").asBoolean());
            assertEquals("reasoning.encrypted_content", req.path("include").get(0).asString());
            assertEquals("high", req.path("reasoning").path("effort").asString());
            assertEquals("开始读取", liveText.toString());
            assertEquals("分析依赖", liveReasoning.toString());
            assertEquals("pom.xml", response.toolCalls().getFirst().args().get("path"));
            assertEquals(ModelResponse.FinishReason.TOOL_CALLS, response.finishReason());
            assertEquals("分析依赖", ReasoningEnvelope.displayText(response.reasoningContent()));

            // 下一轮工具链应原样回放 encrypted_content reasoning item，上一真实用户轮次不回放
            Map<String,
                Object> nextBody = client.requestBody(
                    List.of(Message.user("旧问题"),
                        Message.assistant("", List.of(new ToolCall("old", "read_file", Map.of("path", "A.java"))),
                            response.reasoningContent()),
                        Message.tool("old", "a"), Message.user("新问题"),
                        Message.assistant("开始读取", response.toolCalls(), response.reasoningContent()),
                        Message.tool("call_1", "<project/>")),
                    List.of(new ToolDefinition("read_file", "Read", Map.of("type", "object"))));
            JsonNode input = mapper.valueToTree(nextBody).path("input");
            long reasoningCount = 0;
            for (JsonNode item : input) {
                if ("reasoning".equals(item.path("type").asString())) {
                    reasoningCount++;
                    assertEquals("enc_blob_1", item.path("encrypted_content").asString());
                }
            }
            assertEquals(1, reasoningCount, "仅应在当前真实用户轮次回放 encrypted reasoning item");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void classifiesFailedResponsesAndHandlesRefusalParts() throws Exception {
        HttpServer rateLimitServer = server(new AtomicReference<>(), """
            {"status":"failed","error":{"code":"rate_limit_exceeded","message":"Rate limit reached"}}
            """);
        rateLimitServer.start();
        try {
            ModelClientException err = Assertions.assertThrows(ModelClientException.class,
                () -> client(rateLimitServer).chat(List.of(Message.user("hi")), List.of()));
            assertEquals(ModelFailureKind.TRANSIENT, err.kind());
            assertEquals(429, err.statusCode());
            assertTrue(err.getMessage().contains("rate_limit_exceeded"), err.getMessage());
        } finally {
            rateLimitServer.stop(0);
        }

        HttpServer overflowServer = server(new AtomicReference<>(), """
            {"status":"failed","error":{"code":"context_length_exceeded","message":"Input exceeds context window"}}
            """);
        overflowServer.start();
        try {
            ModelClientException err = Assertions.assertThrows(ModelClientException.class,
                () -> client(overflowServer).chat(List.of(Message.user("hi")), List.of()));
            assertEquals(ModelFailureKind.CONTEXT_OVERFLOW, err.kind());
        } finally {
            overflowServer.stop(0);
        }

        HttpServer refusalServer = server(new AtomicReference<>(),
            """
                {"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":"Cannot assist with that."}]}]}
                """);
        refusalServer.start();
        try {
            ModelResponse resp = client(refusalServer).chat(List.of(Message.user("hi")), List.of());
            assertEquals("Cannot assist with that.", resp.content());
            assertEquals(ModelResponse.FinishReason.CONTENT_FILTER, resp.finishReason());
        } finally {
            refusalServer.stop(0);
        }
    }

    @Test
    void streamsCompletedFallbackCollectsMultipleFunctionCalls() throws Exception {
        String sse =
            """
                event: response.completed
                data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","id":"fc_1","call_id":"call_1","name":"read_file","arguments":"{\\"path\\":\\"a.java\\"}"},{"type":"function_call","id":"fc_2","call_id":"call_2","name":"list_dir","arguments":"{\\"path\\":\\".\\"}"}]}}

                """;
        HttpServer sseServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        sseServer.createContext("/v1/responses", exchange -> {
            byte[] payload = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (var out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        sseServer.start();
        try {
            OpenAiResponsesModelClient c =
                new OpenAiResponsesModelClient(HttpClient.newHttpClient(), JsonMapper.builder().build(),
                    URI.create("http://localhost:" + sseServer.getAddress().getPort() + "/v1/responses"), "key",
                    "gpt-5", Duration.ofSeconds(10), ModelProfile.generic());
            ModelResponse resp = c.chat(List.of(Message.user("hi")), List.of(), d -> {
            }, r -> {
            });
            assertEquals(2, resp.toolCalls().size(), "response.completed 兜底循环必须保留全部 function_call，不能只收第一项");
            assertEquals("call_1", resp.toolCalls().get(0).callId());
            assertEquals("call_2", resp.toolCalls().get(1).callId());
        } finally {
            sseServer.stop(0);
        }
    }

    private static OpenAiResponsesModelClient client(HttpServer server) {
        return new OpenAiResponsesModelClient(HttpClient.newHttpClient(), JsonMapper.builder().build(),
            URI.create("http://localhost:" + server.getAddress().getPort() + "/v1/chat/completions"), "key",
            "test-model", Duration.ofSeconds(10), ModelProfile.generic());
    }

    private static HttpServer server(AtomicReference<String> requestBody, String response) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] payload = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (var output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        return server;
    }
}
