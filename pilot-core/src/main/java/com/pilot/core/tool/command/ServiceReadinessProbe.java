package com.pilot.core.tool.command;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;

import com.pilot.core.exec.OsSandbox;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 受管本地服务就绪探测协作器：负责严格回环 SSRF 校验、有界 HTTP/TCP/日志就绪探活，以及通用参数规范化与停止等待
 */
@Slf4j
class ServiceReadinessProbe implements AutoCloseable {

    static final String DEFAULT_PORT_ENV = "PORT"; // 默认端口环境变量名
    static final String DEFAULT_RUN_ID = "_default"; // 未传 runId 时的默认归属标识
    static final Pattern ENV_NAME_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$"); // 合法环境变量名格式

    private static final int HTTP_PROBE_TIMEOUT_MS = 2_000; // 单次 HTTP 探活请求超时毫秒数
    private static final int TCP_PROBE_TIMEOUT_MS = 500; // 单次 TCP 探活连接超时毫秒数
    private static final int PATTERN_OVERLAP_CHARS = 512; // 日志模式滑动窗口保留重叠字符数
    private static final int PATTERN_BUFFER_MAX_CHARS = 32_768; // 日志模式滑动窗口最大字符数
    private static final int MAX_PATTERN_CHUNKS_PER_POLL = 16; // 单轮轮询最多追平的日志分片数
    private static final Pattern SERVICE_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$"); // 合法服务名格式
    private static final Set<String> STRICT_LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1"); // 允许探测的严格回环主机集合

    enum ProbeState {
        READY, NOT_READY, SSRF_REJECTED
    }

    @FunctionalInterface
    interface PortBinder {
        void bind(int port) throws IOException;
    }

    @Getter
    static class ValidatedReadyUrl {
        private final URI uri; // 通过回环安全校验的目标 URI
        private final String scheme; // 规范化后的协议名（http / https）
        private final String host; // 规范化后的回环主机名（IPv6 不含方括号）
        private final int port; // 显式或协议默认端口

        ValidatedReadyUrl(URI uri, String scheme, String host, int port) {
            this.uri = uri;
            this.scheme = scheme;
            this.host = host;
            this.port = port;
        }
    }

    @Getter
    static class ProbeResult {
        static final ProbeResult READY = new ProbeResult(ProbeState.READY, ""); // 探活已通过
        static final ProbeResult NOT_READY = new ProbeResult(ProbeState.NOT_READY, ""); // 暂未就绪且无额外说明

        private final ProbeState state; // 探测结果状态
        private final String reason; // 失败或未就绪诊断说明

        ProbeResult(ProbeState state, String reason) {
            this.state = state;
            this.reason = reason;
        }

        static ProbeResult notReady(String reason) {
            return new ProbeResult(ProbeState.NOT_READY, reason == null ? "" : reason);
        }

        static ProbeResult ssrfRejected(String reason) {
            return new ProbeResult(ProbeState.SSRF_REJECTED, reason);
        }
    }

    @Getter
    static class ProbeSpec {
        private final ValidatedReadyUrl readyUrl; // HTTP 回环探活目标（可空）
        private final Integer readyPort; // TCP 回环探活端口（可空）
        private final Pattern readyPattern; // 编译后的日志就绪正则（可空）
        private final String rawPattern; // 原始日志就绪正则文本（可空）

        ProbeSpec(ValidatedReadyUrl readyUrl, Integer readyPort, Pattern readyPattern, String rawPattern) {
            this.readyUrl = readyUrl;
            this.readyPort = readyPort;
            this.readyPattern = readyPattern;
            this.rawPattern = rawPattern;
        }

        boolean hasAny() {
            return readyUrl != null || readyPort != null || readyPattern != null;
        }

        // 拼出可读的探活方式摘要，供状态卡片展示
        String describe() {
            List<String> parts = new ArrayList<>();
            if (readyUrl != null) {
                parts.add("http:" + readyUrl.getUri());
            }
            if (readyPort != null) {
                parts.add("tcp:127.0.0.1:" + readyPort);
            }
            if (rawPattern != null && !rawPattern.isBlank()) {
                parts.add("pattern:/" + rawPattern + "/");
            }
            return parts.isEmpty() ? "startup_grace" : String.join(" + ", parts);
        }
    }

