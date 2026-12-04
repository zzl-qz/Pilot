package com.pilot.kit.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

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
        assertEquals("delta", frames.getFirst().event());
        assertEquals("line1\nline2", frames.getFirst().data());

        String fallbackJson = "{\"hello\":1}\n";
        String fallback =
            SseReader.readEventStream(new ByteArrayInputStream(fallbackJson.getBytes(StandardCharsets.UTF_8)),
                SseReader.DEFAULT_LIMITS, frames::add, raw -> "json:" + raw.strip(), () -> "ok");
        assertEquals("json:{\"hello\":1}", fallback);

        assertThrows(SseReader.LimitExceededException.class,
            () -> SseReader.readEventStream(new ByteArrayInputStream("1234567890\n".getBytes(StandardCharsets.UTF_8)),
                new SseReader.Limits(5, 100), frames::add, raw -> raw, () -> "ok"));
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
                List.of(WireRequest.WireMessage.system("你是助手"), WireRequest.WireMessage.user("检查 README")),
                List.of(new WireRequest.WireTool("read_file", "读取文件", Map.of("type", "object"))), Duration.ofSeconds(5),
                Duration.ofSeconds(5), Map.of());

            WireResponse res = client.stream(req, new WireResponse.DeltaSink(text::append, thought::append));
            assertEquals("先检索。", thought.toString());
            assertEquals("结果如下：", text.toString());
            assertEquals("tool_calls", res.finishReason());
            assertEquals(1, res.toolCalls().size());
            assertEquals("read_file", res.toolCalls().getFirst().name());
            assertEquals("README.md", res.toolCalls().getFirst().args().get("path"));
            assertEquals(12L, res.usage().inputTokens());
            assertEquals(4L, res.usage().cachedInputTokens());
            assertEquals(List.of("budget", "metrics", "metrics"), trace);
            assertTrue(server.requests().getFirst().path().contains("gemini-2.5-pro:streamGenerateContent"));
        }
    }
}
