package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.test.SseFixtureServer;

import tools.jackson.databind.ObjectMapper;

/**
 * 三家模型协议离线录放回归（P1/P3 契约）：
 * 使用 {@link SseFixtureServer} 回放 3 家厂商 × 5 场景共 15 份本地 SSE fixture
 *（正常流、工具调用、推理增量、429 限流、断流不完整），作为 P3 Provider 收敛重构的不可破坏基线。
 */
class ProviderReplayFixtureTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final List<Message> PROMPT = List.of(Message.system("你是助手"), Message.user("开始"));

    @Test
    void responsesMergesEveryParallelCallAndFinalArgumentsWithoutReplayingCompletedItems() throws Exception {
        String first = """
            {"type":"function_call","id":"fc1","call_id":"c1","name":"read_file","arguments":"{\\"path\\":\\"a\\"}"}
            """.strip();
        String second = first.replace("fc1", "fc2").replace("c1", "c2").replace("\\\"a\\\"", "\\\"b\\\"");
        String completed = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":["
            + first + "," + second + "]}}\n\n";
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = new OpenAiResponsesModelClient(HTTP, MAPPER, URI.create(server.url("/v1/responses")), "k",
                "fixture", Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
            server.enqueueSse(completed);
            server.enqueueSse(
                """
                    data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc1","call_id":"c1","name":"read_file","arguments":""}}

                    data: {"type":"response.function_call_arguments.delta","item_id":"fc1","output_index":0,"delta":"{\\"path\\":"}

                    data: {"type":"response.function_call_arguments.done","item_id":"fc1","output_index":0,"arguments":"{\\"path\\":\\"a\\"}"}

                    """
                    + completed + completed);
            for (int i = 0; i < 2; i++) {
                ModelResponse response = client.chat(PROMPT, List.of(), ignored -> {
                });
                assertEquals(List.of("c1", "c2"), response.toolCalls().stream().map(ToolCall::callId).toList());
                assertEquals("a", response.toolCalls().getFirst().args().get("path"));
                assertEquals("b", response.toolCalls().getLast().args().get("path"));
            }
        }
    }

    @Test
    void responsesRejectsConflictingArgumentsAndIncompleteItemEvenIfResponseSaysCompleted() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = new OpenAiResponsesModelClient(HTTP, MAPPER, URI.create(server.url("/v1/responses")), "k",
                "fixture", Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
            server.enqueueSse(
                """
                    data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc1","call_id":"c1","name":"edit_file","arguments":""}}

                    data: {"type":"response.function_call_arguments.delta","item_id":"fc1","output_index":0,"delta":"{\\"path\\":\\"a\\"}"}

                    data: {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc1","call_id":"c1","name":"edit_file","arguments":"{\\"path\\":\\"b\\"}"}}

                    data: {"type":"response.completed","response":{"status":"completed","output":[]}}

                    """);
            server.enqueueJson(200,
                """
                    {"status":"completed","output":[{"type":"function_call","status":"incomplete","call_id":"c2","name":"edit_file","arguments":"{}"}]}
                    """);
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL,
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                })).kind());
            assertEquals(ModelFailureKind.INCOMPLETE,
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of())).kind());
        }
    }

    @Test
    void duplicateCallIdWithIdenticalPayloadDoesNotExecuteTwice() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = new OpenAiCompatibleModelClient(HTTP, MAPPER, URI.create(server.url("/v1/chat/completions")),
                "k", "fixture", Duration.ofSeconds(5));
            server.enqueueSse(
                """
                    data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c","function":{"name":"edit_file","arguments":"{\\"path\\":\\"a\\"}"}}]}}]}

                    data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"c","function":{"name":"edit_file","arguments":"{\\"path\\":\\"a\\"}"}}]},"finish_reason":"tool_calls"}]}

                    """);
            assertEquals(1, client.chat(PROMPT, List.of(), ignored -> {
            }).toolCalls().size());
            var nativeClient = new AnthropicMessagesModelClient(HTTP, MAPPER, URI.create(server.url("/v1/messages")),
                "k", "fixture", Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
            server.enqueueJson(200,
                """
                    {"stop_reason":"tool_use","content":[{"type":"tool_use","id":"c","name":"edit_file","input":{"path":"a"}},
                    {"type":"tool_use","id":"c","name":"edit_file","input":{"path":"a"}}]}
                    """);
            assertEquals(1, nativeClient.chat(PROMPT, List.of()).toolCalls().size());
        }
    }

    @Test
    void sameIndexFullReplayDoesNotDuplicateArgumentsOrCollapseLegitimateStringDeltas() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = new OpenAiCompatibleModelClient(HTTP, MAPPER, URI.create(server.url("/v1/chat/completions")),
                "k", "fixture", Duration.ofSeconds(5));
            server.enqueueSse(
                """
                    data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"edit_file","arguments":"{\\"path\\":\\"a\\"}"}}]}}]}

                    data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"edit_file","arguments":"{\\"path\\":\\"a\\"}"}}]}}]}

                    data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"b","function":{"name":"edit_file","arguments":"{\\"path\\":\\""}}]}}]}

                    data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"x"}}]}}]}

                    data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"x"}}]}}]}

                    data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\\"}"}}]},"finish_reason":"tool_calls"}]}

                    """);
            var calls = client.chat(PROMPT, List.of(), ignored -> {
            }).toolCalls();
            assertEquals(List.of("a", "xx"), calls.stream().map(call -> call.args().get("path")).toList());
        }
    }

    @Test
    void responseCompletionCannotPromoteAnEmptyStartEventToACall() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = new OpenAiResponsesModelClient(HTTP, MAPPER, URI.create(server.url("/v1/responses")), "k",
                "fixture", Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
            server.enqueueSse(
                """
                    data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc1","call_id":"c1","name":"edit_file","arguments":""}}

                    data: {"type":"response.completed","response":{"status":"completed","output":[]}}

                    """);
            assertEquals(ModelFailureKind.INCOMPLETE,
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                })).kind());
        }
    }

    @Test
    void rejectsMalformedNativeInputsAndUnmatchedStreamFragments() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = new AnthropicMessagesModelClient(HTTP, MAPPER, URI.create(server.url("/v1/messages")), "k",
                "fixture", Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
            server.enqueueJson(200, """
                {"stop_reason":"tool_use","content":[{"type":"tool_use","id":"c","name":"edit_file","input":["a"]}]}
                """);
            server.enqueueSse(
                """
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"c","name":"edit_file","input":{}}}

                    data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"path\\":"}}

                    data: {"type":"message_delta","delta":{"stop_reason":"tool_use"}}

                    """);
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL,
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of())).kind());
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL,
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                })).kind());
        }
    }

    @Test
    void scopedReasoningRejectionRetriesOnlyTheAffectedEndpointAndGeminiOffOverridesConfiguredBudget()
        throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var chat = new OpenAiCompatibleModelClient(HTTP, MAPPER, URI.create(server.url("/v1/chat/completions")),
                "k", "fixture", Duration.ofSeconds(5));
            var nativeClient = new AnthropicMessagesModelClient(HTTP, MAPPER, URI.create(server.url("/v1/messages")),
                "k", "fixture", Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
            for (ModelClient client : List.of(chat, nativeClient)) {
                String parameter = client == chat ? "reasoning_effort" : "output_config";
                server.enqueueJson(400, "{\"error\":{\"message\":\"Unknown parameter: " + parameter + "\"}}");
                server.enqueueJson(200,
                    client == chat ? "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"ok\"}}]}"
                        : "{\"stop_reason\":\"end_turn\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}");
                var metered = new MeteredModelClient(client, "group", "main", List.of(), ignored -> {
                });
                var response = ModelRequestScope.withReasoningEffort("high", () -> metered.chat(PROMPT, List.of()));
                assertEquals("ok", response.content());
                assertTrue(server.requests().get(server.requests().size() - 2).body().contains(parameter));
                assertFalse(server.lastRequest().body().contains(parameter));
            }
            var other = new OpenAiCompatibleModelClient(HTTP, MAPPER, URI.create(server.url("/other")), "k", "fixture",
                Duration.ofSeconds(5));
            assertTrue(ModelRequestScope.withReasoningEffort("high",
                () -> other.requestBody(PROMPT, List.of(), false).containsKey("reasoning_effort")));
            var gemini = WireModelClient
                .gemini(HTTP, MAPPER, URI.create(server.url("/v1beta")), "k", "gemini-2.5-pro", Duration.ofSeconds(5))
                .withThinking("enabled", 1024, "high");
            var attrs = ModelRequestScope.withReasoningEffort("off", () -> gemini.toWireRequest(PROMPT, List.of()))
                .getAttributes();
            assertEquals("off", attrs.get("thinkingMode"));
            assertFalse(attrs.containsKey("thinkingBudgetTokens"));
            assertEquals("enabled", gemini.toWireRequest(PROMPT, List.of()).getAttributes().get("thinkingMode"));
        }
    }

    @Test
    void openaiChatReplaysAllFiveRecordedScenarios() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = new OpenAiCompatibleModelClient(HTTP, MAPPER, URI.create(server.url("/v1/chat/completions")),
                "k", "gpt-4o", Duration.ofSeconds(5));

            // 1. 正常流
            server.enqueueResource(getClass(), "/fixtures/provider/openai-chat/normal-stream.sse");
            StringBuilder deltas = new StringBuilder();
            ModelResponse normal = client.chat(PROMPT, List.of(), deltas::append, ignored -> {
            });
            assertEquals("你好，世界！", normal.content());
            assertEquals("你好，世界！", deltas.toString());
            assertEquals(ModelResponse.FinishReason.STOP, normal.finishReason());

            // 2. 工具调用
            server.enqueueResource(getClass(), "/fixtures/provider/openai-chat/tool-call.sse");
            ModelResponse tool = client.chat(PROMPT, List.of(), ignored -> {
            }, ignored -> {
            });
            assertEquals(1, tool.toolCalls().size());
            assertEquals("read_file", tool.toolCalls().getFirst().name());
            assertEquals("README.md", tool.toolCalls().getFirst().args().get("path"));

            // 3. 推理增量
            server.enqueueResource(getClass(), "/fixtures/provider/openai-chat/reasoning-delta.sse");
            StringBuilder reasoning = new StringBuilder();
            ModelResponse withReason = client.chat(PROMPT, List.of(), ignored -> {
            }, reasoning::append);
            assertEquals("先分析问题。", reasoning.toString());
            assertEquals("最终结论。", withReason.content());

            // 4. 429 限流
            server.enqueueResource(getClass(), "/fixtures/provider/openai-chat/rate-limit-429.sse");
            ModelClientException rateLimited =
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                }, ignored -> {
                }));
            assertEquals(ModelFailureKind.TRANSIENT, rateLimited.kind());
            assertEquals(2000L, rateLimited.retryAfterMs());

            // 5. 断流不完整
            server.enqueueResource(getClass(), "/fixtures/provider/openai-chat/incomplete-stream.sse");
            ModelClientException incomplete =
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                }, ignored -> {
                }));
            assertEquals(ModelFailureKind.INCOMPLETE, incomplete.kind());
        }
    }

    @Test
    void anthropicMessagesReplaysAllFiveRecordedScenarios() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = new AnthropicMessagesModelClient(HTTP, MAPPER, URI.create(server.url("/v1/messages")), "k",
                "claude-sonnet-4", Duration.ofSeconds(5), ModelProfile.generic(), Set.of());

            // 1. 正常流
            server.enqueueResource(getClass(), "/fixtures/provider/anthropic-messages/normal-stream.sse");
            StringBuilder deltas = new StringBuilder();
            ModelResponse normal = client.chat(PROMPT, List.of(), deltas::append, ignored -> {
            });
            assertEquals("你好，Anthropic！", normal.content());
            assertEquals("你好，Anthropic！", deltas.toString());
            assertEquals(ModelResponse.FinishReason.STOP, normal.finishReason());

            // 2. 工具调用
            server.enqueueResource(getClass(), "/fixtures/provider/anthropic-messages/tool-call.sse");
            ModelResponse tool = client.chat(PROMPT, List.of(), ignored -> {
            }, ignored -> {
            });
            assertEquals(1, tool.toolCalls().size());
            assertEquals("read_file", tool.toolCalls().getFirst().name());
            assertEquals("pom.xml", tool.toolCalls().getFirst().args().get("path"));

            // 3. 推理增量 + 签名保留
            server.enqueueResource(getClass(), "/fixtures/provider/anthropic-messages/reasoning-delta.sse");
            StringBuilder reasoning = new StringBuilder();
            ModelResponse withReason = client.chat(PROMPT, List.of(), ignored -> {
            }, reasoning::append);
            assertEquals("深度推演中", reasoning.toString());
            assertTrue(withReason.reasoningContent().contains("sig_abc_123"));
            assertEquals("推演结论。", withReason.content());

            // 4. 429 限流
            server.enqueueResource(getClass(), "/fixtures/provider/anthropic-messages/rate-limit-429.sse");
            ModelClientException rateLimited =
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                }, ignored -> {
                }));
            assertEquals(ModelFailureKind.TRANSIENT, rateLimited.kind());
            assertEquals(3000L, rateLimited.retryAfterMs());

            // 5. 断流不完整
            server.enqueueResource(getClass(), "/fixtures/provider/anthropic-messages/incomplete-stream.sse");
            ModelClientException incomplete =
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                }, ignored -> {
                }));
            assertEquals(ModelFailureKind.INCOMPLETE, incomplete.kind());
        }
    }

    @Test
    void openaiResponsesReplaysAllFiveRecordedScenarios() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var client = new OpenAiResponsesModelClient(HTTP, MAPPER, URI.create(server.url("/v1/responses")), "k",
                "gpt-5", Duration.ofSeconds(5), ModelProfile.generic(), Set.of());

            // 1. 正常流
            server.enqueueResource(getClass(), "/fixtures/provider/openai-responses/normal-stream.sse");
            StringBuilder deltas = new StringBuilder();
            ModelResponse normal = client.chat(PROMPT, List.of(), deltas::append, ignored -> {
            });
            assertEquals("你好，Responses！", normal.content());
            assertEquals("你好，Responses！", deltas.toString());

            // 2. 工具调用
            server.enqueueResource(getClass(), "/fixtures/provider/openai-responses/tool-call.sse");
            ModelResponse tool = client.chat(PROMPT, List.of(), ignored -> {
            }, ignored -> {
            });
            assertEquals(1, tool.toolCalls().size());
            assertEquals("read_file", tool.toolCalls().getFirst().name());
            assertEquals("AGENTS.md", tool.toolCalls().getFirst().args().get("path"));

            // 3. 推理增量 + 密文回传保留
            server.enqueueResource(getClass(), "/fixtures/provider/openai-responses/reasoning-delta.sse");
            StringBuilder reasoning = new StringBuilder();
            ModelResponse withReason = client.chat(PROMPT, List.of(), ignored -> {
            }, reasoning::append);
            assertEquals("先核对依赖。", reasoning.toString());
            assertFalse(withReason.reasoningContent().isBlank());
            assertTrue(withReason.reasoningContent().contains("enc_xyz"));
            assertEquals("核对完成。", withReason.content());

            // 4. 429 限流
            server.enqueueResource(getClass(), "/fixtures/provider/openai-responses/rate-limit-429.sse");
            ModelClientException rateLimited =
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                }, ignored -> {
                }));
            assertEquals(ModelFailureKind.TRANSIENT, rateLimited.kind());
            assertEquals(4000L, rateLimited.retryAfterMs());

            // 5. 断流不完整
            server.enqueueResource(getClass(), "/fixtures/provider/openai-responses/incomplete-stream.sse");
            ModelClientException incomplete =
                assertThrows(ModelClientException.class, () -> client.chat(PROMPT, List.of(), ignored -> {
                }, ignored -> {
                }));
            assertEquals(ModelFailureKind.INCOMPLETE, incomplete.kind());
        }
    }
}
