package com.pilot.core.tool.command;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.OsSandbox;

/**
 * 受管本地服务的请求校验、端口防冲突分配、严格回环 SSRF 校验与有界 HTTP/TCP/日志就绪探活协作器。
 */
final class ServiceReadinessProbe implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ServiceReadinessProbe.class);
    static final String DEFAULT_PORT_ENV = "PORT";
    static final String DEFAULT_RUN_ID = "_default";
    private static final int HTTP_PROBE_TIMEOUT_MS = 2_000;
    private static final int TCP_PROBE_TIMEOUT_MS = 500;
    private static final int PORT_CHECK_TIMEOUT_MS = 100;
    private static final int MAX_PORT_ALLOC_ATTEMPTS = 16;
    private static final int PATTERN_OVERLAP_CHARS = 512;
    private static final int PATTERN_BUFFER_MAX_CHARS = 32_768;
    private static final int MAX_PATTERN_CHUNKS_PER_POLL = 16;
    private static final int MAX_READY_PATTERN_CHARS = 256;
    private static final Pattern SERVICE_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
    private static final Pattern ENV_NAME_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");
    private static final Set<String> STRICT_LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1");

    record ValidatedStart(String sessionId, String runId, String name, RunCommandTool launcher,
        RunCommandTool.Prepared prepared, String portEnv, String rawReadyUrl, Pattern readyPattern,
        String rawReadyPattern, int readyTimeoutSeconds, ServiceHarness.StartRequest request, String error) {
        static ValidatedStart error(String message) {
            return new ValidatedStart(null, null, null, null, null, null, null, null, null, 0, null, message);
        }
    }

    record ValidatedReadyUrl(URI uri, String scheme, String host, int port) {
    }

    enum ProbeState {
        READY, NOT_READY, SSRF_REJECTED
    }

    record ProbeResult(ProbeState state, String reason) {
        static final ProbeResult READY = new ProbeResult(ProbeState.READY, "");
        static final ProbeResult NOT_READY = new ProbeResult(ProbeState.NOT_READY, "");

        static ProbeResult ssrfRejected(String reason) {
            return new ProbeResult(ProbeState.SSRF_REJECTED, reason);
        }
    }

    record ProbeSpec(ValidatedReadyUrl readyUrl, Integer readyPort, Pattern readyPattern, String rawPattern) {
        boolean hasAny() {
            return readyUrl != null || readyPort != null || readyPattern != null;
        }

        String describe() {
            List<String> parts = new ArrayList<>();
            if (readyUrl != null) {
                parts.add("http:" + readyUrl.uri());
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

    static final class PatternTracker {
        private final Pattern pattern;
        private long offset;
        private final StringBuilder window = new StringBuilder();
        private boolean matched;

        PatternTracker(Pattern pattern) {
            this.pattern = pattern;
            this.matched = pattern == null;
        }

        boolean check(CommandTaskManager taskManager, String sessionId, String taskId) {
            if (matched) {
                return true;
            }
            for (int i = 0; i < MAX_PATTERN_CHUNKS_PER_POLL; i++) {
                CommandTaskManager.LogChunk chunk = taskManager.logs(sessionId, taskId, offset, 8_192);
                if (chunk == null || chunk.text().isEmpty() || chunk.nextOffset() <= offset) {
                    return false;
                }
                offset = chunk.nextOffset();
                window.append(chunk.text());
                if (window.length() > PATTERN_BUFFER_MAX_CHARS) {
                    window.delete(0, window.length() - Math.max(PATTERN_OVERLAP_CHARS, PATTERN_BUFFER_MAX_CHARS / 2));
                }
                if (pattern.matcher(window).find()) {
                    matched = true;
                    return true;
                }
                if (chunk.eof()) {
                    return false;
                }
            }
            return false;
        }
    }

    private final HttpClient httpClient;

    ServiceReadinessProbe() {
        this.httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.of(null)).connectTimeout(Duration.ofMillis(HTTP_PROBE_TIMEOUT_MS)).build();
    }

    ProbeResult evaluateOnce(CommandTaskManager taskManager, String sessionId, String taskId, ProbeSpec spec,
        PatternTracker patternTracker, long remainingMs) {
        if (!patternTracker.check(taskManager, sessionId, taskId)) {
            return ProbeResult.NOT_READY;
        }
        if (spec.readyPort() != null && !probeTcpLoopback(spec.readyPort(), Math.max(50L, remainingMs))) {
            return ProbeResult.NOT_READY;
        }
        if (spec.readyUrl() != null) {
            return probeHttpLoopback(spec.readyUrl(), Math.max(100L, remainingMs));
        }
        return ProbeResult.READY;
    }

    private ProbeResult probeHttpLoopback(ValidatedReadyUrl target, long remainingMs) {
        long timeoutMs = Math.max(100L, Math.min(HTTP_PROBE_TIMEOUT_MS, remainingMs));
        try {
            HttpRequest req = HttpRequest.newBuilder(target.uri()).GET().timeout(Duration.ofMillis(timeoutMs)).build();
            HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            int code = resp.statusCode();
            if (code >= 200 && code < 300) {
                return ProbeResult.READY;
            }
            if (code >= 300 && code < 400) {
                return evaluateRedirect(target, resp.headers().firstValue("Location").orElse("").strip());
            }
            return ProbeResult.NOT_READY;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProbeResult.NOT_READY;
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("HTTP 就绪探测暂未就绪（{}）：{}", target.uri(), e.getMessage());
            return ProbeResult.NOT_READY;
        }
    }

    private static ProbeResult evaluateRedirect(ValidatedReadyUrl target, String location) {
        if (location.isEmpty()) {
            return ProbeResult.NOT_READY;
        }
        URI redirected;
        try {
            redirected = target.uri().resolve(location);
        } catch (IllegalArgumentException e) {
            return ProbeResult.ssrfRejected("readyUrl 返回非法重定向目标（" + location + "），已拒绝（防 SSRF）");
        }
        ValidatedReadyUrl validatedRedirect;
        try {
            validatedRedirect = validateLoopbackReadyUrl(redirected.toString());
        } catch (IllegalArgumentException e) {
            return ProbeResult.ssrfRejected("readyUrl 触发非回环或受限重定向（" + location + "），已拒绝（防 SSRF）");
        }
        if (!validatedRedirect.scheme().equals(target.scheme()) || !validatedRedirect.host().equals(target.host())
            || validatedRedirect.port() != target.port()) {
            return ProbeResult.ssrfRejected("readyUrl 触发跨源/跨端口重定向（" + location + "），已拒绝（防 SSRF）");
        }
        return ProbeResult.READY;
    }

    static boolean probeTcpLoopback(int port, long remainingMs) {
        int timeoutMs = (int)Math.max(50L, Math.min(TCP_PROBE_TIMEOUT_MS, remainingMs));
        if (tryTcpConnect("127.0.0.1", port, timeoutMs)) {
            return true;
        }
        return tryTcpConnect("::1", port, Math.min(150, timeoutMs));
    }

    private static boolean tryTcpConnect(String host, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getByName(host), port), timeoutMs);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static Integer resolveServicePort(Integer requestedPort, boolean autoPort) throws IOException {
        if (requestedPort == null) {
            return autoPort ? allocateLoopbackPort() : null;
        }
        if (isLoopbackPortFree(requestedPort)) {
            return requestedPort;
        }
        if (autoPort) {
            return allocateLoopbackPort();
        }
        throw new IllegalStateException("端口 " + requestedPort + " 已被占用；可改传 autoPort=true 自动分配空闲回环端口");
    }

    static boolean isLoopbackPortFree(int port) {
        if (port < 1 || port > 65535 || OsSandbox.protectedLocalPorts().contains(port)) {
            return false;
        }
        if (isPortListening(port)) {
            return false;
        }
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
            return true;
        } catch (IOException e) {
            LOGGER.debug("回环端口 {} 试绑失败，判定为已占用：{}", port, e.getMessage());
            return false;
        }
    }

    private static boolean isPortListening(int port) {
        return tryTcpConnect("127.0.0.1", port, PORT_CHECK_TIMEOUT_MS)
            || tryTcpConnect("::1", port, PORT_CHECK_TIMEOUT_MS);
    }

    static int allocateLoopbackPort() throws IOException {
        Set<Integer> protectedPorts = OsSandbox.protectedLocalPorts();
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        for (int attempt = 0; attempt < MAX_PORT_ALLOC_ATTEMPTS; attempt++) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress(loopback, 0));
                int port = socket.getLocalPort();
                if (port > 0 && !protectedPorts.contains(port)) {
                    return port;
                }
            }
        }
        throw new IOException("无法分配空闲本机回环端口");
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

    /** 静态校验 readyUrl（含占位符预检），供启动前拦截与 ManageServiceTool.hardBlocked 共享。 */
    static String validateStaticReadyUrl(String rawReadyUrl, String portEnv, boolean hasPort) {
        if (rawReadyUrl == null || rawReadyUrl.isBlank()) {
            return null;
        }
        String effectivePortEnv = portEnv == null || portEnv.isBlank() ? DEFAULT_PORT_ENV : portEnv.strip();
        String trimmed = rawReadyUrl.strip();
        boolean placeholder = hasPortPlaceholder(trimmed, effectivePortEnv);
        if (placeholder && !hasPort) {
            return "readyUrl 包含端口占位符，但未设置 port 或 autoPort=true";
        }
        String probeCheckUrl = placeholder ? applyPortPlaceholder(trimmed, effectivePortEnv, 18_080) : trimmed;
        try {
            validateLoopbackReadyUrl(probeCheckUrl);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /** 严格校验 readyUrl 仅允许本机回环（127.0.0.1 / localhost / ::1），拒绝公网、内网非回环、用户信息与受保护端口。 */
    static ValidatedReadyUrl validateLoopbackReadyUrl(String rawUrl) {
        URI uri = parseStrictHttpUri(rawUrl);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = normalizeLoopbackHost(uri.getHost(), rawUrl);
        int port = resolveValidatedPort(uri, scheme);
        verifyLoopbackDns(host);
        return new ValidatedReadyUrl(uri, scheme, host, port);
    }

    private static URI parseStrictHttpUri(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("readyUrl 不能为空");
        }
        String trimmed = rawUrl.strip();
        if (trimmed.indexOf('\\') >= 0 || trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("readyUrl 包含非法字符：" + trimmed);
        }
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("readyUrl 格式不合法：" + trimmed);
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("readyUrl 不允许包含用户信息（防 SSRF）：" + trimmed);
        }
        String rawAuthority = uri.getRawAuthority();
        if (rawAuthority == null || rawAuthority.isBlank() || rawAuthority.indexOf('@') >= 0) {
            throw new IllegalArgumentException("readyUrl 缺少合法主机或包含非法认证段：" + trimmed);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("readyUrl 仅支持 http/https 协议：" + trimmed);
        }
        return uri;
    }

    private static String normalizeLoopbackHost(String rawHost, String rawUrl) {
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException("readyUrl 缺少主机名：" + rawUrl);
        }
        String host = rawHost.strip().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (!STRICT_LOOPBACK_HOSTS.contains(host)) {
            throw new IllegalArgumentException("readyUrl 仅允许本机回环地址（127.0.0.1 / localhost / [::1]），已拒绝非回环地址：" + rawUrl);
        }
        return host;
    }

    private static int resolveValidatedPort(URI uri, String scheme) {
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("readyUrl 端口超出有效范围（1-65535）：" + port);
        }
        if (OsSandbox.protectedLocalPorts().contains(port)) {
            throw new IllegalArgumentException("readyUrl 禁止探测 Pilot 受保护控制端口（" + port + "）");
        }
        return port;
    }

    private static void verifyLoopbackDns(String host) {
        try {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            if (resolved.length == 0) {
                throw new IllegalArgumentException("readyUrl 主机无法解析为回环地址：" + host);
            }
            for (InetAddress address : resolved) {
                if (!address.isLoopbackAddress()) {
                    throw new IllegalArgumentException("readyUrl 主机解析到非回环地址，已拒绝（防 SSRF）：" + host);
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("readyUrl 回环主机解析失败：" + host);
        }
    }

    static ValidatedStart validateStartRequest(ServiceHarness.StartRequest request) {
        if (request == null) {
            return ValidatedStart.error("缺少启动参数");
        }
        String sessionId = normalizeSession(request.sessionId());
        if (sessionId == null) {
            return ValidatedStart.error("非法会话标识符");
        }
        String name = normalizeServiceName(request.name());
        if (name == null) {
            return ValidatedStart.error("服务名无效：需为 1-64 位字母、数字、点、下划线或连字符，且以字母或数字开头");
        }
        if (request.paths() == null) {
            return ValidatedStart.error("缺少工作区路径校验器");
        }
        RunCommandTool launcher =
            RunCommandTool.forService(request.paths(), request.sandboxEnabled(), request.sandboxMode());
        RunCommandTool.Preparation prep = launcher.prepareForService(request.command(), request.workdir(), true);
        if (prep.error() != null) {
            return ValidatedStart.error(stripErrorPrefix(prep.error()));
        }
        String portEnv = resolvePortEnv(request.portEnv());
        if (portEnv == null) {
            return ValidatedStart.error("portEnv 无效或不允许覆盖受保护环境变量：" + request.portEnv());
        }
        String configError = validatePortsEnvAndReadyUrl(request, portEnv);
        if (configError != null) {
            return ValidatedStart.error(configError);
        }
        Pattern readyPattern;
        try {
            readyPattern = compileReadyPattern(request.readyPattern());
        } catch (IllegalArgumentException e) {
            return ValidatedStart.error(e.getMessage());
        }
        String rawReadyUrl =
            request.readyUrl() == null || request.readyUrl().isBlank() ? null : request.readyUrl().strip();
        int timeout = request.readyTimeoutSeconds() == null ? ServiceHarness.DEFAULT_READY_TIMEOUT_SECONDS
            : Math.clamp(request.readyTimeoutSeconds(), 1, ServiceHarness.MAX_READY_TIMEOUT_SECONDS);
        return new ValidatedStart(sessionId, normalizeRunId(request.runId()), name, launcher, prep.prepared(), portEnv,
            rawReadyUrl, readyPattern, request.readyPattern(), timeout, request, null);
    }

    static ValidatedReadyUrl resolveRuntimeReadyUrl(String rawReadyUrl, String portEnv, Integer resolvedPort) {
        if (rawReadyUrl == null) {
            return null;
        }
        String effective =
            resolvedPort != null ? applyPortPlaceholder(rawReadyUrl, portEnv, resolvedPort) : rawReadyUrl;
        if (hasPortPlaceholder(effective, portEnv)) {
            throw new IllegalArgumentException("readyUrl 包含端口占位符，但未设置 port 或 autoPort=true");
        }
        return validateLoopbackReadyUrl(effective);
    }

    static Integer displayPortOf(Integer resolvedPort, ValidatedReadyUrl readyUrl, Integer readyPort) {
        if (resolvedPort != null) {
            return resolvedPort;
        }
        return readyUrl != null ? Integer.valueOf(readyUrl.port()) : readyPort;
    }

    static String computeServiceUrl(ValidatedReadyUrl readyUrl, Integer port) {
        if (readyUrl != null) {
            return readyUrl.uri().toString();
        }
        return port == null ? "" : "http://127.0.0.1:" + port;
    }

    static String normalizeSession(String sessionId) {
        return sessionId != null && sessionId.matches("[A-Za-z0-9_-]{1,160}") ? sessionId : null;
    }

    static String normalizeServiceName(String name) {
        if (name == null) {
            return null;
        }
        String trimmed = name.strip();
        return SERVICE_NAME_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }

    static String normalizeRunId(String runId) {
        return runId == null || runId.isBlank() ? DEFAULT_RUN_ID : runId.strip();
    }

    private static String validatePortsEnvAndReadyUrl(ServiceHarness.StartRequest request, String portEnv) {
        String envError = validateExtraEnv(request.env());
        if (envError != null) {
            return envError;
        }
        if (request.port() != null) {
            String portError = validatePortNumber("port", request.port());
            if (portError != null) {
                return portError;
            }
        }
        if (request.readyPort() != null) {
            String readyPortError = validatePortNumber("readyPort", request.readyPort());
            if (readyPortError != null) {
                return readyPortError;
            }
        }
        return validateStaticReadyUrl(request.readyUrl(), portEnv, request.port() != null || request.autoPort());
    }

    private static Pattern compileReadyPattern(String rawPattern) {
        if (rawPattern == null || rawPattern.isBlank()) {
            return null;
        }
        if (rawPattern.length() > MAX_READY_PATTERN_CHARS) {
            throw new IllegalArgumentException("readyPattern 长度超过上限（" + MAX_READY_PATTERN_CHARS + " 字符）");
        }
        try {
            return Pattern.compile(rawPattern, Pattern.MULTILINE);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("readyPattern 正则表达式无效：" + e.getDescription());
        }
    }

    private static String validatePortNumber(String field, int port) {
        if (port < 1 || port > 65535) {
            return field + " 必须在 1-65535 之间";
        }
        if (OsSandbox.protectedLocalPorts().contains(port)) {
            return field + " 禁止使用 Pilot 受保护控制端口（" + port + "）";
        }
        return null;
    }

    static String resolvePortEnv(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_PORT_ENV;
        }
        String trimmed = raw.strip();
        if (!ENV_NAME_PATTERN.matcher(trimmed).matches() || CommandPolicy.unsafeEnv(trimmed) != null
            || CommandPolicy.isBlockedPrefixEnv(trimmed)) {
            return null;
        }
        return trimmed;
    }

    private static String validateExtraEnv(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            String key = entry.getKey();
            if (key == null || !ENV_NAME_PATTERN.matcher(key).matches()) {
                return "环境变量名无效：" + key;
            }
            String unsafe = CommandPolicy.unsafeEnv(key);
            if (unsafe != null) {
                return unsafe;
            }
            if (CommandPolicy.isBlockedPrefixEnv(key)) {
                return "禁止覆盖受保护环境变量：" + key;
            }
            if (entry.getValue() == null) {
                return "环境变量值不能为 null：" + key;
            }
        }
        return null;
    }

    private static String stripErrorPrefix(String text) {
        if (text == null) {
            return "命令校验失败";
        }
        return text.startsWith("ERROR:") ? text.substring("ERROR:".length()).strip() : text;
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

    @Override
    public void close() {
        httpClient.close();
    }
}
