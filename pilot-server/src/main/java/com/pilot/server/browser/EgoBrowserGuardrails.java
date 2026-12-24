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
        // 明确禁用的方法始终拒绝，允许清理账号数据也不能放行它们。
        if (FORBIDDEN_CDP_METHODS.contains(method)) {
            throw new BrowserException("安全守卫已禁止通过 CDP 调用：" + method);
        }
        if (PROFILE_CLEAR_CDP_METHODS.contains(method) && !allowClear) {
            throw new BrowserException("已拦截整档破坏性命令 " + method + "：会清空所有站点的登录态或缓存。");
        }
        Object rawParams = command.get("params");
        if (rawParams instanceof Map<?, ?> params) {
            // 调用方不能在参数里另选会话，也不能借清理单个站点的名义清掉所有登录状态。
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
        // 这里只检查带目标地址的操作，以斜杠开头的路径交给后续处理。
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
        // 先核对协议和用户信息，再拿解析出的主机名查授权。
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

    /** 先排除绝不能访问的地址，再看本机、内网和普通站点各自的规则。 */
    private static void enforceResolvedHostPolicy(Map<String, Object> command, String normalizedHost,
        HostPolicy policy) {
        if (BrowserHostPolicy.isLinkLocalOrMetadataHost(normalizedHost)) {
            throw new BrowserException("安全守卫已拦截受保护的云元数据或链路本地地址：" + normalizedHost);
        }
        // 本机服务默认可以用，但明确列入拒绝名单的仍要拦住。
        if (BrowserCommand.isLoopbackHost(normalizedHost)) {
            if (BrowserHostPolicy.matchesAnyPattern(policy.denyHosts(), normalizedHost, true)) {
                throw new BrowserException("主机 " + normalizedHost + " 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开");
            }
            return;
        }
        if (BrowserHostPolicy.matchesAnyPattern(policy.denyHosts(), normalizedHost, true)) {
            throw new BrowserException("主机 " + normalizedHost + " 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开");
        }
        // 局域网地址需要明确放行，或者用户已经批准本次访问。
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
        // 剩下的纯 IP 地址直接拒绝，不套用后面的域名规则。
        if (BrowserHostPolicy.isBareIpAddress(normalizedHost)) {
            throw new BrowserException("安全守卫已拒绝未授权的公网或非 RFC1918 裸 IP 地址：" + normalizedHost);
        }
        if (!policy.allowHosts().isEmpty() && !isApprovedHost(command, normalizedHost)
            && !BrowserHostPolicy.matchesAnyPattern(policy.allowHosts(), normalizedHost, true)) {
            throw new BrowserException("主机 " + normalizedHost + " 不在放行清单（PILOT_BROWSER_ALLOW_HOSTS）里，不能打开");
        }
    }

    /** 如果审批时指定了主机，这次访问也必须是同一台。 */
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
