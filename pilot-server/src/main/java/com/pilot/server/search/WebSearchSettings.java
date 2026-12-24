package com.pilot.server.search;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.pilot.core.tool.search.WebSearchConfig;
import com.pilot.core.tool.search.WebSearchProvider;
import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.model.SearchPreference;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 联网搜索运行时设置（提供商、分商 API 密钥与端点、SearXNG 地址、回退开关、优先策略与出网代理）：
 * 优先级为 SettingsStore 持久化值高于 pilot.web-search.* 默认配置，修改后即时生效且对外不回传明文密钥。
 */
@Component
@Slf4j
public class WebSearchSettings implements SearchPreference {

    public record Snapshot(WebSearchProvider provider, String apiKey, Map<WebSearchProvider, String> providerKeys,
        String apiEndpoint, Map<WebSearchProvider, String> providerEndpoints, String searxngEndpoint,
        boolean fallbackEnabled, boolean preferPilotSearch, String proxy, Duration timeout) {

        // 把设置页保存的地址和各服务商的单独配置换成搜索工具实际使用的参数。
        public WebSearchConfig toConfig(WebSearchConfig.PublicSources publicSources) {
            URI apiUri = apiEndpoint == null || apiEndpoint.isBlank() ? null : URI.create(apiEndpoint);
            Map<WebSearchProvider, URI> endpoints = new EnumMap<>(WebSearchProvider.class);
            for (Map.Entry<WebSearchProvider, String> entry : providerEndpoints.entrySet()) {
                if (entry.getValue() != null && !entry.getValue().isBlank()) {
                    endpoints.put(entry.getKey(), URI.create(entry.getValue()));
                }
            }
            return new WebSearchConfig(provider, apiKey, apiUri, URI.create(searxngEndpoint), timeout, fallbackEnabled,
                providerKeys, publicSources, endpoints);
        }

        public WebSearchConfig toConfig() {
            return toConfig(WebSearchConfig.PublicSources.DEFAULT);
        }

        // 自动选择搜索源时，按最终选中的服务商找密钥。
        public String activeApiKey() {
            WebSearchConfig cfg = toConfig();
            if (provider.requiresApiKey()) {
                return cfg.resolveApiKey(provider);
            }
            WebSearchProvider auto = cfg.resolveAutoApiProvider();
            return auto == null ? apiKey : cfg.resolveApiKey(auto);
        }

        // 独立配置了密钥的搜索源，接口地址也按服务商分开取。
        public String activeApiEndpoint() {
            if (provider.requiresApiKey()) {
                return providerEndpoints.getOrDefault(provider, "");
            }
            return apiEndpoint;
        }

        // 设置页即使选了“自动”，也要告诉用户这次实际会使用谁。
        public String effectiveProviderId() {
            if (provider != WebSearchProvider.AUTO) {
                return provider.id();
            }
            WebSearchProvider auto = toConfig().resolveAutoApiProvider();
            return auto != null ? auto.id() : WebSearchProvider.SEARXNG.id();
        }

        /** 设置快照会写入日志，其中的密钥和代理凭据不能原样输出。 */
        @Override
        public String toString() {
            return "Snapshot[provider=" + provider + ", apiKey=" + WebSearchConfig.maskSecret(apiKey)
                + ", providerKeys=" + providerKeys.keySet() + ", providerEndpoints=" + providerEndpoints.keySet()
                + ", searxngEndpoint=" + searxngEndpoint + ", fallbackEnabled=" + fallbackEnabled
                + ", preferPilotSearch=" + preferPilotSearch + ", proxy=" + SecretScrubber.scrub(proxy) + ", timeout="
                + timeout + "]";
        }
    }

    public record ProviderView(String id, String label, String description, boolean requiresApiKey,
        String defaultEndpoint, String apiEndpoint, boolean apiKeySet, String apiKeyMasked) {
    }

    public record NativeSearchState(boolean active, String summary) {
    }

