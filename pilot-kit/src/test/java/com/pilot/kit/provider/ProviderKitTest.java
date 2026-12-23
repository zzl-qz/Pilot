package com.pilot.kit.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.kit.provider.gemini.GeminiGenerateContentAdapter;
import com.pilot.kit.provider.model.WireAttachment;
import com.pilot.kit.provider.model.WireMessage;
import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireResponse;
import com.pilot.kit.provider.model.WireTool;
import com.pilot.kit.test.SseFixtureRecorder;
import com.pilot.kit.test.SseFixtureServer;

import tools.jackson.databind.ObjectMapper;

class ProviderKitTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Test
    void sseReaderHandlesFramesCommentsJsonFallbackAndLineLimits() throws Exception {
        String sse = ": ping\nevent: delta\ndata: line1\ndata: line2\n\n";
        List<SseReader.Frame> frames = new ArrayList<>();
        String done = SseReader.readEventStream(new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
            SseReader.DEFAULT_LIMITS, frames::add, raw -> "json:" + raw, () -> "ok");
        assertEquals("ok", done);
        assertEquals(1, frames.size());
        assertEquals("delta", frames.getFirst().getEvent());
        assertEquals("line1\nline2", frames.getFirst().getData());

        String fallbackJson = "{\"hello\":1}\n";
        String fallback =
            SseReader.readEventStream(new ByteArrayInputStream(fallbackJson.getBytes(StandardCharsets.UTF_8)),
                SseReader.DEFAULT_LIMITS, frames::add, raw -> "json:" + raw.strip(), () -> "ok");
        assertEquals("json:{\"hello\":1}", fallback);

        assertThrows(SseReader.LimitExceededException.class,
            () -> SseReader.readEventStream(new ByteArrayInputStream("1234567890\n".getBytes(StandardCharsets.UTF_8)),
                new SseReader.Limits(5, 100), frames::add, raw -> raw, () -> "ok"));

        // 线程已置中断位时，SSE 读行应立刻抛 InterruptedIOException 而不是继续消费缓冲行
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedIOException.class,
                () -> SseReader.readEventStream(
                    new ByteArrayInputStream("data: still-here\n\n".getBytes(StandardCharsets.UTF_8)),
                    SseReader.DEFAULT_LIMITS, frames::add, raw -> raw, () -> "ok"));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void geminiAdapterRunsThroughWireClientWithMiddlewareAndRetry() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            List<String> trace = new ArrayList<>();
            WireMiddleware budget = (req, sink, next) -> {
                trace.add("budget");
                return next.proceed(req, sink);
            };
            WireMiddleware metrics = (req, sink, next) -> {
                trace.add("metrics");
                return next.proceed(req, sink);
            };
            var adapter = new GeminiGenerateContentAdapter(MAPPER, URI.create(server.url("/v1beta")), "gm-key");
            var client = new WireClient(HTTP, adapter,
                List.of(budget, WireMiddleware.retry(2, ms -> trace.add("sleep:" + ms)), metrics));

            // 1. 首次 429 自动退避重试，第二次流式返回思考 + 正文 + 工具调用 + 用量
            server.enqueue(new SseFixtureRecorder.RecordedResponse(429, "application/json", Map.of("Retry-After", "0"),
                "{\"error\":{\"message\":\"rate limited\"}}"));
            server.enqueueSse(
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"先检索。\"}]}}]}\n\n"
                    + "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"结果如下：\"},"
                    + "{\"functionCall\":{\"name\":\"read_file\",\"args\":{\"path\":\"README.md\"}}}]},"
                    + "\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":12,"
                    + "\"candidatesTokenCount\":8,\"cachedContentTokenCount\":4}}\n\n");

            StringBuilder text = new StringBuilder();
            StringBuilder thought = new StringBuilder();
            WireRequest req = new WireRequest("gemini-2.5-pro",
                List.of(WireMessage.system("你是助手"), WireMessage.user("检查 README")),
                List.of(new WireTool("read_file", "读取文件", Map.of("type", "object"))), Duration.ofSeconds(5),
                Duration.ofSeconds(5), Map.of());

            WireResponse res = client.stream(req, new WireDeltaSink(text::append, thought::append));
            assertEquals("先检索。", thought.toString());
            assertEquals("结果如下：", text.toString());
            assertEquals("tool_calls", res.getFinishReason());
            assertEquals(1, res.getToolCalls().size());
            assertEquals("read_file", res.getToolCalls().getFirst().getName());
            assertEquals("README.md", res.getToolCalls().getFirst().getArgs().get("path"));
            assertEquals(12L, res.getUsage().getInputTokens());
            assertEquals(4L, res.getUsage().getCachedInputTokens());
            assertEquals(List.of("budget", "metrics", "metrics"), trace);
            assertTrue(server.requests().getFirst().path().contains("gemini-2.5-pro:streamGenerateContent"));
        }
    }

    @Test
    void geminiAdapterEncodesAttachmentsThoughtSignaturesThinkingConfigAndSanitizesSchemas() throws Exception {
        try (SseFixtureServer server = SseFixtureServer.start()) {
            var adapter = new GeminiGenerateContentAdapter(MAPPER, URI.create(server.url("/v1beta")), "gm-key");
            var client = new WireClient(HTTP, adapter, List.of());

            server.enqueueSse("data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"推理中\"},"
                + "{\"functionCall\":{\"id\":\"fc_sig\",\"name\":\"edit_file\",\"args\":{\"path\":\"A.java\"}},"
                + "\"thoughtSignature\":\"sig_abc123\"}]},\"finishReason\":\"STOP\"}]}\n\n");
            server.enqueue(new SseFixtureRecorder.RecordedResponse(200, "application/json", Map.of(),
                "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"done\"}]},\"finishReason\":\"STOP\"}]}"));

            WireMessage imgMsg = new WireMessage("user", "看图修复", List.of(), null, "",
                List.of(new WireAttachment("image/png", "iVBORw0KGgo=", "shot.png")));
            Map<String, Object> rawSchema = Map.of("type", "object", "additionalProperties", false, "properties",
                Map.of("path", Map.of("type", List.of("string", "null"), "default", "a.txt")));
            WireRequest req1 = new WireRequest("gemini-3-pro", List.of(imgMsg),
                List.of(new WireTool("edit_file", "改文件", rawSchema)), Duration.ofSeconds(5),
                Duration.ofSeconds(5), Map.of("maxOutputTokens", 8192, "thinkingMode", "auto"));

            WireResponse res1 = client.stream(req1, WireDeltaSink.NOOP);
            assertEquals("sig_abc123", res1.getToolCalls().getFirst().getThoughtSignature());

            var req1Json = MAPPER.readTree(server.requests().getFirst().body());
            assertEquals("image/png",
                req1Json.path("contents").get(0).path("parts").get(1).path("inlineData").path("mimeType").asString());
            assertEquals(8192, req1Json.path("generationConfig").path("maxOutputTokens").asInt());
            assertTrue(req1Json.path("generationConfig").path("thinkingConfig").path("includeThoughts").asBoolean());
            var declParams = req1Json.path("tools").get(0).path("functionDeclarations").get(0).path("parameters");
            assertTrue(declParams.get("additionalProperties") == null, "应剔除 Gemini 不支持的 additionalProperties");
            assertEquals("string", declParams.path("properties").path("path").path("type").asString());
            assertTrue(declParams.path("properties").path("path").path("nullable").asBoolean());

            WireRequest req2 =
                new WireRequest("gemini-3-pro",
                    List.of(imgMsg,
                        new WireMessage("assistant", "", res1.getToolCalls(), null, res1.getReasoning(),
                            List.of()),
                        new WireMessage("tool", "ok", List.of(), "fc_sig", "", List.of())),
                    List.of(), Duration.ofSeconds(5), Duration.ofSeconds(5), Map.of("thinkingMode", "off"));
            client.call(req2);

            var req2Json = MAPPER.readTree(server.requests().get(1).body());
            assertEquals("sig_abc123",
                req2Json.path("contents").get(1).path("parts").get(0).path("thoughtSignature").asString());
            assertTrue(req2Json.path("generationConfig").get("thinkingConfig") == null, "显式 off 时不应发送 thinkingConfig");
        }
    }
}
