package com.pilot.server.security;

import java.io.IOException;
import java.util.Collections;
import java.util.function.Predicate;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 远程访问过滤链的 HTTP 辅助器：统一处理安全请求头校验、HttpOnly Cookie 读写、JSON 响应与拒绝审计。
 */
@Slf4j
class AccessHttpSupport {

    private static final ObjectMapper JSON = Jsons.mapper(); // 错误与配对响应 JSON 编码器

    private final AccessAudit audit; // 访问拒绝审计写入器

    @Getter
    private static class DenyBody {
        private final String message; // 面向用户的拒绝说明
        private final int status; // HTTP 拒绝状态码

        DenyBody(String message, int status) {
            this.message = message;
            this.status = status;
        }
    }

    AccessHttpSupport(AccessAudit audit) {
        this.audit = Checks.isNotNull(audit, "audit 不能为空");
    }

    /** 记录访问拒绝审计并写出禁止缓存的 JSON 错误响应 */
    void deny(HttpServletResponse response, String remote, HttpServletRequest request, AccessControl.Decision decision,
        AccessControl.Request candidate) throws IOException {
        boolean tokenPresent = candidate.authorizationHeader() != null || candidate.tokenHeader() != null
            || candidate.queryToken() != null || candidate.cookieToken() != null;
        audit.record(remote, request.getMethod(), request.getRequestURI(), decision.status(), decision.reason(),
            tokenPresent);
        log.warn("拒绝访问 {} {}（来自 {}）：{}", request.getMethod(), request.getRequestURI(), remote, decision.reason());
        writeJson(response, decision.status(),
            new DenyBody(decision.reason() == null ? "" : decision.reason(), decision.status()));
    }

    /** 写出禁止缓存且带 nosniff 的 JSON 响应 */
    void writeJson(HttpServletResponse response, int status, Object body) throws IOException {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON.writeValueAsString(body));
    }

    /** 写入远程访问会话 Cookie */
    void setAccessCookie(HttpServletResponse response, HttpServletRequest request, String token, int seconds) {
        setCookie(response, request, RemoteAccessFilter.COOKIE_NAME, token, seconds);
    }

    /** 写入 HttpOnly + SameSite=Strict Cookie，HTTPS 或反代 HTTPS 时附带 Secure 属性 */
    void setCookie(HttpServletResponse response, HttpServletRequest request, String name, String token, int seconds) {
        response.addHeader("Set-Cookie", name + "=" + token + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + seconds
            + (request.isSecure() || forwardedHttps(request) ? "; Secure" : ""));
    }

    /** 检测请求是否携带重复的 Origin 或 Host 头，防止请求头走私 */
    static boolean hasDuplicateSecurityHeaders(HttpServletRequest request) {
        return Collections.list(request.getHeaders("Origin")).size() > 1
            || Collections.list(request.getHeaders("Host")).size() > 1;
    }

    /** 判断请求是否为浏览器 HTML 页面导航 */
    static boolean isHtmlNavigation(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        return accept != null && accept.contains("text/html");
    }

    /** 读取指定名称的首个非空 Cookie 值 */
    static String cookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie item : cookies) {
            if (name.equals(item.getName()) && item.getValue() != null && !item.getValue().isBlank()) {
                return item.getValue();
            }
        }
        return null;
    }

    /** 逐一比对同名 Cookie，避免浏览器/WebView 同时携带旧域与新主机 Cookie 时旧值遮蔽有效令牌 */
    static boolean anyCookieMatches(HttpServletRequest request, String name, Predicate<String> matcher) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return false;
        }
        for (Cookie item : cookies) {
            if (name.equals(item.getName()) && item.getValue() != null && !item.getValue().isBlank()
                && matcher.test(item.getValue())) {
                return true;
            }
        }
        return false;
    }

    /** 经过多层代理时，取最开始那一段协议判断用户访问的是否为 HTTPS。 */
    private static boolean forwardedHttps(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-Proto");
        return forwarded != null && "https".equalsIgnoreCase(forwarded.split(",", 2)[0].strip());
    }
}