    public record View(String provider, String effectiveProvider, String apiEndpoint, boolean apiKeySet,
        String apiKeyMasked, String searxngEndpoint, boolean fallbackEnabled, boolean preferPilotSearch, String proxy,
        String proxyNotice, int requestTimeoutSeconds, boolean localEnabled, boolean localManaged, boolean localRunning,
        boolean localPortOpen, boolean localSettingsUpToDate, boolean localLazyStandby, String localSettingsPath,
        String localLogPath, String localMessage, boolean nativeWebSearchActive, String nativeWebSearchSummary,
        List<ProviderView> providers) {
    }

    public record UpdateCommand(String provider, String apiKey, Boolean clearApiKey, String apiEndpoint,
        String searxngEndpoint, Boolean fallbackEnabled, Boolean preferPilotSearch, String proxy) {
    }

    private final WebSearchProperties defaults; // 配置文件与环境变量默认搜索配置
    private final SettingsStore store; // 持久化设置存储
    private volatile Snapshot current; // 当前生效的不可变配置快照
    private volatile InetSocketAddress activeHttpProxy; // 当前生效的 HTTP/HTTPS 代理地址
    private final HttpClient dynamicClient; // 动态代理感知的共享搜索 HTTP 客户端

    public WebSearchSettings(WebSearchProperties defaults, SettingsStore store) {
        this.defaults = Checks.isNotNull(defaults, "搜索默认配置不能为空");
        this.store = Checks.isNotNull(store, "SettingsStore 不能为空");
        this.current = WebSearchSettingsResolver.restore(this.store, this.defaults);
        this.activeHttpProxy = WebSearchSettingsResolver.parseHttpProxyAddress(this.current.proxy());
        this.dynamicClient = WebSearchSettingsResolver.buildClient(this::currentProxyAddress);
    }

    public Snapshot snapshot() {
        return current;
    }

    public WebSearchConfig toConfig() {
        return current.toConfig();
    }

    @Override
    public boolean preferPilotSearch() {
        return current.preferPilotSearch();
    }

    public String effectiveProxy() {
        return current.proxy();
    }

    /** 共用的动态代理感知 HTTP 客户端：本机回环始终直连，外网按当前 HTTP 代理设置转发 */
    public HttpClient httpClient() {
        return dynamicClient;
    }

    /** 构造一次性代理客户端（供设置页未保存配置测试用）；无变化时直接返回 null 复用默认客户端 */
    public HttpClient createTemporaryClientIfNeeded(String proxyOverride) {
        String normalized = proxyOverride == null ? current.proxy()
            : proxyOverride.isBlank() ? ""
                : WebSearchSettingsResolver.preserveMaskedProxyPassword(current.proxy(), proxyOverride);
        if (normalized.equals(current.proxy())) {
            return null;
        }
        InetSocketAddress addr = WebSearchSettingsResolver.parseHttpProxyAddress(normalized);
        return WebSearchSettingsResolver.buildClient(() -> addr);
    }