    static class PatternTracker {
        private final Pattern pattern; // 目标日志正则（可空表示无需匹配）
        private final StringBuilder window = new StringBuilder(); // 增量滚动日志匹配窗口
        private long offset; // 下一次增量读取的日志偏移量
        private boolean matched; // 是否已匹配目标日志模式

        PatternTracker(Pattern pattern) {
            this.pattern = pattern;
            this.matched = pattern == null;
        }

        boolean isMatched() {
            return matched;
        }

        // 增量追读新日志拼进滑动窗口并匹配正则，保留末尾重叠防止关键字被分片劈成两半
        boolean check(CommandTaskManager taskManager, String sessionId, String taskId) {
            for (int i = 0; !matched && i < MAX_PATTERN_CHUNKS_PER_POLL; i++) {
                CommandTaskManager.LogChunk chunk = taskManager.logs(sessionId, taskId, offset, 8_192);
                if (chunk == null || chunk.text().isEmpty() || chunk.nextOffset() <= offset) {
                    return false;
                }
                // 下一轮只读新日志，旧日志保留末尾一段，防止匹配的文字刚好横跨两批。
                offset = chunk.nextOffset();
                window.append(chunk.text());
                if (window.length() > PATTERN_BUFFER_MAX_CHARS) {
                    window.delete(0, window.length() - Math.max(PATTERN_OVERLAP_CHARS, PATTERN_BUFFER_MAX_CHARS / 2));
                }
                if (pattern.matcher(window).find()) {
                    matched = true;
                } else if (chunk.eof()) {
                    return false;
                }
            }
            return matched;
        }
    }

    private final HttpClient httpClient; // 本机明文回环专用 HTTP/1.1 探活客户端

