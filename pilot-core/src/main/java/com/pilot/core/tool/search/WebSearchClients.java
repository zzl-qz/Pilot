package com.pilot.core.tool.search;

import com.pilot.core.tool.search.WebSearchHttpSupport.HttpText;
import com.pilot.core.tool.search.WebSearchModels.ProviderOutcome;
import com.pilot.core.tool.search.WebSearchModels.SearchHit;
import com.pilot.core.tool.search.WebSearchModels.SearchRequest;
import com.pilot.kit.util.Copies;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 联网搜索客户端统一分发入口与本机/自建 SearXNG 适配器
 */
public final class WebSearchClients {

    private WebSearchClients() {
    }

    /**
     * 按指定搜索提供商执行单次联网检索并返回结构化结果
     */
    public static ProviderOutcome execute(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            WebSearchProvider provider, SearchRequest request) throws InterruptedException {
        return switch (provider) {
            case SEARXNG -> searchSearxng(client, mapper, config, request);
            case BOCHA -> CommercialSearchClients.searchBocha(client, mapper, config, request);
            case TAVILY -> CommercialSearchClients.searchTavily(client, mapper, config, request);
            case BRAVE -> CommercialSearchClients.searchBrave(client, mapper, config, request);
            case SERPER -> CommercialSearchClients.searchSerper(client, mapper, config, request);
            case EXA -> CommercialSearchClients.searchExa(client, mapper, config, request);
            case PUBLIC -> PublicSearchClients.search(client, mapper, config, request);
            case AUTO -> ProviderOutcome.failure(provider.id(), provider.label(), "未解析具体搜索提供商", false, false);
        };
    }

    /**
     * 带上限的 GZIP 解压入口（供网页抓取等复用）
     */
    public static byte[] gunzipBounded(byte[] compressed, int maxBytes) throws IOException {
        return WebSearchHttpSupport.gunzipBounded(compressed, maxBytes);
    }

    /**
     * 解码常见 HTML 命名与数字实体（供网页抓取等复用）
     */
    public static String decodeEntities(String text) {
        return WebSearchHttpSupport.decodeEntities(text);
    }

    static String buildArxivQuery(String query) {
        return PublicResponseParsers.buildArxivQuery(query);
    }

    static boolean isConnectionDown(Throwable error) {
        return WebSearchHttpSupport.isConnectionDown(error);
    }

