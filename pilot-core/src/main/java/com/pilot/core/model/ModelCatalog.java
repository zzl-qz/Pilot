package com.pilot.core.model;

import com.pilot.core.http.BoundedHttp;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * 模型端点可用模型清单探测工具（GET {base}/models）：只读探测不落盘；
 * 兼容 OpenAI / Anthropic / Gemini 及自定义网关路径，API Key 留空时不带鉴权头以兼容本机匿名端点
 */
public final class ModelCatalog {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30); // 默认清单探测超时

    private ModelCatalog() {
    }

    /**
     * 解析端点对应的模型清单 URL：服务根地址补 /v1/models（GLM 补 /api/paas/v4/models），
     * /v1 结尾补 /models，完整协议地址替换协议尾段为 /models
     */
    static URI resolveModelsUri(URI endpoint) {
        Checks.isNotNull(endpoint, "endpoint 不能为空");
        if (isGeminiEndpoint(endpoint)) {
            return resolveGeminiModelsUri(endpoint);
        }
        endpoint = ModelAdapter.chatEndpoint(endpoint);
        String path = endpoint.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return appendPath(endpoint, ModelProfile.glmHost(endpoint) ? "/api/paas/v4/models" : "/v1/models");
        }
        if (path.endsWith("/v1") || path.endsWith("/v1/")) {
            return appendPath(endpoint, "/models");
        }
        // 完整的协议地址：将协议路由换成同一网关前缀下的模型目录
        String normalizedPath = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
        for (String route : List.of("/chat/completions", "/responses", "/messages", "/completions")) {
            if (normalizedPath.endsWith(route)) {
                return replaceSuffix(endpoint, path.endsWith("/") ? route + "/" : route, "/models");
            }
        }
        return appendPath(endpoint, "/models");
    }

    // 按官方域名或 :generateContent / /v1beta 路径特征判断是否为 Gemini 风格端点
    static boolean isGeminiEndpoint(URI endpoint) {
        if (endpoint == null || isAnthropicEndpoint(endpoint)) {
            return false;
        }

        // 1. 先查 Google 官方域名
        String host = endpoint.getHost();
        if (host != null && (host.equalsIgnoreCase(ModelProfile.HOST_GEMINI)
                || host.toLowerCase(Locale.ROOT).endsWith(".generativelanguage.googleapis.com"))) {
            return true;
        }

        // 2. 再按路径里的 Gemini 特有动作后缀或 /v1beta 路由识别中转代理
        String path = endpoint.getPath();
        if (path == null || path.isEmpty()) {
            return false;
        }
        return path.contains(":generateContent") || path.contains(":streamGenerateContent") || "/v1beta".equals(path)
                || path.startsWith("/v1beta/") || path.endsWith("/v1beta") || path.contains("/v1beta/");
    }

    // 按 Anthropic 域名或 /messages 路径后缀识别 Anthropic 端点
    static boolean isAnthropicEndpoint(URI endpoint) {
        if (endpoint == null) {
            return false;
        }
        String host = endpoint.getHost();
        if (host != null && (host.equalsIgnoreCase("api.anthropic.com")
                || host.toLowerCase(Locale.ROOT).endsWith(".anthropic.com"))) {
            return true;
        }
        String path = endpoint.getPath();
        return path != null && (path.endsWith("/messages") || path.endsWith("/messages/"));
    }

    /**
     * 拉取端点上的可用模型清单（忽略大小写去重并按字母序排序）
     */
    public static List<String> fetch(HttpClient httpClient, ObjectMapper objectMapper, URI endpoint, String apiKey) {
        return fetch(httpClient, objectMapper, endpoint, apiKey, REQUEST_TIMEOUT);
    }

    /**
     * 拉取端点上的可用模型清单，支持指定更短的请求超时（用于本机多端口并发扫描）
     */
    public static List<String> fetch(HttpClient httpClient, ObjectMapper objectMapper, URI endpoint, String apiKey,
            Duration timeout) {
        Duration effectiveTimeout =
                timeout == null || timeout.isNegative() || timeout.isZero() ? REQUEST_TIMEOUT : timeout;
        URI modelsUri = resolveModelsUri(endpoint);
        HttpRequest.Builder request = HttpRequest.newBuilder(modelsUri)
                .timeout(effectiveTimeout)
                .header("Accept", "application/json")
                .GET();
        applyAuthHeaders(request, endpoint, apiKey);

        BoundedHttp.TextResponse response;
        try {
            response = BoundedHttp.text(httpClient, request.build(), effectiveTimeout, 4 * 1024 * 1024);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelClientException("模型列表请求被中断", e);
        } catch (IOException e) {
            throw new ModelClientException("模型列表请求失败（" + modelsUri + "）：" + ModelHttp.ioDetail(e), e);
        }

        String body = response.body();
        Checks.isTrue(response.statusCode() >= 200 && response.statusCode() < 300, () -> new ModelClientException(
                "模型列表接口返回 HTTP " + response.statusCode() + "（" + modelsUri + "）：" + ModelHttp.snippet(body)));

        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (RuntimeException e) {
            throw new ModelClientException("模型列表响应不是合法 JSON（" + modelsUri + "）：" + ModelHttp.snippet(body), e);
        }

        // OpenAI 标准是 data[].id；Gemini 与个别网关返回 models[].name / models[].id
        JsonNode items = root.path("data");
        if (!items.isArray()) {
            items = root.path("models");
        }
        Checks.isTrue(items.isArray(),
                () -> new ModelClientException("模型列表响应缺少 data 数组（" + modelsUri + "）：" + ModelHttp.snippet(body)));

        return extractModelIds(items);
    }

    // 在保留原有 query 参数的前提下，去掉尾部斜杠并拼接新路径段
    static URI appendPath(URI endpoint, String suffix) {
        String[] split = ModelHttp.splitQuery(endpoint);
        String base = split[0];
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + suffix + split[1]);
    }

    // 把各种形态的 Gemini 端点（根域名、/v1beta、带 :generateContent 的完整地址）统一归一到 .../models
    private static URI resolveGeminiModelsUri(URI endpoint) {
        // 1. 分离查询串与路径，同时剥掉尾部多余斜杠
        String[] split = ModelHttp.splitQuery(endpoint);
        String base = split[0];
        String query = split[1];
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        int schemeEnd = base.indexOf("://");
        int pathStart = schemeEnd >= 0 ? base.indexOf('/', schemeEnd + 3) : 0;
        String authority = pathStart < 0 ? base : base.substring(0, pathStart);
        String path = pathStart < 0 ? "" : base.substring(pathStart);

        // 2. 按已有路径前缀补齐 /v1beta/models 或直接截到 /models
        String resolvedPath;
        int modelsSegment = path.indexOf("/models/");
        if (modelsSegment >= 0) {
            String prefix = path.substring(0, modelsSegment);
            resolvedPath = (prefix.endsWith("/v1beta") || prefix.endsWith("/v1"))
                    ? prefix + "/models"
                    : prefix + "/v1beta/models";
        } else if (path.endsWith("/models")) {
            resolvedPath = path;
        } else if (path.endsWith("/v1beta") || path.endsWith("/v1")) {
            resolvedPath = path + "/models";
        } else {
            resolvedPath = path + "/v1beta/models";
        }
        return URI.create(authority + resolvedPath + query);
    }

    // 按端点协议风格挂载对应鉴权头（Anthropic 用 x-api-key，Gemini 用 x-goog-api-key，其余用 Bearer）
    private static void applyAuthHeaders(HttpRequest.Builder request, URI endpoint, String apiKey) {
        if (isAnthropicEndpoint(endpoint)) {
            ModelHttp.withHeaderIfPresent(request, "x-api-key", apiKey).header("anthropic-version", "2023-06-01");
        } else if (isGeminiEndpoint(endpoint)) {
            ModelHttp.withHeaderIfPresent(request, "x-goog-api-key", apiKey);
        } else {
            ModelHttp.withBearerAuth(request, apiKey);
        }
    }

    // 从响应数组抽取模型 ID：过滤不支持文本生成的向量/嵌入模型，并剥掉 Gemini 的 models/ 前缀
    private static List<String> extractModelIds(JsonNode items) {
        SortedSet<String> ids = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (JsonNode item : items) {
            if (!supportsGenerateContent(item)) continue;
            JsonNode id = item.get("id");
            if (id == null || !id.isTextual() || id.asString().isBlank()) id = item.get("name");
            if (id == null || !id.isTextual() || id.asString().isBlank()) continue;
            String modelId = id.asString().strip();
            if (modelId.startsWith("models/")) modelId = modelId.substring("models/".length());
            if (!modelId.isBlank()) ids.add(modelId);
        }
        return List.copyOf(ids);
    }

    // 若 Gemini 列表返回了 supportedGenerationMethods，仅保留支持 generateContent 的对话模型
    private static boolean supportsGenerateContent(JsonNode item) {
        JsonNode methods = item.get("supportedGenerationMethods");
        if (methods == null || !methods.isArray()) {
            return true;
        }
        for (JsonNode method : methods) {
            if (method != null && method.isString() && "generateContent".equals(method.asString())) {
                return true;
            }
        }
        return false;
    }

    // 保留 query 参数，把路径尾部的协议后缀替换为 /models
    private static URI replaceSuffix(URI endpoint, String suffix, String replacement) {
        String[] split = ModelHttp.splitQuery(endpoint);
        String base = split[0];
        if (!base.endsWith(suffix)) {
            return appendPath(endpoint, replacement);
        }
        return URI.create(base.substring(0, base.length() - suffix.length()) + replacement + split[1]);
    }
}
