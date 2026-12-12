package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.WindowsJdkLoopbackSensitive;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.test.SseFixtureServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@WindowsJdkLoopbackSensitive
class OpenAiResponsesReplayTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final List<Message> PROMPT = List.of(Message.user("检查"));
    private static final String RESPONSE = """
        {"status":"completed","output":[
          {"type":"message","role":"assistant","phase":"commentary","content":[{"type":"output_text","text":"先看"}]},
          {"type":"reasoning","id":"rs_1","summary":[],"encrypted_content":"cipher-one"},
          {"type":"function_call","id":"fc_a","call_id":"a","name":"read_file","arguments":"{\\"path\\":\\"a\\"}"},
          {"type":"reasoning","id":"rs_2","encrypted_content":"cipher-two",
            "summary":[{"type":"summary_text","text":"摘要"}],"content":[{"type":"reasoning_text","text":"私密正文"}]},
          {"type":"message","role":"assistant","phase":"commentary","content":[{"type":"output_text","text":"再看"}]},
          {"type":"function_call","id":"fc_b","call_id":"b","name":"read_file","arguments":"{\\"path\\":\\"b\\"}"}
        ]}
        """;

    private static OpenAiResponsesModelClient client(URI endpoint, String key, String model) {
        return new OpenAiResponsesModelClient(HTTP, JSON, endpoint, key, model, Duration.ofSeconds(5),
            ModelProfile.generic(), Set.of());
    }

    private static List<Message> history(ModelResponse response) {
        Message assistant = Message.assistant(response.content(), response.toolCalls(), response.reasoningContent());
        Message restored = JSON.readValue(JSON.writeValueAsString(assistant), Message.class);
        return List.of(Message.user("检查"), restored, Message.tool("a", "A"), Message.tool("b", "B"),
            Message.user("继续"));
    }

    @Test
    void restoresStatelessOrderedItemsAfterPersistenceAndAnotherUserTurn() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            server.enqueueJson(200, RESPONSE).enqueueJson(200, RESPONSE);
            URI endpoint = URI.create(server.url("/v1/responses"));
            ModelResponse first = client(endpoint, "credentialA", "gpt-5.4").chat(PROMPT, List.of());
            assertEquals("先看再看", first.content());
            assertEquals("摘要", ReasoningEnvelope.displayText(first.reasoningContent()));
            assertFalse(first.reasoningContent().contains("私密正文"));
            assertFalse(first.reasoningContent().contains("credentialA"));
            StringBuilder text = new StringBuilder();
            StringBuilder reasoning = new StringBuilder();
            client(endpoint, "credentialA", "gpt-5.4").chat(history(first), List.of(), text::append, reasoning::append);
            assertEquals("先看再看", text.toString());
            assertEquals("摘要", reasoning.toString());
            JsonNode body = JSON.readTree(server.requests().getLast().body());
            assertFalse(body.path("store").asBoolean(true));
            assertFalse(body.has("previous_response_id"));
            JsonNode input = body.path("input");
            assertEquals("commentary", input.path(1).path("phase").asString());
            assertTrue(input.path(1).toString().contains("先看"));
            assertEquals("cipher-one", input.path(2).path("encrypted_content").asString());
            assertEquals("a", input.path(3).path("call_id").asString());
            assertEquals("cipher-two", input.path(4).path("encrypted_content").asString());
            assertTrue(input.path(5).toString().contains("再看"));
            assertEquals("b", input.path(6).path("call_id").asString());
            assertEquals("function_call_output", input.path(7).path("type").asString());
            assertEquals("继续", input.path(9).path("content").asString());
        }
    }

    @Test
    void rejectsStaleOrForeignCiphertextAndNeverRebuildsTrimmedMessages() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            server.enqueueJson(200, RESPONSE);
            URI endpoint = URI.create(server.url("/v1/responses"));
            var original = client(endpoint, "A", "gpt-5.4");
            ModelResponse first = original.chat(PROMPT, List.of());
            List<Message> chain = history(first).subList(0, 4);
            for (var changed : List.of(client(endpoint, "B", "gpt-5.4"), client(endpoint, "A", "gpt-5.5"),
                client(URI.create(server.url("/another/v1/responses")), "A", "gpt-5.4"))) {
                String input = JSON.writeValueAsString(changed.requestBody(chain, List.of()));
                assertFalse(input.contains("cipher-"));
                assertTrue(input.contains("function_call_output"));
            }
            var compressed = List.of(
                Message.user("摘要"), Message.assistant("缩短",
                    List.of(new ToolCall("a", "read_file", Map.of("path", "a"))), first.reasoningContent()),
                Message.tool("a", "A"));
            String shortBody = JSON.writeValueAsString(original.requestBody(compressed, List.of()));
            assertFalse(shortBody.contains("cipher-"));
            assertFalse(shortBody.contains("再看"));
            assertTrue(shortBody.contains("缩短"));
        }
    }

    @Test
    void genericRelayDoesNotInferOptionalFieldsFromAlias() {
        var client = client(URI.create("https://relay.invalid/v1"), "A", "tenant/gpt-5.4");
        assertFalse(client.requestBody(PROMPT, List.of()).containsKey("include"));
        client.withReasoningEffort("high");
        assertTrue(client.requestBody(PROMPT, List.of()).containsKey("reasoning"));
        var off = ModelRequestScope.withReasoningEffort("off", () -> client.requestBody(PROMPT, List.of()));
        assertFalse(off.containsKey("reasoning"));
        assertFalse(off.containsKey("include"));
    }

    @Test
    void explicitOpenAiSelectionUsesEachModelsEffortAndPreservesScopedOverrides() {
        URI endpoint = URI.create("https://relay.invalid/v1/responses");
        for (String model : List.of("gpt-5.4", "gpt-6.3-astra")) {
            ModelProfile profile =
                ModelProfile.resolve(endpoint, model, "openai", "auto", "", null, null, "short", null);
            var client = new OpenAiResponsesModelClient(HTTP, JSON, endpoint, "test", model, Duration.ofSeconds(5),
                profile, Set.of());
            var body =
                client.withReasoningEffort(model.equals("gpt-5.4") ? "off" : "max").requestBody(PROMPT, List.of());
            if (model.equals("gpt-5.4")) {
                assertEquals(Map.of("effort", "none"), body.get("reasoning"));
                assertFalse(body.containsKey("include"));
            } else {
                assertEquals(Map.of("effort", "max", "summary", "auto"), body.get("reasoning"));
                assertTrue(body.containsKey("include"));
            }
            var low = ModelRequestScope.withReasoningEffort("low", () -> client.requestBody(PROMPT, List.of()));
            assertEquals(Map.of("effort", "low", "summary", "auto"), low.get("reasoning"));
            assertEquals(body, client.requestBody(PROMPT, List.of()));
        }
    }

    @Test
    void deepSeekResponsesUseNativeEffortAndOnlyTheirOwnPlaintextReasoning() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            URI endpoint = URI.create(server.url("/v1/responses"));
            ModelProfile profile =
                ModelProfile.resolve(endpoint, "deepseek-flash", "deepseek", "auto", "", null, null, "short", null);
            var client = new OpenAiResponsesModelClient(HTTP, JSON, endpoint, "A", "deepseek-flash",
                Duration.ofSeconds(5), profile, Set.of());
            for (String effort : List.of("off", "low", "high", "max")) {
                var request = client.withReasoningEffort(effort).requestBody(PROMPT, List.of());
                assertEquals(Map.of("effort", "off".equals(effort) ? "none" : effort), request.get("reasoning"));
                assertFalse(request.containsKey("include"));
                assertFalse(request.containsKey("store"));
            }
            server.enqueueSse(
                """
                    data: {"type":"response.reasoning_text.delta","output_index":0,"delta":"分析"}

                    data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","id":"ds_r","content":[{"type":"reasoning_text","text":"分析"}],"encrypted_content":"foreign"},{"type":"message","content":[{"type":"output_text","text":"结论"}]}]}}

                    """);
            StringBuilder summary = new StringBuilder();
            var response = client.chat(PROMPT, List.of(), ignored -> {
            }, summary::append);
            assertEquals("分析", summary.toString());
            assertEquals("分析", ReasoningEnvelope.displayText(response.reasoningContent()));
            assertFalse(response.reasoningContent().contains("foreign"));
            var messages = List.of(Message.user("提问"), Message.assistant("结论", List.of(), response.reasoningContent()),
                Message.user("继续"));
            String next = JSON.writeValueAsString(client.requestBody(messages, List.of()));
            assertTrue(next.contains("reasoning_text"));
            assertFalse(next.contains("summary"));
            assertFalse(
                JSON.writeValueAsString(client(endpoint, "A", "deepseek-flash").requestBody(messages, List.of()))
                    .contains("分析"));
        }
    }

    @Test
    void onlySummaryIsVisibleAndUnencryptedItemsAreNotReplayed() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            server.enqueueSse(
                """
                    data: {"type":"response.reasoning_text.delta","delta":"不能外显"}

                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"rs","summary":[{"type":"summary_text","text":"公开"}]}}

                    data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","id":"rs","summary":[{"type":"summary_text","text":"公开"}]},{"type":"message","content":[{"type":"output_text","text":"你好"}]}]}}

                    """);
            var client = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4");
            StringBuilder summary = new StringBuilder();
            var response = client.chat(PROMPT, List.of(), ignored -> {
            }, summary::append);
            assertEquals("公开", summary.toString());
            var input = List.of(Message.user("提问"), Message.assistant("你好", List.of(), response.reasoningContent()));
            assertFalse(JSON.writeValueAsString(client.requestBody(input, List.of())).contains("公开"));
        }
    }

    @Test
    void interleavedSparseAndDuplicateEventsResolveInOutputOrder() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            server.enqueueSse(
                """
                    data: {"type":"response.output_item.added","output_index":3,"item":{"id":"fb","type":"function_call","call_id":"b","name":"b"}}

                    data: {"type":"response.output_item.added","output_index":1,"item":{"id":"fa","type":"function_call","call_id":"a","name":"a"}}

                    data: {"type":"response.function_call_arguments.delta","output_index":3,"sequence_number":3,"delta":"{\\"x\\":2}"}

                    data: {"type":"response.function_call_arguments.delta","output_index":3,"sequence_number":3,"delta":"{\\"x\\":2}"}

                    data: {"type":"response.function_call_arguments.done","item_id":"fa","arguments":"{}"}

                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"ra","encrypted_content":"cipher-a"}}

                    data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","id":"ra","encrypted_content":"cipher-a"},{"type":"function_call","id":"fa","name":"a","call_id":"a","arguments":"{}"},{"type":"reasoning","id":"rb","encrypted_content":"cipher-b"},{"type":"function_call","id":"fb","name":"b","call_id":"b","arguments":"{\\"x\\":2}"}]}}

                    """);
            var client = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4");
            var result = client.chat(PROMPT, List.of(), ignored -> {
            });
            assertEquals(List.of("a", "b"), result.toolCalls().stream().map(ToolCall::callId).toList());
            assertEquals(2, result.toolCalls().getLast().args().get("x"));
            assertTrue(result.reasoningContent().contains("cipher-b"));
        }
    }

    @Test
    void completedWithoutAnAnswerOrCallsIsNotAValidStop() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4");
            server.enqueueJson(200, "{\"status\":\"completed\",\"output\":[]}");
            server.enqueueJson(200, """
                {"status":"completed","output":[{"type":"reasoning","encrypted_content":"cipher-one"}]}
                """);
            server.enqueueSse("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n");
            assertEquals(ModelFailureKind.INCOMPLETE,
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of())).kind());
            for (int i = 0; i < 2; i++) {
                assertEquals(ModelFailureKind.INCOMPLETE,
                    assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                    })).kind());
            }
        }
    }

    @Test
    void refusesPhantomCallsOmittedByAnExplicitTerminalSnapshotAndTruncatedStreams() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4");
            String action =
                """
                    data: {"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","id":"f","call_id":"c","name":"edit_file"}}

                    data: {"type":"response.function_call_arguments.delta","output_index":1,"item_id":"f","delta":"{}"}

                    """;
            for (String output : List.of("[]",
                "[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"结束\"}]}]", "null", "{}")) {
                server.enqueueSse(
                    action + "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":"
                        + output + "}}\n\n");
            }
            server.enqueueSse(action + "data: [DONE]\n\n");
            for (int i = 0; i < 5; i++) {
                var failure = assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                }));
                assertEquals(ModelFailureKind.INCOMPLETE, failure.kind());
            }
            server.enqueueSse(
                action + "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n");
            assertEquals("c", client.chat(PROMPT, List.of(), ignored -> {
            }).toolCalls().getFirst().callId());
        }
    }

    @Test
    void absentOrNullArgumentsNeedRealDeltasAndNeverInventAnEmptyObject() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4");
            String format = """
                {"status":"completed","output":[{"type":"function_call","id":"f","call_id":"c","name":"edit_file"%s}]}
                """.strip();
            for (String field : List.of("", ",\"arguments\":null")) {
                String body = format.formatted(field);
                server.enqueueJson(200, body);
                server.enqueueSse("data: {\"type\":\"response.completed\",\"response\":" + body + "}\n\n");
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of()));
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                }));
            }
            server.enqueueJson(200, format.formatted(",\"arguments\":\"{}\""));
            assertEquals(Map.of(), client.chat(PROMPT, List.of()).toolCalls().getFirst().args());
            server.enqueueSse("data: {\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"f\","
                + "\"output_index\":0,\"delta\":\"{}\"}\n\n" + "data: {\"type\":\"response.completed\",\"response\":"
                + format.formatted("") + "}\n\n");
            assertEquals(Map.of(), client.chat(PROMPT, List.of(), ignored -> {
            }).toolCalls().getFirst().args());
        }
    }

    @Test
    void incompleteToolItemsNeverRunAndPreserveTheTerminalReasonAndUsage() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            server.enqueueSse(
                """
                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","status":"incomplete","call_id":"c","name":"edit_file","arguments":"{"}}

                    data: {"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"usage":{"input_tokens":9,"output_tokens":7}}}

                    """);
            var client = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4");
            var result = client.chat(PROMPT, List.of(), ignored -> {
            });
            assertTrue(result.toolCalls().isEmpty());
            assertEquals(ModelResponse.FinishReason.LENGTH, result.finishReason());
            assertEquals(new ModelUsage(9, 7, 0, true), result.usage());
        }
    }

    @Test
    void singleDataFrameAndBufferedJsonDeduplicateIdenticalItemsAndRejectConflictingIds() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            String first = """
                {"type":"function_call","id":"fc","call_id":"c","name":"read_file","arguments":"{}"}
                """.strip();
            String format = "{\"status\":\"completed\",\"output\":[%s,%s]}";
            String duplicate = format.formatted(first, first);
            String conflict = format.formatted(first, first.replace("\"c\"", "\"d\""));
            server.enqueueSse("data: " + duplicate + "\n\ndata: [DONE]\n\n");
            server.enqueueJson(200, duplicate);
            server.enqueueJson(200, conflict);
            var client = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4");
            assertEquals(1, client.chat(PROMPT, List.of(), ignored -> {
            }).toolCalls().size());
            assertEquals(1, client.chat(PROMPT, List.of()).toolCalls().size());
            var failure = assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of()));
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, failure.kind());
        }
    }

    @Test
    void sparseDoneEventsCompleteDeltasOnceAndPersistOnlyTheProvidersReasoningFormat() throws Exception {
        for (String provider : List.of("deepseek", "openai")) {
            try (SseFixtureServer server = SseFixtureServer.start()) {
                boolean deepSeek = "deepseek".equals(provider);
                String model = deepSeek ? "deepseek-flash" : "gpt-5.4";
                String event = deepSeek ? "reasoning_text" : "reasoning_summary_text";
                URI endpoint = URI.create(server.url("/v1/responses"));
                ModelProfile profile =
                    ModelProfile.resolve(endpoint, model, provider, "auto", "", null, null, "short", null);
                var client = new OpenAiResponsesModelClient(HTTP, JSON, endpoint, "test", model, Duration.ofSeconds(5),
                    profile, Set.of());
                for (boolean indexed : List.of(true, false)) {
                    String frames = """
                        data: {"type":"response.%1$s.delta","output_index":0,"delta":"思"}

                        data: {"type":"response.%1$s.done","output_index":0,"text":"思考"}

                        data: {"type":"response.%1$s.done","output_index":0,"text":"思考"}

                        data: {"type":"response.output_text.delta","output_index":1,"delta":"答"}

                        data: {"type":"response.output_text.done","output_index":1,"text":"答案"}

                        data: {"type":"response.output_text.done","output_index":1,"text":"答案"}

                        data: {"type":"response.completed","response":{"status":"completed"}}

                        """.formatted(event);
                    server.enqueueSse(indexed ? frames
                        : frames.replace("\"output_index\":0,", "").replace("\"output_index\":1,", ""));
                    StringBuilder text = new StringBuilder();
                    StringBuilder summary = new StringBuilder();
                    var response = client.chat(PROMPT, List.of(), text::append, summary::append);
                    assertEquals("答案", text.toString());
                    assertEquals(text.toString(), response.content());
                    assertEquals("思考", summary.toString());
                    assertEquals(summary.toString(), ReasoningEnvelope.displayText(response.reasoningContent()));
                    String input =
                        JSON.writeValueAsString(client.requestBody(
                            List.of(Message.user("测试"),
                                Message.assistant(response.content(), List.of(), response.reasoningContent())),
                            List.of()));
                    assertTrue(input.contains("答案"));
                    assertEquals(deepSeek, input.contains("思考"));
                }
            }
        }
    }

    @Test
    void incompleteSnapshotsMergePublicSummaryAndCipherWithoutCrossContamination() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            server.enqueueSse(
                """
                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"r","summary":[{"type":"summary_text","text":"摘要"}]}}

                    data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","id":"r","encrypted_content":"cipher-one"},{"type":"message","phase":"final_answer","content":[{"type":"output_text","text":"结果"}]}]}}

                    """);
            var client = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4");
            StringBuilder visible = new StringBuilder();
            var response = client.chat(PROMPT, List.of(), ignored -> {
            }, visible::append);
            assertEquals("摘要", visible.toString());
            assertEquals("摘要", ReasoningEnvelope.displayText(response.reasoningContent()));
            var followup = List.of(Message.user("检查"), Message.assistant("结果", List.of(), response.reasoningContent()),
                Message.user("继续"));
            var body = JSON.writeValueAsString(client.requestBody(followup, List.of()));
            assertTrue(body.contains("cipher-one"));
            assertTrue(body.contains("final_answer"));
        }
    }

    @Test
    void unboundLegacyCipherAndPlaintextNeverBecomeResponsesInput() {
        String legacy = ReasoningEnvelope.encodeOpenAiReasoningItems(JSON, List.of(
            Map.of("type", "reasoning", "summary", List.of(Map.of("text", "旧摘要")), "encrypted_content", "old-blob")));
        var messages = List.of(Message.user("开始"), Message.assistant("可见回答", List.of(), legacy),
            Message.assistant("后续", List.of(), "仅内部"));
        String wire = JSON.writeValueAsString(
            client(URI.create("https://relay.invalid/v1/responses"), "A", "gpt-5.4").requestBody(messages, List.of()));
        assertTrue(wire.contains("可见回答"));
        assertFalse(wire.contains("old-blob"));
        assertFalse(wire.contains("仅内部"));
        assertFalse(wire.contains("旧摘要"));
    }

    @Test
    void optionalFieldRejectionsOnlyDisableOneSentFieldForTheSelectedRoute() throws Exception {
        for (String rejected : List.of("reasoning.summary", "reasoning.effort", "include",
            "reasoning.encrypted_content")) {
            try (SseFixtureServer server = SseFixtureServer.start()) {
                URI endpoint = URI.create(server.url("/v1/responses"));
                var state = new ModelParameterState();
                var raw = client(endpoint, "A", "gpt-5.4").withReasoningEffort("high").withParameterState(state);
                var metered = new MeteredModelClient(raw, "session", "main", List.of(), ignored -> {
                });
                server.enqueueJson(422, """
                    {"error":{"param":"%s","code":"unsupported_parameter","message":"Unsupported parameter"}}
                    """.formatted(rejected));
                server.enqueueJson(200, RESPONSE);
                metered.chat(PROMPT, List.of(), ignored -> {
                });
                assertEquals(2, server.requests().size());
                JsonNode retry = JSON.readTree(server.requests().getLast().body());
                String key = "reasoning.encrypted_content".equals(rejected) ? "include" : rejected;
                assertEquals(Set.of(key), state.rejected());
                assertEquals(!key.equals("include"), retry.has("include"));
                assertEquals(!key.equals("reasoning.summary"), retry.path("reasoning").has("summary"));
                assertEquals(!key.equals("reasoning.effort"), retry.path("reasoning").has("effort"));
                assertFalse(retry.path("store").asBoolean(true));
                var other = client(endpoint, "B", "gpt-5.4").withReasoningEffort("high").requestBody(PROMPT, List.of());
                assertTrue(other.containsKey("include"));
                assertEquals(Map.of("summary", "auto", "effort", "high"), other.get("reasoning"));
            }
        }
    }

    @Test
    void invalidCipherRejectionRemovesJustTheCitedItemAndKeepsToolsAndFutureRequests() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var state = new ModelParameterState();
            var raw = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4").withReasoningEffort("high")
                .withParameterState(state);
            server.enqueueJson(200, RESPONSE);
            List<Message> chain = history(raw.chat(PROMPT, List.of()));
            var metered = new MeteredModelClient(raw, "session", "main", List.of(), ignored -> {
            });
            server.enqueueJson(400, """
                {"error":{"code":"invalid_encrypted_content","param":"input[2].encrypted_content","message":"invalid"}}
                """);
            server.enqueueJson(200, RESPONSE.replace("cipher-one", "fresh-cipher"));
            ModelResponse next = metered.chat(chain, List.of());
            assertEquals(3, server.requests().size());
            JsonNode retry = JSON.readTree(server.requests().getLast().body());
            assertTrue(retry.has("include"));
            assertEquals("high", retry.path("reasoning").path("effort").asString());
            assertTrue(retry.toString().contains("cipher-two"));
            assertFalse(retry.toString().contains("cipher-one"));
            assertTrue(retry.toString().contains("function_call_output"));
            assertTrue(raw.requestBody(history(next), List.of()).toString().contains("fresh-cipher"));
            assertTrue(state.rejected().isEmpty());
        }
    }

    @Test
    void unsentAmbiguousOrNonParameterFailuresNeverRetryOrChangeRouteState() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var state = new ModelParameterState();
            var raw = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4").withParameterState(state);
            var metered = new MeteredModelClient(raw, "session", "main", List.of(), ignored -> {
            });
            server.enqueueJson(400, "{\"error\":{\"message\":\"Unsupported parameter: reasoning.summary\"}}");
            server.enqueueJson(400, "{\"error\":{\"message\":\"Invalid reasoning input\"}}");
            server.enqueueJson(401, "{\"error\":{\"message\":\"Unsupported parameter: include\"}}");
            server.enqueueSse("""
                data: {"type":"response.output_text.delta","delta":"partial"}

                data: {"type":"error","message":"HTTP 400 Unsupported parameter: include"}

                """);
            for (int i = 0; i < 4; i++) {
                assertThrows(ModelClientException.class, () -> metered.chat(PROMPT, List.of(), ignored -> {
                }));
                assertEquals(i + 1, server.requests().size());
            }
            assertTrue(state.rejected().isEmpty());
        }
    }

    @Test
    void inconsistentTerminalsAndConflictingItemIdsCannotExecuteCalls() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            String call =
                """
                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"f1","call_id":"c1","name":"a","arguments":"{}"}}

                    """;
            String done = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n";
            server.enqueueSse(call + "data: {\"type\":\"response.cancelled\"}\n\n" + done);
            server.enqueueSse(call + done + done.replace("completed", "incomplete"));
            server.enqueueSse(call + call.replace("f1", "f2").replace("c1", "c2") + done);
            server.enqueueSse(call + done.replace("response.completed", "response.incomplete"));
            var client = client(URI.create(server.url("/v1/responses")), "A", "gpt-5.4");
            for (int i = 0; i < 4; i++) {
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                }));
            }
        }
    }
}
