package com.pilot.kit.test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * 进程内 SSE / JSON 回放服务器：绑定 {@code 127.0.0.1:0}，记录全部请求体与头，
 * 按队列顺序回放 {@link SseFixtureRecorder.RecordedResponse}，供协议客户端离线回归。
 */
public final class SseFixtureServer implements AutoCloseable {
    public record CapturedRequest(String method, String path, Map<String, List<String>> headers, String body) {
        public String firstHeader(String name) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                    return entry.getValue().getFirst();
                }
            }
            return null;
        }
    }

    private final HttpServer server;
    private final Queue<SseFixtureRecorder.RecordedResponse> queue = new ConcurrentLinkedQueue<>();
    private final List<CapturedRequest> captured = new CopyOnWriteArrayList<>();

    private SseFixtureServer() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    public static SseFixtureServer start() throws IOException {
        return new SseFixtureServer();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public String url(String path) {
        String suffix = path.startsWith("/") ? path : "/" + path;
        return baseUrl() + suffix;
    }

    public SseFixtureServer enqueue(SseFixtureRecorder.RecordedResponse response) {
        queue.add(response);
        return this;
    }

    public SseFixtureServer enqueueSse(String... frames) {
        return enqueue(SseFixtureRecorder.sse(frames));
    }

    public SseFixtureServer enqueueJson(int status, String body) {
        return enqueue(SseFixtureRecorder.json(status, body));
    }

    public SseFixtureServer enqueueResource(Class<?> anchor, String resourcePath) {
        return enqueue(SseFixtureRecorder.loadResource(anchor, resourcePath));
    }

    public List<CapturedRequest> requests() {
        return List.copyOf(captured);
    }

    public CapturedRequest lastRequest() {
        if (captured.isEmpty()) {
            throw new IllegalStateException("尚未收到任何请求");
        }
        return captured.getLast();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            captured.add(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                Map.copyOf(exchange.getRequestHeaders()), body));
            SseFixtureRecorder.RecordedResponse next = queue.poll();
            if (next == null) {
                byte[] err = "{\"error\":\"fixture queue exhausted\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(500, err.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", next.contentType());
            for (Map.Entry<String, String> entry : next.headers().entrySet()) {
                exchange.getResponseHeaders().set(entry.getKey(), entry.getValue());
            }
            byte[] payload = next.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(next.status(), payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
