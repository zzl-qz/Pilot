package com.pilot.core.tool.search;

import com.pilot.core.tool.search.CommercialResponseParsers.ParsedResults;
import com.pilot.core.tool.search.WebSearchHttpSupport.HttpText;
import com.pilot.core.tool.search.WebSearchModels.ProviderOutcome;
import com.pilot.core.tool.search.WebSearchModels.SearchHit;
import com.pilot.core.tool.search.WebSearchModels.SearchRequest;
import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 商用搜索 API 请求构造与统一执行适配器（博查 Bocha / Tavily / Brave / Serper / Exa）
 */
final class CommercialSearchClients {

    private CommercialSearchClients() {
    }

    // 调用博查 Bocha 搜索 API：用 Bearer 鉴权并把统一时间范围映射成博查 freshness 枚举
    static ProviderOutcome searchBocha(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.BOCHA;
        return executePaidSearch(client, mapper, config, new PaidSource(provider, "未配置博查 Bocha API Key", "博查 API"),
                request, apiKey -> {
                    // 博查走 JSON POST，开启 summary=true 拿更完整的网页摘要
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("query", request.effectiveQuery());
                    payload.put("count", request.count());
                    payload.put("summary", true);
                    payload.put("freshness", switch (request.timeRange()) {
                        case "day" -> "oneDay";
                        case "week" -> "oneWeek";
                        case "month" -> "oneMonth";
                        case "year" -> "oneYear";
                        default -> "noLimit";
                    });
                    return jsonPostRequest(config.resolveEndpoint(provider), config.timeout(), "Authorization",
                            "Bearer " + apiKey, mapper, payload);
                }, CommercialResponseParsers::parseBocha);
    }

    // 调用 Tavily 搜索 API：支持原生 include_domains 站内过滤和聚合直答
    static ProviderOutcome searchTavily(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.TAVILY;
        return executePaidSearch(client, mapper, config, new PaidSource(provider, "未配置 Tavily API Key", "Tavily API"),
                request, apiKey -> {
                    // Tavily 原生支持 include_domains，所以 query 传原始词即可，不用手拼 site:
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("api_key", apiKey);
                    payload.put("query", request.query());
                    payload.put("max_results", request.count());
                    payload.put("search_depth", "basic");
                    payload.put("include_answer", true);
                    if ("news".equals(request.category())) {
                        payload.put("topic", "news");
                    }
                    if (!request.timeRange().isEmpty()) {
                        payload.put("time_range", request.timeRange());
                    }
                    if (!request.site().isEmpty()) {
                        payload.put("include_domains", List.of(request.site()));
                    }
                    return jsonPostRequest(config.resolveEndpoint(provider), config.timeout(), "Authorization",
                            "Bearer " + apiKey, mapper, payload);
                }, CommercialResponseParsers::parseTavily);
    }

    // 调用 Brave Search GET 接口：用 X-Subscription-Token 鉴权并按参数拼出查询串
    static ProviderOutcome searchBrave(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.BRAVE;
        return executePaidSearch(client, mapper, config,
                new PaidSource(provider, "未配置 Brave Search API Key", "Brave API"),
                request, apiKey -> {
                    // 组装 Brave GET 查询参数，把时间范围、语言和页码偏置映射成 Brave 协议字段
                    String base = WebSearchHttpSupport.stripTrailingSlash(config.resolveEndpoint(provider).toString());
                    StringBuilder url = new StringBuilder(base)
                            .append("?q=").append(WebSearchHttpSupport.encode(request.effectiveQuery()))
                            .append("&count=").append(request.count());
                    String freshness = switch (request.timeRange()) {
                        case "day" -> "pd";
                        case "week" -> "pw";
                        case "month" -> "pm";
                        case "year" -> "py";
                        default -> "";
                    };
                    if (!freshness.isEmpty()) {
                        url.append("&freshness=").append(freshness);
                    }
                    if ("zh".equals(request.language())) {
                        url.append("&search_lang=zh-hans");
                    } else if ("en".equals(request.language())) {
                        url.append("&search_lang=en");
                    }
                    if (request.page() > 1) {
                        url.append("&offset=").append(request.page() - 1);
                    }
                    return HttpRequest.newBuilder(URI.create(url.toString()))
                            .timeout(config.timeout())
                            .header("X-Subscription-Token", apiKey)
                            .header("Accept", "application/json")
                            .header("User-Agent", WebSearchHttpSupport.USER_AGENT)
                            .GET()
                            .build();
                }, CommercialResponseParsers::parseBrave);
    }

