package com.pilot.core.mcp;

import com.pilot.core.http.BoundedHttp;
import com.pilot.kit.util.Checks;
import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 远程 MCP Streamable HTTP 传输层（支持 JSON 与 SSE 流式响应、Mcp-Session-Id、OAuth 401 刷新与断线重初始化）
 * <p>
 * 安全边界：不跟随重定向（防跨站或降级泄露 Authorization 头）、强制响应体积上限、异常消息永不输出请求头明文；
 * 报文编解码与 SSE 流解析委托给 {@link McpHttpWire}。
 */
class McpHttpTransport implements AutoCloseable {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15); // HTTP 建连超时
    private static final Set<String> RESTRICTED_HEADERS =
            Set.of("host", "content-length", "transfer-encoding", "connection", "upgrade", "http2-settings", "te"); // 禁止透传的受限请求头

    private final String name; // 服务器名
    private final McpServerConfig config; // 服务器配置
    private final URI baseUri; // 远程 MCP 端点地址
    private final ObjectMapper mapper; // JSON 序列化器
    private final Runnable onToolsListChanged; // 工具清单变更通知回调
    private final HttpClient http; // 禁止重定向的 HTTP 客户端
    private final McpOAuthTokenProvider oauthProvider; // 可选 OAuth 令牌提供器
    private final AtomicBoolean closed = new AtomicBoolean(); // 关闭标记
    private final AtomicLong requestIds = new AtomicLong(); // 重连初始化专用请求 ID 计数器

    private volatile boolean connected; // 是否已完成初始化握手
    private volatile String sessionId; // 当前远端会话 ID（Mcp-Session-Id）
    private volatile String lastEventId; // 最近收到的 SSE 事件 ID（Last-Event-ID）

    // 初始化远程 HTTP 传输：先校验 URL 安全策略，再创建禁重定向 HttpClient 与可选 OAuth 提供器
    McpHttpTransport(String name, McpServerConfig config, ObjectMapper mapper, Runnable onToolsListChanged) {
        String invalid = McpServerConfig.validateRemoteUrl(config.url());
        Checks.isTrue(invalid == null, () -> new McpException(invalid));
        this.name = name;
        this.config = config;
        this.baseUri = URI.create(config.url());
        this.mapper = mapper;
        this.onToolsListChanged = onToolsListChanged == null ? () -> {
        } : onToolsListChanged;

        // 强制关闭自动重定向，防止跨域名跳转时把 Authorization 认证头漏给第三方
        this.http = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.oauthProvider = config.oauth() != null && config.oauth().configured()
                ? new McpOAuthTokenProvider(config.oauth(), this.http, mapper) : null;
    }

    boolean running() {
        return !closed.get() && connected;
    }

    // 完成远程 initialize + notifications/initialized 握手，遇到旧会话 404 时清会话重初始化一次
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

    // 发送一次 JSON-RPC 请求；若远端因会话过期回 404，则重新握手后再补发一次
    JsonNode request(long id, String method, Map<String, Object> params, long deadline, AtomicBoolean dispatched) {
        Checks.isTrue(!closed.get(), () -> new McpException("MCP 服务器 " + name + " 已关闭"));
        try {
            return postStreamable(id, method, params, deadline, dispatched, true);
        } catch (ExpiredSessionException expired) {
            initializeExpiredSession(requestIds.incrementAndGet(), initializeParams(), deadline, expired.sessionId);
            return postStreamable(id, method, params, deadline, dispatched, false);
        }
    }

    // 幂等关闭传输：尽力发一个 DELETE 通知远端释放会话，再关掉底层 HttpClient
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        connected = false;
        String sid = sessionId;
        sessionId = null;
        sendSessionDelete(sid);
        http.close();
    }

    // 尽力向远端发 DELETE 回收 Mcp-Session-Id，网络不通直接吞掉不卡住退出流程
    private void sendSessionDelete(String sid) {
        if (sid == null || sid.isBlank()) return;
        HttpRequest deleteReq = baseRequest(baseUri, Duration.ofSeconds(3))
                .header("Mcp-Session-Id", sid)
                .DELETE()
                .build();
        try (var ignored = BoundedHttp.open(http, deleteReq, Duration.ofSeconds(3), BoundedHttp.ERROR_BYTES)) {
            // 仅需完成受限 DELETE 通知，响应体直接丢弃关闭
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException ignored) {
            // 关闭通知尽力即可，忽略网络与关闭期异常
        }
    }

    // 串行重初始化已过期的远端会话，双重检查避免多线程同时重复握手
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

    private JsonNode postStreamable(long id, String method, Map<String, Object> params, long deadline,
            AtomicBoolean dispatched, boolean retryExpiredSession) {
        return postStreamable(id, method, params, deadline, dispatched,
                new RetryState(retryExpiredSession, true, null));
    }

    // 发出 Streamable HTTP POST：收到 401 时先关闭旧响应流，再刷新 OAuth 令牌重试一次
    private JsonNode postStreamable(long id, String method, Map<String, Object> params, long deadline,
            AtomicBoolean dispatched, RetryState retry) {
        byte[] payload = McpHttpWire.encodeRequest(mapper, id, method, params);
        PreparedRequest prepared = buildJsonRpcPost(payload, deadline, true, retry.getOverrideToken());
        dispatched.set(true);
        HttpResponse<InputStream> response = send(prepared.getRequest(), method);

        // 先在 try-with-resources 里读取或判定 401，确保旧流关干净后再发起令牌刷新重试
        boolean refreshUnauthorized = false;
        try (InputStream body = response.body()) {
            int code = response.statusCode();
            if (code == 401 && retry.isUnauthorized() && prepared.getOauthToken() != null) {
                refreshUnauthorized = true;
            } else {
                return consumeStreamableResponse(response, body, id, deadline, prepared.getSentSessionId(),
                        retry.isExpiredSession());
            }
        } catch (IOException e) {
            throw new McpException("读取远程 MCP 响应失败：" + e.getMessage());
        }
        if (refreshUnauthorized) {
            String refreshed = oauthProvider.refreshBearerToken(prepared.getOauthToken());
            return postStreamable(id, method, params, deadline, dispatched,
                    new RetryState(retry.isExpiredSession(), false, refreshed));
        }
        throw new McpException("读取远程 MCP 响应失败");
    }

    // 处理 HTTP 响应：更新会话 ID、拦截重定向与非 2xx 错误，再按 Content-Type 走 SSE 或普通 JSON 解包
    private JsonNode consumeStreamableResponse(HttpResponse<InputStream> response, InputStream body, long id,
            long deadline, String sentSessionId, boolean retryExpiredSession) throws IOException {
        // 带了旧 sessionId 却回 404，按 MCP 规范视为会话过期，交给外层重初始化
        int code = response.statusCode();
        Checks.isTrue(!(code == 404 && retryExpiredSession && sentSessionId != null && !sentSessionId.isBlank()),
                () -> new ExpiredSessionException(sentSessionId));
        response.headers().firstValue("Mcp-Session-Id").filter(v -> !v.isBlank()).ifPresent(v -> sessionId = v.strip());

        // 明确拦住 3xx 重定向与其它错误状态码
        Checks.isTrue(!(code >= 300 && code < 400), () -> {
            String location = response.headers().firstValue("Location").orElse("");
            return new McpException("远程 MCP 服务器返回重定向（HTTP " + code + (location.isBlank() ? "" : " -> " + location)
                    + "），为避免泄露认证头已停止跟随，请填写最终地址");
        });
        Checks.isTrue(code >= 200 && code < 300, () -> {
            String snippet = McpHttpWire.readErrorSnippet(body);
            return new McpException(
                    "远程 MCP 服务器 " + name + " 返回 HTTP " + code + (snippet.isBlank() ? "" : "：" + snippet));
        });

        // SSE 流逐块监听直到收到对应 id，普通 JSON 按 8 MiB 上限一次性读完解包
        String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
        if (contentType.contains("text/event-stream")) {
            return McpHttpWire.readSseResponse(body, id, deadline, eventId -> lastEventId = eventId,
                    onToolsListChanged, this::answerServerRequestAsync);
        }
        byte[] bytes = McpHttpWire.readBounded(body, McpJson.MAX_FRAME_BYTES);
        return McpHttpWire.extractRpcResult(bytes, id);
    }

    private void sendNotification(String method, long deadline) {
        sendNotification(method, deadline, true, null);
    }

    // 发送无 id 的 JSON-RPC 通知（如 notifications/initialized），同样支持 401 刷新令牌重试一次
    private void sendNotification(String method, long deadline, boolean retryUnauthorized, String overrideToken) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("method", method);
        PreparedRequest prepared = buildJsonRpcPost(McpHttpWire.encodeRaw(mapper, message), deadline, false,
                overrideToken);
        HttpResponse<InputStream> response = send(prepared.getRequest(), method);

        // 遇到 401 先放行退出 try-with-resources，关掉旧连接后再用新令牌重试
        boolean refreshUnauthorized = false;
        try (InputStream body = response.body()) {
            int code = response.statusCode();
            if (code == 401 && retryUnauthorized && prepared.getOauthToken() != null) {
                refreshUnauthorized = true;
            } else {
                Checks.isTrue(code >= 200 && code < 300, () -> {
                    String snippet = McpHttpWire.readErrorSnippet(body);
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
            String refreshed = oauthProvider.refreshBearerToken(prepared.getOauthToken());
            sendNotification(method, deadline, false, refreshed);
        }
    }

    // 异步应答远端服务器经 SSE 主动发起的 JSON-RPC 请求（如 ping），避免远端挂起等待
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
                byte[] payload = McpHttpWire.encodeRaw(mapper, reply);
                HttpRequest.Builder req = baseRequest(baseUri, Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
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

    // 发送受限 HTTP 请求，把超时、中断和 IO 异常统一翻译成可读的 McpException
    private HttpResponse<InputStream> send(HttpRequest request, String method) {
        try {
            Duration idleTimeout = request.timeout().orElse(Duration.ofSeconds(30));
            return McpHttpWire.boundedSend(http, request, idleTimeout, McpJson.MAX_FRAME_BYTES);
        } catch (HttpTimeoutException e) {
            throw new McpException("远程 MCP 服务器 " + name + " 调用超时（" + method + "）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException("远程 MCP 调用被中断");
        } catch (IOException e) {
            throw new McpException("无法连接远程 MCP 服务器 " + name + "：" + e.getMessage());
        }
    }

    // 组装 MCP JSON-RPC POST 请求，按需挂上 OAuth Bearer、Mcp-Session-Id 和断线续传的 Last-Event-ID
    private PreparedRequest buildJsonRpcPost(byte[] payload, long deadline, boolean includeEventId,
            String overrideBearerToken) {
        HttpRequest.Builder req = baseRequest(baseUri, McpHttpWire.remainingDuration(deadline), false)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", McpClient.PROTOCOL_VERSION)
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload));

        // 优先使用 401 刷新拿到的新令牌；若用户没手写 Authorization 头则走 OAuth 自动取令牌
        String oauthUsed = null;
        if (overrideBearerToken != null) {
            req.header("Authorization", "Bearer " + overrideBearerToken);
            oauthUsed = overrideBearerToken;
        } else if (!hasConfiguredAuthorization() && oauthProvider != null) {
            oauthUsed = oauthProvider.bearerToken();
            req.header("Authorization", "Bearer " + oauthUsed);
        }

        // 附上当前会话 ID 与最近 SSE 事件 ID，便于远端关联上下文或续传
        String sentSessionId = sessionId;
        if (sentSessionId != null && !sentSessionId.isBlank()) {
            req.header("Mcp-Session-Id", sentSessionId);
        }
        String sentEventId = includeEventId ? lastEventId : null;
        if (sentEventId != null && !sentEventId.isBlank()) {
            req.header("Last-Event-ID", sentEventId);
        }
        return new PreparedRequest(req.build(), sentSessionId, oauthUsed);
    }

    // 检查用户是否在配置里手动填了 Authorization 请求头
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

    // 构造基础请求：注入自定义 header（跳过受限底层头），未手写 Authorization 时按需附加 OAuth 令牌
    private HttpRequest.Builder baseRequest(URI target, Duration timeout, boolean attachOAuth) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(target);
        if (timeout != null) {
            builder.timeout(timeout);
        }

        // 过滤掉 JDK HttpClient 禁止设置的底层传输头（如 Host、Content-Length）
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

    @Getter
    private static class RetryState {

        private final boolean expiredSession; // 404 时是否允许重初始化重试
        private final boolean unauthorized; // 401 时是否允许刷新 OAuth 令牌重试
        private final String overrideToken; // 刷新后覆盖使用的 Bearer 令牌

        private RetryState(boolean expiredSession, boolean unauthorized, String overrideToken) {
            this.expiredSession = expiredSession;
            this.unauthorized = unauthorized;
            this.overrideToken = overrideToken;
        }
    }

    @Getter
    private static class PreparedRequest {

        private final HttpRequest request; // 已构造好的 HTTP 请求
        private final String sentSessionId; // 本次请求携带的会话 ID
        private final String oauthToken; // 本次请求自动附带的 OAuth 令牌

        private PreparedRequest(HttpRequest request, String sentSessionId, String oauthToken) {
            this.request = request;
            this.sentSessionId = sentSessionId;
            this.oauthToken = oauthToken;
        }
    }

    private static class ExpiredSessionException extends RuntimeException {

        private final String sessionId; // 失效的远端会话 ID

        private ExpiredSessionException(String sessionId) {
            this.sessionId = sessionId;
        }
    }
}
