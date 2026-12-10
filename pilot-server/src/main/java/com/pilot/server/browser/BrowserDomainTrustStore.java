package com.pilot.server.browser;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.browser.BrowserCommand;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器外网域名白名单与三档授权存储：
 * <ul>
 *   <li>仅本次允许：不落白名单，只放行当前调用；</li>
 *   <li>本次对话允许该域名：仅缓存在内存按父会话隔离，重启或新对话后自动失效；</li>
 *   <li>始终允许：持久化到 {@link SettingsStore}（热生效，不重启正在运行的浏览器 sidecar）。</li>
 * </ul>
 *
 * <p>同时合并只读配置项 {@code pilot.browser.allow-hosts} 与 {@link BrowserSettings#cdpAllowHosts()}；
 * 本机回环主机始终放行。登录/支付页、文件上传与特定类型下载仍由 {@code BrowserTool} 强制审批，不受域名白名单豁免。
 */
@Component
@Slf4j
public class BrowserDomainTrustStore {
    static final String KEY_TRUSTED_DOMAINS = "browser.trusted-domains";
    private static final int MAX_SESSION_DOMAINS = 128;

    private final SettingsStore store;
    private final BrowserSettings browserSettings;
    private final List<String> configuredAllowHosts;
    private final AtomicReference<List<String>> trustedDomains;
    private final ConcurrentMap<String, Set<String>> sessionDomains = new ConcurrentHashMap<>();

    @Autowired
    public BrowserDomainTrustStore(SettingsStore store, BrowserSettings browserSettings,
        @Value("${pilot.browser.allow-hosts:}") String configuredAllowHosts) {
        this.store = store;
        this.browserSettings = browserSettings;
        this.configuredAllowHosts = parseList(configuredAllowHosts);
        this.trustedDomains = new AtomicReference<>(restoreTrustedDomains());
    }

    public BrowserDomainTrustStore(SettingsStore store, BrowserSettings browserSettings) {
        this(store, browserSettings, "");
    }

    /** 检查指定域名在当前会话下是否已处于放行白名单（本机回环 / 会话级 / 永久级 / 静态配置）。 */
    public boolean isDomainAllowed(String sessionId, String rawHost) {
        String host = normalizeHost(rawHost);
        if (host.isEmpty()) {
            return false;
        }
        if (BrowserCommand.isLoopbackHost(host)) {
            return true;
        }
        String parent = normalizeSessionKey(sessionId);
        if (!parent.isEmpty()) {
            Set<String> allowed = sessionDomains.get(parent);
            if (allowed != null && matchesAny(allowed, host)) {
                return true;
            }
        }
        if (matchesAny(trustedDomains.get(), host) || matchesAny(configuredAllowHosts, host)) {
            return true;
        }
        if (browserSettings != null && matchesAny(parseList(browserSettings.cdpAllowHosts()), host)) {
            return true;
        }
        return false;
    }

    /** 仅在当前对话（父会话）内放行指定域名；不持久化，不重启浏览器进程。 */
    public String allowForSession(String sessionId, String rawDomain) {
        String parent = normalizeSessionKey(sessionId);
        String domain = normalizePattern(rawDomain);
        if (parent.isEmpty() || domain.isEmpty()) {
            return "";
        }
        Set<String> allowed = sessionDomains.computeIfAbsent(parent, ignored -> ConcurrentHashMap.newKeySet());
        if (allowed.size() < MAX_SESSION_DOMAINS) {
            allowed.add(domain);
            log.info("浏览器已在本会话放行域名: session={} domain={}", parent, domain);
        }
        return domain;
    }

    /** 永久放行指定域名并落盘，热生效且不中断正在运行的浏览器子代理。 */
    public synchronized String allowAlways(String rawDomain) {
        String domain = normalizePattern(rawDomain);
        if (domain.isEmpty()) {
            return "";
        }
        Set<String> merged = new LinkedHashSet<>(trustedDomains.get());
        merged.add(domain);
        String normalized = BrowserSettings.normalizeAllowHosts(String.join(",", merged));
        store.save(KEY_TRUSTED_DOMAINS, normalized);
        trustedDomains.set(parseList(normalized));
        log.info("浏览器已将域名加入永久白名单: domain={}", domain);
        return domain;
    }

    /** 全量更新永久白名单域名清单（供浏览器设置面板查看与编辑）。 */
    public synchronized List<String> updateTrustedDomains(String raw) {
        String normalized = BrowserSettings.normalizeAllowHosts(raw);
        store.save(KEY_TRUSTED_DOMAINS, normalized);
        List<String> next = parseList(normalized);
        trustedDomains.set(next);
        return next;
    }

    /** 返回已持久化的永久白名单域名列表。 */
    public List<String> trustedDomains() {
        return trustedDomains.get();
    }

    /** 返回当前会话内临时放行的域名列表。 */
    public List<String> sessionDomains(String sessionId) {
        String parent = normalizeSessionKey(sessionId);
        Set<String> allowed = parent.isEmpty() ? null : sessionDomains.get(parent);
        return allowed == null ? List.of() : List.copyOf(allowed);
    }

    /** 清理已删除会话的临时白名单。 */
    public void clearSession(String sessionId) {
        String parent = normalizeSessionKey(sessionId);
        if (!parent.isEmpty()) {
            sessionDomains.remove(parent);
        }
    }

    private List<String> restoreTrustedDomains() {
        if (store == null) {
            return List.of();
        }
        return store.find(KEY_TRUSTED_DOMAINS).map(BrowserDomainTrustStore::parseList).orElse(List.of());
    }

    private static List<String> parseList(String raw) {
        String normalized = BrowserSettings.normalizeAllowHosts(raw);
        if (normalized.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String item : normalized.split(",")) {
            if (!item.isBlank()) {
                out.add(item.strip());
            }
        }
        return List.copyOf(out);
    }

    private static boolean matchesAny(Iterable<String> patterns, String host) {
        for (String pattern : patterns) {
            if (hostMatches(pattern, host)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hostMatches(String pattern, String host) {
        if (pattern == null || pattern.isEmpty() || host.isEmpty()) {
            return false;
        }
        if ("*".equals(pattern)) {
            return true;
        }
        if (pattern.startsWith("*.")) {
            String base = pattern.substring(2);
            return !base.isEmpty() && (host.equals(base) || host.endsWith("." + base));
        }
        return pattern.equals(host);
    }

    private static String normalizeSessionKey(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "";
        }
        String trimmed = sessionId.strip();
        int marker = trimmed.indexOf("::browser::");
        return marker > 0 ? trimmed.substring(0, marker) : trimmed;
    }

    private static String normalizeHost(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw.strip();
        if (text.contains("://")) {
            return BrowserCommand.hostOf(text);
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.startsWith("[") && lower.endsWith("]")) {
            lower = lower.substring(1, lower.length() - 1);
        }
        while (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        return lower;
    }

    private static String normalizePattern(String raw) {
        String host = normalizeHost(raw);
        if (host.isEmpty()) {
            return "";
        }
        return BrowserSettings.normalizeAllowHosts(host);
    }
}