    /** 这次没填的项保留原值，所有改动保存成功后再切换正在使用的设置。 */
    public synchronized Snapshot update(UpdateCommand command) {
        Checks.isNotNull(command, "请求体不能为空");
        Snapshot before = current;
        Map<String, String> writes = new LinkedHashMap<>();

        // 解析目标提供商
        WebSearchProvider nextProvider =
            command.provider() == null ? before.provider() : WebSearchProvider.parse(command.provider());
        if (command.provider() != null) {
            writes.put(WebSearchSettingsResolver.KEY_PROVIDER, nextProvider.id());
        }

        // 更新或清除 API 密钥
        Map<WebSearchProvider, String> nextProviderKeys = new EnumMap<>(WebSearchProvider.class);
        nextProviderKeys.putAll(before.providerKeys());
        String nextGenericKey = before.apiKey();
        if (Boolean.TRUE.equals(command.clearApiKey())) {
            if (nextProvider.requiresApiKey()) {
                nextProviderKeys.remove(nextProvider);
                writes.put(WebSearchSettingsResolver.providerKeySlot(nextProvider), "");
            }
            nextGenericKey = "";
            writes.put(WebSearchSettingsResolver.KEY_API_KEY, "");
        } else if (command.apiKey() != null && !command.apiKey().isBlank()) {
            String trimmedKey = command.apiKey().strip();
            if (nextProvider.requiresApiKey()) {
                nextProviderKeys.put(nextProvider, trimmedKey);
                writes.put(WebSearchSettingsResolver.providerKeySlot(nextProvider), trimmedKey);
            } else {
                nextGenericKey = trimmedKey;
                writes.put(WebSearchSettingsResolver.KEY_API_KEY, trimmedKey);
            }
        }

        // 更新提供商端点、SearXNG 端点、开关与代理
        Map<WebSearchProvider, String> nextProviderEndpoints = new EnumMap<>(WebSearchProvider.class);
        nextProviderEndpoints.putAll(before.providerEndpoints());
        String nextGenericEndpoint = applyEndpointUpdate(command.apiEndpoint(), nextProvider, before.apiEndpoint(),
            nextProviderEndpoints, writes);

        String nextSearxngEndpoint = before.searxngEndpoint();
        if (command.searxngEndpoint() != null) {
            nextSearxngEndpoint = command.searxngEndpoint().isBlank() ? defaults.endpoint()
                : WebSearchProperties.normalizeHttpEndpoint(command.searxngEndpoint(), "searxngEndpoint");
            writes.put(WebSearchSettingsResolver.KEY_SEARXNG_ENDPOINT, nextSearxngEndpoint);
        }

        boolean nextFallback = command.fallbackEnabled() == null ? before.fallbackEnabled() : command.fallbackEnabled();
        if (command.fallbackEnabled() != null) {
            writes.put(WebSearchSettingsResolver.KEY_FALLBACK_ENABLED, Boolean.toString(nextFallback));
        }

        boolean nextPreferPilot =
            command.preferPilotSearch() == null ? before.preferPilotSearch() : command.preferPilotSearch();
        if (command.preferPilotSearch() != null) {
            writes.put(WebSearchSettingsResolver.KEY_PREFER_PILOT_SEARCH, Boolean.toString(nextPreferPilot));
        }

        String nextProxy = before.proxy();
        if (command.proxy() != null) {
            nextProxy = command.proxy().isBlank() ? ""
                : WebSearchSettingsResolver.preserveMaskedProxyPassword(before.proxy(), command.proxy());
            writes.put(WebSearchSettingsResolver.KEY_PROXY, nextProxy);
        }

        // 出站目标发生跨源或代理重定向且未提供新密钥时清空旧密钥，避免向第三方泄漏凭据
        if (shouldResetKeysOnRedirect(before, command, nextProvider, nextGenericEndpoint, nextProviderEndpoints,
            nextSearxngEndpoint, nextProxy)) {
            nextGenericKey = clearProviderKeys(nextProvider, nextProviderKeys, writes);
        }

        if (!writes.isEmpty()) {
            store.saveAll(writes);
        }
        Snapshot next = new Snapshot(nextProvider, nextGenericKey, Map.copyOf(nextProviderKeys), nextGenericEndpoint,
            Map.copyOf(nextProviderEndpoints), nextSearxngEndpoint, nextFallback, nextPreferPilot, nextProxy,
            before.timeout());
        current = next;
        activeHttpProxy = WebSearchSettingsResolver.parseHttpProxyAddress(nextProxy);
        log.info("联网搜索设置已更新：{}", next);
        return next;
    }

    /** 只清掉目标搜索源的密钥，保留其他服务商已经填写的值。 */
    public synchronized Snapshot clearApiKey(String providerId) {
        Snapshot before = current;
        Map<String, String> writes = new LinkedHashMap<>();
        Map<WebSearchProvider, String> nextProviderKeys = new EnumMap<>(WebSearchProvider.class);
        nextProviderKeys.putAll(before.providerKeys());
        String nextGenericKey = before.apiKey();

        // 没有点名时按当前选择清理，指定了服务商就只处理它。
        WebSearchProvider target =
            providerId == null || providerId.isBlank() ? before.provider() : WebSearchProvider.parse(providerId);
        if (target.requiresApiKey()) {
            nextProviderKeys.remove(target);
            writes.put(WebSearchSettingsResolver.providerKeySlot(target), "");
            // 还在用这个服务商或允许自动选择时，通用密钥也清掉，避免又用回旧值。
            if (before.provider() == target || before.provider() == WebSearchProvider.AUTO) {
                nextGenericKey = "";
                writes.put(WebSearchSettingsResolver.KEY_API_KEY, "");
            }
        } else {
            nextGenericKey = "";
            writes.put(WebSearchSettingsResolver.KEY_API_KEY, "");
        }

        // 先一次性保存改动，再让后续请求看到新配置。
        store.saveAll(writes);
        Snapshot next = new Snapshot(before.provider(), nextGenericKey, Map.copyOf(nextProviderKeys),
            before.apiEndpoint(), before.providerEndpoints(), before.searxngEndpoint(), before.fallbackEnabled(),
            before.preferPilotSearch(), before.proxy(), before.timeout());
        current = next;
        log.info("已清除联网搜索 API Key（目标提供商：{}）", target.id());
        return next;
    }

