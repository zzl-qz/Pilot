package com.pilot.server.security;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 访问控制纯函数判定器：按「本机边界 -> 共享令牌 -> 浏览器来源」顺序校验请求，
 * 令牌比对使用常量时间比较以防时序侧信道；面向可信局域网与单人使用，公网暴露需前置独立认证代理。
 */
public class AccessControl {

    private static final Set<String> ALLOWED_FETCH_SITES = Set.of("same-origin", "none"); // 缺少 Origin 时允许的浏览器 Fetch 站点标记
    private static final List<String> PUBLIC_PATH_PREFIXES = List.of("/api/health", "/favicon.ico"); // 无需令牌放行的健康探活与图标路径前缀
    private static final Pattern IPV4_LOOPBACK = Pattern.compile("127\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}"); // IPv4 127/8 回环地址格式

    private final SecurityProperties properties; // 生效的安全配置

    /** 待判定请求的归一化视图；cookieToken 为浏览器通过 ?token= 或配对换取的 HttpOnly Cookie */
    public record Request(String method, String path, String remoteAddress, String authorizationHeader,
        String tokenHeader, String queryToken, String cookieToken, String origin, String host, String scheme,
        String fetchSite, String referer) {

        public Request(String method, String path, String remote, String authorization, String token, String query,
            String cookie, String origin, String host) {
            this(method, path, remote, authorization, token, query, cookie, origin, host, null, null, null);
        }

        /** 兼容不携带 Cookie 的调用方 */
        public Request(String method, String path, String remoteAddress, String authorizationHeader, String tokenHeader,
            String queryToken, String origin, String host) {
            this(method, path, remoteAddress, authorizationHeader, tokenHeader, queryToken, null, origin, host);
        }
    }

    /** 访问判定结果；放行时 status 为 200 */
    public record Decision(boolean allow, int status, String reason) {

        public static Decision permit() {
            return new Decision(true, 200, "");
        }

        public static Decision reject(int status, String reason) {
            return new Decision(false, status, reason);
        }
    }

    public AccessControl(SecurityProperties properties) {
        this.properties = properties == null ? new SecurityProperties(null, null, null, null, null) : properties;
    }

    /** 执行完整的访问策略校验 */
    public Decision check(Request request) {
        if (request == null) {
            return Decision.reject(400, "无法识别的请求");
        }
        if (properties.localOnly()) {
            return localBoundary(request);
        }
        // 配置了令牌模式却没有令牌，比直接放行更危险：明确返回 503 提示配置缺失
        if (properties.token().isEmpty()) {
            return Decision.reject(503, "已启用令牌模式但未配置访问令牌（pilot.security.token）");
        }
        if (!matchesToken(request)) {
            return Decision.reject(401, "缺少或错误的访问令牌");
        }
        if (!originAllowed(request)) {
            return Decision.reject(403, "来源 " + request.origin() + " 不在允许列表中");
        }
        return Decision.permit();
    }

    /** 校验本机回环边界（同时用于公开页面与健康检查，防止通过公开入口绕过 Host/来源检查） */
    public Decision localBoundary(Request request) {
        if (!properties.localOnly()) {
            return Decision.permit();
        }
        // 浏览器访问本机服务时连接也来自本机，还要看它访问的主机名和请求来源。
        if (!isLoopback(request.remoteAddress())) {
            return Decision.reject(403, "当前只允许本机访问；如需远程访问请启用 pilot.security.mode=token 并配置令牌");
        }
        URI host = authority(request.host());
        if (host == null || !isLoopback(host.getHost()) && properties.allowedHosts().stream()
            .map(AccessControl::authority).noneMatch(allowed -> sameAuthority(host, allowed))) {
            return Decision.reject(403, "Host 不在本机允许列表中");
        }
        if (!originAllowed(request)) {
            return Decision.reject(403, "来源不在允许列表中");
        }

        // 无 Origin 的浏览器 GET 仍可能由外站图片或跳转触发；CLI 不会附带 Sec-Fetch-Site/Referer
        if (request.origin() != null && !request.origin().isBlank()) return Decision.permit();
        if (request.fetchSite() != null && !request.fetchSite().isBlank()
            && !ALLOWED_FETCH_SITES.contains(request.fetchSite().toLowerCase(Locale.ROOT))) {
            return Decision.reject(403, "拒绝跨站浏览器请求");
        }
        if (request.referer() == null || request.referer().isBlank()) return Decision.permit();
        URI referer = url(request.referer(), false);
        if (referer == null || !originMatches(request, originOf(referer))) {
            return Decision.reject(403, "Referer 来源不在允许列表中");
        }
        return Decision.permit();
    }