    // 调用 Serper 接口：搜新闻时自动把 /search 切到 /news 端点，时间范围转成 Google tbs 参数
    static ProviderOutcome searchSerper(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.SERPER;
        return executePaidSearch(client, mapper, config, new PaidSource(provider, "未配置 Serper API Key", "Serper API"),
                request, apiKey -> {
                    // 新闻类查询需要打 Serper 的 /news 端点，其他分类继续走 /search
                    String endpoint = WebSearchHttpSupport.stripTrailingSlash(
                            config.resolveEndpoint(provider).toString());
                    if ("news".equals(request.category()) && endpoint.endsWith("/search")) {
                        endpoint = endpoint.substring(0, endpoint.length() - "/search".length()) + "/news";
                    }
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("q", request.effectiveQuery());
                    payload.put("num", request.count());
                    if (request.page() > 1) {
                        payload.put("page", request.page());
                    }
                    String tbs = switch (request.timeRange()) {
                        case "day" -> "qdr:d";
                        case "week" -> "qdr:w";
                        case "month" -> "qdr:m";
                        case "year" -> "qdr:y";
                        default -> "";
                    };
                    if (!tbs.isEmpty()) {
                        payload.put("tbs", tbs);
                    }
                    if ("zh".equals(request.language())) {
                        payload.put("hl", "zh-cn");
                    } else if ("en".equals(request.language())) {
                        payload.put("hl", "en");
                    }
                    return jsonPostRequest(URI.create(endpoint), config.timeout(), "X-API-KEY", apiKey, mapper, payload);
                }, CommercialResponseParsers::parseSerper);
    }

    // 调用 Exa 语义搜索 API：开启前 500 字符正文抽取，并把时间范围换算成 ISO 起始发布时间
    static ProviderOutcome searchExa(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.EXA;
        return executePaidSearch(client, mapper, config, new PaidSource(provider, "未配置 Exa API Key", "Exa API"),
                request, apiKey -> {
                    // Exa 支持原生域名过滤、科研论文/新闻分类与发布时间下界
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("query", request.query());
                    payload.put("numResults", request.count());
                    payload.put("contents", Map.of("text", Map.of("maxCharacters", 500)));
                    if (!request.site().isEmpty()) {
                        payload.put("includeDomains", List.of(request.site()));
                    }
                    if ("news".equals(request.category())) {
                        payload.put("category", "news");
                    } else if ("science".equals(request.category())) {
                        payload.put("category", "research paper");
                    }
                    Instant start = startDateFor(request.timeRange());
                    if (start != null) {
                        payload.put("startPublishedDate", start.toString());
                    }
                    return jsonPostRequest(config.resolveEndpoint(provider), config.timeout(), "x-api-key", apiKey,
                            mapper, payload);
                }, CommercialResponseParsers::parseExa);
    }

