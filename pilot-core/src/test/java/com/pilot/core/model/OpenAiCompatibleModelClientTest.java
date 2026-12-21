package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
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
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import com.pilot.core.WindowsJdkLoopbackSensitive;
import com.pilot.core.http.BoundedHttp;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@WindowsJdkLoopbackSensitive
class OpenAiCompatibleModelClientTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void completesEndpointPathFromBaseUrl() {
        URI root = URI.create("https://gateway.test");
        URI rootSlash = URI.create("https://gateway.test/");
        URI v1 = URI.create("https://gateway.test/v1");
        URI full = URI.create("https://gateway.test/v1/chat/completions");

        assertEquals(URI.create("https://gateway.test/v1/chat/completions"),
            OpenAiCompatibleModelClient.resolveEndpoint(root));
        assertEquals(URI.create("https://gateway.test/v1/chat/completions"),
            OpenAiCompatibleModelClient.resolveEndpoint(rootSlash));
        assertEquals(URI.create("https://gateway.test/v1/chat/completions"),
            OpenAiCompatibleModelClient.resolveEndpoint(v1));
        assertEquals(full, OpenAiCompatibleModelClient.resolveEndpoint(full));
        assertEquals(URI.create("https://gateway.test/custom/chat"),
            OpenAiCompatibleModelClient.resolveEndpoint(URI.create("https://gateway.test/custom/chat")));
    }

    /** 自建网关常把兼容层挂在 /api/llm/v1 这类前缀下：只认裸 /v1 会把 POST 打到网关根。 */
    @Test
    void completesChatPathForPrefixedV1Endpoints() {
        assertEquals(URI.create("https://gateway.test/api/llm/v1/chat/completions"),
            OpenAiCompatibleModelClient.resolveEndpoint(URI.create("https://gateway.test/api/llm/v1")));
        assertEquals(URI.create("https://gateway.test/api/llm/v1/chat/completions"),
            OpenAiCompatibleModelClient.resolveEndpoint(URI.create("https://gateway.test/api/llm/v1/")));
        // /v11、/service-v1 这类不是兼容层基址，仍原样使用
        assertEquals(URI.create("https://gateway.test/v11"),
            OpenAiCompatibleModelClient.resolveEndpoint(URI.create("https://gateway.test/v11")));
        assertEquals(URI.create("https://gateway.test/service-v1"),
            OpenAiCompatibleModelClient.resolveEndpoint(URI.create("https://gateway.test/service-v1")));
    }

    @Test
    void parsesToolCallsFromResponse() throws IOException {
        AtomicReference<String> captured = new AtomicReference<String>();
        HttpServer server = startServer(captured, 200,
            """
                {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"read_file","arguments":"{\\"path\\":\\"pom.xml\\"}"}},
                  {"id":"call_2","type":"function","function":{"name":"list_dir","arguments":"{\\"path\\":\\".\\"}"}}]}}]}
                """);
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("看看 pom")),
                List.of(new ToolDefinition("read_file", "读文件", Map.of("type", "object"))));

            assertEquals("", response.content());
            assertEquals(2, response.toolCalls().size());
            assertEquals("call_1", response.toolCalls().get(0).callId());
            assertEquals("read_file", response.toolCalls().get(0).name());
            assertEquals("pom.xml", response.toolCalls().get(0).args().get("path"));
            assertEquals("list_dir", response.toolCalls().get(1).name());
            assertEquals(ModelResponse.FinishReason.TOOL_CALLS, response.finishReason());

            JsonNode request = json.readTree(captured.get());
            assertEquals("test-model", request.get("model").asText());
            assertEquals("read_file", request.get("tools").get(0).get("function").get("name").asText());
            assertEquals("user", request.get("messages").get(0).get("role").asText());
        } finally {
            server.stop(0);
        }
    }

    /** 非流式响应里有的兼容端点把推理放在 reasoning 字段：也要收下来，否则下一轮没法回传。 */
    @Test
    void parsesReasoningFieldFromNonStreamingResponse() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200,
            "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"ok\",\"reasoning\":\"先想清楚\"}}]}");
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("开始")), List.of());

            assertEquals("ok", response.content());
            assertEquals("先想清楚", ReasoningEnvelope.displayText(response.reasoningContent()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void streamsReasoningSeparatelyFromTheAnswer() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            data: {"choices":[{"delta":{"reasoning_content":"先看分隔条"},"finish_reason":null}]}

            data: {"choices":[{"delta":{"content":"<think>再核对"},"finish_reason":null}]}

            data: {"choices":[{"delta":{"content":"宽度</think>可以拖"},"finish_reason":"stop"}]}

            data: [DONE]

            """);
        server.start();
        try {
            StringBuilder answer = new StringBuilder();
            StringBuilder reasoning = new StringBuilder();
            ModelResponse response =
                client(server).chat(List.of(Message.user("开始")), List.of(), answer::append, reasoning::append);
            assertEquals("可以拖", response.content());
            assertEquals("可以拖", answer.toString());
            assertEquals("先看分隔条再核对宽度", reasoning.toString());
            assertEquals("先看分隔条再核对宽度", ReasoningEnvelope.displayText(response.reasoningContent()),
                "流式 <think> 推理正文也必须写入 ModelResponse 缓冲");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void parsesStreamingLengthFinishReason() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            data: {"choices":[{"delta":{"content":"部分结果"},"finish_reason":null}]}

            data: {"choices":[{"delta":{},"finish_reason":"length"}]}

            data: [DONE]

            """);
        server.start();
        try {
            StringBuilder streamed = new StringBuilder();
            ModelResponse response = client(server).chat(List.of(Message.user("开始")), List.of(), streamed::append);
            assertEquals("部分结果", response.content());
            assertEquals("部分结果", streamed.toString());
            assertEquals(ModelResponse.FinishReason.LENGTH, response.finishReason());
        } finally {
            server.stop(0);
        }
    }

    /** 给界面的流式回调必须是增量：每帧只含新生成的字，不能把之前的内容重发一遍。 */
    @Test
    void streamsEachChunkOnlyOnceWithoutRepeatingEarlierText() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            data: {"choices":[{"delta":{"content":"第一段"},"finish_reason":null}]}

            data: {"choices":[{"delta":{"content":"第二段"},"finish_reason":null}]}

            data: {"choices":[{"delta":{"content":"第三段"},"finish_reason":"stop"}]}

            data: [DONE]

            """);
        server.start();
        try {
            List<String> frames = new ArrayList<String>();
            ModelResponse response = client(server).chat(List.of(Message.user("开始")), List.of(), frames::add);

            assertEquals(List.of("第一段", "第二段", "第三段"), frames, "每一帧必须是增量，不能把已经发过的内容再发一次");
            assertEquals("第一段第二段第三段", response.content());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void serializesAssistantToolCallsAndToolResults() throws IOException {
        AtomicReference<String> captured = new AtomicReference<String>();
        HttpServer server = startServer(captured, 200, """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"已完成"}}]}
            """);
        server.start();
        try {
            ToolCall call = new ToolCall("call_1", "read_file", Map.of("path", "pom.xml"));
            ModelResponse response = client(server).chat(List.of(Message.user("读 pom.xml"),
                Message.assistant("", List.of(call)), Message.tool("call_1", "1 | <project/>")), List.of());

            assertEquals("已完成", response.content());
            JsonNode messages = json.readTree(captured.get()).get("messages");
            assertTrue(messages.get(1).get("content").isNull());
            assertEquals("function", messages.get(1).get("tool_calls").get(0).get("type").asText());
            assertEquals("{\"path\":\"pom.xml\"}",
                messages.get(1).get("tool_calls").get(0).get("function").get("arguments").asText());
            assertEquals("call_1", messages.get(2).get("tool_call_id").asText());
            assertEquals("tool", messages.get(2).get("role").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void keepsExactTokenUsageWhenEndpointReportsIt() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"完成"}}],
             "usage":{"prompt_tokens":321,"completion_tokens":17,
               "completion_tokens_details":{"reasoning_tokens":9}}}
            """);
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("开始")), List.of());
            assertEquals(new ModelUsage(321, 17, 9, true), response.usage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void readsCachedTokensFromOpenAiStyleUsage() throws IOException {
        // OpenAI 风格：prompt_tokens 已包含缓存部分，缓存是分子，不能重复加进总输入
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"完成"}}],
             "usage":{"prompt_tokens":1000,"completion_tokens":17,
               "prompt_tokens_details":{"cached_tokens":800}}}
            """);
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("开始")), List.of());
            assertEquals(1000, response.usage().inputTokens(), "总输入已含缓存，再相加会虚增成本");
            assertEquals(800, response.usage().cachedInputTokens());
            assertEquals(0, response.usage().cacheWriteTokens(), "OpenAI 端点不返回缓存写入量");
            assertTrue(response.usage().exact());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void addsAnthropicCacheTokensBackIntoTotalInput() throws IOException {
        // Anthropic 风格：input_tokens 不含缓存，缓存量是加数
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"完成"}}],
             "usage":{"input_tokens":100,"completion_tokens":17,
               "cache_read_input_tokens":700,"cache_creation_input_tokens":200}}
            """);
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("开始")), List.of());
            assertEquals(1000, response.usage().inputTokens());
            assertEquals(700, response.usage().cachedInputTokens());
            assertEquals(200, response.usage().cacheWriteTokens());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void countsAnthropicCacheWriteWithoutRead() throws IOException {
        // 首次写入缓存：只有 creation 没有 read，仍按 Anthropic 口径处理
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"完成"}}],
             "usage":{"input_tokens":50,"completion_tokens":17,
               "cache_creation_input_tokens":250}}
            """);
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("开始")), List.of());
            assertEquals(300, response.usage().inputTokens());
            assertEquals(0, response.usage().cachedInputTokens());
            assertEquals(250, response.usage().cacheWriteTokens());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fallsBackToFlatCachedTokens() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"完成"}}],
             "usage":{"prompt_tokens":600,"completion_tokens":17,"cached_tokens":300}}
            """);
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("开始")), List.of());
            assertEquals(600, response.usage().inputTokens());
            assertEquals(300, response.usage().cachedInputTokens(), "网关把缓存量平铺时也要读到");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reportsZeroCacheWhenEndpointOmitsIt() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"完成"}}],
             "usage":{"prompt_tokens":321,"completion_tokens":17}}
            """);
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("开始")), List.of());
            assertEquals(321, response.usage().inputTokens());
            assertEquals(0, response.usage().cachedInputTokens());
            assertEquals(0d, response.usage().cacheHitRatio());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void clampsCacheAboveReportedInput() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"完成"}}],
             "usage":{"prompt_tokens":100,"completion_tokens":17,
               "prompt_tokens_details":{"cached_tokens":400}}}
            """);
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("开始")), List.of());
            assertEquals(100, response.usage().inputTokens());
            assertEquals(100, response.usage().cachedInputTokens(), "命中率不允许超过 100%");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsImageAttachmentAsMultimodalParts() throws IOException {
        Path image = Files.createTempFile("pilot-attach", ".png");
        writePng(image);
        AtomicReference<String> captured = new AtomicReference<String>();
        HttpServer server = startServer(captured, 200, """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"看到了"}}]}
            """);
        server.start();
        try {
            client(server).chat(
                List.of(Message.user("看这张截图", List.of(new Attachment("shot.png", "image/png", image.toString())))),
                List.of());

            JsonNode content = json.readTree(captured.get()).get("messages").get(0).get("content");
            assertTrue(content.isArray(), "带图片的用户消息应折叠成多模态数组");
            assertEquals("text", content.get(0).get("type").asText());
            assertEquals("image_url", content.get(1).get("type").asText());
            assertTrue(content.get(1).get("image_url").get("url").asText().startsWith("data:image/png;base64,"));
        } finally {
            server.stop(0);
            Files.deleteIfExists(image);
        }
    }

    @Test
    void keepsPlainTextWhenNoImageAttachment() {
        assertEquals("hi", OpenAiCompatibleModelClient.contentFor(Message.user("hi")));
    }

    @Test
    void preservesImagePositionBetweenText() throws IOException {
        Path image = Files.createTempFile("pilot-position", ".png");
        writePng(image);
        try {
            Message message = Message.user("beforeafter",
                List.of(new Attachment("image.png", "image/png", image.toString())), List.of(6));
            JsonNode content = json.valueToTree(OpenAiCompatibleModelClient.contentFor(message));
            assertEquals("before", content.get(0).get("text").asText());
            assertEquals("image_url", content.get(1).get("type").asText());
            assertEquals("after", content.get(2).get("text").asText());
        } finally {
            Files.deleteIfExists(image);
        }
    }

    @Test
    void degradesMissingUserImageToPlaceholderInsteadOfFailing() {
        // 附件保留策略可能清理掉旧图片；历史回放不能因为图片缺失整段发不出去
        Message message =
            Message.user("看这张截图", List.of(new Attachment("shot.png", "image/png", "C:\\不存在的目录\\shot.png")));

        JsonNode content = json.valueToTree(OpenAiCompatibleModelClient.contentFor(message));

        assertEquals("text", content.get(0).get("type").asText());
        assertEquals("text", content.get(1).get("type").asText(), "用户图片缺失也应降级为文字占位");
        assertTrue(content.get(1).get("text").asText().contains("图片已不存在"));
    }

    @Test
    void surfacesHttpErrorStatus() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 503, "{\"error\":\"overloaded\"}");
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("hi")), List.of()));
            assertTrue(exception.getMessage().contains("503"), exception.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsMalformedToolArguments() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":"","tool_calls":[
              {"id":"call_1","type":"function","function":{"name":"read_file","arguments":"{not json"}}]}}]}
            """);
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("hi")), List.of()));
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, exception.kind(),
                "工具调用参数偶发非法 JSON 应标记为可纠偏重试，不能直接判死整轮任务");
            assertTrue(exception.kind().retryable());
            assertTrue(exception.getMessage().contains("工具调用参数"), exception.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsResponseWithoutChoices() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, "{\"error\":{\"message\":\"bad key\"}}");
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("hi")), List.of()));
            assertTrue(exception.getMessage().contains("choices"), exception.getMessage());
        } finally {
            server.stop(0);
        }
    }

    /** 非流式响应缺有效 finish_reason 属于未完成，不能当成正常结束提交。 */
    @Test
    void rejectsNonStreamResponseWithoutFinishReason() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            {"choices":[{"message":{"role":"assistant","content":"半截"}}]}
            """);
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("hi")), List.of()));
            assertEquals(ModelFailureKind.INCOMPLETE, exception.kind());
        } finally {
            server.stop(0);
        }
    }

    /** 流在有效 finish_reason 到达前 EOF：半截工具调用不得返回给调用方执行。 */
    @Test
    void rejectsStreamEndedBeforeFinishReason() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200,
            """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read_file","arguments":"{}"}}]}}]}

                """);
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("hi")), List.of(), frame -> {
                }));
            assertEquals(ModelFailureKind.INCOMPLETE, exception.kind());
        } finally {
            server.stop(0);
        }
    }

    /** 只有 DONE、没有任何 finish_reason 不是有效终止信息。 */
    @Test
    void rejectsStreamWithOnlyDoneMarker() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, "data: [DONE]\n\n");
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("hi")), List.of(), frame -> {
                }));
            assertEquals(ModelFailureKind.INCOMPLETE, exception.kind());
        } finally {
            server.stop(0);
        }
    }

    /** 流式响应直接 EOF、没给 [DONE] 也没给 finish_reason，不能把截断回复补成 STOP 当成完成。 */
    @Test
    void prematureEndWithoutTerminationIsIncompleteNotStop() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            data: {"choices":[{"delta":{"content":"只生成了一半的回答"},"finish_reason":null}]}

            """);
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("开始")), List.of(), ignored -> {
                }));
            assertEquals(ModelFailureKind.INCOMPLETE, exception.kind(), "提前断流应判为可重试的网络错误，而不是把部分回复当成完整答复返回");
        } finally {
            server.stop(0);
        }
    }

    /** 断流时工具参数可能只收到一半：必须抛可重试错误，不能把它当 TOOL_CALLS 去执行。 */
    @Test
    void prematureEndWithPartialToolCallIsRetryableNotPermanent() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200,
            """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read_file","arguments":"{"}}],"finish_reason":null}}]}

                """);
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("读文件")), List.of(), ignored -> {
                }));
            assertEquals(ModelFailureKind.INCOMPLETE, exception.kind(), "断流下的半截工具调用属于网络问题，不应被误判成永久参数错误");
        } finally {
            server.stop(0);
        }
    }

    /** DONE 只标记传输结束，缺少 finish_reason 时不能确认业务输出完整。 */
    @Test
    void rejectsDoneOnlyStreamWithoutConfirmedFinish() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200,
            "data: {\"choices\":[{\"delta\":{\"content\":\"回答\"}}]}\n\ndata: [DONE]\n\n");
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("开始")), List.of(), ignored -> {
                }));
            assertEquals(ModelFailureKind.INCOMPLETE, exception.kind());
        } finally {
            server.stop(0);
        }
    }

    /** 响应头到达后后端不再发数据（半开连接）：看门狗应在空闲超时后关闭流，报为可重试网络错误，而不是无限等待。 */
    @Test
    void streamTimesOutWhenBackendStallsAfterHeaders() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(executor);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"开头\"},\"finish_reason\":null}]}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
                out.flush();
                // 发完第一个分片后保持连接、不再响应，制造半开卡死
                Thread.sleep(60_000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class, () -> client(server)
                .withIdleTimeout(Duration.ofMillis(300)).chat(List.of(Message.user("开始")), List.of(), ignored -> {
                }));
            assertEquals(ModelFailureKind.NETWORK, exception.kind());
            assertTrue(exception.getMessage().contains("超时"), exception.getMessage());
        } finally {
            server.stop(0);
            executor.shutdownNow();

        }
    }

    /** 异常端点给单条超长分片时，应在达到上限后停止读取，而不是整行驻留内存。 */
    @Test
    void rejectsOversizedStreamingLine() throws IOException {
        String oversized = "x".repeat(BoundedHttp.SSE_LINE_CHARS + 1);
        HttpServer server = startServer(new AtomicReference<>(), 200, "data: " + oversized + "\n\n");
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("开始")), List.of(), ignored -> {
                }));
            assertEquals(ModelFailureKind.PERMANENT, exception.kind());
            assertTrue(exception.getMessage().contains("SSE"), exception.getMessage());
        } finally {
            server.stop(0);
        }
    }

    /** 流式工具参数 JSON 非法时必须归类为 MALFORMED_TOOL_CALL，让 AgentLoop 触发纠偏重试而非直接判死。 */
    @Test
    void classifiesStreamingMalformedToolArgumentsAsRetryableMalformedToolCall() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200,
            """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read_file","arguments":"{broken"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """);
        server.start();
        try {
            ModelClientException exception = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("读文件")), List.of(), ignored -> {
                }));
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, exception.kind());
            assertTrue(exception.kind().retryable());
        } finally {
            server.stop(0);
        }
    }

    /** 流式工具调用兼容：空字符串参数、缺失 index（含续片）、JSON 对象型 arguments 及数值型 id/字符串 index。 */
    @Test
    void parsesStreamingToolCallsWithEmptyArgsMissingIndexObjectArgsAndTypeDrift() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200,
            """
                data: {"error":null,"choices":[{"delta":{"tool_calls":[{"id":"c1","function":{"name":"git_status","arguments":""}}]},"finish_reason":null}]}

                data: {"choices":[{"delta":{"tool_calls":[{"id":2,"function":{"name":"read_file","arguments":"{\\"path\\":"}}]},"finish_reason":null}]}

                data: {"choices":[{"delta":{"tool_calls":[{"function":{"arguments":"\\"pom.xml\\"}"}}]},"finish_reason":null}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":"2","id":"c3","function":{"name":"list_dir","arguments":{"path":"."}}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """);
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("检查")), List.of(), ignored -> {
            });
            assertEquals(3, response.toolCalls().size());
            assertEquals("git_status", response.toolCalls().get(0).name());
            assertEquals(Map.of(), response.toolCalls().get(0).args());
            assertEquals("2", response.toolCalls().get(1).callId());
            assertEquals("pom.xml", response.toolCalls().get(1).args().get("path"));
            assertEquals(".", response.toolCalls().get(2).args().get("path"));
        } finally {
            server.stop(0);
        }
    }

    /** 流式半截 JSON 帧归为 INCOMPLETE 可重试；SSE 鉴权 error 帧归为 PERMANENT；200 HTML 网关页归为 TRANSIENT 有界重试。 */
    @Test
    void classifiesTruncatedJsonFrameErrorFrameAndHtmlGatewayPage() throws IOException {
        HttpServer truncated =
            startServer(new AtomicReference<>(), 200, "data: {\"choices\":[{\"delta\":{\"content\":\"hi\n");
        truncated.start();
        try {
            ModelClientException e = assertThrows(ModelClientException.class,
                () -> client(truncated).chat(List.of(Message.user("hi")), List.of(), ignored -> {
                }));
            assertEquals(ModelFailureKind.INCOMPLETE, e.kind());
        } finally {
            truncated.stop(0);
        }

        HttpServer errFrame = startServer(new AtomicReference<>(), 200,
            "data: {\"error\":{\"message\":\"invalid api key\",\"type\":\"auth_error\"}}\n\n");
        errFrame.start();
        try {
            ModelClientException e = assertThrows(ModelClientException.class,
                () -> client(errFrame).chat(List.of(Message.user("hi")), List.of(), ignored -> {
                }));
            assertEquals(ModelFailureKind.PERMANENT, e.kind());
            assertTrue(e.getMessage().contains("invalid api key"));
        } finally {
            errFrame.stop(0);
        }

        HttpServer htmlPage =
            startServer(new AtomicReference<>(), 200, "<!DOCTYPE html><html><body>502 Bad Gateway</body></html>");
        htmlPage.start();
        try {
            ModelClientException e = assertThrows(ModelClientException.class,
                () -> client(htmlPage).chat(List.of(Message.user("hi")), List.of(), ignored -> {
                }));
            assertEquals(ModelFailureKind.TRANSIENT, e.kind());
            assertTrue(e.getMessage().contains("HTML"));
        } finally {
            htmlPage.stop(0);
        }
    }

    /** 代码块和行内反引号里的 <think> 字面量不应被误拆进推理通道。 */
    @Test
    void ignoresLiteralThinkTagInsideMarkdownCodeFenceAndInlineBackticks() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200,
            """
                data: {"choices":[{"delta":{"content":"用 `<think>` 或：\\n```xml\\n<think>示例</think>\\n```\\n完成"},"finish_reason":"stop"}]}

                data: [DONE]

                """);
        server.start();
        try {
            StringBuilder answer = new StringBuilder();
            StringBuilder reasoning = new StringBuilder();
            ModelResponse response =
                client(server).chat(List.of(Message.user("解释标签")), List.of(), answer::append, reasoning::append);
            assertEquals("", reasoning.toString());
            assertEquals("", ReasoningEnvelope.displayText(response.reasoningContent()));
            assertTrue(response.content().contains("<think>示例</think>"));
            assertTrue(response.content().contains("`<think>`"));
        } finally {
            server.stop(0);
        }
    }

    /** 显式绑定 ModelCapacity 的客户端不受全局 ModelCapacity.active() 影响。 */
    @Test
    void boundCapacityOverridesGlobalActiveCapacity() {
        ModelCapacity.activate(ModelCapacity.of(200_000L, 16_000));
        try {
            var bound = new OpenAiCompatibleModelClient(HttpClient.newHttpClient(), json,
                URI.create("https://gateway.test/v1/chat/completions"), "key", "backup")
                .withCapacity(ModelCapacity.of(32_000L, 4_000));
            assertEquals(4_000, bound.requestBody(List.of(Message.user("hi")), List.of(), false).get("max_tokens"));
        } finally {
            ModelCapacity.activate(null);
        }
    }

    /** LiteLLM/Gemini/vLLM/Ollama 等网关会在每个流式分片重复 id 与 name，不能拼接成 call_1call_1 / read_fileread_file。 */
    @Test
    void deduplicatesRepeatedToolCallIdsAndNamesInStreamingDeltas() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200,
            """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read_file","arguments":"{\\"path\\":"}}]},"finish_reason":null}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read_file","arguments":"\\"README.md\\"}"}}]},"finish_reason":null}]}

                data: {"choices":[{"delta":{"tool_calls":[{"id":"call_2","function":{"name":"list_dir","arguments":"{\\"path\\":"}}]},"finish_reason":null}]}

                data: {"choices":[{"delta":{"tool_calls":[{"id":"call_2","function":{"name":"list_dir","arguments":"\\".\\"}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """);
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("检查")), List.of(), ignored -> {
            });
            assertEquals(2, response.toolCalls().size());
            assertEquals("call_1", response.toolCalls().get(0).callId());
            assertEquals("read_file", response.toolCalls().get(0).name());
            assertEquals("README.md", response.toolCalls().get(0).args().get("path"));
            assertEquals("call_2", response.toolCalls().get(1).callId());
            assertEquals("list_dir", response.toolCalls().get(1).name());
            assertEquals(".", response.toolCalls().get(1).args().get("path"));
        } finally {
            server.stop(0);
        }
    }

    /** 部分代理忽略 stream=true 直接返回 200 JSON 补全结果；流式调用应平滑兜底而不是报 PERMANENT。 */
    @Test
    void acceptsNonSseJsonCompletionFallbackDuringStreaming() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200, """
            {"choices":[{"finish_reason":"end_turn","message":{"role":"assistant","content":"<think>先核对</think>最终答复"}}],
             "usage":{"prompt_tokens":12,"completion_tokens":5}}
            """);
        server.start();
        try {
            StringBuilder text = new StringBuilder();
            StringBuilder thinking = new StringBuilder();
            ModelResponse response =
                client(server).chat(List.of(Message.user("hi")), List.of(), text::append, thinking::append);
            assertEquals("最终答复", response.content());
            assertEquals("最终答复", text.toString());
            assertEquals("先核对", ReasoningEnvelope.displayText(response.reasoningContent()));
            assertEquals("先核对", thinking.toString());
            assertEquals(ModelResponse.FinishReason.STOP, response.finishReason());
        } finally {
            server.stop(0);
        }
    }

    /** 支持多行 data: 拼接的 SSE 事件以及非流式响应中的 <think> 分离。 */
    @Test
    void supportsMultilineSseDataFramesAndNonStreamingThinkSplit() throws IOException {
        HttpServer multiline = startServer(new AtomicReference<>(), 200, "data: {\"choices\":[{\"delta\":\n"
            + "data: {\"content\":\"分片\"},\"finish_reason\":\"stop\"}]}\n\n" + "data: [DONE]\n\n");
        multiline.start();
        try {
            StringBuilder text = new StringBuilder();
            ModelResponse response = client(multiline).chat(List.of(Message.user("hi")), List.of(), text::append);
            assertEquals("分片", response.content());
            assertEquals("分片", text.toString());
        } finally {
            multiline.stop(0);
        }

        HttpServer nonStream = startServer(new AtomicReference<>(), 200,
            "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"<think>内部推理</think>外部答案\"}}]}");
        nonStream.start();
        try {
            ModelResponse response = client(nonStream).chat(List.of(Message.user("hi")), List.of());
            assertEquals("外部答案", response.content());
            assertEquals("内部推理", ReasoningEnvelope.displayText(response.reasoningContent()));
        } finally {
            nonStream.stop(0);
        }
    }

    /** 超过 300 字符前缀的错误正文不能在分类前被截断，否则上下文超限会被误判为 PERMANENT。 */
    @Test
    void classifiesLongErrorBodyWithoutPreTruncation() throws IOException {
        String paddedOverflow = "{\"request_id\":\"" + "x".repeat(360)
            + "\",\"error\":{\"message\":\"This request exceeds the maximum number of tokens allowed\"}}";
        HttpServer server = startServer(new AtomicReference<>(), 400, paddedOverflow);
        server.start();
        try {
            ModelClientException error = assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("hi")), List.of()));
            assertEquals(ModelFailureKind.CONTEXT_OVERFLOW, error.kind());
        } finally {
            server.stop(0);
        }
    }

    /** 经由代理访问 OpenAI 推理模型应默认发 max_completion_tokens；被 400 拒绝输出上限参数时自动切换重试。 */
    @Test
    void selectsAndFallsBackOutputLimitParameterAutomatically() throws IOException {
        var reasoningClient = new OpenAiCompatibleModelClient(HttpClient.newHttpClient(), json,
            URI.create("https://openrouter.ai/api/v1/chat/completions"), "key", "openai/o3-mini");
        assertTrue(reasoningClient.requestBody(List.of(Message.user("hi")), List.of(), false)
            .containsKey("max_completion_tokens"));

        List<String> bodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(req);
            int status;
            String resp;
            if (req.contains("\"max_tokens\"")) {
                status = 400;
                resp =
                    "{\"error\":{\"message\":\"Unsupported parameter: 'max_tokens' is not supported with this model. Use 'max_completion_tokens' instead.\"}}";
            } else {
                status = 200;
                resp = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"ok\"}}]}";
            }
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            ModelResponse response = client(server).chat(List.of(Message.user("hi")), List.of());
            assertEquals("ok", response.content());
            assertEquals(2, bodies.size());
            assertTrue(bodies.get(0).contains("\"max_tokens\""));
            assertTrue(bodies.get(1).contains("\"max_completion_tokens\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emptyStopAndReasoningOnlyStopCannotFinishATask() throws IOException {
        for (String data : List.of("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"\"}}]}",
            "data: {\"choices\":[{\"finish_reason\":\"stop\",\"delta\":{\"reasoning_content\":\"thinking\"}}]}\n\n",
            "data: {\"choices\":[{\"finish_reason\":\"tool_calls\",\"delta\":{\"content\":\"done\"}}]}\n\n")) {
            HttpServer server = startServer(new AtomicReference<>(), 200, data);
            server.start();
            try {
                var failure = Assertions.assertThrows(ModelClientException.class,
                    () -> client(server).chat(List.of(Message.user("hi")), List.of(), ignored -> {
                    }));
                assertEquals(ModelFailureKind.INCOMPLETE, failure.kind());
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void mistralTextAndThinkingAreSeparateForJsonAndSse() throws IOException {
        String parts = """
            [{"type":"thinking","thinking":[{"type":"text","text":"plan"}]},{"type":"text","text":"answer"}]
            """.strip();
        for (boolean stream : List.of(true, false)) {
            String body = "{\"choices\":[{\"finish_reason\":\"stop\",\"" + (stream ? "delta" : "message")
                + "\":{\"content\":" + parts + "}}]}";
            HttpServer server =
                startServer(new AtomicReference<>(), 200, stream ? "data: " + body + "\n\ndata: [DONE]\n\n" : body);
            server.start();
            try {
                var c = client(server).withProfile(ModelProfile.resolve(URI.create("https://api.mistral.ai"),
                    "mistral-small-2603", "mistral", "auto", "", null, null, null, null));
                var input = List.of(Message.user("hi"));
                var response = stream ? c.chat(input, List.of(), ignored -> {
                }) : c.chat(input, List.of());
                assertEquals("answer", response.content());
                assertEquals("plan", ReasoningEnvelope.displayText(response.reasoningContent()));
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void refusesConflictingIdsWithinOneStreamIndex() throws IOException {
        HttpServer server = startServer(new AtomicReference<>(), 200,
            """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"write","arguments":"{"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"b","function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """);
        server.start();
        try {
            var failure = Assertions.assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("hi")), List.of(), ignored -> {
                }));
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, failure.kind());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void repairsTrailingCommaButRejectsConflictingCallIds() throws IOException {
        Map<String, Object> repaired = ModelHttp.parseToolArgs(json, "```json\n{\"path\":\"src/A.java\",}\n```\n说明文字");
        assertEquals("src/A.java", repaired.get("path"));

        String payload = """
            {"choices":[{"finish_reason":"tool_calls","message":{"content":"","tool_calls":[
              {"id":"","type":"function","function":{"name":"read_file","arguments":"{\\"path\\":\\"a.txt\\",}"}},
              {"id":"dup_1","type":"function","function":{"name":"read_file","arguments":"{\\"path\\":\\"b.txt\\"}"}},
              {"id":"dup_1","type":"function","function":{"name":"read_file","arguments":"{\\"path\\":\\"c.txt\\"}"}}
            ]}}]}
            """;
        HttpServer server = startServer(new AtomicReference<>(), 200, payload);
        server.start();
        try {
            var error = Assertions.assertThrows(ModelClientException.class,
                () -> client(server).chat(List.of(Message.user("hi")), List.of()));
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, error.kind());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void compressesOversizedImageAndDegradesUncompressibleHugeImageGracefully(
        @org.junit.jupiter.api.io.TempDir Path tempDir) throws IOException {
        Path pngPath = tempDir.resolve("big.png");
        BufferedImage image = new BufferedImage(1200, 900, BufferedImage.TYPE_INT_ARGB);
        var g = image.createGraphics();
        try {
            g.setColor(Color.BLUE);
            g.fillRect(0, 0, 1200, 900);
            for (int i = 0; i < 600; i += 4) {
                g.setColor(new Color((i * 37) % 255, (i * 19) % 255, (i * 73) % 255));
                g.drawLine(i, 0, 1199 - i, 899);
            }
        } finally {
            g.dispose();
        }
        ImageIO.write(image, "png", pngPath.toFile());
        long rawSize = Files.size(pngPath);
        assertTrue(rawSize > 20_000, "测试 PNG 应有足够体积");

        var attachment = new Attachment("big.png", "image/png", pngPath.toString());
        ModelHttp.ContentPart compressed = ModelHttp.imagePart(attachment, 15_000, 50_000);
        assertTrue(compressed instanceof ModelHttp.ImagePart, "大图应自动缩放压缩为 JPEG");
        ModelHttp.ImagePart imgPart = (ModelHttp.ImagePart)compressed;
        assertEquals("image/jpeg", imgPart.mimeType());
        assertTrue(Base64.getDecoder().decode(imgPart.base64()).length < rawSize);

        Path corruptHuge = tempDir.resolve("corrupt.png");
        Files.write(corruptHuge, new byte[2048]);
        var corruptAtt = new Attachment("corrupt.png", "image/png", corruptHuge.toString());
        ModelHttp.ContentPart degraded = ModelHttp.imagePart(corruptAtt, 512, 1024);
        assertTrue(degraded instanceof ModelHttp.TextPart text && text.text().contains("无法解码"));
    }

    private static void writePng(Path target) throws IOException {
        BufferedImage img = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        ImageIO.write(img, "png", target.toFile());
    }

    @Test
    void sendsReasoningEffortWhenConfiguredAndDisablesOn400Rejection() throws IOException {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startServer(captured, 200,
            "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}");
        server.start();
        try {
            OpenAiCompatibleModelClient client = client(server).withReasoningEffort("high");
            client.chat(List.of(Message.user("分析架构")), List.of());
            JsonNode first = json.readTree(captured.get());
            assertEquals("high", first.path("reasoning_effort").asString());

            ModelClientException rejected = ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, 0,
                "Unrecognized request argument supplied: reasoning_effort");
            assertTrue(client.disableRejectedCache(rejected));
            client.chat(List.of(Message.user("继续")), List.of());
            JsonNode second = json.readTree(captured.get());
            assertTrue(second.get("reasoning_effort") == null, "降级后不应再发 reasoning_effort");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void streamsIncrementalToolNameAndIdWithoutDroppingPrefixMatchingSingleChars() throws Exception {
        String sse =
            """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"git_","arguments":""}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"g","arguments":"{}"}}]}}]}

                data: {"choices":[{"finish_reason":"tool_calls","delta":{}}]}

                data: [DONE]

                """;
        HttpServer sseServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        sseServer.createContext("/v1/chat/completions", exchange -> {
            byte[] payload = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        sseServer.start();
        try {
            ModelResponse resp = client(sseServer).chat(List.of(Message.user("run")), List.of(), d -> {
            });
            assertEquals(1, resp.toolCalls().size());
            assertEquals("call_a", resp.toolCalls().getFirst().callId());
            assertEquals("git_g", resp.toolCalls().getFirst().name(), "当首片工具名以目标单字符开头时，后续增量单字符片段绝不得被错误丢弃");
        } finally {
            sseServer.stop(0);
        }
    }

    @Test
    void streamingUpstreamAccessForbiddenErrorFrameIsClassifiedAsTransientRetryable() throws Exception {
        String sse = "data: {\"error\":{\"message\":\"Upstream access forbidden, please contact administrator\"}}\n\n";
        HttpServer sseServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        sseServer.createContext("/v1/chat/completions", exchange -> {
            byte[] payload = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        sseServer.start();
        try {
            ModelClientException ex = assertThrows(ModelClientException.class,
                () -> client(sseServer).chat(List.of(Message.user("run")), List.of(), d -> {
                }));
            assertEquals(ModelFailureKind.TRANSIENT, ex.kind(), ex.getMessage());
            assertTrue(ex.kind().retryable());
        } finally {
            sseServer.stop(0);
        }
    }

    @Test
    void streamingKeepaliveOnlyTriggersRetryableIdleTimeoutAndRecoversOnRetry() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        AtomicReference<IOException> disconnectError = new AtomicReference<>();
        HttpServer sseServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sseServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        sseServer.createContext("/v1/chat/completions", exchange -> {
            int attempt = attempts.incrementAndGet();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                if (attempt == 1) {
                    byte[] keepalive = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
                    for (int i = 0; i < 60; i++) {
                        out.write(keepalive);
                        out.flush();
                        try {
                            Thread.sleep(35);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    return;
                }
                String okSse =
                    "data: {\"choices\":[{\"delta\":{\"content\":\"recovered\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
                out.write(okSse.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException e) {
                disconnectError.set(e);
            }
        });
        sseServer.start();
        try {
            OpenAiCompatibleModelClient raw =
                new OpenAiCompatibleModelClient(HttpClient.newHttpClient(), JsonMapper.builder().build(),
                    URI.create("http://127.0.0.1:" + sseServer.getAddress().getPort() + "/v1/chat/completions"),
                    "test-key", "test-model", Duration.ofSeconds(5)).withIdleTimeout(Duration.ofMillis(250));
            long start = System.nanoTime();
            ModelClientException ex = assertThrows(ModelClientException.class,
                () -> raw.chat(List.of(Message.user("hello")), List.of(), d -> {
                }));
            assertEquals(ModelFailureKind.NETWORK, ex.kind(), ex.getMessage());
            assertTrue(ex.kind().retryable(), "流式空闲超时必须标记为可重试");
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1500);

            ModelResponse retried = raw.chat(List.of(Message.user("hello")), List.of(), d -> {
            });
            assertEquals("recovered", retried.content());
            assertEquals(2, attempts.get());
        } finally {
            sseServer.stop(0);
        }
    }

    @Test
    void streamingKeepaliveBeforeFirstEventPreventsFalseIdleTimeout() throws Exception {
        HttpServer sseServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sseServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        sseServer.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                byte[] keepalive = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
                for (int i = 0; i < 8; i++) {
                    out.write(keepalive);
                    out.flush();
                    try {
                        Thread.sleep(40);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                String okSse =
                    "data: {\"choices\":[{\"delta\":{\"content\":\"after-keepalive\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
                out.write(okSse.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
        sseServer.start();
        try {
            OpenAiCompatibleModelClient raw =
                new OpenAiCompatibleModelClient(HttpClient.newHttpClient(), JsonMapper.builder().build(),
                    URI.create("http://127.0.0.1:" + sseServer.getAddress().getPort() + "/v1/chat/completions"),
                    "test-key", "gpt-6-sol", Duration.ofSeconds(5)).withFirstEventTimeout(Duration.ofMillis(200))
                    .withIdleTimeout(Duration.ofMillis(150)).withHeartbeatLimit(Duration.ofMillis(1200));
            ModelResponse response = raw.chat(List.of(Message.user("hello")), List.of(), d -> {
            });
            assertEquals("after-keepalive", response.content());
        } finally {
            sseServer.stop(0);
        }
    }

    private static OpenAiCompatibleModelClient client(HttpServer server) {
        return new OpenAiCompatibleModelClient(HttpClient.newHttpClient(), JsonMapper.builder().build(),
            URI.create("http://localhost:" + server.getAddress().getPort() + "/v1/chat/completions"), "test-key",
            "test-model");
    }

    private static HttpServer startServer(AtomicReference<String> captured, int status, String responseBody)
        throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            captured.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        return server;
    }
}
