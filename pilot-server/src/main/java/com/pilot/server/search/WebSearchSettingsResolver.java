package com.pilot.server.search;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import com.pilot.core.tool.search.WebSearchConfig;
import com.pilot.core.tool.search.WebSearchProvider;
import com.pilot.server.config.EndpointSecurity;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.search.WebSearchSettings.NativeSearchState;
import com.pilot.server.search.WebSearchSettings.ProviderView;
import com.pilot.server.search.WebSearchSettings.Snapshot;
import com.pilot.server.search.WebSearchSettings.UpdateCommand;
import com.pilot.server.search.WebSearchSettings.View;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 联网搜索配置解析协作者：负责持久化恢复、只读探测配置合成、前端脱敏视图构建及代理感知 HTTP 客户端构造。
 */
@Slf4j
final class WebSearchSettingsResolver {

    static final String KEY_PROVIDER = "web-search.provider";
    static final String KEY_API_KEY = "web-search.api-key";
    static final String KEY_API_ENDPOINT = "web-search.api-endpoint";
    static final String KEY_SEARXNG_ENDPOINT = "web-search.searxng-endpoint";
    static final String KEY_FALLBACK_ENABLED = "web-search.fallback-enabled";
    static final String KEY_PREFER_PILOT_SEARCH = "web-search.prefer-pilot-search";
    static final String KEY_PROXY = "web-search.proxy";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5); // 搜索 HTTP 客户端连接超时

    private WebSearchSettingsResolver() {
    }

    static String providerKeySlot(WebSearchProvider provider) {
        return KEY_API_KEY + "." + provider.id();
    }

    static String providerEndpointSlot(WebSearchProvider provider) {
        return KEY_API_ENDPOINT + "." + provider.id();
    }

    /** 从 SettingsStore 恢复联网搜索快照，缺失或非法项自动回退至默认配置 */
    static Snapshot restore(SettingsStore store, WebSearchProperties props) {
        WebSearchProvider provider = restoreProvider(store, props.searchProvider());

        // 恢复通用密钥与各 API 提供商独立密钥
        String genericKey = store.find(KEY_API_KEY).orElse(props.apiKey()).strip();
        Map<WebSearchProvider, String> providerKeys = new EnumMap<>(WebSearchProvider.class);
        Map<WebSearchProvider, String> defaultKeys = props.providerKeys();
        for (WebSearchProvider candidate : WebSearchProvider.apiProviders()) {
            String value =
                store.find(providerKeySlot(candidate)).orElse(defaultKeys.getOrDefault(candidate, "")).strip();
            if (!value.isBlank()) {
                providerKeys.put(candidate, value);
            }
        }

        // 恢复自定义 API 端点、SearXNG 地址、开关及代理
        String apiEndpoint =
            restoreOptionalEndpoint(store.find(KEY_API_ENDPOINT).orElse(props.apiEndpoint()), props.apiEndpoint());
        Map<WebSearchProvider, String> providerEndpoints = new EnumMap<>(WebSearchProvider.class);
        for (WebSearchProvider candidate : WebSearchProvider.apiProviders()) {
            String stored = restoreOptionalEndpoint(store.find(providerEndpointSlot(candidate)).orElse(""), "");
            if (!stored.isBlank()) {
                providerEndpoints.put(candidate, stored);
            }
        }
        String searxngEndpoint =
            restoreRequiredEndpoint(store.find(KEY_SEARXNG_ENDPOINT).orElse(props.endpoint()), props.endpoint());
        boolean fallbackEnabled = store.find(KEY_FALLBACK_ENABLED).filter(v -> !v.isBlank()).map(Boolean::parseBoolean)
            .orElse(props.fallbackEnabledDefault());
        boolean preferPilotSearch =
            store.find(KEY_PREFER_PILOT_SEARCH).filter(v -> !v.isBlank()).map(Boolean::parseBoolean).orElse(false);
        String proxy = restoreOptionalProxy(store.find(KEY_PROXY).orElse(props.proxy()), props.proxy());

        return new Snapshot(provider, genericKey, Map.copyOf(providerKeys), apiEndpoint, Map.copyOf(providerEndpoints),
            searxngEndpoint, fallbackEnabled, preferPilotSearch, proxy, props.requestTimeout());
    }

    /** 构造只读探测配置（不落盘、不修改当前状态），支持叠加未保存的表单字段 */
    static WebSearchConfig probeConfig(Snapshot base, UpdateCommand overrides,
        WebSearchConfig.PublicSources publicSources) {
        if (overrides == null) {
            return base.toConfig(publicSources);
        }
        WebSearchProvider provider = overrides.provider() == null || overrides.provider().isBlank() ? base.provider()
            : WebSearchProvider.parse(overrides.provider());

        // 叠加未保存的密钥变更
        Map<WebSearchProvider, String> keys = new EnumMap<>(WebSearchProvider.class);
        keys.putAll(base.providerKeys());
        String genericKey = base.apiKey();
        if (Boolean.TRUE.equals(overrides.clearApiKey())) {
            if (provider.requiresApiKey()) {
                keys.remove(provider);
            }
            genericKey = "";
        } else if (overrides.apiKey() != null && !overrides.apiKey().isBlank()) {
            String trimmed = overrides.apiKey().strip();
            if (provider.requiresApiKey()) {
                keys.put(provider, trimmed);
            } else {
                genericKey = trimmed;
            }
        }

        // 叠加未保存的端点覆盖
        Map<WebSearchProvider, URI> endpoints = new EnumMap<>(WebSearchProvider.class);
        for (Map.Entry<WebSearchProvider, String> entry : base.providerEndpoints().entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isBlank()) {
                endpoints.put(entry.getKey(), URI.create(entry.getValue()));
            }
        }
        String genericEndpoint =
            applyProbeEndpointOverride(overrides.apiEndpoint(), provider, base.apiEndpoint(), endpoints);
        String searxngEndpoint =
            overrides.searxngEndpoint() == null || overrides.searxngEndpoint().isBlank() ? base.searxngEndpoint()
                : WebSearchProperties.normalizeHttpEndpoint(overrides.searxngEndpoint(), "searxngEndpoint");

        // 出站端点或代理变更且未显式提交新密钥时清空旧密钥，防止凭据重定向泄漏
        String beforeEffectiveEndpoint = effectiveEndpointFor(base, provider);
        String probeEffectiveEndpoint = provider.requiresApiKey()
            ? (endpoints.containsKey(provider) ? endpoints.get(provider).toString() : provider.defaultEndpoint())
            : genericEndpoint;
        String probeProxy = overrides.proxy() == null ? base.proxy()
            : overrides.proxy().isBlank() ? "" : preserveMaskedProxyPassword(base.proxy(), overrides.proxy());
        boolean outboundTargetChanged = isOutboundTargetChanged(provider, beforeEffectiveEndpoint,
            probeEffectiveEndpoint, base.searxngEndpoint(), searxngEndpoint, base.proxy(), probeProxy);
        if (outboundTargetChanged && (overrides.apiKey() == null || overrides.apiKey().isBlank())
            && !Boolean.TRUE.equals(overrides.clearApiKey())) {
            genericKey = "";
            keys.remove(provider);
        }

        boolean fallback = overrides.fallbackEnabled() == null ? base.fallbackEnabled() : overrides.fallbackEnabled();
        URI apiUri = genericEndpoint.isBlank() ? null : URI.create(genericEndpoint);
        return new WebSearchConfig(provider, genericKey, apiUri, URI.create(searxngEndpoint), base.timeout(), fallback,
            Map.copyOf(keys), publicSources, Map.copyOf(endpoints));
    }

    /** 组装前端设置页只读视图（所有密钥与代理凭据均脱敏） */
    static View buildView(Snapshot snap, WebSearchProperties defaults, LocalSearchRuntime.RuntimeStatus runtimeStatus,
        NativeSearchState nativeSearch) {
        WebSearchConfig cfg = snap.toConfig();
        String activeKey = snap.activeApiKey();
        List<ProviderView> providers = new ArrayList<>();
        // 给每个搜索源分别显示是否填了密钥，原始值不能交给页面。
        for (WebSearchProvider provider : WebSearchProvider.values()) {
            String key = provider.requiresApiKey() ? cfg.resolveApiKey(provider) : "";
            String customEndpoint = provider.requiresApiKey() ? snap.providerEndpoints().getOrDefault(provider, "") : "";
            providers.add(new ProviderView(provider.id(), provider.label(), provider.description(),
                provider.requiresApiKey(), provider.defaultEndpoint(), customEndpoint, !key.isBlank(),
                WebSearchConfig.maskSecret(key)));
        }

        // 有运行中的服务就看实际状态，没有时只显示默认配置，别推断成已启动。
        boolean localEnabled = runtimeStatus != null ? runtimeStatus.localEnabled() : defaults.local();
        boolean localManaged = runtimeStatus != null ? runtimeStatus.managed() : defaults.managedHost() != null;
        boolean localRunning = runtimeStatus != null && runtimeStatus.running();
        boolean localPortOpen = runtimeStatus != null && runtimeStatus.portOpen();
        boolean localSettingsUpToDate = runtimeStatus == null || runtimeStatus.settingsUpToDate();
        boolean localLazyStandby = runtimeStatus != null && runtimeStatus.lazyStandby();
        String settingsPath = runtimeStatus == null ? "" : runtimeStatus.settingsPath();
        String logPath = runtimeStatus == null ? "" : runtimeStatus.logPath();
        String localMessage = runtimeStatus == null ? "本机搜索运行时未启用" : runtimeStatus.message();
        // 本地服务可用不代表模型一定会用它，模型自带搜索另行说明。
        boolean nativeActive = nativeSearch != null && nativeSearch.active();
        String nativeSummary = nativeSearch == null ? "" : nativeSearch.summary();

        return new View(snap.provider().id(), snap.effectiveProviderId(), snap.activeApiEndpoint(),
            !activeKey.isBlank(), WebSearchConfig.maskSecret(activeKey), snap.searxngEndpoint(), snap.fallbackEnabled(),
            snap.preferPilotSearch(), maskProxy(snap.proxy()), proxyNoticeFor(snap.proxy()),
            (int)snap.timeout().toSeconds(), localEnabled, localManaged, localRunning, localPortOpen,
            localSettingsUpToDate, localLazyStandby, settingsPath, logPath, localMessage, nativeActive, nativeSummary,
            List.copyOf(providers));
    }

    static String effectiveEndpointFor(Snapshot snapshot, WebSearchProvider provider) {
        return effectiveEndpointFor(provider, snapshot.apiEndpoint(), snapshot.providerEndpoints());
    }

    /** 优先用服务商单独配置的地址，再看通用地址，最后用它自己的默认值。 */
    static String effectiveEndpointFor(WebSearchProvider provider, String genericEndpoint,
        Map<WebSearchProvider, String> providerEndpoints) {
        if (!provider.requiresApiKey()) {
            return genericEndpoint == null ? "" : genericEndpoint;
        }
        String custom = providerEndpoints.getOrDefault(provider, "");
        if (custom != null && !custom.isBlank()) {
            return custom;
        }
        if (genericEndpoint != null && !genericEndpoint.isBlank()) {
            return genericEndpoint;
        }
        return provider.defaultEndpoint();
    }

    /** 判断本次目标端点、SearXNG 地址或代理是否发生跨源/重定向变更 */
    static boolean isOutboundTargetChanged(WebSearchProvider provider, String beforeEffectiveEndpoint,
        String nextEffectiveEndpoint, String beforeSearxngEndpoint, String nextSearxngEndpoint, String beforeProxy,
        String nextProxy) {
        boolean searxngChanged = !provider.requiresApiKey()
            && !EndpointSecurity.sameOriginOrBothBlank(beforeSearxngEndpoint, nextSearxngEndpoint);
        boolean proxyRedirected = !nextProxy.isBlank() && !beforeProxy.equals(nextProxy);
        return !EndpointSecurity.sameOriginOrBothBlank(beforeEffectiveEndpoint, nextEffectiveEndpoint) || searxngChanged
            || proxyRedirected;
    }

    /** 若提交值与当前脱敏代理串一致则保留原代理，否则重新校验规范化 */
    static String preserveMaskedProxyPassword(String currentProxy, String requestedProxy) {
        if (currentProxy != null && !currentProxy.isBlank() && requestedProxy.strip().equals(maskProxy(currentProxy))) {
            return currentProxy;
        }
        return WebSearchProperties.normalizeProxy(requestedProxy);
    }

    /** 代理地址可能带用户名和密码，返回设置页前先遮住凭据。 */
    static String maskProxy(String proxy) {
        if (proxy == null || proxy.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(proxy);
            String userInfo = uri.getRawUserInfo();
            if (userInfo == null || userInfo.isEmpty()) {
                return proxy;
            }
            // 能分清用户名就只隐藏密码，分不清就把整段登录信息藏起来。
            int colon = userInfo.indexOf(':');
            String safe = colon >= 0 ? userInfo.substring(0, colon) + ":***" : "***";
            return new URI(uri.getScheme(), safe, uri.getHost(), uri.getPort(), uri.getPath(), uri.getQuery(),
                uri.getFragment()).toString();
        } catch (Exception e) {
            // 解析失败也不能把带密码的原文直接传回去。
            return "[REDACTED]";
        }
    }

    /** 有些代理只能覆盖部分搜索源，要说清哪些请求仍会直连。 */
    static String proxyNoticeFor(String proxy) {
        if (proxy == null || proxy.isBlank()) {
            return "";
        }
        String lower = proxy.strip().toLowerCase(Locale.ROOT);
        if (lower.startsWith("socks5://") || lower.startsWith("socks5h://")) {
            return "SOCKS5 代理当前仅作用于本机 SearXNG，云端搜索 API 与公开只读源将直连；建议改用 http://host:port 以同时覆盖全部搜索源。";
        }
        return "";
    }

    /** 解析 HTTP/HTTPS 代理地址为未解析的 InetSocketAddress，非 HTTP 代理或格式非法时返回 null */
    static InetSocketAddress parseHttpProxyAddress(String proxy) {
        if (proxy == null || proxy.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(proxy.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return null;
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            // 端口没写时按协议取默认值，等真正请求时再解析主机名。
            int port = uri.getPort();
            if (port < 0) {
                port = "https".equals(scheme) ? 443 : 80;
            }
            return InetSocketAddress.createUnresolved(host, port);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 构造动态代理感知的 HttpClient：本机回环地址始终直连，外网按代理配置转发 */
    static HttpClient buildClient(Supplier<InetSocketAddress> proxySupplier) {
        ProxySelector selector = new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                // 每次建立请求都看最新配置，访问本机搜索服务时绕过外部代理。
                InetSocketAddress proxy = proxySupplier.get();
                if (proxy == null || uri == null || isLoopbackHost(uri.getHost())) {
                    return List.of(Proxy.NO_PROXY);
                }
                return List.of(new Proxy(Proxy.Type.HTTP, proxy));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
                log.debug("搜索代理连接失败：{} via {} ({})", uri, sa, ioe.getMessage());
            }
        };
        return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER)
            .proxy(selector).build();
    }

    /** 把常见的本机域名、IPv4 和 IPv6 写法都认作本机。 */
    static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String lower = host.strip().toLowerCase(Locale.ROOT);
        return "localhost".equals(lower) || "127.0.0.1".equals(lower) || "::1".equals(lower) || "[::1]".equals(lower);
    }

    /** 曾经保存的服务商可能已经不再支持，恢复失败时使用默认配置。 */
    private static WebSearchProvider restoreProvider(SettingsStore store, WebSearchProvider fallback) {
        String stored = store.find(KEY_PROVIDER).orElse("");
        if (stored.isBlank()) return fallback;
        try {
            return WebSearchProvider.parse(stored);
        } catch (IllegalArgumentException e) {
            log.warn("忽略无效的已保存搜索提供商 {}，回退为 {}", stored, fallback.id());
            return fallback;
        }
    }

    /** 测试用的地址只写进本次配置，不能覆盖已经保存的接口地址。 */
    private static String applyProbeEndpointOverride(String rawEndpoint, WebSearchProvider provider,
        String currentGenericEndpoint, Map<WebSearchProvider, URI> endpoints) {
        if (rawEndpoint == null) return currentGenericEndpoint;
        String normalized = rawEndpoint.isBlank() ? ""
            : WebSearchProperties.normalizeHttpEndpoint(rawEndpoint, "apiEndpoint");
        if (!provider.requiresApiKey()) return normalized;
        if (normalized.isEmpty()) endpoints.remove(provider);
        else endpoints.put(provider, URI.create(normalized));
        return currentGenericEndpoint;
    }

    /** 可选地址允许用户主动清空，填写了无效地址才用备用值。 */
    private static String restoreOptionalEndpoint(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return WebSearchProperties.normalizeHttpEndpoint(raw, "apiEndpoint");
        } catch (IllegalArgumentException e) {
            return fallback == null ? "" : fallback;
        }
    }

    /** 必填地址为空或无效时，仍要保留一个能用的默认地址。 */
    private static String restoreRequiredEndpoint(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return WebSearchProperties.normalizeHttpEndpoint(raw, "searxngEndpoint");
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    /** 空值表示不使用代理，已有地址格式不对时才退回默认配置。 */
    private static String restoreOptionalProxy(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return WebSearchProperties.normalizeProxy(raw.strip());
        } catch (IllegalArgumentException e) {
            return fallback == null ? "" : fallback;
        }
    }
}