    ServiceReadinessProbe() {
        // 本机明文回环探活锁定 HTTP/1.1，避免 Java HttpClient 默认发 h2c 升级请求导致 Vite/Node 等纯 HTTP/1.1 服务挂起超时
        this.httpClient =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null)).connectTimeout(Duration.ofMillis(HTTP_PROBE_TIMEOUT_MS)).build();
    }

    // 执行一轮综合探活：按「日志正则 -> TCP 端口 -> HTTP 地址」顺序逐级放行
    ProbeResult evaluateOnce(CommandTaskManager taskManager, String sessionId, String taskId, ProbeSpec spec,
        PatternTracker patternTracker, long remainingMs) {
        if (!patternTracker.check(taskManager, sessionId, taskId)) {
            return ProbeResult.notReady("日志尚未匹配 readyPattern");
        }
        if (spec.getReadyPort() != null && !probeTcpLoopback(spec.getReadyPort(), Math.max(50L, remainingMs))) {
            return ProbeResult.notReady("TCP 端口 127.0.0.1:" + spec.getReadyPort() + " 连接被拒绝");
        }
        return spec.getReadyUrl() != null ? probeHttpLoopback(spec.getReadyUrl(), Math.max(100L, remainingMs))
            : ProbeResult.READY;
    }

    // 发一次不跟随跳转的本机 HTTP GET：2xx 算就绪，根路径 4xx 也算服务已起（常见于纯 API 后端），3xx 再查同源防 SSRF
    ProbeResult probeHttpLoopback(ValidatedReadyUrl target, long remainingMs) {
        long timeoutMs = Math.max(100L, Math.min(HTTP_PROBE_TIMEOUT_MS, remainingMs));
        try {
            // 丢弃响应体省内存，只根据状态码和 Location 判断服务是否就绪
            HttpRequest req =
                HttpRequest.newBuilder(target.getUri()).GET().timeout(Duration.ofMillis(timeoutMs)).build();
            HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            int code = resp.statusCode();
            if ((code >= 200 && code < 300) || (code >= 400 && code < 500 && isBareRootPath(target.getUri()))) {
                return ProbeResult.READY;
            }
            return code >= 300 && code < 400
                ? evaluateRedirect(target, resp.headers().firstValue("Location").orElse("").strip(), code)
                : ProbeResult.notReady("HTTP " + code + " (" + target.getUri() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProbeResult.NOT_READY;
        } catch (HttpTimeoutException e) {
            log.debug("HTTP 就绪探测超时（{}）：{}", target.getUri(), e.getMessage());
            return ProbeResult.notReady("HTTP 探测超时 (" + target.getUri() + ")");
        } catch (IOException | RuntimeException e) {
            log.debug("HTTP 就绪探测暂未就绪（{}）：{}", target.getUri(), e.getMessage());
            return ProbeResult.notReady(describeHttpError(target, e));
        }
    }

    static boolean isBareRootPath(URI uri) {
        String path = uri == null ? null : uri.getPath();
        return uri != null && (path == null || path.isEmpty() || "/".equals(path))
            && (uri.getRawQuery() == null || uri.getRawQuery().isEmpty());
    }

    static boolean probeTcpLoopback(int port, long remainingMs) {
        int timeoutMs = (int)Math.max(50L, Math.min(TCP_PROBE_TIMEOUT_MS, remainingMs));
        return ServicePortAllocator.tryTcpConnect("127.0.0.1", port, timeoutMs)
            || ServicePortAllocator.tryTcpConnect("::1", port, Math.min(150, timeoutMs));
    }

    static Integer resolveServicePort(Integer requestedPort, boolean autoPort) throws IOException {
        return ServicePortAllocator.resolveServicePort(requestedPort, autoPort);
    }

    static String diagnosePortOwner(int port) {
        return ServicePortAllocator.diagnosePortOwner(port);
    }

    static Map<Long, String> parseLsofOutput(String output) {
        return ServicePortAllocator.parseLsofOutput(output);
    }

    static Map<Long, String> parseSsOutput(String output) {
        return ServicePortAllocator.parseSsOutput(output);
    }

    static Map<Long, String> parseNetstatOutput(String output, int port) {
        return ServicePortAllocator.parseNetstatOutput(output, port);
    }

    static String formatPortOwners(Map<Long, String> owners) {
        return ServicePortAllocator.formatPortOwners(owners);
    }

    static boolean isLoopbackPortFree(int port) {
        return ServicePortAllocator.isLoopbackPortFree(port);
    }

    static boolean isLoopbackPortFree(int port, IntPredicate listeningCheck, PortBinder loopbackBind,
        PortBinder wildcardBind) {
        return ServicePortAllocator.isLoopbackPortFree(port, listeningCheck, loopbackBind, wildcardBind);
    }

    static boolean isPermissionDenied(IOException e) {
        return ServicePortAllocator.isPermissionDenied(e);
    }

    static int allocateLoopbackPort() throws IOException {
        return ServicePortAllocator.allocateLoopbackPort();
    }

    static boolean hasPortPlaceholder(String rawUrl, String portEnv) {
        return rawUrl.contains("${PORT}")
            || (!DEFAULT_PORT_ENV.equals(portEnv) && rawUrl.contains("${" + portEnv + "}"));
    }

    static String applyPortPlaceholder(String rawUrl, String portEnv, int port) {
        String value = String.valueOf(port);
        String out = rawUrl.replace("${PORT}", value);
        return DEFAULT_PORT_ENV.equals(portEnv) ? out : out.replace("${" + portEnv + "}", value);
    }

    // 启动前静态预检 readyUrl：含 ${PORT} 占位符时先拿 18080 假端口试跑一遍回环 SSRF 校验
    static String validateStaticReadyUrl(String rawReadyUrl, String portEnv, boolean hasPort) {
        if (rawReadyUrl == null || rawReadyUrl.isBlank()) {
            return null;
        }
        String effectivePortEnv = portEnv == null || portEnv.isBlank() ? DEFAULT_PORT_ENV : portEnv.strip();
        String trimmed = rawReadyUrl.strip();
        // 地址里留了端口占位符，得先确认启动时从哪里取端口。
        boolean placeholder = hasPortPlaceholder(trimmed, effectivePortEnv);
        if (placeholder && !hasPort) {
            return "readyUrl 包含端口占位符，但未设置 port 或 autoPort=true";
        }
        try {
            validateLoopbackReadyUrl(placeholder ? applyPortPlaceholder(trimmed, effectivePortEnv, 18_080) : trimmed);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /** 严格校验 readyUrl 仅允许本机回环（127.0.0.1 / localhost / ::1），拒绝公网、认证段与受保护端口 */
    static ValidatedReadyUrl validateLoopbackReadyUrl(String rawUrl) {
        URI uri = parseStrictHttpUri(rawUrl);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = normalizeLoopbackHost(uri.getHost(), rawUrl);
        int port = resolveValidatedPort(uri, scheme);
        verifyLoopbackDns(host);
        return new ValidatedReadyUrl(uri, scheme, host, port);
    }

    static ValidatedReadyUrl resolveRuntimeReadyUrl(String rawReadyUrl, String portEnv, Integer resolvedPort) {
        if (rawReadyUrl == null) {
            return null;
        }
        String effective =
            resolvedPort != null ? applyPortPlaceholder(rawReadyUrl, portEnv, resolvedPort) : rawReadyUrl;
        Checks.isTrue(!hasPortPlaceholder(effective, portEnv), "readyUrl 包含端口占位符，但未设置 port 或 autoPort=true");
        return validateLoopbackReadyUrl(effective);
    }

    static Integer displayPortOf(Integer resolvedPort, ValidatedReadyUrl readyUrl, Integer readyPort) {
        return resolvedPort != null ? resolvedPort
            : (readyUrl != null ? Integer.valueOf(readyUrl.getPort()) : readyPort);
    }

    static String computeServiceUrl(ValidatedReadyUrl readyUrl, Integer port) {
        return readyUrl != null ? readyUrl.getUri().toString() : (port == null ? "" : "http://127.0.0.1:" + port);
    }

    static String normalizeSession(String sessionId) {
        return sessionId != null && sessionId.matches("[A-Za-z0-9_-]{1,160}") ? sessionId : null;
    }

    static String normalizeServiceName(String name) {
        String trimmed = name == null ? "" : name.strip();
        return !trimmed.isEmpty() && SERVICE_NAME_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }

    static String normalizeRunId(String runId) {
        return runId == null || runId.isBlank() ? DEFAULT_RUN_ID : runId.strip();
    }

    static String resolvePortEnv(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_PORT_ENV;
        }
        String trimmed = raw.strip();
        return ENV_NAME_PATTERN.matcher(trimmed).matches() && CommandPolicy.unsafeEnv(trimmed) == null
            && !CommandPolicy.isBlockedPrefixEnv(trimmed) ? trimmed : null;
    }

    static boolean sleepBounded(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // 发起停止并短轮询等到进程真正退出（或超上限放弃）
    static void stopTaskAndWait(CommandTaskManager taskManager, String sessionId, String taskId, long stopWaitMs) {
        try {
            taskManager.stop(sessionId, taskId);
        } catch (RuntimeException e) {
            log.debug("停止受管服务任务 {} 时出现状态偏差：{}", taskId, e.getMessage());
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(stopWaitMs);
        while (System.nanoTime() < deadline) {
            if (!isTaskRunning(taskManager, sessionId, taskId) || !sleepBounded(25L)) break;
        }
    }

    private static boolean isTaskRunning(CommandTaskManager taskManager, String sessionId, String taskId) {
        try {
            CommandTaskManager.Task task = taskManager.get(sessionId, taskId);
            return task != null && CommandToolSupport.running(task);
        } catch (RuntimeException e) {
            log.debug("等待服务停止时读取任务 {} 失败：{}", taskId, e.getMessage());
            return false;
        }
    }

    @Override
    public void close() {
        httpClient.close();
    }

    private static String describeHttpError(ValidatedReadyUrl target, Exception e) {
        if (isConnectRefused(e)) {
            return "连接被拒绝 (" + target.getUri() + ")";
        }
        String msg = e.getMessage();
        return "HTTP 探测失败 (" + target.getUri() + "): "
            + (msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg);
    }

    private static boolean isConnectRefused(Throwable e) {
        for (Throwable cur = e; cur != null; cur = cur.getCause()) {
            String msg = cur.getMessage();
            if (cur instanceof ConnectException
                || (msg != null && msg.toLowerCase(Locale.ROOT).contains("connection refused"))) {
                return true;
            }
        }
        return false;
    }

    // 审查 3xx 跳转目标：必须仍指向同一个回环协议+主机+端口，防止服务把探活诱导到外网或其他本地端口
    private static ProbeResult evaluateRedirect(ValidatedReadyUrl target, String location, int statusCode) {
        if (location.isEmpty()) {
            return ProbeResult.notReady("HTTP " + statusCode + " 缺少 Location (" + target.getUri() + ")");
        }
        // 重定向后的地址可能指向另一台机器，拼出完整地址后要重新确认它仍指向本机。
        ValidatedReadyUrl redirected;
        try {
            redirected = validateLoopbackReadyUrl(target.getUri().resolve(location).toString());
        } catch (IllegalArgumentException e) {
            return ProbeResult.ssrfRejected("readyUrl 触发非回环或非法重定向（" + location + "），已拒绝（防 SSRF）");
        }
        if (!redirected.getScheme().equals(target.getScheme()) || !redirected.getHost().equals(target.getHost())
            || redirected.getPort() != target.getPort()) {
            return ProbeResult.ssrfRejected("readyUrl 触发跨源/跨端口重定向（" + location + "），已拒绝（防 SSRF）");
        }
        return ProbeResult.READY;
    }

    // 严苛解析 HTTP(S) URI：拦掉反斜杠、换行、user@host 认证段以及非 http/https 协议
    private static URI parseStrictHttpUri(String rawUrl) {
        String trimmed = Checks.isNotBlank(rawUrl, "readyUrl 不能为空");
        Checks.isTrue(trimmed.indexOf('\\') < 0 && trimmed.indexOf('\r') < 0 && trimmed.indexOf('\n') < 0,
            "readyUrl 包含非法字符：" + trimmed);
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("readyUrl 格式不合法：" + trimmed);
        }
        // 拒绝带 @ 认证段的 URL（如 http://127.0.0.1@evil.com），防解析歧义绕过主机检查
        String rawAuthority = uri.getRawAuthority();
        Checks.isTrue(uri.getRawUserInfo() == null && uri.getUserInfo() == null && rawAuthority != null
            && !rawAuthority.isBlank() && rawAuthority.indexOf('@') < 0,
            "readyUrl 缺少合法主机或包含非法认证段（防 SSRF）：" + trimmed);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        Checks.isTrue("http".equals(scheme) || "https".equals(scheme), "readyUrl 仅支持 http/https 协议：" + trimmed);
        return uri;
    }

    // 去掉 IPv6 方括号并卡死只允许 localhost / 127.0.0.1 / ::1
    private static String normalizeLoopbackHost(String rawHost, String rawUrl) {
        String host = Checks.isNotBlank(rawHost, "readyUrl 缺少主机名：" + rawUrl).toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        Checks.isTrue(STRICT_LOOPBACK_HOSTS.contains(host),
            "readyUrl 仅允许本机回环地址（127.0.0.1 / localhost / [::1]），已拒绝非回环地址：" + rawUrl);
        return host;
    }

    // 解析最终端口并禁止探测 Pilot 自身占用的受保护控制端口
    private static int resolveValidatedPort(URI uri, String scheme) {
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
        Checks.isTrue(port >= 1 && port <= 65535, "readyUrl 端口超出有效范围（1-65535）：" + port);
        Checks.isTrue(!OsSandbox.protectedLocalPorts().contains(port), "readyUrl 禁止探测 Pilot 受保护控制端口（" + port + "）");
        return port;
    }

    // 二次校验 DNS 解析出的全部 IP 都必须是回环地址，防止本地 hosts 篡改或 DNS 重绑定
    private static void verifyLoopbackDns(String host) {
        try {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            Checks.isTrue(resolved.length > 0, "readyUrl 主机无法解析为回环地址：" + host);
            for (InetAddress address : resolved) {
                Checks.isTrue(address.isLoopbackAddress(), "readyUrl 主机解析到非回环地址，已拒绝（防 SSRF）：" + host);
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("readyUrl 回环主机解析失败：" + host);
        }
    }
}
