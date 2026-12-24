package com.pilot.server.ide.debug;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import com.pilot.kit.wire.Jsons;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * Node.js V8 Inspector (CDP) WebSocket 传输层：负责建连、分片消息重组、RPC 请求关联与连接关闭清理。
 */
@Slf4j
class NodeCdpTransport {

    private static final long CONNECT_TIMEOUT_SECONDS = 5L; // WebSocket 握手超时秒数
    private static final long CDP_TIMEOUT_SECONDS = 10L; // 单次 CDP RPC 响应超时秒数
    private static final long CLOSE_TIMEOUT_SECONDS = 1L; // 优雅关闭 WebSocket 等待秒数

    private final String debugId; // 归属调试会话 ID
    private final AtomicInteger cdpId = new AtomicInteger(); // 递增 CDP 请求编号
    private final AtomicBoolean closed = new AtomicBoolean(false); // 传输关闭标记
    private final ConcurrentHashMap<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>(); // 在途请求表
    private final BiConsumer<String, JsonNode> onEvent; // CDP 通知事件回调
    private final BiConsumer<String, Throwable> onDisconnected; // 对端断开或连接异常回调
    private volatile WebSocket webSocket; // 底层 JDK WebSocket 连接

    NodeCdpTransport(String debugId, BiConsumer<String, JsonNode> onEvent,
        BiConsumer<String, Throwable> onDisconnected) {
        this.debugId = debugId;
        this.onEvent = onEvent;
        this.onDisconnected = onDisconnected;
    }

    /** 建立到 Node Inspector 的 WebSocket 连接 */
    void connect(String wsUrl) throws Exception {
        HttpClient client = NodeCdpSupport.newInspectorHttpClient();
        this.webSocket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
            .buildAsync(URI.create(wsUrl), new CdpSocketListener()).get(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /** 发送 CDP RPC 命令并同步等待响应结果 */
    JsonNode send(String method, Map<String, Object> params) {
        WebSocket ws = webSocket;
        if (ws == null || closed.get()) {
            throw new IllegalStateException("Node Inspector WebSocket 未连接");
        }
        int id = cdpId.incrementAndGet();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        // 先让接收端能找到这次请求，再把命令发到连接上。
        pending.put(id, future);
        ws.sendText(Jsons.toJson(Map.of("id", id, "method", method, "params", params == null ? Map.of() : params)),
            true).whenComplete((ignored, err) -> {
                if (err != null) {
                    pending.remove(id);
                    future.completeExceptionally(err);
                }
            });
        try {
            // 发出消息只代表写入成功，实际命令结果还得等同一 ID 的回包。
            return future.get(CDP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            pending.remove(id);
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("CDP 调用失败 " + method + ": " + e.getMessage(), e);
        }
    }

    /** 主动关闭 WebSocket 并令全部在途请求失败 */
    void close(Throwable error) {
        closed.set(true);
        WebSocket ws = webSocket;
        webSocket = null;
        closeSocketQuietly(ws);
        failPending(error);
    }

    /** 正常关闭要等对方回应，超时后直接断开，不能卡住调试器退出。 */
    private static void closeSocketQuietly(WebSocket ws) {
        if (ws == null) return;
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("关闭 Node WebSocket 异常: {}", e.getMessage());
            ws.abort();
        }
    }

    /** 调试连接断开后，所有尚未收到回复的命令都要结束等待。 */
    void failPending(Throwable error) {
        pending.forEach((id, future) -> {
            pending.remove(id);
            future.completeExceptionally(error);
        });
    }

    /** 一条连接同时接收命令回包和 Node 主动发来的事件。 */
    private void onMessage(String rawJson) {
        JsonNode msg;
        try {
            msg = Jsons.readTree(rawJson);
        } catch (RuntimeException e) {
            log.debug("忽略无法解析的 CDP 消息: {}", e.getMessage());
            return;
        }
        // 带 ID 的消息只交给对应的请求，即使它已超时也不能把回包当事件发出去。
        if (msg.has("id")) {
            CompletableFuture<JsonNode> future = pending.remove(msg.path("id").asInt());
            if (future != null && msg.has("error")) {
                future.completeExceptionally(
                    new IllegalStateException(msg.path("error").path("message").asString("CDP 错误")));
            } else if (future != null) {
                future.complete(msg.path("result"));
            }
            return;
        }
        onEvent.accept(msg.path("method").asString(""), msg.path("params"));
    }

    private class CdpSocketListener implements WebSocket.Listener {

        private final StringBuilder buffer = new StringBuilder(); // 分片文本帧重组缓冲

        /** 一条消息可能拆成几段送达，收到最后一段再尝试解析 JSON。 */
        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String msg = buffer.toString();
                buffer.setLength(0);
                onMessage(msg);
            }
            ws.request(1);
            return null;
        }

        /** 先唤醒还在等命令结果的线程，再通知调试会话目标已退出。 */
        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            closed.set(true);
            IllegalStateException err = new IllegalStateException("Node Inspector 连接已关闭: " + statusCode);
            failPending(err);
            onDisconnected.accept("exited", err);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            closed.set(true);
            log.debug("Node Inspector WebSocket 错误 debugId={}: {}", debugId, error.getMessage());
            failPending(error);
            onDisconnected.accept("disconnected", error);
        }
    }
}
