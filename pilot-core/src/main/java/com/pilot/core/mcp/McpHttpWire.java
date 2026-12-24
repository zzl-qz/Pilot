package com.pilot.core.mcp;

import com.pilot.core.http.BoundedHttp;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLSession;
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
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 远程 MCP Streamable HTTP 编解码与受限帧读取工具：负责 JSON-RPC 编解码、SSE 流解析与受限 HTTP 响应包装
 */
final class McpHttpWire {

    private McpHttpWire() {
    }

    // 把单次 JSON-RPC 2.0 请求编码成 UTF-8 字节数组
    static byte[] encodeRequest(ObjectMapper mapper, long id, String method, Map<String, Object> params) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("method", method);
        message.put("params", params == null ? Map.of() : params);
        return encodeRaw(mapper, message);
    }

    // 序列化 JSON 报文并在发送前卡住 8 MiB 上限
    static byte[] encodeRaw(ObjectMapper mapper, Map<String, Object> message) {
        byte[] bytes = mapper.writeValueAsString(message).getBytes(StandardCharsets.UTF_8);
        Checks.isTrue(bytes.length <= McpJson.MAX_FRAME_BYTES, () -> new McpException("MCP 请求超过大小上限，尚未发送"));
        return bytes;
    }

    /**
     * 读取并解析 SSE 事件流，直至匹配到目标 {@code requestId} 的 JSON-RPC 响应
     */
    static JsonNode readSseResponse(InputStream body, long requestId, long deadline, Consumer<String> onEventId,
            Runnable onToolsListChanged, Consumer<JsonNode> onServerRequest) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            return readSseLoop(reader, requestId, deadline, onEventId, onToolsListChanged, onServerRequest);
        }
    }

    // 逐行读 SSE 流，同时检查总截止时间与总字节上限，流结束前再冲刷最后一块缓冲
    private static JsonNode readSseLoop(BufferedReader reader, long requestId, long deadline, Consumer<String> onEventId,
            Runnable onToolsListChanged, Consumer<JsonNode> onServerRequest) throws IOException {
        StringBuilder data = new StringBuilder();
        long totalBytes = 0;
        String line;

        // 按受限行长逐行推进，空行触发事件块结算，命中目标 requestId 立刻返回
        while ((line = BoundedHttp.readLine(reader, BoundedHttp.SSE_LINE_CHARS)) != null) {
            Checks.isTrue(System.nanoTime() < deadline, () -> new McpException("远程 MCP 流式响应读取超时"));
            totalBytes += line.length() + 1L;
            Checks.isTrue(totalBytes <= McpJson.MAX_FRAME_BYTES, () -> new McpException("远程 MCP 流式响应超过大小上限"));
            JsonNode matched = processSseLine(line, data, requestId, onEventId, onToolsListChanged, onServerRequest);
            if (matched != null) return matched;
        }

        // 兼容末尾不带空行就直接 EOF 的服务端
        JsonNode trailing = flushSseBlock(data, requestId, onToolsListChanged, onServerRequest);
        if (trailing != null) return trailing;
        throw new McpException("远程 MCP 流式响应提前结束，未收到请求 " + requestId + " 的返回结果");
    }

    // 解析单行 SSE：空行结算、id: 记录事件号、data: 拼进当前事件正文
    private static JsonNode processSseLine(String line, StringBuilder data, long requestId, Consumer<String> onEventId,
            Runnable onToolsListChanged, Consumer<JsonNode> onServerRequest) {
        if (line.isEmpty()) return flushSseBlock(data, requestId, onToolsListChanged, onServerRequest);
        if (line.startsWith("id:")) {
            String idValue = line.substring("id:".length()).strip();
            if (!idValue.isEmpty() && !idValue.contains("\0")) onEventId.accept(idValue);
            return null;
        }
        if (!line.startsWith("data:")) return null;
        if (!data.isEmpty()) data.append('\n');
        String piece = line.substring("data:".length());
        data.append(piece.startsWith(" ") ? piece.substring(1) : piece);
        return null;
    }

    // 把攒好的一整块 data 文本取出并清空缓冲，交给 JSON-RPC 分发逻辑
    private static JsonNode flushSseBlock(StringBuilder data, long requestId, Runnable onToolsListChanged,
            Consumer<JsonNode> onServerRequest) {
        if (data.isEmpty()) return null;
        String payload = data.toString();
        data.setLength(0);
        return tryConsumeSseBlock(payload, requestId, onToolsListChanged, onServerRequest);
    }

    // 解包普通 HTTP JSON 响应，兼容单个对象和 JSON-RPC 批量数组
    static JsonNode extractRpcResult(byte[] bytes, long requestId) {
        Checks.isTrue(bytes.length > 0, () -> new McpException("远程 MCP 服务器返回空响应"));
        JsonNode parsed = McpJson.parse(bytes);
        Checks.isTrue(parsed != null && !parsed.isMissingNode(),
                () -> new McpException("远程 MCP 服务器返回的响应不是合法 JSON-RPC"));
        if (!parsed.isArray()) return validateAndUnwrap(parsed);
        for (JsonNode item : parsed) {
            if (!item.has("method") && item.has("id") && item.path("id").asLong(-1) == requestId) {
                return validateAndUnwrap(item);
            }
        }
        throw new McpException("远程 MCP 批量响应中未包含请求 " + requestId + " 的结果");
    }

    // 校验 JSON-RPC 2.0 响应结构（result 与 error 必须二选一），有 error 则抛异常，否则返回 result
    static JsonNode validateAndUnwrap(JsonNode node) {
        boolean valid = "2.0".equals(node.path("jsonrpc").asString(""))
                && node.has("result") != node.has("error")
                && (!node.has("result") || node.path("result").isObject())
                && (!node.has("error") || node.path("error").isObject());
        Checks.isTrue(valid, () -> new McpException("MCP 响应结构无效，不能确认调用结果"));
        JsonNode error = node.path("error");
        Checks.isTrue(error.isMissingNode() || error.isNull(),
                () -> new McpException(error.path("message").asString("MCP 服务器返回错误")
                        + (error.has("code") ? "（code " + error.path("code").asInt() + "）" : "")));
        return node.path("result");
    }

    // 通过 BoundedHttp 发送请求并包装响应流，关流时自动联动关闭底层交换句柄
    static HttpResponse<InputStream> boundedSend(HttpClient http, HttpRequest request, Duration idleTimeout,
            int maxBytes) throws IOException, InterruptedException {
        BoundedHttp.Exchange exchange = BoundedHttp.open(http, request, idleTimeout, maxBytes);
        InputStream body = new FilterInputStream(exchange.body()) {
            @Override
            public void close() throws IOException {
                exchange.close();
            }
        };
        return new BoundedHttpResponse(request, exchange, body);
    }

    // 带字节硬上限读完响应流，超限立刻抛错防止 OOM
    static byte[] readBounded(InputStream stream, int maxBytes) throws IOException {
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

    // 最多截前 512 字节错误响应拼进报错提示，折叠换行避免刷屏
    static String readErrorSnippet(InputStream stream) {
        try {
            byte[] buf = stream.readNBytes(512);
            return new String(buf, StandardCharsets.UTF_8).replaceAll("\\s+", " ").strip();
        } catch (IOException e) {
            return "";
        }
    }

    static Duration remainingDuration(long deadline) {
        return Duration.ofNanos(Math.max(1L, deadline - System.nanoTime()));
    }

    // 消费单个 SSE 事件块：区分服务端工具变更通知、服务端主动请求和匹配目标 id 的最终响应
    private static JsonNode tryConsumeSseBlock(String block, long requestId, Runnable onToolsListChanged,
            Consumer<JsonNode> onServerRequest) {
        if (block == null || block.isBlank()) {
            return null;
        }
        JsonNode node = McpJson.parse(block.getBytes(StandardCharsets.UTF_8));
        if (node == null || node.isMissingNode()) {
            return null;
        }

        // 先处理服务端推送的通知和反向请求（比如 ping），这些不会结束当前等待
        if ("notifications/tools/list_changed".equals(node.path("method").asString("")) && !node.has("id")) {
            onToolsListChanged.run();
            return null;
        }
        if (node.has("method") && node.has("id")) {
            onServerRequest.accept(node);
            return null;
        }

        // 无 method 且 id 对得上，就是我们要等的那条 JSON-RPC 返回
        if (!node.has("method") && node.has("id") && node.path("id").asLong(-1) == requestId) {
            return validateAndUnwrap(node);
        }
        return null;
    }

    private static class BoundedHttpResponse implements HttpResponse<InputStream> {

        private final HttpRequest request; // 原始请求对象
        private final BoundedHttp.Exchange exchange; // 受限连接交换句柄
        private final InputStream body; // 联动关闭 exchange 的响应体流

        private BoundedHttpResponse(HttpRequest request, BoundedHttp.Exchange exchange, InputStream body) {
            this.request = request;
            this.exchange = exchange;
            this.body = body;
        }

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
    }
}
