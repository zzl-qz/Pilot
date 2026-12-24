package com.pilot.core.tool.search;

import com.pilot.kit.util.Checks;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 联网搜索运行时配置
 * <p>
 * 覆盖 {@code toString()} 以避免日志或异常堆栈输出明文 API Key。
 */
public record WebSearchConfig(
        WebSearchProvider provider,
        String apiKey,
        URI apiEndpoint,
        URI searxngEndpoint,
        Duration timeout,
        boolean fallbackEnabled,
        Map<WebSearchProvider, String> providerKeys,
        PublicSources publicSources,
        Map<WebSearchProvider, URI> providerEndpoints) {

    public static final URI DEFAULT_ENDPOINT = URI.create("http://127.0.0.1:8888"); // 本机 SearXNG 默认地址
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(20); // 单次搜索请求默认超时

    /**
     * 免密钥公开只读官方 API 基址集合（测试可替换为本机模拟服务）
     */
    public record PublicSources(
            URI wikipediaZh,
            URI wikipediaEn,
            URI github,
            URI stackExchange,
            URI arxiv,
            URI hackerNews,
            URI openAlex) {

        public static final PublicSources DEFAULT = new PublicSources(
                URI.create("https://zh.wikipedia.org/w/api.php"),
                URI.create("https://en.wikipedia.org/w/api.php"),
                URI.create("https://api.github.com/search/repositories"),
                URI.create("https://api.stackexchange.com/2.3/search/advanced"),
                URI.create("https://export.arxiv.org/api/query"),
                URI.create("https://hn.algolia.com/api/v1/search"),
                URI.create("https://api.openalex.org/works"));

        public PublicSources(URI wikipediaZh, URI wikipediaEn, URI github, URI stackExchange, URI arxiv) {
            this(wikipediaZh, wikipediaEn, github, stackExchange, arxiv, null, null);
        }
    }

    public WebSearchConfig(
            WebSearchProvider provider,
            String apiKey,
            URI apiEndpoint,
            URI searxngEndpoint,
            Duration timeout,
            boolean fallbackEnabled,
            Map<WebSearchProvider, String> providerKeys,
            PublicSources publicSources) {
        this(provider, apiKey, apiEndpoint, searxngEndpoint, timeout, fallbackEnabled, providerKeys, publicSources,
                Map.of());
    }

    public WebSearchConfig {
        provider = provider == null ? WebSearchProvider.AUTO : provider;
        apiKey = apiKey == null ? "" : apiKey.strip();
        apiEndpoint = apiEndpoint == null ? null : stripTrailingSlash(apiEndpoint);
        searxngEndpoint = searxngEndpoint == null ? DEFAULT_ENDPOINT : stripTrailingSlash(searxngEndpoint);
        timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        Checks.isTrue(!timeout.isZero() && !timeout.isNegative(), "搜索请求超时必须为正数");

        // 清洗分提供商密钥表，仅保留需要密钥且非空的条目
        Map<WebSearchProvider, String> cleanedKeys = new EnumMap<>(WebSearchProvider.class);
        if (providerKeys != null) {
            for (Map.Entry<WebSearchProvider, String> entry : providerKeys.entrySet()) {
                if (entry.getKey() != null && entry.getKey().requiresApiKey()
                        && entry.getValue() != null && !entry.getValue().isBlank()) {
                    cleanedKeys.put(entry.getKey(), entry.getValue().strip());
                }
            }
        }
        providerKeys = Map.copyOf(cleanedKeys);
        publicSources = publicSources == null ? PublicSources.DEFAULT : publicSources;

        // 清洗分提供商自定义端点表并去除尾部多余斜杠
        Map<WebSearchProvider, URI> cleanedEndpoints = new EnumMap<>(WebSearchProvider.class);
        if (providerEndpoints != null) {
            for (Map.Entry<WebSearchProvider, URI> entry : providerEndpoints.entrySet()) {
                if (entry.getKey() != null && entry.getKey().requiresApiKey() && entry.getValue() != null) {
                    cleanedEndpoints.put(entry.getKey(), stripTrailingSlash(entry.getValue()));
                }
            }
        }
        providerEndpoints = Map.copyOf(cleanedEndpoints);
    }

    /**
     * 兼容旧单端点 SearXNG 构造器：不自动回退外部公开源，确保离线与单元测试行为确定
     */
    public static WebSearchConfig searxngOnly(URI endpoint, Duration timeout) {
        return new WebSearchConfig(WebSearchProvider.SEARXNG, "", null, endpoint, timeout, false, Map.of(),
                PublicSources.DEFAULT, Map.of());
    }

    // 解析目标提供商的 API Key：显式指定 > 分提供商专属表 > AUTO 模式下从通用 Key 反推
    public String resolveApiKey(WebSearchProvider target) {
        if (target == null || !target.requiresApiKey()) {
            return "";
        }

        // 优先用当前显式选中的单 Key，再查分厂商专属表，最后兼容旧版只填了一个通用 Key 的配置
        if (provider == target && !apiKey.isBlank()) {
            return apiKey;
        }
        String specific = providerKeys.get(target);
        if (specific != null && !specific.isBlank()) {
            return specific;
        }
        if (provider == WebSearchProvider.AUTO && !apiKey.isBlank() && inferGenericApiProvider() == target) {
            return apiKey;
        }
        return "";
    }

    public boolean hasApiKey(WebSearchProvider target) {
        return !resolveApiKey(target).isBlank();
    }

    /**
     * 按优先级列出所有已配置密钥的商用搜索提供商，供 AUTO 模式逐个故障转移
     */
    public List<WebSearchProvider> configuredApiProviders() {
        List<WebSearchProvider> list = new ArrayList<>();

        // 按固定优先级把配了专属 Key 的商用源排出来，最后再补上通用 apiKey 推断出的那一家
        for (WebSearchProvider candidate : WebSearchProvider.apiProviders()) {
            String specific = providerKeys.get(candidate);
            if (specific != null && !specific.isBlank()) {
                list.add(candidate);
            }
        }
        if (!apiKey.isBlank()) {
            WebSearchProvider inferred = inferGenericApiProvider();
            if (inferred != null && !list.contains(inferred)) {
                list.add(inferred);
            }
        }
        return List.copyOf(list);
    }

    /**
     * AUTO 模式下按固定顺序挑选首个已配置密钥的搜索 API
     */
    public WebSearchProvider resolveAutoApiProvider() {
        List<WebSearchProvider> list = configuredApiProviders();
        return list.isEmpty() ? null : list.get(0);
    }

    // 解析请求端点：SearXNG 走本机地址，商用源按“专属端点 > 通用端点 > 厂商默认地址”依次兜底
    public URI resolveEndpoint(WebSearchProvider target) {
        if (target == WebSearchProvider.SEARXNG) {
            return searxngEndpoint;
        }
        if (target != null && providerEndpoints.containsKey(target)) {
            return providerEndpoints.get(target);
        }

        // 通用 apiEndpoint 只配给当前显式选中或自动推断命中的厂商，避免串到别的商用源
        if (apiEndpoint != null
                && (target == provider || (provider == WebSearchProvider.AUTO && inferGenericApiProvider() == target))) {
            return apiEndpoint;
        }
        if (target != null && !target.defaultEndpoint().isBlank()) {
            return URI.create(target.defaultEndpoint());
        }
        return searxngEndpoint;
    }

    /**
     * 生成不含明文密钥的短时冷却指纹：换 Key 或换端点后立即失效
     */
    public String fingerprintFor(WebSearchProvider target) {
        URI endpoint = resolveEndpoint(target);
        String key = resolveApiKey(target);
        return target.id() + "|" + (endpoint == null ? "" : endpoint) + "|" + key.hashCode() + ":" + key.length();
    }

    /**
     * 将密钥脱敏为首尾掩码形式，避免在配置视图与日志中泄漏明文
     */
    public static String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return "";
        }
        String trimmed = secret.strip();
        if (trimmed.length() <= 8) {
            return "••••";
        }
        return trimmed.substring(0, Math.min(6, trimmed.length())) + "…" + trimmed.substring(trimmed.length() - 4);
    }

    // 当用户只填了通用 apiKey/apiEndpoint 没选厂商时，先按域名关键词、再按 Key 特征前缀猜提供商
    private WebSearchProvider inferGenericApiProvider() {
        // 1. 优先从自定义端点主机名识别厂商
        if (apiEndpoint != null && apiEndpoint.getHost() != null) {
            String host = apiEndpoint.getHost().toLowerCase(Locale.ROOT);
            if (host.contains("bocha")) {
                return WebSearchProvider.BOCHA;
            }
            if (host.contains("tavily")) {
                return WebSearchProvider.TAVILY;
            }
            if (host.contains("brave")) {
                return WebSearchProvider.BRAVE;
            }
            if (host.contains("serper")) {
                return WebSearchProvider.SERPER;
            }
            if (host.contains("exa.ai")) {
                return WebSearchProvider.EXA;
            }
        }

        // 2. 没配自定义端点时，根据各家特征前缀识别（Tavily 以 tvly- 开头，Brave 以 BSA 开头）
        if (apiKey.startsWith("tvly-")) {
            return WebSearchProvider.TAVILY;
        }
        if (apiKey.startsWith("BSA")) {
            return WebSearchProvider.BRAVE;
        }
        return null;
    }

    // 去掉端点末尾多余斜杠，避免后面拼路径时出现双斜杠
    private static URI stripTrailingSlash(URI uri) {
        String text = uri.toString();
        while (text.endsWith("/") && text.length() > "http://a".length()) {
            text = text.substring(0, text.length() - 1);
        }
        return URI.create(text);
    }

    @Override
    public String toString() {
        return "WebSearchConfig[provider=" + provider + ", apiKey=" + maskSecret(apiKey)
                + ", apiEndpoint=" + apiEndpoint + ", providerEndpoints=" + providerEndpoints.keySet()
                + ", searxngEndpoint=" + searxngEndpoint + ", timeout=" + timeout
                + ", fallbackEnabled=" + fallbackEnabled + ", providerKeys=" + providerKeys.keySet() + "]";
    }
}
