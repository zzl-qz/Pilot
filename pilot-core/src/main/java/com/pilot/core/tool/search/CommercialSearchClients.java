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

    static ProviderOutcome searchBocha(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.BOCHA;
        return executePaidSearch(client, mapper, config, new PaidSource(provider, "未配置博查 Bocha API Key", "博查 API"),
                request, apiKey -> {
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

    static ProviderOutcome searchTavily(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.TAVILY;
        return executePaidSearch(client, mapper, config, new PaidSource(provider, "未配置 Tavily API Key", "Tavily API"),
                request, apiKey -> {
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

    static ProviderOutcome searchBrave(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.BRAVE;
        return executePaidSearch(client, mapper, config,
                new PaidSource(provider, "未配置 Brave Search API Key", "Brave API"),
                request, apiKey -> {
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

    static ProviderOutcome searchSerper(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.SERPER;
        return executePaidSearch(client, mapper, config, new PaidSource(provider, "未配置 Serper API Key", "Serper API"),
                request, apiKey -> {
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

    static ProviderOutcome searchExa(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            SearchRequest request) throws InterruptedException {
        WebSearchProvider provider = WebSearchProvider.EXA;
        return executePaidSearch(client, mapper, config, new PaidSource(provider, "未配置 Exa API Key", "Exa API"),
                request, apiKey -> {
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

    private static ProviderOutcome executePaidSearch(HttpClient client, ObjectMapper mapper, WebSearchConfig config,
            PaidSource source, SearchRequest request, PaidRequestBuilder requestBuilder, PaidResponseParser parser)
            throws InterruptedException {
        WebSearchProvider provider = source.getProvider();
        String apiName = source.getApiName();
        String apiKey = config.resolveApiKey(provider);
        if (apiKey.isBlank()) {
            return ProviderOutcome.failure(provider.id(), provider.label(), source.getMissingKeyMessage(), false, false);
        }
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

    private static ProviderOutcome apiStatusFailure(WebSearchProvider provider, String apiName, HttpText response,
            String apiKey) {
        int status = response.getStatusCode();
        String msg = apiName + " 返回 HTTP " + status + WebSearchHttpSupport.detailSnippet(response.getBody(), apiKey);
        if (status == 401 || status == 403 || status == 429) {
            return ProviderOutcome.hardFailure(provider.id(), provider.label(), msg);
        }
        return ProviderOutcome.failure(provider.id(), provider.label(), msg, false, false);
    }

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
