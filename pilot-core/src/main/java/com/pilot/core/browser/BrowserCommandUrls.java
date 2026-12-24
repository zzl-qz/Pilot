package com.pilot.core.browser;

import com.pilot.core.util.Urls;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * 浏览器 URL 规范化、回环/外网/支付/登录站点识别与导航边界校验工具
 */
final class BrowserCommandUrls {

    private static final Set<String> PAYMENT_HOSTS = Set.of("checkout.stripe.com", "paypal.com", "www.paypal.com");
    private static final Set<String> AUTH_HOSTS = Set.of("accounts.google.com", "login.microsoftonline.com",
            "login.live.com", "appleid.apple.com", "idmsa.apple.com");
    private static final Pattern PAYMENT_HOST_PATTERN =
            Pattern.compile("(^|\\.)(?:checkout|payments?)\\.", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAYMENT_PATH_PATTERN =
            Pattern.compile("/(?:checkout|payments?|pay|billing|cashier)(?:/|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern AUTH_HOST_PATTERN =
            Pattern.compile("(^|\\.)(?:accounts?|auth|identity|login|signin)\\.", Pattern.CASE_INSENSITIVE);
    private static final Pattern AUTH_PATH_PATTERN = Pattern.compile(
            "/(?:login|log-in|sign-?in|sign_in|oauth|authorize|sso|mfa|2fa|auth)(?:/|$)", Pattern.CASE_INSENSITIVE);

    private BrowserCommandUrls() {
    }

    /**
     * 返回规范化小写主机名（去掉方括号与尾点）；无效或非 HTTP(S) 返回空串
     */
    static String hostOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            // 仅接受 http / https 协议，跳过 data:/file:/javascript: 等非网页地址
            URI uri = new URI(raw.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return "";
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return "";
            }

            // 统一转小写并剥离 IPv6 方括号和 FQDN 末尾的点，避免同主机不同写法比对失败
            String lower = host.strip().toLowerCase(Locale.ROOT);
            if (lower.startsWith("[") && lower.endsWith("]")) {
                lower = lower.substring(1, lower.length() - 1);
            }
            while (lower.endsWith(".")) {
                lower = lower.substring(0, lower.length() - 1);
            }
            return lower;
        } catch (URISyntaxException e) {
            return "";
        }
    }

    static String originOf(String raw) {
        return Urls.originOf(raw);
    }

    static boolean isLoopbackHost(String host) {
        return Urls.isLoopbackHost(host);
    }