    /** 构造只读探测配置（不落盘、不修改当前状态），支持叠加未保存的表单字段 */
    public WebSearchConfig probeConfig(UpdateCommand overrides, WebSearchConfig.PublicSources publicSources) {
        return WebSearchSettingsResolver.probeConfig(current, overrides, publicSources);
    }

    public View view(LocalSearchRuntime.RuntimeStatus runtimeStatus) {
        return view(runtimeStatus, null);
    }

    public View view(LocalSearchRuntime.RuntimeStatus runtimeStatus, NativeSearchState nativeSearch) {
        return WebSearchSettingsResolver.buildView(current, defaults, runtimeStatus, nativeSearch);
    }

    /** 独立配置的 API 地址按服务商分别保存，留空表示恢复默认。 */
    private String applyEndpointUpdate(String rawEndpoint, WebSearchProvider nextProvider,
        String currentGenericEndpoint, Map<WebSearchProvider, String> nextProviderEndpoints,
        Map<String, String> writes) {
        if (rawEndpoint == null) return currentGenericEndpoint;
        String normalized = rawEndpoint.isBlank() ? ""
            : WebSearchProperties.normalizeHttpEndpoint(rawEndpoint, "apiEndpoint");
        if (!nextProvider.requiresApiKey()) {
            writes.put(WebSearchSettingsResolver.KEY_API_ENDPOINT, normalized);
            return normalized;
        }
        if (normalized.isEmpty()) nextProviderEndpoints.remove(nextProvider);
        else nextProviderEndpoints.put(nextProvider, normalized);
        writes.put(WebSearchSettingsResolver.providerEndpointSlot(nextProvider), normalized);
        return currentGenericEndpoint;
    }

    /** 换了请求去向又没给新密钥时，检查是否还可以沿用原来的密钥。 */
    private boolean shouldResetKeysOnRedirect(Snapshot before, UpdateCommand command, WebSearchProvider nextProvider,
        String nextGenericEndpoint, Map<WebSearchProvider, String> nextProviderEndpoints, String nextSearxngEndpoint,
        String nextProxy) {
        if (command.apiKey() != null && !command.apiKey().isBlank()) return false;
        if (Boolean.TRUE.equals(command.clearApiKey())) return false;
        String beforeEffective = WebSearchSettingsResolver.effectiveEndpointFor(before, nextProvider);
        String nextEffective =
            WebSearchSettingsResolver.effectiveEndpointFor(nextProvider, nextGenericEndpoint, nextProviderEndpoints);
        return WebSearchSettingsResolver.isOutboundTargetChanged(nextProvider, beforeEffective, nextEffective,
            before.searxngEndpoint(), nextSearxngEndpoint, before.proxy(), nextProxy);
    }

    /** 清理时同时处理通用和服务商专属的密钥，避免后续又选回旧值。 */
    private String clearProviderKeys(WebSearchProvider nextProvider, Map<WebSearchProvider, String> nextProviderKeys,
        Map<String, String> writes) {
        nextProviderKeys.remove(nextProvider);
        writes.put(WebSearchSettingsResolver.KEY_API_KEY, "");
        if (nextProvider.requiresApiKey()) writes.put(WebSearchSettingsResolver.providerKeySlot(nextProvider), "");
        return "";
    }

    private InetSocketAddress currentProxyAddress() {
        return activeHttpProxy;
    }
}
