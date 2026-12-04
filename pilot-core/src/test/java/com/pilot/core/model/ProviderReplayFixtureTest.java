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
