package com.pilot.server.browser;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.browser.BrowserBackend.BrowserException;
import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.browser.BrowserHostPolicy;
import com.pilot.server.browser.EgoBrowserBackend.HostPolicy;

/**
 * Ego Lite 外部引擎安全守卫：负责 CDP 破坏性命令拦截与外网/私网主机访问策略校验。
 */
final class EgoBrowserGuardrails {

    private static final Set<String> PROFILE_CLEAR_CDP_METHODS =
        Set.of("Network.clearBrowserCookies", "Network.clearBrowserCache"); // 整档清理类 CDP 方法
    private static final Set<String> FORBIDDEN_CDP_METHODS =
        Set.of("Browser.close", "Browser.crash", "Browser.crashGpuProcess"); // 进程级破坏性 CDP 方法
    private static final Set<String> HOST_CHECKED_OPS = Set.of("navigate", "open", "new_tab", "fetch"); // 需校验目标主机的动作

    private EgoBrowserGuardrails() {
    }

    /** 校验 CDP 命令安全性，拦截整档清理、进程级销毁与 sessionId 注入 */
    static void enforceSecurityGuardrails(Map<String, Object> command) {
        String op = String.valueOf(command.getOrDefault("op", "")).strip().toLowerCase(Locale.ROOT);
        if (!"cdp".equals(op)) {
            return;
        }
        String method = String.valueOf(command.getOrDefault("method", "")).strip();
        boolean allowClear = Boolean.TRUE.equals(command.get("allowProfileClear"));
        if (FORBIDDEN_CDP_METHODS.contains(method)) {
            throw new BrowserException("安全守卫已禁止通过 CDP 调用：" + method);
        }
        if (PROFILE_CLEAR_CDP_METHODS.contains(method) && !allowClear) {
            throw new BrowserException("已拦截整档破坏性命令 " + method + "：会清空所有站点的登录态或缓存。");
        }
        Object rawParams = command.get("params");
        if (rawParams instanceof Map<?, ?> params) {
            if (params.containsKey("sessionId")) {
                throw new BrowserException("不允许在 CDP params 中注入 sessionId。");
            }
            if ("Storage.clearCookies".equals(method) && !allowClear && !params.containsKey("browserContextId")) {
                throw new BrowserException("已拦截未限定上下文的 Storage.clearCookies。");
            }
        } else if ("Storage.clearCookies".equals(method) && !allowClear) {
            throw new BrowserException("已拦截未限定上下文的 Storage.clearCookies。");
        }
    }

    /** 校验导航与抓取目标 URL 的协议、凭据与主机白/黑名单策略 */
    static void enforceHostPolicy(Map<String, Object> command, HostPolicy policy) {
        if (command == null) {
            return;
        }
        String op = String.valueOf(command.getOrDefault("op", "")).strip().toLowerCase(Locale.ROOT);
        if (!HOST_CHECKED_OPS.contains(op)) {
            return;
        }
        Object rawUrl = command.get("url");
        if (rawUrl == null) {
            return;
        }
        String urlText = String.valueOf(rawUrl).strip();
        if (urlText.isEmpty() || urlText.startsWith("/")) {
            return;
        }

        URI uri;
        try {
            uri = URI.create(urlText);
        } catch (IllegalArgumentException e) {
            throw new BrowserException("目标 URL 格式无效：" + urlText);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new BrowserException("仅允许访问 http/https 地址，已拒绝：" + urlText);
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new BrowserException("出于安全限制，禁止访问包含用户名或密码凭据的 URL");
        }
        String normalizedHost = BrowserHostPolicy.normalizeHost(uri.getHost());
        if (normalizedHost.isEmpty()) {
            throw new BrowserException("目标 URL 缺少有效主机名：" + urlText);
        }
        HostPolicy effectivePolicy = policy == null ? HostPolicy.UNRESTRICTED : policy;
        enforceResolvedHostPolicy(command, normalizedHost, effectivePolicy);
    }

    private static void enforceResolvedHostPolicy(Map<String, Object> command, String normalizedHost,
        HostPolicy policy) {
        if (BrowserHostPolicy.isLinkLocalOrMetadataHost(normalizedHost)) {
            throw new BrowserException("安全守卫已拦截受保护的云元数据或链路本地地址：" + normalizedHost);
        }
        if (BrowserCommand.isLoopbackHost(normalizedHost)) {
            if (BrowserHostPolicy.matchesAnyPattern(policy.denyHosts(), normalizedHost, true)) {
                throw new BrowserException("主机 " + normalizedHost + " 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开");
            }
            return;
        }
        if (BrowserHostPolicy.matchesAnyPattern(policy.denyHosts(), normalizedHost, true)) {
            throw new BrowserException("主机 " + normalizedHost + " 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开");
        }
        if (BrowserHostPolicy.isPrivateLanIpv4(normalizedHost)) {
            boolean explicitAllow = BrowserHostPolicy.isPrivateLanHostAllowedByRules(normalizedHost,
                policy.allowHosts(), policy.denyHosts());
            boolean explicitApproved = isApprovedHost(command, normalizedHost);
            if (!explicitAllow && !explicitApproved) {
                throw new BrowserException(
                    "私有局域网地址 " + normalizedHost + " 未在放行清单（PILOT_BROWSER_ALLOW_HOSTS）中且未经本次审批，不能打开");
            }
            return;
        }
        if (BrowserHostPolicy.isBareIpAddress(normalizedHost)) {
            throw new BrowserException("安全守卫已拒绝未授权的公网或非 RFC1918 裸 IP 地址：" + normalizedHost);
        }
        if (!policy.allowHosts().isEmpty() && !isApprovedHost(command, normalizedHost)
            && !BrowserHostPolicy.matchesAnyPattern(policy.allowHosts(), normalizedHost, true)) {
            throw new BrowserException("主机 " + normalizedHost + " 不在放行清单（PILOT_BROWSER_ALLOW_HOSTS）里，不能打开");
        }
    }

    private static boolean isApprovedHost(Map<String, Object> command, String normalizedHost) {
        if (!Boolean.TRUE.equals(command.get("approvedExternal"))) {
            return false;
        }
        Object rawApprovedHost = command.get("approvedHost");
        if (rawApprovedHost == null) {
            return true;
        }
        String approvedHost = BrowserHostPolicy.normalizeHost(String.valueOf(rawApprovedHost));
        return approvedHost.isEmpty() || approvedHost.equals(normalizedHost);
    }
}
