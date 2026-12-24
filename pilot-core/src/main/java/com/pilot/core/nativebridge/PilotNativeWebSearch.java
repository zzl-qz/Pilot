package com.pilot.core.nativebridge;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 进程内 Rust 零 Python 并发元搜索与正文 Markdown 抽取桥接
 * <p>
 * 封装 websearch.query（DuckDuckGo / Wikipedia / GitHub / ArXiv 并发 RRF 融合去重）
 * 与 websearch.extract_markdown（轻量 Readability 正文抽取，内置严格 SSRF 防护与响应体硬上限）。
 */
public final class PilotNativeWebSearch {

    public record QueryRequest(String query, List<String> engines, String category, String language, Integer maxResults,
                               Long engineTimeoutMs, Long totalTimeoutMs, String proxy) {
    }

    public record SearchHit(String title, String url, String snippet, String publishedDate, List<String> engines,
                            double score) {
    }

    public record EngineError(String engine, String reason) {
    }

    public record QueryResult(String query, List<SearchHit> results, List<String> enginesUsed,
                              List<EngineError> unresponsiveEngines, long elapsedMs) {
    }

    public record ExtractRequest(String html, String url, Boolean fetch, Integer maxChars, Long timeoutMs,
                                 String proxy) {
    }

    public record ExtractResult(String title, String markdown, int textLength, boolean truncated) {
    }

    private PilotNativeWebSearch() {
    }

    /**
     * 原生 Rust 并发元搜索引擎当前是否可用
     */
    public static boolean isAvailable() {
        return PilotNativeLibrary.isAvailable();
    }

    /**
     * 执行并发多源元搜索与 RRF 相关性融合；原生不可用或调用失败时返回空
     */
    public static Optional<QueryResult> query(QueryRequest request) {
        if (request == null || request.query() == null || request.query().isBlank()
                || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }

        // 只填入调用方显式提供的可选参数，其余交给 Rust 元搜索引擎使用内置默认值
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", request.query().strip());
        if (request.engines() != null && !request.engines().isEmpty()) {
            payload.put("engines", request.engines());
        }
        putIfNonBlank(payload, "category", request.category());
        putIfNonBlank(payload, "language", request.language());
        if (request.maxResults() != null) {
            payload.put("max_results", request.maxResults());
        }
        if (request.engineTimeoutMs() != null) {
            payload.put("engine_timeout_ms", request.engineTimeoutMs());
        }
        if (request.totalTimeoutMs() != null) {
            payload.put("total_timeout_ms", request.totalTimeoutMs());
        }
        putIfNonBlank(payload, "proxy", request.proxy());

        return PilotNativeLibrary.call("websearch.query", payload).map(PilotNativeWebSearch::parseQueryResult);
    }

    /**
     * 将 HTML 片段或公网 URL 正文抽取为干净 Markdown（去除脚本、导航与广告，内置 SSRF 拦截）
     */
    public static Optional<ExtractResult> extractMarkdown(ExtractRequest request) {
        if (request == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }

        // html 和 url 至少要有一个；传 html 时直接离线抽取，只传 url 时由 Rust 带 SSRF 防护抓取
        boolean hasHtml = request.html() != null && !request.html().isBlank();
        boolean hasUrl = request.url() != null && !request.url().isBlank();
        if (!hasHtml && !hasUrl) {
            return Optional.empty();
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        if (hasHtml) {
            payload.put("html", request.html());
        }
        putIfNonBlank(payload, "url", request.url());
        if (request.fetch() != null) {
            payload.put("fetch", request.fetch());
        }
        if (request.maxChars() != null) {
            payload.put("max_chars", request.maxChars());
        }
        if (request.timeoutMs() != null) {
            payload.put("timeout_ms", request.timeoutMs());
        }
        putIfNonBlank(payload, "proxy", request.proxy());

        return PilotNativeLibrary.call("websearch.extract_markdown", payload).map(data -> new ExtractResult(
                data.path("title").asString(""),
                data.path("markdown").asString(""),
                data.path("text_length").asInt(0),
                data.path("truncated").asBoolean(false)));
    }

    // 解包并发元搜索结果：提取融合后的命中条、已用引擎和无响应引擎诊断原因
    private static QueryResult parseQueryResult(JsonNode data) {
        // 先还原按 RRF 融合排序的命中条目
        List<SearchHit> hits = new ArrayList<>();
        for (JsonNode item : data.path("results")) {
            List<String> engines = readStringArray(item.path("engines"));
            hits.add(new SearchHit(
                    item.path("title").asString(""),
                    item.path("url").asString(""),
                    item.path("snippet").asString(""),
                    item.path("published_date").asString(""),
                    engines,
                    item.path("score").asDouble(0.0)));
        }

        // 再提取参与引擎和失败引擎错误，方便外层汇总给调用方排障
        List<String> enginesUsed = readStringArray(data.path("engines_used"));
        List<EngineError> errors = new ArrayList<>();
        for (JsonNode item : data.path("unresponsive_engines")) {
            String engine = item.path("engine").asString("").strip();
            String reason = item.path("reason").asString("").strip();
            if (!engine.isEmpty()) {
                errors.add(new EngineError(engine, reason));
            }
        }
        return new QueryResult(
                data.path("query").asString(""),
                List.copyOf(hits),
                enginesUsed,
                List.copyOf(errors),
                data.path("elapsed_ms").asLong(0L));
    }

    // 把 JSON 字符串数组转成去空白后的不可变 List
    private static List<String> readStringArray(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            String val = item.asString("").strip();
            if (!val.isEmpty()) {
                out.add(val);
            }
        }
        return List.copyOf(out);
    }

    private static void putIfNonBlank(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value.strip());
        }
    }
}
