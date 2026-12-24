package com.pilot.server.security;

import java.io.IOException;
import java.util.Optional;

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

import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 远程访问边界过滤器：默认仅放行本机回环并实施本地写接口控制面防护；
 * 启用 pilot.security.mode=token 后允许远程访问，校验共享令牌或按设备会话令牌、来源与限流，
 * 认证前的 /connect 登录页与一次性配对换票委托给 RemotePairingHandler。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RemoteAccessFilter extends OncePerRequestFilter {

    /** 按设备远程令牌认证通过后挂载到 HttpServletRequest 的属性名 */
    public static final String ATTR_REMOTE_DEVICE = "pilot.remote.device";

    static final String COOKIE_NAME = "PILOT_ACCESS"; // 远程访问 HttpOnly 会话 Cookie 名
    static final int STATIC_COOKIE_SECONDS = 86400; // 共享静态令牌 Cookie 有效期（1 天）
    static final int DEVICE_COOKIE_SECONDS = 7 * 86400; // 按设备令牌 Cookie 有效期（7 天）

    private final SecurityProperties properties; // 安全模式与限流配置
    private final AccessControl control; // 访问策略与本机边界判定器
    private final SlidingWindowRateLimiter limiter; // 远程请求限流器（未启用时为 null）
    private final LocalControlGuard localGuard; // 本机写接口控制面令牌守卫
    private final RemoteDeviceTokenService deviceTokens; // 按设备远程令牌服务（未装配时为 null）
    private final AccessHttpSupport http; // HTTP Cookie 与拒绝审计辅助器
    private final RemotePairingHandler pairing; // 认证前登录页与配对换票处理器

    @Getter
    private static class AuthResult {
        private final AccessControl.Decision decision; // 访问控制判定结果
        private final RemoteDeviceTokenService.DeviceView device; // 设备令牌认证命中时的设备信息
        private final String token; // 待写入会话 Cookie 的有效令牌

        AuthResult(AccessControl.Decision decision, RemoteDeviceTokenService.DeviceView device, String token) {
            this.decision = decision;
            this.device = device;
            this.token = token;
        }
    }

    public RemoteAccessFilter(SecurityProperties properties, AccessAudit audit) {
        this(properties, audit, new LocalControlGuard(true, false), (RemoteDeviceTokenService)null);
    }

    public RemoteAccessFilter(SecurityProperties properties, AccessAudit audit, LocalControlGuard localGuard) {
        this(properties, audit, localGuard, (RemoteDeviceTokenService)null);
    }

    public RemoteAccessFilter(SecurityProperties properties, AccessAudit audit, LocalControlGuard localGuard,
        RemoteDeviceTokenService deviceTokens) {
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
        this.control = new AccessControl(this.properties);
        this.localGuard = localGuard == null ? new LocalControlGuard(true, false) : localGuard;
        this.deviceTokens = deviceTokens;
        this.limiter = this.properties.tokenMode() && this.properties.rateLimitPerMinute() > 0
            ? new SlidingWindowRateLimiter(this.properties.rateLimitPerMinute(), SlidingWindowRateLimiter.DEFAULT_WINDOW)
            : null;
        this.http = new AccessHttpSupport(Checks.isNotNull(audit, "audit 不能为空"));
        this.pairing = new RemotePairingHandler(this.properties, this.control, this.limiter, this.deviceTokens,
            this.http);
    }

    @Autowired
    public RemoteAccessFilter(SecurityProperties properties, AccessAudit audit, LocalControlGuard localGuard,
        ObjectProvider<RemoteDeviceTokenService> deviceTokens) {
        this(properties, audit, localGuard, deviceTokens == null ? null : deviceTokens.getIfAvailable());
    }

    /** 先检查请求能不能到这里，再区分配对、登录和需要额外确认的本机写操作。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String remote = request.getRemoteAddr();
        String path = request.getRequestURI();
        AccessControl.Request candidate = buildCandidate(request, remote, path);

        // 先拒绝重复头与本机越界请求，再处理认证前配对路由与公开探活路径
        if (AccessHttpSupport.hasDuplicateSecurityHeaders(request)) {
            http.deny(response, remote, request, AccessControl.Decision.reject(403, "拒绝重复的来源或 Host 请求头"), candidate);
            return;
        }
        AccessControl.Decision boundary = control.localBoundary(candidate);
        if (!boundary.allow()) {
            http.deny(response, remote, request, boundary, candidate);
            return;
        }
        response.addHeader("Vary", "Origin, Sec-Fetch-Site, Referer, Host");
        if (pairing.handlePreAuthRoutes(request, response, candidate, remote, path)) {
            return;
        }
        if (AccessControl.isPublicPath(path)) {
            chain.doFilter(request, response);
            return;
        }

        // 失败的登录也计入限流，避免只限制通过认证后的请求
        if (limiter != null && !limiter.allow(remote)) {
            http.deny(response, remote, request, AccessControl.Decision.reject(429, "请求过于频繁，请稍后再试"), candidate);
            return;
        }

        // 执行令牌认证并挂载设备上下文
        AuthResult auth = resolveAuth(request, candidate, remote);
        if (!auth.getDecision().allow()) {
            rejectUnauthenticated(request, response, candidate, remote, path, auth.getDecision());
            return;
        }
        if (auth.getDevice() != null) {
            request.setAttribute(ATTR_REMOTE_DEVICE, auth.getDevice());
        }

        // 处理认证后登录/登出路由及本机写接口控制面守卫
        if (handlePostAuthSessionRoutes(request, response, path, auth)) {
            return;
        }
        if (!handleLocalGuard(request, response, candidate, remote, path)) {
            return;
        }
        chain.doFilter(request, response);
    }

    /** 把不同入口传来的令牌和来源信息放在一起，交给同一套规则判定。 */
    private AccessControl.Request buildCandidate(HttpServletRequest request, String remote, String path) {
        String cookieToken = AccessHttpSupport.cookie(request, COOKIE_NAME);
        String host = request.getHeader("Host");
        // HTTP/1.0 与 MockMvc 可不携带 Host；以 Servlet 本机服务器名称和端口兜底
        if (host == null) {
            host = request.getServerName() + ":" + request.getServerPort();
        }
        return new AccessControl.Request(request.getMethod(), path, remote, request.getHeader("Authorization"),
            request.getHeader("X-Pilot-Token"), request.getParameter("token"), cookieToken, request.getHeader("Origin"),
            host, request.getScheme(), request.getHeader("Sec-Fetch-Site"), request.getHeader("Referer"));
    }

    /** 先走常规认证，只有令牌未通过时才尝试已配对设备的凭据。 */
    private AuthResult resolveAuth(HttpServletRequest request, AccessControl.Request candidate, String remote) {
        AccessControl.Decision decision = control.check(candidate);
        if (decision.allow()) {
            return new AuthResult(decision, null, properties.token());
        }
        // 设备令牌只用于补充身份认证，不能绕过其他拒绝决定。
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
        // 设备身份通过后还要核对网页来源，别把登录状态借给其他站点。
        if (!control.originAllowed(candidate)) {
            return new AuthResult(AccessControl.Decision.reject(403, "来源 " + candidate.origin() + " 不在允许列表中"), null,
                null);
        }
        return new AuthResult(AccessControl.Decision.permit(), device.get(), presented);
    }

    /** 只有用户在浏览器里打开首页才跳到配对页，接口请求仍返回原来的错误。 */
    private void rejectUnauthenticated(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote, String path, AccessControl.Decision decision)
        throws IOException {
        if (decision.status() == 401 && "GET".equals(request.getMethod())
            && ("/".equals(path) || "/index.html".equals(path)) && AccessHttpSupport.isHtmlNavigation(request)) {
            response.setHeader("Cache-Control", "no-store");
            response.sendRedirect("/connect");
            return;
        }
        http.deny(response, remote, request, decision, candidate);
    }

    /** 登录时写入本次验证过的凭据，已配对设备退出时也要撤销设备授权。 */
    private boolean handlePostAuthSessionRoutes(HttpServletRequest request, HttpServletResponse response, String path,
        AuthResult auth) throws IOException {
        if ("POST".equals(request.getMethod()) && "/api/access/login".equals(path)) {
            if (properties.tokenMode()) {
                int maxAge = auth.getDevice() != null ? DEVICE_COOKIE_SECONDS : STATIC_COOKIE_SECONDS;
                http.setAccessCookie(response, request, auth.getToken(), maxAge);
            }
            response.setHeader("Cache-Control", "no-store");
            response.setStatus(204);
            return true;
        }
        if ("POST".equals(request.getMethod()) && "/api/access/logout".equals(path)) {
            // 配对设备退出时要让服务端的令牌一起失效，光清掉浏览器里的 Cookie 还不够。
            if (auth.getDevice() != null && deviceTokens != null) {
                deviceTokens.revokeDevice(auth.getDevice().deviceId());
            }
            http.setAccessCookie(response, request, "", 0);
            response.setStatus(204);
            return true;
        }
        // 浏览器仅首次访问带 ?token=；换写成 HttpOnly Cookie 后，页面内 fetch 与 EventSource 会自动携带
        if (!properties.tokenMode() || request.getParameter("token") == null) return false;
        int maxAge = auth.getDevice() != null ? DEVICE_COOKIE_SECONDS : STATIC_COOKIE_SECONDS;
        http.setAccessCookie(response, request, auth.getToken(), maxAge);
        if (!"GET".equals(request.getMethod()) || (!"/".equals(path) && !"/index.html".equals(path))) return false;
        // 首页换好 Cookie 后跳到不带令牌的地址，避免用户复制链接时把令牌带出去。
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cache-Control", "no-store");
        response.sendRedirect("/");
        return true;
    }

    /** 仅允许本机访问时，敏感写操作还得确认请求来自工作台。 */
    private boolean handleLocalGuard(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote, String path) throws IOException {
        if (!properties.localOnly() || !localGuard.enabled()) {
            return true;
        }
        // 桌面端先用请求头里的控制令牌换取浏览器后续请求能自动携带的 Cookie。
        if ("POST".equals(request.getMethod()) && LocalControlGuard.BOOTSTRAP_PATH.equals(path)) {
            String guardHeader = request.getHeader(LocalControlGuard.HEADER_NAME);
            if (!localGuard.matches(guardHeader)) {
                http.deny(response, remote, request,
                    AccessControl.Decision.reject(403, "需要有效的 " + LocalControlGuard.HEADER_NAME + " 以换取工作台控制令牌"),
                    candidate);
                return false;
            }
            http.setCookie(response, request, LocalControlGuard.COOKIE_NAME, localGuard.token(), STATIC_COOKIE_SECONDS);
            response.setHeader("Cache-Control", "no-store");
            response.setStatus(204);
            return false;
        }
        // 通过带令牌的链接打开首页时，写完 Cookie 就跳回不含令牌的地址。
        if ("GET".equals(request.getMethod()) && ("/".equals(path) || "/index.html".equals(path))) {
            String providedQuery = request.getParameter(LocalControlGuard.QUERY_PARAM);
            if (providedQuery != null && localGuard.matches(providedQuery)) {
                http.setCookie(response, request, LocalControlGuard.COOKIE_NAME, localGuard.token(),
                    STATIC_COOKIE_SECONDS);
                response.setHeader("Referrer-Policy", "no-referrer");
                response.setHeader("Cache-Control", "no-store");
                response.sendRedirect("/");
                return false;
            }
            // 只有非严格模式允许普通页面导航直接领取控制令牌。
            if (!localGuard.strict() && AccessHttpSupport.isHtmlNavigation(request)) {
                http.setCookie(response, request, LocalControlGuard.COOKIE_NAME, localGuard.token(),
                    STATIC_COOKIE_SECONDS);
            }
        } else if (LocalControlGuard.isProtectedMutation(request.getMethod(), path)) {
            // 写操作既可能来自工作台页面，也可能来自显式提供令牌的客户端。
            String guardHeader = request.getHeader(LocalControlGuard.HEADER_NAME);
            if (!AccessHttpSupport.anyCookieMatches(request, LocalControlGuard.COOKIE_NAME, localGuard::matches)
                && !localGuard.matches(guardHeader)) {
                http.deny(response, remote, request, AccessControl.Decision.reject(403,
                    "敏感权限控制接口需要有效的工作台会话令牌（请从 Pilot 工作台操作，或携带 " + LocalControlGuard.HEADER_NAME + "）"), candidate);
                return false;
            }
        }
        return true;
    }
}
