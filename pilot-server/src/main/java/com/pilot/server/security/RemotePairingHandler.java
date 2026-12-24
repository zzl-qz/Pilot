package com.pilot.server.security;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 认证前的远程配对与登录页处理器：负责 /connect 登录页渲染、/connect?code= 浏览器换票与 POST /api/access/exchange 接口。
 */
@Slf4j
class RemotePairingHandler {

    private static final ObjectMapper JSON = Jsons.mapper(); // 配对请求体 JSON 解码器
    private static final int MAX_EXCHANGE_BODY_BYTES = 4096; // 配对接口请求体最大字节上限

    private final SecurityProperties properties; // 安全模式配置
    private final AccessControl control; // 来源与边界策略判定器
    private final SlidingWindowRateLimiter limiter; // 远程请求限流器（未启用时为 null）
    private final RemoteDeviceTokenService deviceTokens; // 设备令牌配对服务（未装配时为 null）
    private final AccessHttpSupport http; // HTTP Cookie 与拒绝响应辅助器

    @Getter
    @Setter
    private static class ExchangeRequest {
        private String code; // 一次性远程配对码
        private String deviceName; // 客户端上报的设备名称

        public ExchangeRequest() {
        }
    }

    @Getter
    private static class ExchangeResponse {
        private final boolean authenticated; // 是否已换取有效设备会话
        private final RemoteDeviceTokenService.DeviceView device; // 已签发的远程设备视图
        private final String redirect; // 换票成功后的跳转路径

        ExchangeResponse(boolean authenticated, RemoteDeviceTokenService.DeviceView device, String redirect) {
            this.authenticated = authenticated;
            this.device = device;
            this.redirect = redirect;
        }
    }

    RemotePairingHandler(SecurityProperties properties, AccessControl control, SlidingWindowRateLimiter limiter,
        RemoteDeviceTokenService deviceTokens, AccessHttpSupport http) {
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
        this.control = Checks.isNotNull(control, "control 不能为空");
        this.limiter = limiter;
        this.deviceTokens = deviceTokens;
        this.http = Checks.isNotNull(http, "http 不能为空");
    }

    /** 拦截认证前公开配对路由；返回 true 表示响应已处理完毕，不再继续过滤链 */
    boolean handlePreAuthRoutes(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote, String path) throws IOException {
        if ("GET".equals(request.getMethod()) && "/connect".equals(path)) {
            // 从邀请链接进来就直接兑换，没带配对码时显示手动输入页。
            String code = request.getParameter("code");
            if (code != null && !code.isBlank()) {
                handleConnectCodeExchange(request, response, candidate, remote, code);
            } else {
                renderConnectPage(response);
            }
            return true;
        }
        // 页面提交走单独的接口，成功和失败都要让页面能读到处理结果。
        if ("POST".equals(request.getMethod()) && "/api/access/exchange".equals(path)) {
            handleApiCodeExchange(request, response, candidate, remote);
            return true;
        }
        return false;
    }

    /** 用户打开配对链接时，用一次性配对码换设备凭据。 */
    private void handleConnectCodeExchange(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote, String code) throws IOException {
        if (!guardCodeExchange(request, response, candidate, remote)) {
            return;
        }
        // 先检查请求能不能配对，再尝试消耗只能用一次的配对码。
        Optional<RemoteDeviceTokenService.ExchangeResult> exchanged = deviceTokens.exchangeCode(code,
            request.getParameter("deviceName"), request.getHeader("User-Agent"), remote);
        if (exchanged.isEmpty()) {
            http.deny(response, remote, request, AccessControl.Decision.reject(401, "一次性远程配对码无效或已过期，请在电脑端重新生成"),
                candidate);
            return;
        }
        // 后续请求改带 Cookie，跳回首页时不要把含配对码的网址传出去。
        http.setAccessCookie(response, request, exchanged.get().token(), RemoteAccessFilter.DEVICE_COOKIE_SECONDS);
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cache-Control", "no-store");
        response.sendRedirect("/");
    }

    /** 手动提交配对码的页面需要知道设备信息和下一步要去的地址。 */
    private void handleApiCodeExchange(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote) throws IOException {
        if (!guardCodeExchange(request, response, candidate, remote)) {
            return;
        }
        ExchangeRequest payload = parseExchangeBody(request);
        // 请求内容不完整和配对码已经失效，要给用户不同的提示。
        if (payload == null || payload.getCode() == null || payload.getCode().isBlank()) {
            http.deny(response, remote, request, AccessControl.Decision.reject(400, "请提供有效的一次性远程配对码"), candidate);
            return;
        }
        Optional<RemoteDeviceTokenService.ExchangeResult> exchanged = deviceTokens.exchangeCode(payload.getCode(),
            payload.getDeviceName(), request.getHeader("User-Agent"), remote);
        if (exchanged.isEmpty()) {
            http.deny(response, remote, request, AccessControl.Decision.reject(401, "一次性远程配对码无效或已过期，请在电脑端重新生成"),
                candidate);
            return;
        }
        // 真正的设备令牌只进 Cookie，不放在页面收到的 JSON 里。
        http.setAccessCookie(response, request, exchanged.get().token(), RemoteAccessFilter.DEVICE_COOKIE_SECONDS);
        http.writeJson(response, 200, new ExchangeResponse(true, exchanged.get().device(), "/"));
    }

    /** 链接和手动输入共用这套检查，都要在兑换配对码之前完成。 */
    private boolean guardCodeExchange(HttpServletRequest request, HttpServletResponse response,
        AccessControl.Request candidate, String remote) throws IOException {
        // 连失败的尝试也要计数，不能等兑换成功才开始限流。
        if (limiter != null && !limiter.allow(remote)) {
            http.deny(response, remote, request, AccessControl.Decision.reject(429, "请求过于频繁，请稍后再试"), candidate);
            return false;
        }
        if (properties.localOnly()) {
            http.deny(response, remote, request,
                AccessControl.Decision.reject(403, "当前处于本机模式（local），请先启用 pilot.security.mode=token 后再使用远程配对"),
                candidate);
            return false;
        }
        // 能打开配对页面不代表当前来源就可以替用户配对。
        if (!control.originAllowed(candidate)) {
            http.deny(response, remote, request,
                AccessControl.Decision.reject(403, "来源 " + candidate.origin() + " 不在允许列表中"), candidate);
            return false;
        }
        if (deviceTokens == null) {
            http.deny(response, remote, request, AccessControl.Decision.reject(503, "远程设备配对服务暂不可用"), candidate);
            return false;
        }
        return true;
    }

    /** 最多多读一个字节判断请求是否过大，不把任意长度的正文交给解析器。 */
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

    /** 每次打开配对页都生成只供这一次响应用的脚本和样式标记。 */
    private void renderConnectPage(HttpServletResponse response) throws IOException {
        String nonce = UUID.randomUUID().toString();
        response.setContentType("text/html;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        // 响应头允许的标记要和下面填入页面的值一致，否则页面自己的脚本也跑不了。
        response.setHeader("Content-Security-Policy",
            "default-src 'none'; script-src 'nonce-" + nonce + "'; style-src 'nonce-" + nonce
                + "'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
        try (InputStream input = RemotePairingHandler.class.getResourceAsStream("/remote-connect.html")) {
            if (input == null) {
                response.sendError(503, "登录页面不可用");
                return;
            }
            response.getWriter()
                .write(new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("__NONCE__", nonce));
        }
    }
}
