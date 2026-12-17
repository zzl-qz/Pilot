package com.pilot.server.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 远程访问边界。
 *
 * <p>默认只允许本机回环访问；开启 {@code pilot.security.mode=token} 后允许远程，但必须先通过访问令牌
 * 或按设备签发的可撤销会话令牌、来源校验与限流。SSE 的 {@code EventSource} 不能设置请求头，因此令牌也接受
 * {@code ?token=} 形式，这也是为什么必须同时校验来源并限制速率。
 *
 * <p>API 拒绝返回 JSON；浏览器首次打开首页时引导至无数据的令牌登录页，或通过一次性 {@code /connect?code=...}
 * 链接换取独立的 HttpOnly {@code PILOT_ACCESS} 会话 Cookie。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@Slf4j
public class RemoteAccessFilter extends OncePerRequestFilter {
    private static final ObjectMapper JSON = Jsons.mapper();

    /** 当前请求通过按设备远程令牌认证时挂载到 {@link HttpServletRequest} 的属性名。 */
    public static final String ATTR_REMOTE_DEVICE = "pilot.remote.device";

    /** 首次用 {@code ?token=} 或一次性配对码通过后写入的 HttpOnly Cookie。 */
    static final String COOKIE_NAME = "PILOT_ACCESS";

    private static final int STATIC_COOKIE_SECONDS = 86400;
    private static final int DEVICE_COOKIE_SECONDS = 7 * 86400;
    private static final int MAX_EXCHANGE_BODY_BYTES = 4096;

    private record DenyBody(String message, int status) {
    }

    private record ExchangeRequest(String code, String deviceName) {
    }

    private record ExchangeResponse(boolean authenticated, RemoteDeviceTokenService.DeviceView device,
        String redirect) {
    }

    private record AuthResult(AccessControl.Decision decision, RemoteDeviceTokenService.DeviceView device,
        String token) {
    }

    private final SecurityProperties properties;
    private final AccessControl control;
    private final AccessAudit audit;
    private final SlidingWindowRateLimiter limiter;
    private final LocalControlGuard localGuard;
    private final RemoteDeviceTokenService deviceTokens;

    public RemoteAccessFilter(SecurityProperties properties, AccessAudit audit) {
        this(properties, audit, new LocalControlGuard(true, false), (RemoteDeviceTokenService)null);
    }

    public RemoteAccessFilter(SecurityProperties properties, AccessAudit audit, LocalControlGuard localGuard) {
        this(properties, audit, localGuard, (RemoteDeviceTokenService)null);
    }

    public RemoteAccessFilter(SecurityProperties properties, AccessAudit audit, LocalControlGuard localGuard,
        RemoteDeviceTokenService deviceTokens) {
        this.properties = properties;
        this.control = new AccessControl(properties);
        this.audit = audit;
        this.localGuard = localGuard == null ? new LocalControlGuard(true, false) : localGuard;
        this.deviceTokens = deviceTokens;
        this.limiter = properties.tokenMode() && properties.rateLimitPerMinute() > 0
            ? new SlidingWindowRateLimiter(properties.rateLimitPerMinute(), SlidingWindowRateLimiter.DEFAULT_WINDOW)
            : null;
    }

    @Autowired
    public RemoteAccessFilter(SecurityProperties properties, AccessAudit audit, LocalControlGuard localGuard,
        ObjectProvider<RemoteDeviceTokenService> deviceTokens) {
        this(properties, audit, localGuard, deviceTokens == null ? null : deviceTokens.getIfAvailable());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String remote = request.getRemoteAddr();
        String path = request.getRequestURI();
        AccessControl.Request candidate = buildCandidate(request, remote, path);
        if (hasDuplicateSecurityHeaders(request)) {
            deny(response, remote, request, AccessControl.Decision.reject(403, "拒绝重复的来源或 Host 请求头"), candidate);
            return;
        }
        AccessControl.Decision boundary = control.localBoundary(candidate);
        if (!boundary.allow()) {
            deny(response, remote, request, boundary, candidate);
            return;
        }
        response.addHeader("Vary", "Origin, Sec-Fetch-Site, Referer, Host");
        if (handlePreAuthRoutes(request, response, candidate, remote, path)) {
            return;
        }
        if (AccessControl.isPublicPath(path)) {
            chain.doFilter(request, response);
            return;
        }
        // 失败的登录也计入限流，避免只限制通过认证后的请求。
        if (limiter != null && !limiter.allow(remote)) {
            deny(response, remote, request, AccessControl.Decision.reject(429, "请求过于频繁，请稍后再试"), candidate);
            return;
        }
        AuthResult auth = resolveAuth(request, candidate, remote);
        if (!auth.decision().allow()) {
            rejectUnauthenticated(request, response, candidate, remote, path, auth.decision());
            return;
        }
        if (auth.device() != null) {
            request.setAttribute(ATTR_REMOTE_DEVICE, auth.device());
        }
        if (handlePostAuthSessionRoutes(request, response, path, auth)) {
            return;
        }
        if (!handleLocalGuard(request, response, candidate, remote, path)) {
            return;
        }
        chain.doFilter(request, response);
    }

