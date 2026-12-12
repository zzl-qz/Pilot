package com.pilot.core.mcp;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLSession;

import com.pilot.core.http.BoundedHttp;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 远程 MCP Streamable HTTP 传输层（支持 JSON 与 SSE 流式响应、Mcp-Session-Id 与断线重初始化）。
 *
 * <p>安全边界：不跟随重定向（防跨站或降级泄露 Authorization 头）、强制响应体积上限、
 * 异常消息永不输出请求头明文。
 */
final class McpHttpTransport implements AutoCloseable {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    private static final Set<String> RESTRICTED_HEADERS =
        Set.of("host", "content-length", "transfer-encoding", "connection", "upgrade", "http2-settings", "te");

    private final String name;
    private final McpServerConfig config;
    private final URI baseUri;
    private final ObjectMapper mapper;
    private final Runnable onToolsListChanged;
    private final HttpClient http;
    private final McpOAuthTokenProvider oauthProvider;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong requestIds = new AtomicLong();

    private volatile boolean connected;
    private volatile String sessionId;
    private volatile String lastEventId;

    McpHttpTransport(String name, McpServerConfig config, ObjectMapper mapper, Runnable onToolsListChanged) {
        String invalid = McpServerConfig.validateRemoteUrl(config.url());
        Checks.isTrue(invalid == null, () -> new McpException(invalid));
        this.name = name;
        this.config = config;
        this.baseUri = URI.create(config.url());
        this.mapper = mapper;
        this.onToolsListChanged = onToolsListChanged == null ? () -> {
        } : onToolsListChanged;
        this.http =
            HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
        this.oauthProvider = config.oauth() != null && config.oauth().configured()
            ? new McpOAuthTokenProvider(config.oauth(), this.http, mapper) : null;
    }

    boolean running() {
        return !closed.get() && connected;
    }

    void start(long initializeId, Map<String, Object> initParams, long deadline) {
        Checks.isTrue(!closed.get() && !connected, () -> new McpException("MCP 客户端不能重复启动"));
        try {
            postStreamable(initializeId, "initialize", initParams, deadline, new AtomicBoolean(), true);
            sendNotification("notifications/initialized", deadline);
            connected = true;
        } catch (ExpiredSessionException expired) {
            initializeExpiredSession(requestIds.incrementAndGet(), initParams, deadline, expired.sessionId);
            connected = true;
        } catch (McpException e) {
            close();
            throw e;
        }
    }

    JsonNode request(long id, String method, Map<String, Object> params, long deadline, AtomicBoolean dispatched) {
        Checks.isTrue(!closed.get(), () -> new McpException("MCP 服务器 " + name + " 已关闭"));
        try {
            return postStreamable(id, method, params, deadline, dispatched, true);
        } catch (ExpiredSessionException expired) {
            initializeExpiredSession(requestIds.incrementAndGet(), initializeParams(), deadline, expired.sessionId);
            return postStreamable(id, method, params, deadline, dispatched, false);
        }
    }

    private synchronized void initializeExpiredSession(long id, Map<String, Object> params, long deadline,
        String failedSessionId) {
        String current = sessionId;
        if (current != null && !current.isBlank() && !current.equals(failedSessionId)) {
            return;
        }
        sessionId = null;
        postStreamable(id, "initialize", params, deadline, new AtomicBoolean(), false);
        sendNotification("notifications/initialized", deadline);
    }

    private static Map<String, Object> initializeParams() {
        return McpAppResource.initializeParams(McpClient.PROTOCOL_VERSION);
    }

    private record RetryState(boolean expiredSession, boolean unauthorized, String overrideToken) {
    }

    private JsonNode postStreamable(long id, String method, Map<String, Object> params, long deadline,
        AtomicBoolean dispatched, boolean retryExpiredSession) {
        return postStreamable(id, method, params, deadline, dispatched,
            new RetryState(retryExpiredSession, true, null));
    }

    private JsonNode postStreamable(long id, String method, Map<String, Object> params, long deadline,
        AtomicBoolean dispatched, RetryState retry) {
        byte[] payload = encodeRequest(id, method, params);
        PreparedRequest prepared = buildJsonRpcPost(payload, deadline, true, retry.overrideToken());
        dispatched.set(true);
        HttpResponse<InputStream> response = send(prepared.request(), method);
        boolean refreshUnauthorized = false;
        try (InputStream body = response.body()) {
            int code = response.statusCode();
            if (code == 401 && retry.unauthorized() && prepared.oauthToken() != null) {
                refreshUnauthorized = true;
            } else {
                return consumeStreamableResponse(response, body, id, deadline, prepared.sentSessionId(),
                    retry.expiredSession());
            }
        } catch (IOException e) {
            throw new McpException("读取远程 MCP 响应失败：" + e.getMessage());
        }
        if (refreshUnauthorized) {
            String refreshed = oauthProvider.refreshBearerToken(prepared.oauthToken());
            return postStreamable(id, method, params, deadline, dispatched,
                new RetryState(retry.expiredSession(), false, refreshed));
        }
        throw new McpException("读取远程 MCP 响应失败");
    }

