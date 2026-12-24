package com.pilot.server.config;

import java.net.URI;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.pilot.core.tool.search.WebSearchConfig;
import com.pilot.core.tool.search.WebSearchProvider;
import com.pilot.core.tool.search.WebSearchTool;
import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.util.Checks;

/**
 * 联网搜索配置：支持多搜索 API 提供商、本机或自建 SearXNG、代理以及免密钥公开源兜底。
 */
@ConfigurationProperties(prefix = "pilot.web-search")
public record WebSearchProperties(boolean local, String endpoint, String python, String home,
    Integer requestTimeoutSeconds, String provider, String apiKey, String apiEndpoint, Boolean fallbackEnabled,
    String proxy, String bochaApiKey, String tavilyApiKey, String braveApiKey, String serperApiKey, String exaApiKey) {

    public WebSearchProperties(boolean local, String endpoint, String python, String home) {
        this(local, endpoint, python, home, null, null, null, null, null, null, null, null, null, null, null);
    }

    public WebSearchProperties(boolean local, String endpoint, String python, String home,
        Integer requestTimeoutSeconds) {
        this(local, endpoint, python, home, requestTimeoutSeconds, null, null, null, null, null, null, null, null, null,
            null);
    }

    @ConstructorBinding
    public WebSearchProperties {
        // 校验并规范化搜索服务端点与回环托管端口
        if (endpoint == null || endpoint.isBlank()) {
            endpoint = WebSearchTool.DEFAULT_ENDPOINT.toString();
        }
        endpoint = normalizeHttpEndpoint(endpoint, "pilot.web-search.endpoint");
        URI uri = URI.create(endpoint);
        Checks.isTrue(!EndpointSecurity.isCloudMetadataHost(uri.getHost()), "联网搜索端点不能指向云元数据地址");
        if (local && managedHost(uri) != null && uri.getPort() < 0) {
            endpoint = uri.getScheme() + "://" + uri.getHost() + ":" + WebSearchTool.DEFAULT_ENDPOINT.getPort();
        }
        Checks.isTrue(requestTimeoutSeconds == null || requestTimeoutSeconds >= 1,
            "pilot.web-search.request-timeout-seconds 必须为正数");

        // 规范化搜索提供商、API 端点、代理及各厂商密钥
        python = clean(python);
        home = clean(home);
        provider = WebSearchProvider.parse(provider).id();
        apiKey = clean(apiKey);
        apiEndpoint = apiEndpoint == null || apiEndpoint.isBlank() ? ""
            : normalizeHttpEndpoint(apiEndpoint, "pilot.web-search.api-endpoint");
        Checks.isTrue(apiEndpoint.isBlank() || !EndpointSecurity.isCloudMetadataHost(URI.create(apiEndpoint).getHost()),
            "联网搜索 API 端点不能指向云元数据地址");
        proxy = proxy == null || proxy.isBlank() ? "" : normalizeProxy(proxy);
        bochaApiKey = clean(bochaApiKey);
        tavilyApiKey = clean(tavilyApiKey);
        braveApiKey = clean(braveApiKey);
        serperApiKey = clean(serperApiKey);
        exaApiKey = clean(exaApiKey);
    }

    /** 返回规范化后的搜索端点 URI */
    public URI endpointUri() {
        return URI.create(endpoint);
    }

    /** 解析生效的搜索提供商枚举 */
    public WebSearchProvider searchProvider() {
        return WebSearchProvider.parse(provider);
    }

    /** 返回自定义搜索 API 端点 URI，未配置时返回 null */
    public URI apiEndpointUri() {
        return apiEndpoint.isBlank() ? null : URI.create(apiEndpoint);
    }

    /** 未显式关闭时默认允许免密钥公开源兜底 */
    public boolean fallbackEnabledDefault() {
        return fallbackEnabled == null || fallbackEnabled;
    }

    /** 汇总已配置的各厂商独立 API 密钥映射 */
    public Map<WebSearchProvider, String> providerKeys() {
        Map<WebSearchProvider, String> map = new EnumMap<>(WebSearchProvider.class);
        putIfPresent(map, WebSearchProvider.BOCHA, bochaApiKey);
        putIfPresent(map, WebSearchProvider.TAVILY, tavilyApiKey);
        putIfPresent(map, WebSearchProvider.BRAVE, braveApiKey);
        putIfPresent(map, WebSearchProvider.SERPER, serperApiKey);
        putIfPresent(map, WebSearchProvider.EXA, exaApiKey);
        return Map.copyOf(map);
    }

    /** 转换为 core 搜索工具使用的不可变配置对象 */
    public WebSearchConfig toConfig() {
        return new WebSearchConfig(searchProvider(), apiKey, apiEndpointUri(), endpointUri(), requestTimeout(),
            fallbackEnabledDefault(), providerKeys(), WebSearchConfig.PublicSources.DEFAULT);
    }

    /** 内置服务仅监听回环 HTTP 根地址，代理与外部独立部署返回 null */
    public String managedHost() {
        return local ? managedHost(endpointUri()) : null;
    }

    /** 校验并规范化 HTTP/HTTPS 端点地址，禁止携带凭据、查询参数、片段或指向云元数据地址 */
    public static String normalizeHttpEndpoint(String raw, String fieldName) {
        String value = stripTrailingSlashes(Checks.isNotNull(raw, fieldName + " 不能为空").strip());
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(fieldName + " 必须为不含凭据、查询参数或片段的 HTTP/HTTPS 地址");
        }
        // 搜索时还要拼上请求参数，基础地址里不能先带一段查询串或片段。
        Checks.isTrue(
            ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                && uri.getHost() != null && uri.getUserInfo() == null && uri.getRawQuery() == null
                && uri.getRawFragment() == null && uri.getPort() != 0 && uri.getPort() <= 65_535,
            fieldName + " 必须为不含凭据、查询参数或片段的 HTTP/HTTPS 地址");
        // 云主机上的元数据服务可能返回本机凭据，不能把它当作搜索服务访问。
        Checks.isTrue(!EndpointSecurity.isCloudMetadataHost(uri.getHost()), fieldName + " 不能指向云元数据地址");
        return value;
    }

    /** 校验并规范化代理地址，仅允许无凭据的 http/https/socks5/socks5h 地址 */
    public static String normalizeProxy(String raw) {
        String value = Checks.isNotNull(raw, "代理地址不能为空").strip();
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("代理地址格式无效，请使用 http://host:port 或 socks5://host:port");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        // 单独指出账号密码的配置问题，报错时不要把原地址和密码一起带出来。
        Checks.isTrue(uri.getUserInfo() == null, "代理地址不支持内嵌账号密码，请使用无凭据的代理地址（如 http://127.0.0.1:7890）");
        Checks.isTrue(!EndpointSecurity.isCloudMetadataHost(uri.getHost()), "代理地址不能指向云元数据地址");
        // 代理比搜索地址多支持两种 SOCKS 写法，端口范围仍按同一标准检查。
        Checks.isTrue(
            ("http".equals(scheme) || "https".equals(scheme) || "socks5".equals(scheme) || "socks5h".equals(scheme))
                && uri.getHost() != null && uri.getRawQuery() == null && uri.getRawFragment() == null
                && uri.getPort() != 0 && uri.getPort() <= 65_535,
            "代理地址必须为合法的 http/https/socks5 地址（如 http://127.0.0.1:7890）");
        return value;
    }

    /** 返回搜索请求超时时间，未配置时沿用工具默认值 */
    public Duration requestTimeout() {
        return requestTimeoutSeconds == null ? WebSearchTool.DEFAULT_TIMEOUT
            : Duration.ofSeconds(requestTimeoutSeconds);
    }

    private static String managedHost(URI uri) {
        if (!"http".equalsIgnoreCase(uri.getScheme()) || !uri.getRawPath().isEmpty()) {
            return null;
        }
        String host = uri.getHost();
        if ("[::1]".equals(host)) {
            return "::1";
        }
        return WebSearchTool.DEFAULT_ENDPOINT.getHost().equals(host) || "localhost".equalsIgnoreCase(host)
            ? WebSearchTool.DEFAULT_ENDPOINT.getHost() : null;
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return end == value.length() ? value : value.substring(0, end);
    }

    private static void putIfPresent(Map<WebSearchProvider, String> target, WebSearchProvider key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    @Override
    public String toString() {
        return "WebSearchProperties[local=" + local + ", endpoint=" + endpoint + ", provider=" + provider + ", apiKey="
            + WebSearchConfig.maskSecret(apiKey) + ", apiEndpoint=" + apiEndpoint + ", fallbackEnabled="
            + fallbackEnabledDefault() + ", proxy=" + SecretScrubber.scrub(proxy) + ", configuredProviderKeys="
            + providerKeys().keySet() + "]";
    }
}
