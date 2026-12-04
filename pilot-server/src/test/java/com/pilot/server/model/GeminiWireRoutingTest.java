package com.pilot.server.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.server.store.InMemorySettingsStore;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

/** 验证 ModelClientConfiguration / DiscoveredModelClient 将 Gemini 端点路由到 WireModelClient。 */
class GeminiWireRoutingTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void routesGeminiGenerateContentThroughWireClient() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"gemini-routed\"}]},"
                    + "\"finishReason\":\"STOP\"}]}\n\n").getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            String endpoint =
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta/models/gemini-2.5-pro:generateContent";
            var store = new InMemorySettingsStore();
            var models = new ModelSettings(new ModelProperties("gm-key", endpoint, "gemini-2.5-pro", null), store);
            var runtime = new ModelRuntimeSettings(store, models, MAPPER);
            assertTrue(runtime.geminiGenerateContent(models.snapshot()));
            var config = new ModelClientConfiguration();
            var client = config.modelClient(models, MAPPER, runtime,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
            StringBuilder delta = new StringBuilder();
            var response = client.chat(List.of(Message.user("hello")), List.of(), delta::append, null);
            assertEquals("gemini-routed", response.content());
            assertEquals("gemini-routed", delta.toString());
        } finally {
            server.stop(0);
        }
    }
}