    private static ProviderOutcome searchSearxng(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        String sourceId = WebSearchProvider.SEARXNG.id();
        String label = WebSearchProvider.SEARXNG.label();
        try {
            HttpRequest httpRequest = buildSearxngRequest(config, request);
            HttpText response = WebSearchHttpSupport.sendText(client, httpRequest, config.timeout());
            if (response.getStatusCode() != 200) {
                return ProviderOutcome.failure(sourceId, label,
                        "搜索服务返回 HTTP " + response.getStatusCode()
                                + WebSearchHttpSupport.detailSnippet(response.getBody(), ""),
                        false, false);
            }
            return parseSearxngResponse(sourceId, label, mapper.readTree(response.getBody()), request);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (HttpTimeoutException e) {
            return ProviderOutcome.failure(sourceId, label, "搜索请求超时", false, true);
        } catch (Exception e) {
            if (WebSearchHttpSupport.isConnectionDown(e)) {
                return ProviderOutcome.failure(sourceId, label,
                        "本地搜索未启动。把 pilot.web-search.local 设为 true 后重启。", true, false);
            }
            return ProviderOutcome.failure(sourceId, label,
                    "搜索请求失败: " + e.getClass().getSimpleName(), false, false);
        }
    }

    private static HttpRequest buildSearxngRequest(WebSearchConfig config, SearchRequest request) {
        String base = WebSearchHttpSupport.stripTrailingSlash(
                config.resolveEndpoint(WebSearchProvider.SEARXNG).toString());
        StringBuilder url = new StringBuilder(base)
                .append("/search?q=").append(WebSearchHttpSupport.encode(request.effectiveQuery()))
                .append("&format=json");
        if (request.page() > 1) {
            url.append("&pageno=").append(request.page());
        }
        if ("it".equals(request.category())) {
            url.append("&categories=general,it");
        } else if (!"general".equals(request.category())) {
            url.append("&categories=").append(WebSearchHttpSupport.encode(request.category()));
        }
        if (!request.timeRange().isEmpty()) {
            url.append("&time_range=").append(WebSearchHttpSupport.encode(request.timeRange()));
        }
        String searxLang = switch (request.language()) {
            case "zh" -> "zh-CN";
            case "en" -> "en-US";
            case "all" -> "all";
            default -> "";
        };
        if (!searxLang.isEmpty()) {
            url.append("&language=").append(WebSearchHttpSupport.encode(searxLang));
        }
        return HttpRequest.newBuilder(URI.create(url.toString()))
                .timeout(config.timeout())
                .header("Accept", "application/json")
                .header("User-Agent", WebSearchHttpSupport.USER_AGENT)
                .header("X-Forwarded-For", "127.0.0.1")
                .header("X-Real-IP", "127.0.0.1")
                .GET()
                .build();
    }

    private static ProviderOutcome parseSearxngResponse(String sourceId, String label, JsonNode root,
            SearchRequest request) {
        // 解析主结果列表
        List<SearchHit> hits = new ArrayList<>();
        for (JsonNode item : root.path("results")) {
            String title = WebSearchHttpSupport.cleanText(item.path("title").asString(""));
            String hitUrl = item.path("url").asString("").strip();
            String snippet = WebSearchHttpSupport.truncate(
                    WebSearchHttpSupport.cleanText(Copies.firstNonBlank(
                            item.path("content").asString(""), item.path("description").asString(""))),
                    WebSearchHttpSupport.MAX_SNIPPET_CHARS);
            String published = Copies.firstNonBlank(
                    item.path("publishedDate").asString(""), item.path("pubdate").asString(""));
            List<String> engines = readEngines(item);
            double score = item.path("score").isNumber() ? item.path("score").asDouble(0.0) : 0.0;
            if (!title.isEmpty() || !hitUrl.isEmpty()) {
                hits.add(new SearchHit(title, hitUrl, snippet,
                        WebSearchHttpSupport.normalizeDate(published), engines, score));
            }
        }

        // 解析直接回答、知识卡片与搜索建议
        List<String> answers = new ArrayList<>();
        for (JsonNode answer : root.path("answers")) {
            String text = answer.isString()
                    ? answer.asString("")
                    : Copies.firstNonBlank(answer.path("answer").asString(""), answer.path("content").asString(""));
            String cleaned = WebSearchHttpSupport.truncate(
                    WebSearchHttpSupport.cleanText(text), WebSearchHttpSupport.MAX_SNIPPET_CHARS);
            if (!cleaned.isEmpty()) {
                answers.add(cleaned);
            }
        }

        List<String> infoboxes = new ArrayList<>();
        for (JsonNode box : root.path("infoboxes")) {
            String boxTitle = WebSearchHttpSupport.cleanText(box.path("infobox").asString(""));
            String boxContent = WebSearchHttpSupport.truncate(
                    WebSearchHttpSupport.cleanText(box.path("content").asString("")),
                    WebSearchHttpSupport.MAX_SNIPPET_CHARS);
            String boxUrl = "";
            JsonNode urls = box.path("urls");
            if (urls.isArray() && !urls.isEmpty()) {
                boxUrl = urls.get(0).path("url").asString("").strip();
            }
            String formatted = WebSearchHttpSupport.formatInfobox(boxTitle, boxContent, boxUrl);
            if (!formatted.isEmpty()) {
                infoboxes.add(formatted);
            }
        }

        Set<String> suggestions = new LinkedHashSet<>();
        collectSuggestions(root.path("suggestions"), suggestions);
        collectSuggestions(root.path("corrections"), suggestions);

        // 汇总上游未响应引擎诊断信息并执行去重重排
        List<String> warnings = new ArrayList<>();
        List<String> failedEngines = new ArrayList<>();
        for (JsonNode item : root.path("unresponsive_engines")) {
            if (item.isArray() && !item.isEmpty()) {
                String engine = item.get(0).asString("").strip();
                String reason = item.size() > 1 ? item.get(1).asString("").strip() : "";
                if (!engine.isEmpty()) {
                    failedEngines.add(reason.isEmpty() ? engine : engine + "(" + reason + ")");
                }
            }
        }
        if (!failedEngines.isEmpty()) {
            warnings.add("部分上游引擎未响应: " + String.join(", ", failedEngines));
        }

        List<SearchHit> ranked = WebSearchModels.deduplicateAndRank(
                hits, request.count(), request.query(), request.site());
        warnings.addAll(WebSearchHttpSupport.siteFilterWarnings(hits, ranked, request.site()));
        return new ProviderOutcome(sourceId, label, ranked, answers, infoboxes, List.copyOf(suggestions),
                warnings, null, false, false);
    }

    private static void collectSuggestions(JsonNode array, Set<String> target) {
        for (JsonNode item : array) {
            String value = WebSearchHttpSupport.cleanText(item.asString(""));
            if (!value.isEmpty() && target.size() < 5) {
                target.add(value);
            }
        }
    }

    private static List<String> readEngines(JsonNode item) {
        List<String> engines = new ArrayList<>();
        JsonNode array = item.path("engines");
        if (array.isArray()) {
            for (JsonNode entry : array) {
                String value = entry.asString("").strip();
                if (!value.isEmpty()) {
                    engines.add(value);
                }
            }
        }
        if (engines.isEmpty()) {
            String single = item.path("engine").asString("").strip();
            if (!single.isEmpty()) {
                engines.add(single);
            }
        }
        return engines;
    }
}