    private AccessControl.Request buildCandidate(HttpServletRequest request, String remote, String path) {
        String cookieToken = cookie(request, COOKIE_NAME);
        String host = request.getHeader("Host");
        // HTTP/1.0 与 MockMvc 可不携带 Host；Servlet 的本机服务器名称提供兼容回退。
        if (host == null) {
            host = request.getServerName() + ":" + request.getServerPort();
        }
        return new AccessControl.Request(request.getMethod(), path, remote, request.getHeader("Authorization"),
            request.getHeader("X-Pilot-Token"), request.getParameter("token"), cookieToken, request.getHeader("Origin"),
            host, request.getScheme(), request.getHeader("Sec-Fetch-Site"), request.getHeader("Referer"));
    }

    private static boolean hasDuplicateSecurityHeaders(HttpServletRequest request) {
        return java.util.Collections.list(request.getHeaders("Origin")).size() > 1
            || java.util.Collections.list(request.getHeaders("Host")).size() > 1;
    }

    private boolean handlePreAuthRoutes(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote, String path) throws IOException {
        if ("GET".equals(request.getMethod()) && "/connect".equals(path)) {
            String code = request.getParameter("code");
            if (code != null && !code.isBlank()) {
                handleConnectCodeExchange(request, response, candidate, remote, code);
            } else {
                connectPage(response);
            }
            return true;
        }
        if ("POST".equals(request.getMethod()) && "/api/access/exchange".equals(path)) {
            handleApiCodeExchange(request, response, candidate, remote);
            return true;
        }
        return false;
    }

    private void handleConnectCodeExchange(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote, String code) throws IOException {
        if (!guardCodeExchange(request, response, candidate, remote)) {
            return;
        }
        Optional<RemoteDeviceTokenService.ExchangeResult> exchanged = deviceTokens.exchangeCode(code,
            request.getParameter("deviceName"), request.getHeader("User-Agent"), remote);
        if (exchanged.isEmpty()) {
            deny(response, remote, request, AccessControl.Decision.reject(401, "一次性远程配对码无效或已过期，请在电脑端重新生成"), candidate);
            return;
        }
        accessCookie(response, request, exchanged.get().token(), DEVICE_COOKIE_SECONDS);
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cache-Control", "no-store");
        response.sendRedirect("/");
    }

