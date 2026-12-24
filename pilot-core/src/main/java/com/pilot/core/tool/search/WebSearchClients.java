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

    // 调用本机或自建 SearXNG JSON 接口；连不上时专门给出开启本地搜索的配置提示
    private static ProviderOutcome searchSearxng(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        String sourceId = WebSearchProvider.SEARXNG.id();
        String label = WebSearchProvider.SEARXNG.label();
        try {
            // 发起 JSON 搜索请求，非 200 时带回截断后的响应体帮助排障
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
            // 连接被拒单独标 connectionDown=true，方便上层自动切下一个兜底源
            if (WebSearchHttpSupport.isConnectionDown(e)) {
                return ProviderOutcome.failure(sourceId, label,
                        "本地搜索未启动。把 pilot.web-search.local 设为 true 后重启。", true, false);
            }
            return ProviderOutcome.failure(sourceId, label,
                    "搜索请求失败: " + e.getClass().getSimpleName(), false, false);
        }
    }

    // 组装 SearXNG GET 请求：it 分类自动带 general 避免纯 IT 引擎缺结果，并补本机转发头满足限流插件要求
    private static HttpRequest buildSearxngRequest(WebSearchConfig config, SearchRequest request) {
        String base = WebSearchHttpSupport.stripTrailingSlash(
                config.resolveEndpoint(WebSearchProvider.SEARXNG).toString());
        StringBuilder url = new StringBuilder(base)
                .append("/search?q=").append(WebSearchHttpSupport.encode(request.effectiveQuery()))
                .append("&format=json");

        // 按页码、分类、时间范围与语言映射 SearXNG 查询参数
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

        // 自托管 SearXNG 启用 limiter 时会检查客户端 IP 头，补上 127.0.0.1 避免本机被误拦
        return HttpRequest.newBuilder(URI.create(url.toString()))
                .timeout(config.timeout())
                .header("Accept", "application/json")
                .header("User-Agent", WebSearchHttpSupport.USER_AGENT)
                .header("X-Forwarded-For", "127.0.0.1")
                .header("X-Real-IP", "127.0.0.1")
                .GET()
                .build();
    }

    // 解析 SearXNG JSON：汇总结果、直答、知识卡片、建议词与未响应上游引擎告警，最后统一去重重排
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
            if (!item.isArray() || item.isEmpty()) continue;
            String engine = item.get(0).asString("").strip();
            if (engine.isEmpty()) continue;
            String reason = item.size() > 1 ? item.get(1).asString("").strip() : "";
            failedEngines.add(reason.isEmpty() ? engine : engine + "(" + reason + ")");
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

    // 收集相关搜索词和纠错建议，去重并限制最多 5 条
    private static void collectSuggestions(JsonNode array, Set<String> target) {
        for (JsonNode item : array) {
            String value = WebSearchHttpSupport.cleanText(item.asString(""));
            if (!value.isEmpty() && target.size() < 5) {
                target.add(value);
            }
        }
    }

    // 提取该条命中的来源引擎列表（优先读 engines 数组，缺省退回单个 engine 字段）
    private static List<String> readEngines(JsonNode item) {
        List<String> engines = readEngineArray(item.path("engines"));
        if (!engines.isEmpty()) return engines;
        String single = item.path("engine").asString("").strip();
        return single.isEmpty() ? engines : List.of(single);
    }

    private static List<String> readEngineArray(JsonNode array) {
        if (!array.isArray()) return List.of();
        List<String> engines = new ArrayList<>();
        for (JsonNode entry : array) {
            String value = entry.asString("").strip();
            if (!value.isEmpty()) engines.add(value);
        }
        return engines;
    }
}