    private JsonNode consumeStreamableResponse(HttpResponse<InputStream> response, InputStream body, long id,
        long deadline, String sentSessionId, boolean retryExpiredSession) throws IOException {
        int code = response.statusCode();
        Checks.isTrue(!(code == 404 && retryExpiredSession && sentSessionId != null && !sentSessionId.isBlank()),
            () -> new ExpiredSessionException(sentSessionId));
        response.headers().firstValue("Mcp-Session-Id").filter(v -> !v.isBlank()).ifPresent(v -> sessionId = v.strip());
        Checks.isTrue(!(code >= 300 && code < 400), () -> {
            String location = response.headers().firstValue("Location").orElse("");
            return new McpException("远程 MCP 服务器返回重定向（HTTP " + code + (location.isBlank() ? "" : " -> " + location)
                + "），为避免泄露认证头已停止跟随，请填写最终地址");
        });
        Checks.isTrue(code >= 200 && code < 300, () -> {
            String snippet = readErrorSnippet(body);
            return new McpException(
                "远程 MCP 服务器 " + name + " 返回 HTTP " + code + (snippet.isBlank() ? "" : "：" + snippet));
        });
        String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
        if (contentType.contains("text/event-stream")) {
            return readSseResponse(body, id, deadline);
        }
        byte[] bytes = readBounded(body, McpJson.MAX_FRAME_BYTES);
        return extractRpcResult(bytes, id);
    }

    private void sendNotification(String method, long deadline) {
        sendNotification(method, deadline, true, null);
    }