    /** 判断来源地址是否为本机回环（IPv4 127/8、IPv6 ::1 及未开启反查时的 localhost 字面量） */
    public static boolean isLoopback(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        String value = address.strip();
        // 先去掉方括号和网卡标识，同一个 IPv6 地址可能有多种写法。
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        int zone = value.indexOf('%');
        if (zone > 0) {
            value = value.substring(0, zone);
        }
        if (value.equals("::1") || value.equals("0:0:0:0:0:0:0:1") || value.equalsIgnoreCase("localhost")) {
            return true;
        }
        // 形状像 127 开头的地址还不够，后面每段也都必须在有效范围内。
        if (!IPV4_LOOPBACK.matcher(value).matches()) {
            return false;
        }
        return Arrays.stream(value.split("\\.")).allMatch(part -> Integer.parseInt(part) <= 255);
    }

    /** 判断路径是否属于可免令牌放行的公开健康检查或图标资源 */
    public static boolean isPublicPath(String path) {
        if (path == null) {
            return false;
        }
        return PUBLIC_PATH_PREFIXES.stream().anyMatch(path::startsWith);
    }

    /** 提取请求携带的令牌（依次兼容 Authorization Bearer / X-Pilot-Token / ?token= / Cookie） */
    static String presentedToken(Request request) {
        if (request == null) {
            return null;
        }
        String presented = firstNonBlank(request.authorizationHeader(), request.tokenHeader(), request.queryToken(),
            request.cookieToken());
        if (presented == null) {
            return null;
        }
        String value =
            presented.regionMatches(true, 0, "Bearer ", 0, 7) ? presented.substring(7).strip() : presented.strip();
        return value.isEmpty() ? null : value;
    }

    boolean originAllowed(Request request) {
        return request.origin() == null || request.origin().isBlank() || originMatches(request, request.origin());
    }

    /** 把客户端提交的令牌按相同编码转换成字节后再比较。 */
    private boolean matchesToken(Request request) {
        String value = presentedToken(request);
        if (value == null) {
            return false;
        }
        byte[] expected = properties.token().getBytes(StandardCharsets.UTF_8);
        byte[] actual = value.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    /** 明确允许的来源可以跨站访问，其他来源必须和这次请求同源。 */
    private boolean originMatches(Request request, String value) {
        URI origin = url(value, true);
        if (origin == null) {
            return false;
        }
        if (properties.allowedOrigins().stream().map(allowed -> url(allowed, true))
            .anyMatch(allowed -> sameOrigin(origin, allowed))) {
            return true;
        }
        URI host = authority(request.host());
        URI target = host == null ? null
            : url((request.scheme() == null ? origin.getScheme() : request.scheme()) + "://" + request.host(), true);
        return sameOrigin(origin, target);
    }

    /** Host 只应包含主机和端口，不能混入路径或首尾空白。 */
    private static URI authority(String host) {
        if (host == null || host.isBlank() || !host.equals(host.strip())) {
            return null;
        }
        return url("http://" + host, true);
    }

    /** 来源地址只能有协议、主机和端口，检查完整页面地址时才允许路径和参数。 */
    private static URI url(String value, boolean originOnly) {
        try {
            URI uri = URI.create(value);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || originOnly
                    && (uri.getRawQuery() != null || uri.getRawPath() != null && !uri.getRawPath().isEmpty())) {
                return null;
            }
            return uri;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String originOf(URI uri) {
        return uri.getScheme() + "://" + uri.getRawAuthority();
    }

    private static boolean sameOrigin(URI a, URI b) {
        return sameAuthority(a, b) && a.getScheme().equalsIgnoreCase(b.getScheme());
    }

    /** 比端口时把没写出的默认端口补上，避免把同一个服务误当成两个。 */
    private static boolean sameAuthority(URI a, URI b) {
        return a != null && b != null && a.getHost().equalsIgnoreCase(b.getHost())
            && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() < 0 ? ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80) : uri.getPort();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