    /**
     * 是否为严格的本机回环 HTTP(S) URL（不含用户信息，且主机严格属于回环地址）
     */
    static boolean isLoopbackUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            // 带 userinfo 的 URL（如 http://localhost@evil.com）直接拒判回环，防混淆绕过
            URI uri = new URI(raw.strip());
            if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
                return false;
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            return ("http".equals(scheme) || "https".equals(scheme)) && isLoopbackHost(uri.getHost());
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /**
     * 是否为非本机回环的 HTTP(S) 外网地址，用于识别针对已打开外网页面的后续交互
     */
    static boolean isExternalUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            URI uri = new URI(raw.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            return ("http".equals(scheme) || "https".equals(scheme)) && uri.getHost() != null
                    && !isLoopbackHost(uri.getHost());
        } catch (URISyntaxException e) {
            return false;
        }
    }

    static boolean isPaymentUrl(String raw) {
        return matchesSensitiveUrl(raw, PAYMENT_HOSTS, PAYMENT_HOST_PATTERN, PAYMENT_PATH_PATTERN);
    }

    static boolean isAuthUrl(String raw) {
        return matchesSensitiveUrl(raw, AUTH_HOSTS, AUTH_HOST_PATTERN, AUTH_PATH_PATTERN);
    }

    // 判断批量操作里的新主机是否仍落在已审批外网/私网站点内（裸 IP 必须精确相等，域名允许子域名）
    static boolean sameBatchExternalHost(String candidateHost, String approvedHost) {
        if (candidateHost == null || candidateHost.isBlank() || approvedHost == null || approvedHost.isBlank()) {
            return false;
        }
        String candidate = BrowserHostPolicy.normalizeHost(candidateHost);
        String approved = BrowserHostPolicy.normalizeHost(approvedHost);
        if (BrowserHostPolicy.isBareIpAddress(approved)) {
            return candidate.equals(approved);
        }
        return candidate.equals(approved) || candidate.endsWith("." + approved);
    }

    // 默认（非 external）导航校验：允许本机回环与白名单内的私有局域网 IP，拦云元数据与未放行外网
    static String checkUrl(String url, Predicate<String> allowPrivateLanHost) {
        // 先校验基础 URI 语法、禁止内嵌凭据、仅允许 http / https
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            return "url 格式不正确: " + url;
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            return "url 不允许包含用户名或密码凭据: " + url;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return "url 只支持 http / https: " + url;
        }

        // 本机回环直接放行；云元数据/链路本地地址一律硬拦截
        String host = BrowserHostPolicy.normalizeHost(uri.getHost());
        if (host.isEmpty()) {
            return "url 缺少有效主机名: " + url;
        }
        if (isLoopbackHost(host)) {
            return null;
        }
        if (BrowserHostPolicy.isLinkLocalOrMetadataHost(host)) {
            return "已拦截受保护的云元数据或链路本地地址: " + url;
        }

        // 非私有局域网直接拒绝；私有局域网看是否在用户白名单里
        if (!BrowserHostPolicy.isPrivateLanIpv4(host)) {
            return "browser 只能打开本机地址（localhost / 127.0.0.1 / [::1]）: " + url + "；外部网页内容请用 web_fetch";
        }
        if (allowPrivateLanHost != null && allowPrivateLanHost.test(host)) return null;
        return "私有局域网地址 " + host
                + " 未在白名单（PILOT_BROWSER_ALLOW_HOSTS）中；请加入白名单，或传 external=true 与 purpose 申请审批后访问: " + url;
    }

    // 外网审批流程（external=true）的 URL 校验：接受受控私网 IP 或公开 HTTPS 域名，拒回环/云元数据/公网裸 IP
    static String checkExternalUrl(String value) {
        try {
            // 基础语法、无凭据、http(s) 协议检查
            URI uri = new URI(value);
            if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
                return "外网与局域网地址均不允许包含用户名/密码";
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return "仅支持 http / https 地址";
            }
            String host = BrowserHostPolicy.normalizeHost(uri.getHost());
            if (host.isEmpty()) {
                return "外网 URL 无效";
            }

            // 先拦 SSRF 高危目标（云元数据/链路本地与本机回环），再放行受控私网 IP
            if (BrowserHostPolicy.isLinkLocalOrMetadataHost(host)) {
                return "已拦截受保护的云元数据或链路本地地址（禁止访问 169.254.0.0/16、fe80::/10 等）";
            }
            if (isLoopbackHost(host)) {
                return "外网流程不接受本机或 IP 地址；请使用公开 HTTPS 域名或受控 RFC1918 私有局域网地址";
            }
            if (BrowserHostPolicy.isPrivateLanIpv4(host)) {
                return null;
            }

            // 公网目标必须是 HTTPS 域名，不接受公网裸 IP 或明文 HTTP
            if (BrowserHostPolicy.isBareIpAddress(host)) {
                return "外网流程不接受公网裸 IP 或未授权 IP 地址；请使用公开 HTTPS 域名或受控 RFC1918 私有局域网地址";
            }
            if (!"https".equals(scheme)) {
                return "外网仅支持无用户名/密码的 HTTPS 地址";
            }
            return null;
        } catch (URISyntaxException e) {
            return "外网 URL 无效";
        }
    }

    // 统一按精确主机集合、子域前缀正则、敏感路径正则三层匹配支付或登录页面
    private static boolean matchesSensitiveUrl(String raw, Set<String> hosts, Pattern hostPattern,
            Pattern pathPattern) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            URI uri = new URI(raw.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return false;
            }
            // 主机与路径任意一处命中敏感模式即判为敏感页
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            return hosts.contains(host) || hostPattern.matcher(host).find() || pathPattern.matcher(path).find();
        } catch (URISyntaxException e) {
            return false;
        }
    }
}
