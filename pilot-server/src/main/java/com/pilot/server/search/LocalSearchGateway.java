package com.pilot.server.search;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import com.pilot.core.nativebridge.PilotNativeWebSearch;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import lombok.extern.slf4j.Slf4j;

/**
 * 进程内回环 HTTP 搜索网关（兼容 SearXNG JSON 协议），底层直连 Rust PilotNativeWebSearch：
 * 零 Python、零虚拟环境、冷启动 &lt;10ms；仅监听本机回环地址，对外暴露 /search 与 /healthz。
 */
@Slf4j
class LocalSearchGateway {

    private static final int DEFAULT_MAX_RESULTS = 15; // 默认单次返回结果数
    private static final int HARD_MAX_RESULTS = 30; // 单次查询硬上限结果数
    private static final int MAX_QUERY_CHARS = 512; // 查询关键词最大字符数

    interface SearchBackend {
        boolean isAvailable();

        Optional<PilotNativeWebSearch.QueryResult> query(PilotNativeWebSearch.QueryRequest request);
    }

    static final SearchBackend NATIVE_BACKEND = new SearchBackend() {
        @Override
        public boolean isAvailable() {
            return PilotNativeWebSearch.isAvailable();
        }

        @Override
        public Optional<PilotNativeWebSearch.QueryResult> query(PilotNativeWebSearch.QueryRequest request) {
            return PilotNativeWebSearch.query(request);
        }
    };

    private final HttpServer server; // 轻量内嵌 HTTP 服务端
    private final ExecutorService executor; // 虚拟线程请求执行器
    private final SearchBackend backend; // 底层原生搜索后端
    private final Supplier<String> proxySupplier; // 动态出网代理读取回调
    private volatile boolean active; // 网关当前运行状态

    private LocalSearchGateway(HttpServer server, ExecutorService executor, SearchBackend backend,
        Supplier<String> proxySupplier) {
        this.server = server;
        this.executor = executor;
        this.backend = backend;
        this.proxySupplier = proxySupplier;
        this.active = true;
    }

    static LocalSearchGateway start(InetSocketAddress address, SearchBackend backend, Supplier<String> proxySupplier)
        throws IOException {
        Checks.isNotNull(address, "监听地址不能为空");
        Checks.isNotNull(backend, "搜索后端不能为空");
        HttpServer httpServer = HttpServer.create(address, 0);
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        httpServer.setExecutor(exec);
        LocalSearchGateway gateway = new LocalSearchGateway(httpServer, exec, backend, proxySupplier);
        httpServer.createContext("/search", gateway::handleSearch);
        httpServer.createContext("/healthz", gateway::handleHealth);
        httpServer.start();
        return gateway;
    }

    boolean isRunning() {
        return active;
    }

    InetSocketAddress address() {
        return server.getAddress();
    }

    void stop() {
        active = false;
        server.stop(0);
        executor.shutdownNow();
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                writeJson(exchange, 405, Map.of("ok", false, "error", "Method Not Allowed"));
                return;
            }
            writeJson(exchange, 200,
                Map.of("ok", true, "engine", "pilot-native-websearch", "available", backend.isAvailable()));
        }
    }

    private void handleSearch(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                writeJson(exchange, 405, Map.of("error", "Method Not Allowed"));
                return;
            }
            Map<String, String> params = parseQueryParams(exchange.getRequestURI().getRawQuery());
            String query = params.getOrDefault("q", "").strip();
            if (query.isEmpty() || query.length() > MAX_QUERY_CHARS) {
                writeJson(exchange, 400, Map.of("error", "Invalid or empty query parameter 'q'"));
                return;
            }
            String category = mapCategory(params.getOrDefault("categories", ""));
            String language = mapLanguage(params.getOrDefault("language", ""));
            int maxResults = parseCount(params.get("count"));
            String proxy = proxySupplier == null ? "" : proxySupplier.get();

            PilotNativeWebSearch.QueryRequest req = new PilotNativeWebSearch.QueryRequest(query, List.of(), category,
                language, maxResults, null, null, proxy);
            Optional<PilotNativeWebSearch.QueryResult> outcome = backend.query(req);
            if (outcome.isEmpty()) {
                writeJson(exchange, 503, Map.of("error", "Native Rust websearch engine returned no result"));
                return;
            }
            writeJson(exchange, 200, toSearxngPayload(outcome.get()));
        } catch (RuntimeException e) {
            log.warn("本机原生搜索网关处理请求异常：{}", e.getMessage());
            writeJson(exchange, 500, Map.of("error", "Internal native search error"));
        }
    }

    private static Map<String, Object> toSearxngPayload(PilotNativeWebSearch.QueryResult res) {
        List<Map<String, Object>> results = new ArrayList<>(res.results().size());
        for (PilotNativeWebSearch.SearchHit hit : res.results()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", hit.title());
            item.put("url", hit.url());
            item.put("content", hit.snippet());
            if (hit.publishedDate() != null && !hit.publishedDate().isBlank()) {
                item.put("publishedDate", hit.publishedDate());
            }
            item.put("engines", hit.engines());
            item.put("score", hit.score());
            results.add(item);
        }
        List<List<String>> unresponsive = new ArrayList<>(res.unresponsiveEngines().size());
        for (PilotNativeWebSearch.EngineError err : res.unresponsiveEngines()) {
            unresponsive.add(List.of(err.engine(), err.reason()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", res.query());
        body.put("results", results);
        body.put("answers", List.of());
        body.put("infoboxes", List.of());
        body.put("suggestions", List.of());
        body.put("unresponsive_engines", unresponsive);
        return body;
    }

    private static void writeJson(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] bytes = Jsons.toJson(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    static Map<String, String> parseQueryParams(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return params;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
            String rawVal = eq >= 0 ? pair.substring(eq + 1) : "";
            String key = decodePart(rawKey);
            if (!key.isEmpty()) {
                params.put(key, decodePart(rawVal));
            }
        }
        return params;
    }

    private static String decodePart(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            log.debug("解码查询参数失败，保留原串：{}", e.getMessage());
            return raw;
        }
    }

    private static String mapCategory(String raw) {
        String lower = raw.strip().toLowerCase(Locale.ROOT);
        if (lower.contains("science")) {
            return "science";
        }
        if (lower.contains("it") || lower.contains("code")) {
            return "it";
        }
        if (lower.contains("news")) {
            return "news";
        }
        return "general";
    }

    private static String mapLanguage(String raw) {
        String lower = raw.strip().toLowerCase(Locale.ROOT);
        if (lower.startsWith("zh")) {
            return "zh";
        }
        if (lower.startsWith("en")) {
            return "en";
        }
        return "all";
    }

    private static int parseCount(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MAX_RESULTS;
        }
        try {
            return Math.clamp(Integer.parseInt(raw.strip()), 1, HARD_MAX_RESULTS);
        } catch (NumberFormatException e) {
            log.debug("忽略非法 count 参数 {}：{}", raw, e.getMessage());
            return DEFAULT_MAX_RESULTS;
        }
    }
}