    private void handleApiCodeExchange(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote) throws IOException {
        if (!guardCodeExchange(request, response, candidate, remote)) {
            return;
        }
        ExchangeRequest payload = parseExchangeBody(request);
        if (payload == null || payload.code() == null || payload.code().isBlank()) {
            deny(response, remote, request, AccessControl.Decision.reject(400, "请提供有效的一次性远程配对码"), candidate);
            return;
        }
        Optional<RemoteDeviceTokenService.ExchangeResult> exchanged =
            deviceTokens.exchangeCode(payload.code(), payload.deviceName(), request.getHeader("User-Agent"), remote);
        if (exchanged.isEmpty()) {
            deny(response, remote, request, AccessControl.Decision.reject(401, "一次性远程配对码无效或已过期，请在电脑端重新生成"), candidate);
            return;
        }
        accessCookie(response, request, exchanged.get().token(), DEVICE_COOKIE_SECONDS);
        response.setStatus(200);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON.writeValueAsString(new ExchangeResponse(true, exchanged.get().device(), "/")));
    }

    private boolean guardCodeExchange(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote) throws IOException {
        if (limiter != null && !limiter.allow(remote)) {
            deny(response, remote, request, AccessControl.Decision.reject(429, "请求过于频繁，请稍后再试"), candidate);
            return false;
        }
        if (properties.localOnly()) {
            deny(response, remote, request,
                AccessControl.Decision.reject(403, "当前处于本机模式（local），请先启用 pilot.security.mode=token 后再使用远程配对"),
                candidate);
            return false;
        }
        if (!control.originAllowed(candidate)) {
            deny(response, remote, request, AccessControl.Decision.reject(403, "来源 " + candidate.origin() + " 不在允许列表中"),
                candidate);
            return false;
        }
        if (deviceTokens == null) {
            deny(response, remote, request, AccessControl.Decision.reject(503, "远程设备配对服务暂不可用"), candidate);
            return false;
        }
        return true;
    }

    private static ExchangeRequest parseExchangeBody(HttpServletRequest request) {
        try {
            byte[] raw = request.getInputStream().readNBytes(MAX_EXCHANGE_BODY_BYTES + 1);
            if (raw.length == 0 || raw.length > MAX_EXCHANGE_BODY_BYTES) {
                return null;
            }
            return JSON.readValue(raw, ExchangeRequest.class);
        } catch (IOException | RuntimeException e) {
            log.debug("解析远程配对请求体失败: {}", e.getMessage());
            return null;
        }
    }

    private AuthResult resolveAuth(HttpServletRequest request, AccessControl.Request candidate, String remote) {
        AccessControl.Decision decision = control.check(candidate);
        if (decision.allow()) {
            return new AuthResult(decision, null, properties.token());
        }
        if (decision.status() != 401 || !properties.tokenMode() || deviceTokens == null) {
            return new AuthResult(decision, null, null);
        }
        String presented = AccessControl.presentedToken(candidate);
        if (presented == null || !RemoteDeviceTokenService.isDeviceToken(presented)) {
            return new AuthResult(decision, null, null);
        }
        Optional<RemoteDeviceTokenService.DeviceView> device =
            deviceTokens.authenticate(presented, remote, request.getHeader("User-Agent"));
        if (device.isEmpty()) {
            return new AuthResult(decision, null, null);
        }
        if (!control.originAllowed(candidate)) {
            return new AuthResult(AccessControl.Decision.reject(403, "来源 " + candidate.origin() + " 不在允许列表中"), null,
                null);
        }
        return new AuthResult(AccessControl.Decision.permit(), device.get(), presented);
    }

    private void rejectUnauthenticated(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote, String path, AccessControl.Decision decision)
        throws IOException {
        if (decision.status() == 401 && "GET".equals(request.getMethod())
            && ("/".equals(path) || "/index.html".equals(path)) && isHtmlNavigation(request)) {
            response.setHeader("Cache-Control", "no-store");
            response.sendRedirect("/connect");
            return;
        }
        // 拒绝理由需要给用户看，同时写审计
        deny(response, remote, request, decision, candidate);
    }

    private boolean handlePostAuthSessionRoutes(HttpServletRequest request, HttpServletResponse response, String path,
        AuthResult auth) throws IOException {
        if ("POST".equals(request.getMethod()) && "/api/access/login".equals(path)) {
            if (properties.tokenMode()) {
                int maxAge = auth.device() != null ? DEVICE_COOKIE_SECONDS : STATIC_COOKIE_SECONDS;
                accessCookie(response, request, auth.token(), maxAge);
            }
            response.setHeader("Cache-Control", "no-store");
            response.setStatus(204);
            return true;
        }
        if ("POST".equals(request.getMethod()) && "/api/access/logout".equals(path)) {
            if (auth.device() != null && deviceTokens != null) {
                deviceTokens.revokeDevice(auth.device().deviceId());
            }
            accessCookie(response, request, "", 0);
            response.setStatus(204);
            return true;
        }
        // 浏览器只会在首次访问时带 ?token=；换成 HttpOnly Cookie，页面内的 fetch/EventSource 才能继续带上
        if (properties.tokenMode() && request.getParameter("token") != null) {
            int maxAge = auth.device() != null ? DEVICE_COOKIE_SECONDS : STATIC_COOKIE_SECONDS;
            accessCookie(response, request, auth.token(), maxAge);
        }
        if (properties.tokenMode() && request.getParameter("token") != null && "GET".equals(request.getMethod())
            && ("/".equals(path) || "/index.html".equals(path))) {
            response.setHeader("Referrer-Policy", "no-referrer");
            response.setHeader("Cache-Control", "no-store");
            response.sendRedirect("/");
            return true;
        }
        return false;
    }

    private boolean handleLocalGuard(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote, String path) throws IOException {
        if (!properties.localOnly() || !localGuard.enabled()) {
            return true;
        }
        if ("POST".equals(request.getMethod()) && LocalControlGuard.BOOTSTRAP_PATH.equals(path)) {
            String guardHeader = request.getHeader(LocalControlGuard.HEADER_NAME);
            if (!localGuard.matches(guardHeader)) {
                deny(response, remote, request,
                    AccessControl.Decision.reject(403, "需要有效的 " + LocalControlGuard.HEADER_NAME + " 以换取工作台控制令牌"),
                    candidate);
                return false;
            }
            namedCookie(response, request, LocalControlGuard.COOKIE_NAME, localGuard.token(), STATIC_COOKIE_SECONDS);
            response.setHeader("Cache-Control", "no-store");
            response.setStatus(204);
            return false;
        }
        if ("GET".equals(request.getMethod()) && ("/".equals(path) || "/index.html".equals(path))) {
            String providedQuery = request.getParameter(LocalControlGuard.QUERY_PARAM);
            if (providedQuery != null && localGuard.matches(providedQuery)) {
                namedCookie(response, request, LocalControlGuard.COOKIE_NAME, localGuard.token(),
                    STATIC_COOKIE_SECONDS);
                response.setHeader("Referrer-Policy", "no-referrer");
                response.setHeader("Cache-Control", "no-store");
                response.sendRedirect("/");
                return false;
            }
            if (!localGuard.strict() && isHtmlNavigation(request)) {
                namedCookie(response, request, LocalControlGuard.COOKIE_NAME, localGuard.token(),
                    STATIC_COOKIE_SECONDS);
            }
        } else if (LocalControlGuard.isProtectedMutation(request.getMethod(), path)) {
            String guardHeader = request.getHeader(LocalControlGuard.HEADER_NAME);
            if (!anyCookieMatches(request, LocalControlGuard.COOKIE_NAME, localGuard::matches)
                && !localGuard.matches(guardHeader)) {
                deny(response, remote, request, AccessControl.Decision.reject(403,
                    "敏感权限控制接口需要有效的工作台会话令牌（请从 Pilot 工作台操作，或携带 " + LocalControlGuard.HEADER_NAME + "）"), candidate);
                return false;
            }
        }
        return true;
    }

    private static boolean isHtmlNavigation(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        return accept != null && accept.contains("text/html");
    }

    private void accessCookie(HttpServletResponse response, HttpServletRequest request, String token, int seconds) {
        namedCookie(response, request, COOKIE_NAME, token, seconds);
    }

    private void namedCookie(HttpServletResponse response, HttpServletRequest request, String name, String token,
        int seconds) {
        response.addHeader("Set-Cookie", name + "=" + token + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + seconds
            + (request.isSecure() || forwardedHttps(request) ? "; Secure" : ""));
    }

    private static boolean forwardedHttps(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-Proto");
        return forwarded != null && "https".equalsIgnoreCase(forwarded.split(",", 2)[0].strip());
    }

    private void connectPage(HttpServletResponse response) throws IOException {
        String nonce = UUID.randomUUID().toString();
        response.setContentType("text/html;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy",
            "default-src 'none'; script-src 'nonce-" + nonce + "'; style-src 'nonce-" + nonce
                + "'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
        try (var input = RemoteAccessFilter.class.getResourceAsStream("/remote-connect.html")) {
            if (input == null) {
                response.sendError(503, "登录页面不可用");
                return;
            }
            response.getWriter()
                .write(new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("__NONCE__", nonce));
        }
    }

    private static String cookie(HttpServletRequest request, String name) {
        jakarta.servlet.http.Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (jakarta.servlet.http.Cookie item : cookies) {
            if (name.equals(item.getName()) && item.getValue() != null && !item.getValue().isBlank()) {
                return item.getValue();
            }
        }
        return null;
    }

    /** 浏览器/WebView 偶尔会同时携带旧域 Cookie 与新主机 Cookie，逐一比对避免旧值遮蔽有效令牌。 */
    private static boolean anyCookieMatches(HttpServletRequest request, String name, Predicate<String> matcher) {
        jakarta.servlet.http.Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return false;
        }
        for (jakarta.servlet.http.Cookie item : cookies) {
            if (name.equals(item.getName()) && item.getValue() != null && !item.getValue().isBlank()
                && matcher.test(item.getValue())) {
                return true;
            }
        }
        return false;
    }

    private void deny(HttpServletResponse response, String remote, HttpServletRequest request,
        AccessControl.Decision decision, AccessControl.Request candidate) throws IOException {
        boolean tokenPresent = candidate.authorizationHeader() != null || candidate.tokenHeader() != null
            || candidate.queryToken() != null || candidate.cookieToken() != null;
        audit.record(remote, request.getMethod(), request.getRequestURI(), decision.status(), decision.reason(),
            tokenPresent);
        log.warn("拒绝访问 {} {}（来自 {}）：{}", request.getMethod(), request.getRequestURI(), remote, decision.reason());
        response.setStatus(decision.status());
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON
            .writeValueAsString(new DenyBody(decision.reason() == null ? "" : decision.reason(), decision.status())));
    }
}
