package com.pilot.core.model;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.SortedSet;
import java.util.TreeSet;

import com.pilot.core.http.BoundedHttp;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * OpenAI 兼容端点的模型清单：{@code GET {base}/models}。
 *
 * <p>供设置界面「获取可用模型」使用：只读探测，不改任何配置、不落盘。
 * 端点写法与 {@link OpenAiCompatibleModelClient#resolveEndpoint(URI)} 同一套约定——
 * 服务根地址补 {@code /v1/models}、{@code /v1} 结尾补 {@code /models}、
 * 完整的 {@code /chat/completions} 地址把尾部替换成 {@code /models}。
 *
 * <p>API Key 留空时不带 Authorization 头：Ollama / LM Studio 这类本机端点
 * 允许匿名访问，强制带空密钥反而会被部分网关判 401。
 */
public final class ModelCatalog {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private ModelCatalog() {
    }

    /**
     * 端点写法兼容，规则与运行客户端保持一致：
     * 服务根地址补 {@code /v1/models}、任意 {@code /v1} 结尾（含 {@code /api/llm/v1}
     * 这类带前缀的）补 {@code /models}、完整的 {@code /chat/completions} 或 {@code /responses}
     * 地址把尾部替换成 {@code /models}（协议路由换成同一前缀下的目录）。
     *
     * <p>其它自定义路径原样追加 {@code /models}：猜错了会在响应里
     * fail-visible 地报出来，用户可以改端点写法再试。
     */
    static URI resolveModelsUri(URI endpoint) {
        Checks.isNotNull(endpoint, () -> new IllegalArgumentException("model endpoint must not be null"));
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
        // 完整的协议地址：把协议路由换成同一网关前缀下的模型目录
        String normalizedPath = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
        for (String route : List.of("/chat/completions", "/responses", "/messages", "/completions")) {
            if (normalizedPath.endsWith(route)) {
                return replaceSuffix(endpoint, path.endsWith("/") ? route + "/" : route, "/models");
            }
        }
        return appendPath(endpoint, "/models");
    }

    private static URI resolveGeminiModelsUri(URI endpoint) {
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

        String resolvedPath;
        int modelsSegment = path.indexOf("/models/");
        if (modelsSegment >= 0) {
            String prefix = path.substring(0, modelsSegment);
            resolvedPath =
                (prefix.endsWith("/v1beta") || prefix.endsWith("/v1")) ? prefix + "/models" : prefix + "/v1beta/models";
        } else if (path.endsWith("/models")) {
            resolvedPath = path;
        } else if (path.endsWith("/v1beta") || path.endsWith("/v1")) {
            resolvedPath = path + "/models";
        } else {
            resolvedPath = path + "/v1beta/models";
        }
        return URI.create(authority + resolvedPath + query);
    }

    static boolean isGeminiEndpoint(URI endpoint) {
        if (endpoint == null || isAnthropicEndpoint(endpoint)) {
            return false;
        }
        String host = endpoint.getHost();
        if (host != null && (host.equalsIgnoreCase(ModelProfile.HOST_GEMINI)
            || host.toLowerCase(Locale.ROOT).endsWith(".generativelanguage.googleapis.com"))) {
            return true;
        }
        String path = endpoint.getPath();
        if (path == null || path.isEmpty()) {
            return false;
        }
        return path.contains(":generateContent") || path.contains(":streamGenerateContent") || "/v1beta".equals(path)
            || path.startsWith("/v1beta/") || path.endsWith("/v1beta") || path.contains("/v1beta/");
    }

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
     * 拉取端点上的可用模型清单。
     *
     * @param endpoint 用户配置的端点（任意合法写法，见 {@link #resolveModelsUri(URI)}）
     * @param apiKey   可为空；空白时不带 Authorization 头
     * @return 去重（忽略大小写）并按字母序排序的模型 id 列表；端点没返回任何模型时为空列表
     * @throws ModelClientException 网络失败、非 2xx 响应或响应结构不合法
     */
    public static List<String> fetch(HttpClient httpClient, ObjectMapper objectMapper, URI endpoint, String apiKey) {
        return fetch(httpClient, objectMapper, endpoint, apiKey, REQUEST_TIMEOUT);
    }

    /** 拉取端点上的可用模型清单，支持指定更短的请求超时（用于本机多端口并发扫描）。 */
    public static List<String> fetch(HttpClient httpClient, ObjectMapper objectMapper, URI endpoint, String apiKey,
        Duration timeout) {
        Duration effectiveTimeout =
            timeout == null || timeout.isNegative() || timeout.isZero() ? REQUEST_TIMEOUT : timeout;
        URI modelsUri = resolveModelsUri(endpoint);
        HttpRequest.Builder request =
            HttpRequest.newBuilder(modelsUri).timeout(effectiveTimeout).header("Accept", "application/json").GET();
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

    private static void applyAuthHeaders(HttpRequest.Builder request, URI endpoint, String apiKey) {
        if (isAnthropicEndpoint(endpoint)) {
            ModelHttp.withHeaderIfPresent(request, "x-api-key", apiKey).header("anthropic-version", "2023-06-01");
        } else if (isGeminiEndpoint(endpoint)) {
            ModelHttp.withHeaderIfPresent(request, "x-goog-api-key", apiKey);
        } else {
            ModelHttp.withBearerAuth(request, apiKey);
        }
    }

    private static List<String> extractModelIds(JsonNode items) {
        SortedSet<String> ids = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (JsonNode item : items) {
            if (!supportsGenerateContent(item)) {
                continue;
            }
            JsonNode id = item.get("id");
            if (id == null || !id.isTextual() || id.asString().isBlank()) {
                id = item.get("name");
            }
            if (id != null && id.isTextual() && !id.asString().isBlank()) {
                String modelId = id.asString().strip();
                if (modelId.startsWith("models/")) {
                    modelId = modelId.substring("models/".length());
                }
                if (!modelId.isBlank()) {
                    ids.add(modelId);
                }
            }
        }
        return List.copyOf(ids);
    }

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

    static URI appendPath(URI endpoint, String suffix) {
        String[] split = ModelHttp.splitQuery(endpoint);
        String base = split[0];
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + suffix + split[1]);
    }

    private static URI replaceSuffix(URI endpoint, String suffix, String replacement) {
        String[] split = ModelHttp.splitQuery(endpoint);
        String base = split[0];
        if (!base.endsWith(suffix)) {
            return appendPath(endpoint, replacement);
        }
        return URI.create(base.substring(0, base.length() - suffix.length()) + replacement + split[1]);
    }
}
