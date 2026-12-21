package com.pilot.core.tool.command;

import java.io.IOException;
import java.net.ConnectException;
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
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/**
 * 受管本地服务的端口防冲突分配、严格回环 SSRF 校验与有界 HTTP/TCP/日志就绪探活协作器。
 */
final class ServiceReadinessProbe implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ServiceReadinessProbe.class);
    static final String DEFAULT_PORT_ENV = "PORT";
    static final String DEFAULT_RUN_ID = "_default";
    private static final int HTTP_PROBE_TIMEOUT_MS = 2_000;
    private static final int TCP_PROBE_TIMEOUT_MS = 500;
    private static final int PORT_CHECK_TIMEOUT_MS = 100;
    private static final long PORT_OWNER_DIAG_TIMEOUT_MS = 1_200L;
    private static final int PORT_OWNER_MAX_OUTPUT_BYTES = 64 * 1024;
    private static final Pattern SS_USER_PATTERN = Pattern.compile("\"([^\"]+)\",pid=(\\d+)");
    private static final Pattern NETSTAT_LINE_PATTERN =
        Pattern.compile("(?i)^\\s*TCP\\s+\\S+:(\\d{1,5})\\s+\\S+\\s+LISTENING\\s+(\\d+)\\s*$");
    private static final int MAX_PORT_ALLOC_ATTEMPTS = 16;
    private static final int PATTERN_OVERLAP_CHARS = 512;
    private static final int PATTERN_BUFFER_MAX_CHARS = 32_768;
    private static final int MAX_PATTERN_CHUNKS_PER_POLL = 16;
    private static final Pattern SERVICE_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
    static final Pattern ENV_NAME_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");
    private static final Set<String> STRICT_LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1");

    record ValidatedReadyUrl(URI uri, String scheme, String host, int port) {
    }

    enum ProbeState {
        READY, NOT_READY, SSRF_REJECTED
    }

    record ProbeResult(ProbeState state, String reason) {
        static final ProbeResult READY = new ProbeResult(ProbeState.READY, "");
        static final ProbeResult NOT_READY = new ProbeResult(ProbeState.NOT_READY, "");

        static ProbeResult notReady(String reason) {
            return new ProbeResult(ProbeState.NOT_READY, reason == null ? "" : reason);
        }

        static ProbeResult ssrfRejected(String reason) {
            return new ProbeResult(ProbeState.SSRF_REJECTED, reason);
        }
    }

    @FunctionalInterface
    interface PortBinder {
        void bind(int port) throws IOException;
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

        boolean isMatched() {
            return matched;
        }

        boolean check(CommandTaskManager taskManager, String sessionId, String taskId) {
            for (int i = 0; !matched && i < MAX_PATTERN_CHUNKS_PER_POLL; i++) {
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
                } else if (chunk.eof()) {
                    return false;
                }
            }
            return matched;
        }
    }

    private final HttpClient httpClient;

    ServiceReadinessProbe() {
        // 本机明文回环探活锁定 HTTP/1.1，避免 Java HttpClient 默认发 h2c 升级请求导致 Vite/Node 等纯 HTTP/1.1 服务挂起超时。
        this.httpClient =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null)).connectTimeout(Duration.ofMillis(HTTP_PROBE_TIMEOUT_MS)).build();
    }

    ProbeResult evaluateOnce(CommandTaskManager taskManager, String sessionId, String taskId, ProbeSpec spec,
        PatternTracker patternTracker, long remainingMs) {
        if (!patternTracker.check(taskManager, sessionId, taskId)) {
            return ProbeResult.notReady("日志尚未匹配 readyPattern");
        }
        if (spec.readyPort() != null && !probeTcpLoopback(spec.readyPort(), Math.max(50L, remainingMs))) {
            return ProbeResult.notReady("TCP 端口 127.0.0.1:" + spec.readyPort() + " 连接被拒绝");
        }
        return spec.readyUrl() != null ? probeHttpLoopback(spec.readyUrl(), Math.max(100L, remainingMs))
            : ProbeResult.READY;
    }

    ProbeResult probeHttpLoopback(ValidatedReadyUrl target, long remainingMs) {
        long timeoutMs = Math.max(100L, Math.min(HTTP_PROBE_TIMEOUT_MS, remainingMs));
        try {
            HttpRequest req = HttpRequest.newBuilder(target.uri()).GET().timeout(Duration.ofMillis(timeoutMs)).build();
            HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            int code = resp.statusCode();
            if ((code >= 200 && code < 300) || (code >= 400 && code < 500 && isBareRootPath(target.uri()))) {
                return ProbeResult.READY;
            }
            return code >= 300 && code < 400
                ? evaluateRedirect(target, resp.headers().firstValue("Location").orElse("").strip(), code)
                : ProbeResult.notReady("HTTP " + code + " (" + target.uri() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProbeResult.NOT_READY;
        } catch (HttpTimeoutException e) {
            LOGGER.debug("HTTP 就绪探测超时（{}）：{}", target.uri(), e.getMessage());
            return ProbeResult.notReady("HTTP 探测超时 (" + target.uri() + ")");
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("HTTP 就绪探测暂未就绪（{}）：{}", target.uri(), e.getMessage());
            return ProbeResult.notReady(describeHttpError(target, e));
        }
    }

    static boolean isBareRootPath(URI uri) {
        String path = uri == null ? null : uri.getPath();
        return uri != null && (path == null || path.isEmpty() || "/".equals(path))
            && (uri.getRawQuery() == null || uri.getRawQuery().isEmpty());
    }

    private static String describeHttpError(ValidatedReadyUrl target, Exception e) {
        if (isConnectRefused(e)) {
            return "连接被拒绝 (" + target.uri() + ")";
        }
        String msg = e.getMessage();
        return "HTTP 探测失败 (" + target.uri() + "): "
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

    private static ProbeResult evaluateRedirect(ValidatedReadyUrl target, String location, int statusCode) {
        if (location.isEmpty()) {
            return ProbeResult.notReady("HTTP " + statusCode + " 缺少 Location (" + target.uri() + ")");
        }
        ValidatedReadyUrl redirected;
        try {
            redirected = validateLoopbackReadyUrl(target.uri().resolve(location).toString());
        } catch (IllegalArgumentException e) {
            return ProbeResult.ssrfRejected("readyUrl 触发非回环或非法重定向（" + location + "），已拒绝（防 SSRF）");
        }
        if (!redirected.scheme().equals(target.scheme()) || !redirected.host().equals(target.host())
            || redirected.port() != target.port()) {
            return ProbeResult.ssrfRejected("readyUrl 触发跨源/跨端口重定向（" + location + "），已拒绝（防 SSRF）");
        }
        return ProbeResult.READY;
    }

    static boolean probeTcpLoopback(int port, long remainingMs) {
        int timeoutMs = (int)Math.max(50L, Math.min(TCP_PROBE_TIMEOUT_MS, remainingMs));
        return tryTcpConnect("127.0.0.1", port, timeoutMs) || tryTcpConnect("::1", port, Math.min(150, timeoutMs));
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
        if (requestedPort == null || (autoPort && !isLoopbackPortFree(requestedPort))) {
            return autoPort ? allocateLoopbackPort() : null;
        }
        if (isLoopbackPortFree(requestedPort)) {
            return requestedPort;
        }
        String owner = diagnosePortOwner(requestedPort);
        String note = owner.isEmpty() ? "" : "（占用进程：" + owner + "）";
        throw new IllegalStateException("端口 " + requestedPort + " 已被占用" + note + "；可改传 autoPort=true 自动分配空闲回环端口");
    }

    static String diagnosePortOwner(int port) {
        if (port < 1 || port > 65535) {
            return "";
        }
        try {
            Map<Long,
                String> owners = HostOs.isWindows()
                    ? parseNetstatOutput(runDiagnosticCommand(List.of("netstat", "-ano", "-p", "TCP")), port)
                    : parseLsofOutput(
                        runDiagnosticCommand(List.of("lsof", "-nP", "-iTCP:" + port, "-sTCP:LISTEN", "-F", "pcn")));
            if (!HostOs.isWindows() && owners.isEmpty()) {
                owners = parseSsOutput(runDiagnosticCommand(List.of("ss", "-ltnp", "sport", "=", ":" + port)));
            }
            return formatPortOwners(owners);
        } catch (RuntimeException e) {
            LOGGER.debug("诊断端口 {} 占用进程失败：{}", port, e.getMessage());
            return "";
        }
    }

    static Map<Long, String> parseLsofOutput(String output) {
        Map<Long, String> owners = new LinkedHashMap<>();
        Long currentPid = null;
        for (String line : output == null || output.isBlank() ? new String[0] : output.split("\\R")) {
            if (line.length() < 2) {
                continue;
            }
            String value = line.substring(1).strip();
            if (line.charAt(0) == 'p') {
                currentPid = parsePositiveLong(value);
                if (currentPid != null) {
                    owners.putIfAbsent(currentPid, "");
                }
            } else if (line.charAt(0) == 'c' && currentPid != null && !value.isEmpty()) {
                owners.put(currentPid, value);
            }
        }
        return owners;
    }

    static Map<Long, String> parseSsOutput(String output) {
        Map<Long, String> owners = new LinkedHashMap<>();
        Matcher m = output == null || output.isBlank() ? null : SS_USER_PATTERN.matcher(output);
        while (m != null && m.find()) {
            Long pid = parsePositiveLong(m.group(2));
            if (pid != null) {
                owners.putIfAbsent(pid, m.group(1));
            }
        }
        return owners;
    }

    static Map<Long, String> parseNetstatOutput(String output, int port) {
        Map<Long, String> owners = new LinkedHashMap<>();
        for (String line : output == null || output.isBlank() ? new String[0] : output.split("\\R")) {
            Matcher m = NETSTAT_LINE_PATTERN.matcher(line);
            if (m.matches()) {
                Long foundPort = parsePositiveLong(m.group(1));
                Long pid = parsePositiveLong(m.group(2));
                if (foundPort != null && foundPort.intValue() == port && pid != null) {
                    owners.putIfAbsent(pid, "");
                }
            }
        }
        return owners;
    }

    private static Long parsePositiveLong(String raw) {
        try {
            long value = Long.parseLong(raw);
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            LOGGER.debug("忽略无法解析的端口诊断数字：{}", raw);
            return null;
        }
    }

    static String formatPortOwners(Map<Long, String> owners) {
        if (owners == null || owners.isEmpty()) {
            return "";
        }
        return owners.entrySet().stream().limit(3).map(entry -> {
            long pid = entry.getKey();
            String fallback = entry.getValue() == null ? "" : entry.getValue().strip();
            String resolved =
                ProcessHandle.of(pid).map(h -> h.info().commandLine().orElse(h.info().command().orElse(""))).orElse("");
            String display = !resolved.isBlank() ? Texts.oneLine(resolved, 96) : fallback;
            return display.isEmpty() ? "PID " + pid : "PID " + pid + " (" + display + ")";
        }).reduce((a, b) -> a + ", " + b).orElse("");
    }

    private static String runDiagnosticCommand(List<String> command) {
        Process proc = null;
        try {
            proc = new ProcessBuilder(command).redirectErrorStream(true).start();
            byte[] buf = proc.getInputStream().readNBytes(PORT_OWNER_MAX_OUTPUT_BYTES);
            if (!proc.waitFor(PORT_OWNER_DIAG_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly();
                return "";
            }
            return new String(buf, StandardCharsets.UTF_8);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (proc != null) {
                proc.destroyForcibly();
            }
            return "";
        }
    }

    static boolean isLoopbackPortFree(int port) {
        return isLoopbackPortFree(port, ServiceReadinessProbe::isPortListening,
            p -> tryBind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), p)),
            p -> tryBind(new InetSocketAddress(p)));
    }

    static boolean isLoopbackPortFree(int port, IntPredicate listeningCheck, PortBinder loopbackBind,
        PortBinder wildcardBind) {
        if (port < 1 || port > 65535 || OsSandbox.protectedLocalPorts().contains(port) || listeningCheck.test(port)) {
            return false;
        }
        try {
            loopbackBind.bind(port);
            return true;
        } catch (IOException e) {
            if (!isPermissionDenied(e)) {
                LOGGER.debug("回环端口 {} 试绑失败，判定为已占用：{}", port, e.getMessage());
                return false;
            }
            try {
                wildcardBind.bind(port);
                return true;
            } catch (IOException wildcardError) {
                LOGGER.debug("通配端口 {} 试绑失败，判定为不可用：{}", port, wildcardError.getMessage());
                return false;
            }
        }
    }

    private static void tryBind(InetSocketAddress address) throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(true);
            socket.bind(address);
        }
    }

    static boolean isPermissionDenied(IOException e) {
        String msg = e == null || e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return !msg.contains("address already in use") && !msg.contains("in use") && (msg.contains("permission denied")
            || msg.contains("access is denied") || msg.contains("eacces") || msg.contains("operation not permitted"));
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
                if (socket.getLocalPort() > 0 && !protectedPorts.contains(socket.getLocalPort())) {
                    return socket.getLocalPort();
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
        try {
            validateLoopbackReadyUrl(placeholder ? applyPortPlaceholder(trimmed, effectivePortEnv, 18_080) : trimmed);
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
        String trimmed = Checks.isNotBlank(rawUrl, () -> new IllegalArgumentException("readyUrl 不能为空"));
        Checks.isTrue(trimmed.indexOf('\\') < 0 && trimmed.indexOf('\r') < 0 && trimmed.indexOf('\n') < 0,
            () -> new IllegalArgumentException("readyUrl 包含非法字符：" + trimmed));
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("readyUrl 格式不合法：" + trimmed);
        }
        String rawAuthority = uri.getRawAuthority();
        Checks.isTrue(
            uri.getRawUserInfo() == null && uri.getUserInfo() == null && rawAuthority != null && !rawAuthority.isBlank()
                && rawAuthority.indexOf('@') < 0,
            () -> new IllegalArgumentException("readyUrl 缺少合法主机或包含非法认证段（防 SSRF）：" + trimmed));
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        Checks.isTrue("http".equals(scheme) || "https".equals(scheme),
            () -> new IllegalArgumentException("readyUrl 仅支持 http/https 协议：" + trimmed));
        return uri;
    }

    private static String normalizeLoopbackHost(String rawHost, String rawUrl) {
        String host = Checks.isNotBlank(rawHost, () -> new IllegalArgumentException("readyUrl 缺少主机名：" + rawUrl))
            .toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        String checkedHost = host;
        Checks.isTrue(STRICT_LOOPBACK_HOSTS.contains(checkedHost),
            () -> new IllegalArgumentException("readyUrl 仅允许本机回环地址（127.0.0.1 / localhost / [::1]），已拒绝非回环地址：" + rawUrl));
        return checkedHost;
    }

    private static int resolveValidatedPort(URI uri, String scheme) {
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
        Checks.isTrue(port >= 1 && port <= 65535,
            () -> new IllegalArgumentException("readyUrl 端口超出有效范围（1-65535）：" + port));
        Checks.isTrue(!OsSandbox.protectedLocalPorts().contains(port),
            () -> new IllegalArgumentException("readyUrl 禁止探测 Pilot 受保护控制端口（" + port + "）"));
        return port;
    }

    private static void verifyLoopbackDns(String host) {
        try {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            Checks.isTrue(resolved.length > 0, () -> new IllegalArgumentException("readyUrl 主机无法解析为回环地址：" + host));
            for (InetAddress address : resolved) {
                Checks.isTrue(address.isLoopbackAddress(),
                    () -> new IllegalArgumentException("readyUrl 主机解析到非回环地址，已拒绝（防 SSRF）：" + host));
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("readyUrl 回环主机解析失败：" + host);
        }
    }

    static ValidatedReadyUrl resolveRuntimeReadyUrl(String rawReadyUrl, String portEnv, Integer resolvedPort) {
        if (rawReadyUrl == null) {
            return null;
        }
        String effective =
            resolvedPort != null ? applyPortPlaceholder(rawReadyUrl, portEnv, resolvedPort) : rawReadyUrl;
        Checks.isTrue(!hasPortPlaceholder(effective, portEnv),
            () -> new IllegalArgumentException("readyUrl 包含端口占位符，但未设置 port 或 autoPort=true"));
        return validateLoopbackReadyUrl(effective);
    }

    static Integer displayPortOf(Integer resolvedPort, ValidatedReadyUrl readyUrl, Integer readyPort) {
        return resolvedPort != null ? resolvedPort : (readyUrl != null ? Integer.valueOf(readyUrl.port()) : readyPort);
    }

    static String computeServiceUrl(ValidatedReadyUrl readyUrl, Integer port) {
        return readyUrl != null ? readyUrl.uri().toString() : (port == null ? "" : "http://127.0.0.1:" + port);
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
        String t = raw.strip();
        return ENV_NAME_PATTERN.matcher(t).matches() && CommandPolicy.unsafeEnv(t) == null
            && !CommandPolicy.isBlockedPrefixEnv(t) ? t : null;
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

    static void stopTaskAndWait(CommandTaskManager taskManager, String sessionId, String taskId, long stopWaitMs) {
        try {
            taskManager.stop(sessionId, taskId);
        } catch (RuntimeException e) {
            LOGGER.debug("停止受管服务任务 {} 时出现状态偏差：{}", taskId, e.getMessage());
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(stopWaitMs);
        while (System.nanoTime() < deadline) {
            try {
                CommandTaskManager.Task task = taskManager.get(sessionId, taskId);
                if (task == null || !CommandToolSupport.running(task) || !sleepBounded(25L)) {
                    break;
                }
            } catch (RuntimeException e) {
                LOGGER.debug("等待服务停止时读取任务 {} 失败：{}", taskId, e.getMessage());
                break;
            }
        }
    }

    @Override
    public void close() {
        httpClient.close();
    }
}
