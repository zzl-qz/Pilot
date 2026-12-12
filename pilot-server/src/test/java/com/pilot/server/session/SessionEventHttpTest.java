package com.pilot.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.apache.coyote.AbstractProtocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.session.SessionService;
import com.pilot.server.session.events.SseStreamTransport;

/** 真实 Tomcat/Socket 验证非阻塞发送，MockMvc 的输出流不支持 WriteListener。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"pilot.store=memory", "pilot.events.send-timeout-ms=800", "pilot.events.queue-wait-ms=5000",
        "pilot.events.queue-bytes=1048576", "pilot.events.reference-bytes=524288",
        "pilot.events.session-connections=64"})
@com.pilot.server.WindowsJdkLoopbackSensitive
class SessionEventHttpTest {
    @org.springframework.beans.factory.annotation.Value("${local.server.port}")
    int port;
    @Autowired
    SessionService sessions;
    @Autowired
    SseStreamTransport eventTransport;
    @Autowired
    ServletWebServerApplicationContext application;

    @AfterEach
    void releasesSubscriptionsAndServletStreamsBeforeNextTest() throws Exception {
        await(() -> sessions.subscriberCount() == 0);
        await(() -> eventTransport.metrics().connections() == 0);
        var tomcat = (TomcatWebServer)application.getWebServer();
        var protocol = (AbstractProtocol<?>)tomcat.getTomcat().getConnector().getProtocolHandler();
        await(() -> protocol.getWaitingProcessorCount() == 0);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String root =
            Path.of(System.getProperty("java.io.tmpdir"), "pilot-stream-http-" + UUID.randomUUID()).toString();
        registry.add("pilot.data.dir", () -> root);
    }

    private Socket open(String path) throws Exception {
        Socket socket = new Socket();
        socket.setReceiveBufferSize(1024);
        socket.connect(new InetSocketAddress("127.0.0.1", port));
        socket.setSoTimeout(5000);
        socket.getOutputStream()
            .write(("GET " + path + " HTTP/1.1\r\nHost: localhost:" + port + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        return socket;
    }

    private String readUntil(Socket socket, String marker) throws Exception {
        BufferedReader reader =
            new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder text = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            text.append(line).append('\n');
            if (text.indexOf(marker) >= 0) {
                break;
            }
        }
        return text.toString();
    }

    private static AssistantBlockEvent textBlock(int seq, String text) {
        return AssistantBlockEvent.settledText("r:0:" + seq, seq, 1, text, AssistantBlockPhase.FINAL);
    }

    @Test
    void historyAndCursorReplayUseActualHttp() throws Exception {
        String id = sessions.createSession("真实回放").id();
        var run = sessions.sendMessage(id, "你好");
        sessions.publish(id, run.runId(), textBlock(0, "世界"));
        try (Socket all = open("/api/sessions/" + id + "/events?after=0&revision=0")) {
            String text = readUntil(all, "\"sequence\":2");
            assertTrue(text.contains("200"), text);
            assertTrue(text.contains("event:stream.ready"));
            assertTrue(text.contains("event:run.started"));
            assertTrue(text.contains("event:assistant.block"));
        }
        try (Socket after = open("/api/sessions/" + id + "/events?after=1&revision=0")) {
            String text = readUntil(after, "\"sequence\":2");
            assertFalse(text.contains("event:run.started"));
            assertTrue(text.contains("event:assistant.block"));
        } finally {
            sessions.delete(id);
        }
    }

    @Test
    void staleVersionReceivesResetAndLargeEventUsesFetchWithoutAdvancingCursor() throws Exception {
        String id = sessions.createSession("版本与大事件").id();
        sessions.publish(id, "run", textBlock(0, "长".repeat(100_000)));
        try (Socket socket = open("/api/sessions/" + id + "/events?after=0&revision=0")) {
            String text = readUntil(socket, "\"sequence\":1");
            assertTrue(text.contains("event:stream.event"), text);
            assertFalse(text.contains("id:1\n"));
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sessions/" + id + "/events/1?revision=0"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("长".repeat(1000)));
        }
        sessions.dropEventsFrom(id, 1);
        try (Socket socket = open("/api/sessions/" + id + "/events?after=1&revision=0")) {
            String text = readUntil(socket, "\"historyRevision\":1");
            assertTrue(text.contains("event:stream.reset"), text);
        } finally {
            sessions.delete(id);
        }
    }

    @Test
    void compactHistoryOmitsToolOutputButDetailEndpointReturnsIt() throws Exception {
        String id = sessions.createSession("按需读取操作详情").id();
        String output = "大段操作输出\n" + "正文".repeat(20_000);
        var run = sessions.sendMessage(id, "检查历史");
        sessions.publish(id, run.runId(), new ToolCompleted("call-1", output, 12));
        try (HttpClient client = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + port + "/api/sessions/" + id;
            var compact =
                client.send(HttpRequest.newBuilder(URI.create(base + "/history?compactTools=true&limit=20")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, compact.statusCode());
            assertTrue(compact.body().contains("\"detailAvailable\":true"));
            assertFalse(compact.body().contains("正文".repeat(100)));

            var full = client.send(HttpRequest.newBuilder(URI.create(base + "/history?limit=20")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertTrue(full.body().contains("正文".repeat(100)), "默认历史接口保留兼容性");

            var detail = client.send(HttpRequest.newBuilder(URI.create(base + "/events/2?revision=0")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, detail.statusCode());
            assertTrue(detail.body().contains("正文".repeat(100)));
        } finally {
            sessions.delete(id);
        }
    }

    @Test
    void clientThatNeverReadsIsDisconnectedAndPublisherKeepsRunning() throws Exception {
        String id = sessions.createSession("不读连接").id();
        try (Socket socket = open("/api/sessions/" + id + "/events?after=0")) {
            await(() -> sessions.subscriberCount() > 0);
            long started = System.nanoTime();
            for (int i = 0; i < 800 && sessions.subscriberCount() > 0; i++) {
                sessions.publish(id, "r", textBlock(i, "x".repeat(60_000)));
                Thread.sleep(2);
            }
            assertTrue(System.nanoTime() - started < Duration.ofSeconds(10).toNanos());
            await(() -> sessions.subscriberCount() == 0);
            await(() -> eventTransport.metrics().connections() == 0);
            assertEquals(0, eventTransport.metrics().queuedBytes());
            assertTrue(eventTransport.metrics().closed().getOrDefault("byte_or_count_limit", 0L)
                + eventTransport.metrics().closed().getOrDefault("send_timeout", 0L) > 0);
        } finally {
            sessions.delete(id);
        }
    }

    @Test
    void stoppedReaderIsClosedByDeadlineEvenWhenQueueIsNotFull() throws Exception {
        String id = sessions.createSession("发送期限").id();
        long before = eventTransport.metrics().closed().getOrDefault("send_timeout", 0L);
        try (Socket socket = open("/api/sessions/" + id + "/events?after=0")) {
            await(() -> sessions.subscriberCount() > 0);
            boolean waiting = false;
            for (int i = 0; i < 300; i++) {
                sessions.publish(id, "r", textBlock(i, "x".repeat(60_000)));
                Thread.sleep(10);
                if (eventTransport.metrics().queuedBytes() > 0) {
                    Thread.sleep(100);
                    if (eventTransport.metrics().queuedBytes() > 0) {
                        waiting = true;
                        break;
                    }
                }
            }
            assertTrue(waiting, "实际 socket 必须进入不可写状态");
            await(() -> eventTransport.metrics().closed().getOrDefault("send_timeout", 0L) > before);
            await(() -> sessions.subscriberCount() == 0);
            assertEquals(0, eventTransport.metrics().queuedBytes());
        } finally {
            sessions.delete(id);
        }
    }

    @Test
    void reconnectRestoresCurrentOutputAfterHistoryOverHttp() throws Exception {
        String id = sessions.createSession("正在生成").id();
        var run = sessions.sendMessage(id, "开始").runId();
        sessions.preview(id, run, AssistantBlockPreview.textDelta(run + ":0:0", 0, 1, "当前中文🙂", null));
        try (Socket socket = open("/api/sessions/" + id + "/events?after=0&revision=0")) {
            String text = readUntil(socket, "当前中文🙂");
            assertTrue(text.indexOf("event:run.started") < text.indexOf("event:stream.preview"), text);
            assertTrue(text.contains("\"baseSequence\":1"));
            assertTrue(text.contains("\"complete\":true"));
            assertFalse(text.substring(text.indexOf("event:stream.preview")).contains("id:1"));
        } finally {
            sessions.delete(id);
        }
    }

    @Test
    void streamsBlockPreviewsAndCompactsToolBlocks() throws Exception {
        String id = sessions.createSession("块协议流式与压缩").id();
        String run = sessions.sendMessage(id, "开始").runId();
        sessions.preview(id, run, AssistantBlockPreview.textDelta(run + ":0:0", 0, 1, "块预览内容", null));
        try {
            try (Socket stream = open("/api/sessions/" + id + "/events?after=0&revision=0")) {
                String text = readUntil(stream, "块预览内容");
                assertTrue(text.contains("\"blocks\":[{"), text);
                assertTrue(text.contains(run + ":0:0"), text);
            }
            sessions.publish(id, run,
                AssistantBlockEvent.settledTool(run + ":0:1", 1, 2, new AssistantBlockToolCall("c1", "run_command",
                    "echo hi", "ok", "第一行输出\n第二行很长内容" + "x".repeat(120), "25 ms", null)));
            sessions.publish(id, run,
                AssistantBlockEvent.settledText(run + ":0:0", 0, 2, "块预览内容完成", AssistantBlockPhase.FINAL));
            HttpClient client = HttpClient.newHttpClient();
            var compact = client.send(HttpRequest
                .newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/sessions/" + id + "/history?compactTools=true"))
                .GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            assertTrue(compact.contains("\"detailAvailable\":true"), compact);
            assertFalse(compact.contains("第二行很长内容"), compact);
            var metrics = client
                .send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sessions/stream-metrics"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString())
                .body();
            assertTrue(metrics.contains("\"delivery\":"), metrics);
            assertTrue(metrics.contains("\"transport\":"), metrics);
        } finally {
            sessions.delete(id);
        }
    }

    @Test
    void malformedLastEventIdHeaderDegradesToReplayFromStartWithoutHttp400() throws Exception {
        String id = sessions.createSession("异常 Last-Event-ID 重连").id();
        sessions.sendMessage(id, "重连恢复消息");
        try {
            Socket socket = new Socket();
            socket.connect(new InetSocketAddress("127.0.0.1", port));
            socket.setSoTimeout(5000);
            try (socket) {
                socket.getOutputStream()
                    .write(("GET /api/sessions/" + id + "/events?revision=0 HTTP/1.1\r\nHost: localhost:" + port
                        + "\r\nLast-Event-ID: not-a-valid-number\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                String text = readUntil(socket, "重连恢复消息");
                assertTrue(text.startsWith("HTTP/1.1 200"), text);
                assertTrue(text.contains("event:run.started"), text);
            }
        } finally {
            sessions.delete(id);
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(6).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean());
    }
}