    private void sendNotification(String method, long deadline, boolean retryUnauthorized, String overrideToken) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("method", method);
        PreparedRequest prepared = buildJsonRpcPost(encodeRaw(message), deadline, false, overrideToken);
        HttpResponse<InputStream> response = send(prepared.request(), method);
        boolean refreshUnauthorized = false;
        try (InputStream body = response.body()) {
            int code = response.statusCode();
            if (code == 401 && retryUnauthorized && prepared.oauthToken() != null) {
                refreshUnauthorized = true;
            } else {
                Checks.isTrue(code >= 200 && code < 300, () -> {
                    String snippet = readErrorSnippet(body);
                    return new McpException(
                        "远程 MCP 通知 " + method + " 失败（HTTP " + code + (snippet.isBlank() ? "" : "：" + snippet) + "）");
                });
            }
        } catch (IOException e) {
            if (!refreshUnauthorized) {
                throw new McpException("关闭远程 MCP 通知响应失败：" + e.getMessage());
            }
        }
        if (refreshUnauthorized) {
            String refreshed = oauthProvider.refreshBearerToken(prepared.oauthToken());
            sendNotification(method, deadline, false, refreshed);
        }
    }

    private JsonNode readSseResponse(InputStream body, long requestId, long deadline) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            StringBuilder data = new StringBuilder();
            long totalBytes = 0;
            String line;
            while ((line = BoundedHttp.readLine(reader, BoundedHttp.SSE_LINE_CHARS)) != null) {
                Checks.isTrue(System.nanoTime() < deadline, () -> new McpException("远程 MCP 流式响应读取超时"));
                totalBytes += line.length() + 1L;
                Checks.isTrue(totalBytes <= McpJson.MAX_FRAME_BYTES, () -> new McpException("远程 MCP 流式响应超过大小上限"));
                if (line.isEmpty()) {
                    JsonNode matched = tryConsumeSseBlock(data.toString(), requestId);
                    data.setLength(0);
                    if (matched != null) {
                        return matched;
                    }
                    continue;
                }
                if (line.startsWith("id:")) {
                    String idValue = line.substring("id:".length()).strip();
                    if (!idValue.isEmpty() && !idValue.contains("\0")) {
                        lastEventId = idValue;
                    }
                    continue;
                }
                if (line.startsWith("data:")) {
                    if (data.length() > 0) {
                        data.append('\n');
                    }
                    String piece = line.substring("data:".length());
                    if (piece.startsWith(" ")) {
                        piece = piece.substring(1);
                    }
                    data.append(piece);
                }
            }
            if (data.length() > 0) {
                JsonNode matched = tryConsumeSseBlock(data.toString(), requestId);
                if (matched != null) {
                    return matched;
                }
            }
        }
        throw new McpException("远程 MCP 流式响应提前结束，未收到请求 " + requestId + " 的返回结果");
    }

    private JsonNode tryConsumeSseBlock(String block, long requestId) {
        if (block == null || block.isBlank()) {
            return null;
        }
        JsonNode node = McpJson.parse(block.getBytes(StandardCharsets.UTF_8));
        if (node == null || node.isMissingNode()) {
            return null;
        }
        if ("notifications/tools/list_changed".equals(node.path("method").asString("")) && !node.has("id")) {
            onToolsListChanged.run();
            return null;
        }
        if (node.has("method") && node.has("id")) {
            answerServerRequestAsync(node);
            return null;
        }
        if (!node.has("method") && node.has("id") && node.path("id").asLong(-1) == requestId) {
            return validateAndUnwrap(node);
        }
        return null;
    }

    /** 异步应答远端服务器经 SSE 主动发起的 JSON-RPC 请求（如 ping），避免远端挂起等待。 */
    private void answerServerRequestAsync(JsonNode request) {
        if (closed.get()) {
            return;
        }
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("jsonrpc", "2.0");
        reply.put("id", mapper.convertValue(request.path("id"), Object.class));
        if ("ping".equals(request.path("method").asString(""))) {
            reply.put("result", Map.of());
        } else {
            reply.put("error", Map.of("code", -32601, "message", "Pilot 不支持该方法"));
        }
        Thread.ofVirtual().name("pilot-mcp-http-reply-" + name).start(() -> {
            if (closed.get()) {
                return;
            }
            try {
                byte[] payload = encodeRaw(reply);
                HttpRequest.Builder req = baseRequest(baseUri, Duration.ofSeconds(10))
                    .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", McpClient.PROTOCOL_VERSION)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
                String sid = sessionId;
                if (sid != null && !sid.isBlank()) {
                    req.header("Mcp-Session-Id", sid);
                }
                try (var ignored =
                    BoundedHttp.open(http, req.build(), Duration.ofSeconds(10), BoundedHttp.ERROR_BYTES)) {
                    // 仅需把应答投递给服务端
                }
            } catch (IOException | InterruptedException | RuntimeException ignored) {
                if (ignored instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        });
    }

    private JsonNode extractRpcResult(byte[] bytes, long requestId) {
        Checks.isTrue(bytes.length > 0, () -> new McpException("远程 MCP 服务器返回空响应"));
        JsonNode parsed = McpJson.parse(bytes);
        Checks.isTrue(parsed != null && !parsed.isMissingNode(),
            () -> new McpException("远程 MCP 服务器返回的响应不是合法 JSON-RPC"));
        if (parsed.isArray()) {
            for (JsonNode item : parsed) {
                if (!item.has("method") && item.has("id") && item.path("id").asLong(-1) == requestId) {
                    return validateAndUnwrap(item);
                }
            }
            throw new McpException("远程 MCP 批量响应中未包含请求 " + requestId + " 的结果");
        }
        return validateAndUnwrap(parsed);
    }

    private JsonNode validateAndUnwrap(JsonNode node) {
        Checks
            .isTrue(
                !(!"2.0".equals(node.path("jsonrpc").asString("")) || node.has("result") == node.has("error")
                    || node.has("result") && !node.path("result").isObject()
                    || node.has("error") && !node.path("error").isObject()),
                () -> new McpException("MCP 响应结构无效，不能确认调用结果"));
        JsonNode error = node.path("error");
        Checks.isTrue(error.isMissingNode() || error.isNull(),
            () -> new McpException(error.path("message").asString("MCP 服务器返回错误")
                + (error.has("code") ? "（code " + error.path("code").asInt() + "）" : "")));
        return node.path("result");
    }

    private HttpResponse<InputStream> send(HttpRequest request, String method) {
        try {
            Duration idleTimeout = request.timeout().orElse(Duration.ofSeconds(30));
            return boundedSend(request, idleTimeout, McpJson.MAX_FRAME_BYTES);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new McpException("远程 MCP 服务器 " + name + " 调用超时（" + method + "）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException("远程 MCP 调用被中断");
        } catch (IOException e) {
            throw new McpException("无法连接远程 MCP 服务器 " + name + "：" + e.getMessage());
        }
    }

    private HttpResponse<InputStream> boundedSend(HttpRequest request, Duration idleTimeout, int maxBytes)
        throws IOException, InterruptedException {
        BoundedHttp.Exchange exchange = BoundedHttp.open(http, request, idleTimeout, maxBytes);
        InputStream body = new FilterInputStream(exchange.body()) {
            @Override
            public void close() throws IOException {
                exchange.close();
            }
        };
        return new HttpResponse<>() {
            @Override
            public int statusCode() {
                return exchange.statusCode();
            }

            @Override
            public HttpRequest request() {
                return request;
            }

            @Override
            public Optional<HttpResponse<InputStream>> previousResponse() {
                return Optional.empty();
            }

            @Override
            public HttpHeaders headers() {
                return exchange.headers();
            }

            @Override
            public InputStream body() {
                return body;
            }

            @Override
            public Optional<SSLSession> sslSession() {
                return Optional.empty();
            }

            @Override
            public URI uri() {
                return request.uri();
            }

            @Override
            public HttpClient.Version version() {
                return HttpClient.Version.HTTP_1_1;
            }
        };
    }

    private PreparedRequest buildJsonRpcPost(byte[] payload, long deadline, boolean includeEventId,
        String overrideBearerToken) {
        HttpRequest.Builder req = baseRequest(baseUri, remainingDuration(deadline), false)
            .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", McpClient.PROTOCOL_VERSION)
            .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        String oauthUsed = null;
        if (overrideBearerToken != null) {
            req.header("Authorization", "Bearer " + overrideBearerToken);
            oauthUsed = overrideBearerToken;
        } else if (!hasConfiguredAuthorization() && oauthProvider != null) {
            oauthUsed = oauthProvider.bearerToken();
            req.header("Authorization", "Bearer " + oauthUsed);
        }
        String sentSessionId = sessionId;
        if (sentSessionId != null && !sentSessionId.isBlank()) {
            req.header("Mcp-Session-Id", sentSessionId);
        }
        if (includeEventId) {
            String sentEventId = lastEventId;
            if (sentEventId != null && !sentEventId.isBlank()) {
                req.header("Last-Event-ID", sentEventId);
            }
        }
        return new PreparedRequest(req.build(), sentSessionId, oauthUsed);
    }

    private boolean hasConfiguredAuthorization() {
        for (Map.Entry<String, String> entry : config.headers().entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().strip();
            if ("authorization".equalsIgnoreCase(key) && entry.getValue() != null) {
                return true;
            }
        }
        return false;
    }

    private HttpRequest.Builder baseRequest(URI target, Duration timeout) {
        return baseRequest(target, timeout, true);
    }

    private HttpRequest.Builder baseRequest(URI target, Duration timeout, boolean attachOAuth) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(target);
        if (timeout != null) {
            builder.timeout(timeout);
        }
        boolean hasAuthorization = false;
        for (Map.Entry<String, String> entry : config.headers().entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().strip();
            String value = entry.getValue();
            if (key.isEmpty() || value == null || RESTRICTED_HEADERS.contains(key.toLowerCase(Locale.ROOT))) {
                continue;
            }
            if ("authorization".equalsIgnoreCase(key)) {
                hasAuthorization = true;
            }
            builder.header(key, value);
        }
        if (attachOAuth && !hasAuthorization && oauthProvider != null) {
            builder.header("Authorization", "Bearer " + oauthProvider.bearerToken());
        }
        return builder;
    }

    private record PreparedRequest(HttpRequest request, String sentSessionId, String oauthToken) {
    }

    private byte[] encodeRequest(long id, String method, Map<String, Object> params) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("method", method);
        message.put("params", params == null ? Map.of() : params);
        return encodeRaw(message);
    }

    private byte[] encodeRaw(Map<String, Object> message) {
        byte[] bytes = mapper.writeValueAsString(message).getBytes(StandardCharsets.UTF_8);
        Checks.isTrue(bytes.length <= McpJson.MAX_FRAME_BYTES, () -> new McpException("MCP 请求超过大小上限，尚未发送"));
        return bytes;
    }

    private static byte[] readBounded(InputStream stream, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = stream.read(buf)) != -1) {
            total += n;
            Checks.isTrue(total <= maxBytes, () -> new McpException("远程 MCP 响应超过大小上限（" + maxBytes + " 字节）"));
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String readErrorSnippet(InputStream stream) {
        try {
            byte[] buf = stream.readNBytes(512);
            return new String(buf, StandardCharsets.UTF_8).replaceAll("\\s+", " ").strip();
        } catch (IOException e) {
            return "";
        }
    }

    private static Duration remainingDuration(long deadline) {
        return Duration.ofNanos(Math.max(1L, deadline - System.nanoTime()));
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        connected = false;
        String sid = sessionId;
        sessionId = null;
        if (sid != null && !sid.isBlank()) {
            try {
                HttpRequest deleteReq =
                    baseRequest(baseUri, Duration.ofSeconds(3)).header("Mcp-Session-Id", sid).DELETE().build();
                try (var ignored = BoundedHttp.open(http, deleteReq, Duration.ofSeconds(3), BoundedHttp.ERROR_BYTES)) {
                    // 仅需完成受限 DELETE 通知，响应体直接丢弃关闭
                }
            } catch (IOException | InterruptedException | RuntimeException ignored) {
                if (ignored instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        http.close();
    }

    private static final class ExpiredSessionException extends RuntimeException {
        private final String sessionId;

        private ExpiredSessionException(String sessionId) {
            this.sessionId = sessionId;
        }
    }
}
