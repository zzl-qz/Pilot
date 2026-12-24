package com.pilot.core.verify;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 本机回环 HTTP 验收执行器：严格校验回环目标、阻断跳出回环的 SSRF 重定向，并执行状态码/文本/JSON 路径断言
 */
final class E2eLoopbackHttp {

    private static final int MAX_REDIRECTS = 5; // 最大允许跟随重定向次数
    private static final int MAX_HTTP_BODY_BYTES = 2 * 1024 * 1024; // 响应体最大读取字节数
    private static final Set<String> ALLOWED_METHODS = Set.of(
            "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"); // 允许的 HTTP 方法白名单
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308); // 重定向状态码集合
    private static final Pattern IPV4_LOOPBACK_LITERAL = Pattern.compile(
            "^127\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$"); // 合法 IPv4 127.x.x.x 回环字面量

    /**
     * 单次 HTTP 交互（含受限重定向）的终态结果
     */
    @Getter
    private static class ExchangeOutcome {

        private final URI finalUri; // 最终落点 URI
        private final int statusCode; // 响应 HTTP 状态码
        private final String bodyText; // 截断后的 UTF-8 响应正文
        private final String errorMessage; // 失败原因描述（成功为空串）
        private final String errorCode; // 失败分类码（成功为空串）

        /** 构造单次 HTTP 交互终态对象 */
        private ExchangeOutcome(URI finalUri, int statusCode, String bodyText, String errorMessage, String errorCode) {
            this.finalUri = finalUri;
            this.statusCode = statusCode;
            this.bodyText = bodyText;
            this.errorMessage = errorMessage;
            this.errorCode = errorCode;
        }

        static ExchangeOutcome ok(URI uri, int status, String body) {
            return new ExchangeOutcome(uri, status, body, "", "");
        }

        static ExchangeOutcome fail(String message, String code) {
            return new ExchangeOutcome(null, 0, "", message, code);
        }

        boolean isFailed() {
            return !errorMessage.isBlank();
        }
    }

    private E2eLoopbackHttp() {
    }

    /** 严格校验目标地址仅限 http/https 本机回环且不含 userinfo，防字面量绕过与 DNS 重绑定 SSRF */
    static URI validateLoopbackUri(String rawUrl) {
        String text = Checks.isNotBlank(rawUrl, "URL 不能为空");
        URI uri;
        try {
            uri = new URI(text);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("非法 URL: " + text, e);
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        Checks.isTrue("http".equals(scheme) || "https".equals(scheme), "仅允许 http/https 协议，已拒绝: " + text);
        Checks.isTrue(uri.getRawUserInfo() == null, "禁止 URL 包含认证信息（userinfo），已拒绝: " + text);
        String host = uri.getHost();
        Checks.isTrue(host != null && !host.isBlank(), "URL 缺少合法主机名，已拒绝: " + text);

        // 先校验字面量白名单，再复核 DNS 解析结果全部落在本机回环段
        String bareHost = stripIpv6Brackets(host).toLowerCase(Locale.ROOT);
        Checks.isTrue(isAllowedLoopbackHostLiteral(bareHost),
                () -> new SecurityException("仅允许访问本机回环地址（127.0.0.1 / localhost / ::1），已拦截 SSRF 目标: " + host));
        verifyResolvedAddressesLoopback(host, bareHost);
        return uri;
    }

    /** 执行单条 HTTP 验收场景：校验方法与回环地址、发送带重定向上限的请求并跑完状态码/正文/JSON 断言 */
    static E2eSpecReport.ScenarioResult execute(String id, String name, E2eAcceptanceSpec.HttpCheck check,
                                                Duration timeout, long startNanos, LongSupplier nanosSource) {
        // 先校验 HTTP 方法白名单与本机回环地址，不合法直接抛错拦截
        String method = check.method();
        Checks.isTrue(ALLOWED_METHODS.contains(method), "不支持的 HTTP 方法: " + method);
        URI initialUri = validateLoopbackUri(check.url());

        // 发起受限重定向请求，网络/超时/SSRF 拦截直接封装成 FAIL 返回
        ExchangeOutcome exchange = sendWithBoundedRedirects(initialUri, check, timeout, nanosSource);
        long durationMs = elapsedMillis(startNanos, nanosSource);
        if (exchange.isFailed()) {
            return E2eSpecRunner.failResult(
                    id, name, E2eAcceptanceSpec.ScenarioType.HTTP, durationMs,
                    List.of(exchange.getErrorMessage()), exchange.getErrorCode());
        }

        // 跑完状态码、文本与 JSONPath 断言，按是否命中失败项返回 FAIL 或 PASS
        List<String> failures = evaluateAssertions(check, exchange.getStatusCode(), exchange.getBodyText());
        String summary = method + " " + exchange.getFinalUri() + " -> HTTP " + exchange.getStatusCode();
        if (!failures.isEmpty()) {
            return E2eSpecRunner.failResult(
                    id, name, E2eAcceptanceSpec.ScenarioType.HTTP, durationMs, failures, summary);
        }
        return new E2eSpecReport.ScenarioResult(
                id, name, E2eAcceptanceSpec.ScenarioType.HTTP, E2eSpecReport.Status.PASS,
                durationMs, "", List.of(), summary);
    }

    /** 构造禁用自动重定向的短生命周期 HttpClient，把中断与 IO 异常转成统一失败结果 */
    private static ExchangeOutcome sendWithBoundedRedirects(URI initialUri, E2eAcceptanceSpec.HttpCheck check,
                                                            Duration timeout, LongSupplier nanosSource) {
        try (HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(timeout)
                .build()) {
            return executeRedirectLoop(client, initialUri, check, timeout, nanosSource);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ExchangeOutcome.fail("HTTP 请求被中断", "interrupted");
        } catch (IOException e) {
            return ExchangeOutcome.fail("HTTP 请求失败: " + e.getMessage(), "http_io_error");
        }
    }

    /** 在总超时预算内逐跳发请求并手工跟进 3xx，确保每一跳都过回环校验且响应体按字节上限截断 */
    private static ExchangeOutcome executeRedirectLoop(HttpClient client, URI initialUri,
                                                       E2eAcceptanceSpec.HttpCheck check, Duration timeout,
                                                       LongSupplier nanosSource) throws IOException, InterruptedException {
        long deadlineNanos = nanosSource.getAsLong() + timeout.toNanos();
        URI currentUri = initialUri;
        String activeMethod = check.method();
        String activeBody = check.body();

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanosSource.getAsLong());
            if (remainingMs <= 0L) {
                return ExchangeOutcome.fail("HTTP 请求超时（上限 " + timeout.toMillis() + "ms）", "timeout");
            }
            HttpRequest request = buildRequest(
                    currentUri, activeMethod, activeBody, check.headers(), Duration.ofMillis(remainingMs));
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            int statusCode = response.statusCode();
            byte[] rawBody = ProcessSupport.readBoundedBytes(response.body(), MAX_HTTP_BODY_BYTES);
            String bodyText = new String(rawBody, StandardCharsets.UTF_8);

            // 手动控制每一跳重定向，阻断跳出回环地址的 SSRF 与重定向环
            String location = response.headers().firstValue("Location").orElse("");
            if (!REDIRECT_STATUSES.contains(statusCode) || !check.shouldFollowRedirects() || location.isBlank()) {
                return ExchangeOutcome.ok(currentUri, statusCode, bodyText);
            }
            ExchangeOutcome redirectErr = validateRedirectTarget(currentUri, location, hop);
            if (redirectErr != null) return redirectErr;
            currentUri = currentUri.resolve(location.strip());
            if (statusCode <= 303 && !"GET".equals(activeMethod) && !"HEAD".equals(activeMethod)) {
                activeMethod = "GET";
                activeBody = null;
            }
        }
        return ExchangeOutcome.fail("HTTP 重定向超过上限（" + MAX_REDIRECTS + " 次）", "redirect_loop");
    }

    /** 组装单跳 HttpRequest：写入自定义请求头，GET/HEAD 或空体一律用 noBody */
    private static HttpRequest buildRequest(URI uri, String method, String body, Map<String, String> headers,
                                            Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(timeout);
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (header.getKey() != null && !header.getKey().isBlank() && header.getValue() != null) {
                builder.header(header.getKey().strip(), header.getValue());
            }
        }
        HttpRequest.BodyPublisher publisher = body == null || body.isEmpty() || "GET".equals(method) || "HEAD".equals(method)
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        return builder.method(method, publisher).build();
    }

    /** 校验 3xx 重定向的 Location 是否合法、仍在回环内且未超最大跳数，通过返回 null */
    private static ExchangeOutcome validateRedirectTarget(URI currentUri, String location, int hop) {
        // 先基于当前地址解析相对/绝对 Location，语法非法直接拦下
        URI nextUri;
        try {
            nextUri = currentUri.resolve(location.strip());
        } catch (IllegalArgumentException e) {
            return ExchangeOutcome.fail("HTTP 重定向 Location 非法: " + location, "invalid_redirect");
        }

        // 每一跳都重跑完整回环校验，防止服务端 302 把请求引流到内网或外网地址
        try {
            validateLoopbackUri(nextUri.toString());
        } catch (SecurityException | IllegalArgumentException ssrf) {
            return ExchangeOutcome.fail(
                    "禁止重定向跳出本机回环地址: " + nextUri + "（" + ssrf.getMessage() + "）", "ssrf_redirect_blocked");
        }

        // 跳数到顶直接按重定向环失败返回
        if (hop >= MAX_REDIRECTS) {
            return ExchangeOutcome.fail("HTTP 重定向超过上限（" + MAX_REDIRECTS + " 次）", "redirect_loop");
        }
        return null;
    }

    /** 依次核对 HTTP 状态码（默认要求 2xx）、响应文本包含/排除规则与 JSONPath 断言 */
    private static List<String> evaluateAssertions(E2eAcceptanceSpec.HttpCheck check, int statusCode, String bodyText) {
        // 先校验显式配置的状态码精确值或上下界，都没配时默认要求 2xx
        List<String> failures = new ArrayList<>();
        if (check.expectStatus() != null && statusCode != check.expectStatus()) {
            failures.add("期望状态码 " + check.expectStatus() + "，实际返回 " + statusCode);
        }
        if (check.expectStatusMin() != null && statusCode < check.expectStatusMin()) {
            failures.add("期望状态码 >= " + check.expectStatusMin() + "，实际返回 " + statusCode);
        }
        if (check.expectStatusMax() != null && statusCode > check.expectStatusMax()) {
            failures.add("期望状态码 <= " + check.expectStatusMax() + "，实际返回 " + statusCode);
        }
        if (check.expectStatus() == null && check.expectStatusMin() == null && check.expectStatusMax() == null
                && (statusCode < 200 || statusCode >= 300)) {
            failures.add("未指定状态码范围且实际状态码非 2xx: " + statusCode);
        }

        // 再复用公共断言器检查响应体文本与 JSON 路径（旁路捕获也会在这一步拿到 bodyText）
        E2eJsonPath.checkTextAssertions(
                bodyText, check.expectBodyContains(), check.expectBodyNotContains(), "响应体", failures);
        E2eJsonPath.checkJsonAssertions(
                bodyText, check.expectJsonPathExists(), check.expectJsonPathEquals(), "响应 JSON", failures);
        return failures;
    }

    /** 复核 DNS 解析出的全部 IP 都是本机回环地址，防止 localhost 被 /etc/hosts 或 DNS 劫持到非回环网段 */
    private static void verifyResolvedAddressesLoopback(String host, String bareHost) {
        try {
            InetAddress[] resolved = InetAddress.getAllByName(bareHost);
            Checks.isTrue(resolved != null && resolved.length > 0, () -> new SecurityException("无法解析本机回环主机: " + host));
            for (InetAddress address : resolved) {
                Checks.isTrue(address.isLoopbackAddress(),
                        () -> new SecurityException(
                                "主机 " + host + " 解析到了非回环地址 " + address.getHostAddress() + "，已拦截 SSRF"));
            }
        } catch (UnknownHostException e) {
            throw new SecurityException("无法解析主机 " + host + "，拒绝发起网络请求", e);
        }
    }

    private static String stripIpv6Brackets(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    /** 判断去括号后的主机字面量是否属于 localhost、::1 或 127.0.0.0/8 白名单 */
    private static boolean isAllowedLoopbackHostLiteral(String bareHost) {
        return "localhost".equals(bareHost) || "::1".equals(bareHost) || "0:0:0:0:0:0:0:1".equals(bareHost)
                || IPV4_LOOPBACK_LITERAL.matcher(bareHost).matches();
    }

    private static long elapsedMillis(long startNanos, LongSupplier nanosSource) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nanosSource.getAsLong() - startNanos));
    }
}
