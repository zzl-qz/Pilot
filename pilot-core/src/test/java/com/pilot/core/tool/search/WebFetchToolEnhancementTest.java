package com.pilot.core.tool.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.pilot.core.WindowsJdkLoopbackSensitive;
import com.pilot.core.tool.Tool;
import com.sun.net.httpserver.HttpServer;

@WindowsJdkLoopbackSensitive
class WebFetchToolEnhancementTest {
    @Test
    void webFetchAndWebSearchImplementParallelReadOnlyAndPreserveStructuredIndentation() throws Exception {
        assertTrue(Tool.ParallelReadOnly.class.isAssignableFrom(WebFetchTool.class));
        assertTrue(Tool.ParallelReadOnly.class.isAssignableFrom(WebSearchTool.class));

        String yamlBody = "services:\n  api:\n    image: app:latest\n    ports:\n      - \"8080:8080\"\n";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/compose.yml", exchange -> {
            byte[] bytes = yamlBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            HttpClient client = HttpClient.newHttpClient();
            WebFetchTool tool = new WebFetchTool(client, uri -> {
            }, Duration.ofSeconds(5));
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/compose.yml";
            String result = tool.execute(Map.of("url", url));
            assertTrue(result.contains("  api:\n    image: app:latest\n    ports:\n      - \"8080:8080\""),
                "非 HTML 文本应完整保留代码与 YAML 缩进，实际输出：\n" + result);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void revalidatesTargetAfterConnectToMitigateDnsRebinding() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/secret", exchange -> {
            byte[] bytes = "internal-secret".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            AtomicInteger checks = new AtomicInteger();
            WebFetchTool tool = new WebFetchTool(HttpClient.newHttpClient(), uri -> {
                if (checks.incrementAndGet() >= 2) {
                    throw new IOException("DNS 重绑定解析到了内网地址");
                }
            }, Duration.ofSeconds(5));
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/secret";
            String result = tool.execute(Map.of("url", url));
            assertEquals(2, checks.get(), "建连后应再次执行地址校验");
            assertTrue(result.startsWith("ERROR: 目标地址复核被拒绝"), result);
        } finally {
            server.stop(0);
        }
    }
}