    // 所有商用搜索的公共执行骨架：取 Key -> 带瞬时重试发请求 -> 解析响应 -> 去重重排 -> 统一异常归类
    private static ProviderOutcome executePaidSearch(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            PaidSource source, SearchRequest request, PaidRequestBuilder requestBuilder, PaidResponseParser parser)
            throws InterruptedException {
        // 1. 先检查本提供商是否配了 API Key，没配直接返回非硬失败方便切下一个源
        WebSearchProvider provider = source.getProvider();
        String apiName = source.getApiName();
        String apiKey = config.resolveApiKey(provider);
        if (apiKey.isBlank()) {
            return ProviderOutcome.failure(provider.id(), provider.label(), source.getMissingKeyMessage(), false, false);
        }

        // 2. 发请求（5xx/429 自动做一次短暂重试），解析命中后统一做去重重排与站内过滤告警
        try {
            HttpRequest httpRequest = requestBuilder.build(apiKey);
            HttpText response = WebSearchHttpSupport.sendTextWithTransientRetry(client, httpRequest, config.timeout());
            if (response.getStatusCode() != 200) {
                return apiStatusFailure(provider, apiName, response, apiKey);
            }
            ParsedResults parsed = parser.parse(mapper.readTree(response.getBody()));
            List<SearchHit> ranked = WebSearchModels.deduplicateAndRank(
                    parsed.getHits(), request.count(), request.query(), request.site());
            List<String> warnings = WebSearchHttpSupport.siteFilterWarnings(parsed.getHits(), ranked, request.site());
            return new ProviderOutcome(provider.id(), provider.label(), ranked, parsed.getAnswers(),
                    parsed.getInfoboxes(), parsed.getSuggestions(), warnings, null, false, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (HttpTimeoutException e) {
            return ProviderOutcome.failure(provider.id(), provider.label(), apiName + " 请求超时", false, true);
        } catch (Exception e) {
            return ProviderOutcome.failure(provider.id(), provider.label(),
                    apiName + " 请求失败: " + e.getClass().getSimpleName(),
                    WebSearchHttpSupport.isConnectionDown(e), false);
        }
    }

    // 构造标准 JSON POST 请求并附带对应提供商的鉴权头
    private static HttpRequest jsonPostRequest(URI uri, Duration timeout, String authHeader, String authValue,
            ObjectMapper mapper, Map<String, Object> payload) {
        String body = mapper.writeValueAsString(payload);
        return HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header(authHeader, authValue)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("User-Agent", WebSearchHttpSupport.USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
    }

    // 将非 200 响应转成失败结果（脱敏掉 apiKey），401/403/429 标为硬失败避免自动回退掩盖配额/密钥问题
    private static ProviderOutcome apiStatusFailure(WebSearchProvider provider, String apiName, HttpText response,
            String apiKey) {
        int status = response.getStatusCode();
        String msg = apiName + " 返回 HTTP " + status + WebSearchHttpSupport.detailSnippet(response.getBody(), apiKey);
        if (status == 401 || status == 403 || status == 429) {
            return ProviderOutcome.hardFailure(provider.id(), provider.label(), msg);
        }
        return ProviderOutcome.failure(provider.id(), provider.label(), msg, false, false);
    }

    // 把 day/week/month/year 相对时间范围换算为 UTC 起始时间点
    private static Instant startDateFor(String timeRange) {
        Instant now = Instant.now();
        return switch (timeRange) {
            case "day" -> now.minus(1, ChronoUnit.DAYS);
            case "week" -> now.minus(7, ChronoUnit.DAYS);
            case "month" -> now.minus(30, ChronoUnit.DAYS);
            case "year" -> now.minus(365, ChronoUnit.DAYS);
            default -> null;
        };
    }

    @Getter
    private static class PaidSource {

        private final WebSearchProvider provider; // 商用提供商枚举
        private final String missingKeyMessage; // 缺密钥时的提示文案
        private final String apiName; // 错误日志中的接口简称

        PaidSource(WebSearchProvider provider, String missingKeyMessage, String apiName) {
            this.provider = provider;
            this.missingKeyMessage = missingKeyMessage;
            this.apiName = apiName;
        }
    }

    @FunctionalInterface
    private interface PaidRequestBuilder {
        HttpRequest build(String apiKey) throws Exception;
    }

    @FunctionalInterface
    private interface PaidResponseParser {
        ParsedResults parse(JsonNode root);
    }
}
