package com.pilot.core.http;

import com.pilot.kit.provider.SseReader;
import com.pilot.kit.util.Checks;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;

/**
 * 受限 HTTP 客户端封装：请求头与响应体共用总超时与空闲截止时间，关闭、取消与超时均会释放底层连接
 */
public final class BoundedHttp {

    public static final int ERROR_BYTES = 64 * 1024;
    public static final int JSON_BYTES = 32 * 1024 * 1024;
    public static final int STREAM_BYTES = 64 * 1024 * 1024;
    public static final int SSE_LINE_CHARS = 1024 * 1024;

    private BoundedHttp() {
    }

    /**
     * 立即中止指定工作线程上所有未结束的 HTTP 请求与流式响应，消除取消等待延迟
     */
    public static void abortThread(Thread thread) {
        HttpDeadlineScheduler.abortThread(thread);
    }

    public static Exchange open(HttpClient client, HttpRequest request, Duration idleTimeout, int maxBytes)
            throws IOException, InterruptedException {
        return open(client, request, idleTimeout, idleTimeout, idleTimeout, maxBytes, true);
    }

    /**
     * 打开 SSE 等事件流响应：原始字节不重置空闲超时，
     * 仅在调用方收到有效业务事件调用 recordProgress() 时刷新计时，
     * 或收到注释心跳调用 recordHeartbeat() 在独立心跳上限内续命
     */
    public static Exchange openEventStream(HttpClient client, HttpRequest request, Duration idleTimeout, int maxBytes)
            throws IOException, InterruptedException {
        return openEventStream(client, request, idleTimeout, idleTimeout, idleTimeout, maxBytes);
    }

    /**
     * 打开支持两段超时与心跳续命上限的 SSE 事件流：
     * 首有效业务事件前使用 firstEventTimeout，首帧到达后切换为 interEventIdleTimeout；
     * 注释心跳可刷新连接存活但不突破 heartbeatLimit
     */
    public static Exchange openEventStream(HttpClient client, HttpRequest request, Duration firstEventTimeout,
                                           Duration interEventIdleTimeout, Duration heartbeatLimit, int maxBytes)
            throws IOException, InterruptedException {
        return open(client, request, firstEventTimeout, interEventIdleTimeout, heartbeatLimit, maxBytes, false);
    }

    private static Exchange open(HttpClient client, HttpRequest request, Duration firstEventTimeout,
                                 Duration interEventIdleTimeout, Duration heartbeatLimit, int maxBytes,
                                 boolean trackByteProgress) throws IOException, InterruptedException {
        Duration timeout = request.timeout().orElseThrow(() -> new IllegalArgumentException("请求必须设置总超时"));
        Checks.isTrue(
                firstEventTimeout != null && !firstEventTimeout.isNegative() && !firstEventTimeout.isZero()
                        && interEventIdleTimeout != null && !interEventIdleTimeout.isNegative()
                        && !interEventIdleTimeout.isZero() && maxBytes > 0,
                "空闲超时和响应大小上限必须为正数");
        long heartbeatNanos = heartbeatLimit == null || heartbeatLimit.isNegative() || heartbeatLimit.isZero()
                ? firstEventTimeout.toNanos()
                : heartbeatLimit.toNanos();

        Thread owner = Thread.currentThread();
        Exchange exchange = new Exchange(owner, firstEventTimeout.toNanos(), interEventIdleTimeout.toNanos(),
                heartbeatNanos, maxBytes, trackByteProgress);
        HttpDeadlineScheduler.register(owner, exchange);
        try {
            exchange.start(client, request, timeout);
            exchange.awaitHeaders();
            return exchange;
        } catch (IOException | InterruptedException | RuntimeException e) {
            exchange.close();
            throw e;
        }
    }

    public static TextResponse text(HttpClient client, HttpRequest request, Duration idleTimeout, int maxBytes)
            throws IOException, InterruptedException {
        try (Exchange response = open(client, request, idleTimeout, maxBytes)) {
            byte[] bytes = response.statusCode() >= 200 && response.statusCode() < 300
                    ? response.body().readAllBytes()
                    : response.body().readNBytes(ERROR_BYTES);
            return new TextResponse(response.statusCode(), response.headers(),
                    new String(bytes, StandardCharsets.UTF_8));
        }
    }

    /**
     * 按标准换行规则读取单行，在分配完整超长行之前即拒绝
     */
    public static String readLine(BufferedReader reader, int maxChars) throws IOException {
        try {
            return SseReader.readLine(reader, maxChars);
        } catch (SseReader.LimitExceededException e) {
            throw new ResponseLimitException(e.getMessage());
        }
    }

    /**
     * 已完整读取的文本响应载体
     */
    public record TextResponse(int statusCode, HttpHeaders headers, String body) {
    }

    /**
     * 响应体字节数或单行字符数超过受限阈值时抛出的异常
     */
    public static class ResponseLimitException extends IOException {

        public ResponseLimitException(String message) {
            super(message);
        }
    }

    /**
     * 单次受限 HTTP 交换会话，管理响应流生命周期以及总超时/两段空闲超时定时器
     */
    public static class Exchange implements AutoCloseable {

        private final Thread owner; // 发起请求的工作线程（用于取消时快速中止）
        private final long firstEventNanos; // 首帧/首字节空闲超时（纳秒）
        private final long interEventIdleNanos; // 首帧到达后的帧间空闲超时（纳秒）
        private final long heartbeatLimitNanos; // 注释心跳允许续命的最大窗口（纳秒）
        private final int maxBytes; // 2xx 响应体字节上限
        private boolean trackByteProgress; // 是否按原始字节刷新进度（非 SSE 为 true）
        private boolean firstEventReceived; // 是否已收到首条有效业务事件
        private long lastProgress = System.nanoTime(); // 最近一次有效进度时间戳
        private long lastHeartbeat = lastProgress; // 最近一次心跳时间戳
        private long heartbeatWindowStart = lastProgress; // 当前心跳续命窗口起点
        private boolean closed; // 会话是否已关闭
        private IOException failure; // 超时或中断触发的优先失败原因
        private CompletableFuture<HttpResponse<InputStream>> pending; // 异步请求句柄
        private HttpResponse<InputStream> response; // 已收到的响应头与原始流
        private InputStream body; // 包装上限与中断检查后的响应流
        private ScheduledFuture<?> totalTimer; // 总超时定时任务
        private ScheduledFuture<?> idleTimer; // 空闲超时定时任务

        private Exchange(Thread owner, long firstEventNanos, long interEventIdleNanos, long heartbeatLimitNanos,
                         int maxBytes, boolean trackByteProgress) {
            this.owner = owner;
            this.firstEventNanos = firstEventNanos;
            this.interEventIdleNanos = interEventIdleNanos;
            this.heartbeatLimitNanos = heartbeatLimitNanos;
            this.maxBytes = maxBytes;
            this.trackByteProgress = trackByteProgress;
        }

        private synchronized void start(HttpClient client, HttpRequest request, Duration total) {
            totalTimer = HttpDeadlineScheduler.schedule(() -> expire("HTTP 请求总超时（包含响应体）"), total.toNanos());
            idleTimer = HttpDeadlineScheduler.schedule(this::checkIdle, firstEventNanos);
            pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
            pending.thenAccept(value -> {
                boolean discard;
                synchronized (this) {
                    discard = closed;
                    if (!discard) {
                        response = value;
                        if (trackByteProgress) {
                            lastProgress = System.nanoTime();
                        }
                    }
                }
                if (discard) {
                    closeBody(value.body());
                }
            });
        }

        private void awaitHeaders() throws IOException, InterruptedException {
            HttpResponse<InputStream> value;
            try {
                value = pending.get();
            } catch (ExecutionException e) {
                // JDK 取消可能直接抛 CancellationException，也可能包在 ExecutionException 中；
                // 自己触发的超时优先，不能因线程竞态被改写成普通网络错误
                checkFailure();
                if (e.getCause() instanceof IOException io) {
                    throw io;
                }
                throw new IOException("HTTP 请求失败", e.getCause());
            } catch (CancellationException e) {
                synchronized (this) {
                    if (failure != null) {
                        throw failure;
                    }
                }
                throw new IOException("HTTP 请求已关闭", e);
            }

            synchronized (this) {
                checkFailure();
                response = value;
                if (trackByteProgress) {
                    lastProgress = System.nanoTime();
                }
                int limit = value.statusCode() >= 200 && value.statusCode() < 300 ? maxBytes : ERROR_BYTES;
                body = new BoundedBodyInputStream(value.body(), this, limit);
            }
        }

        synchronized void checkFailure() throws IOException {
            Checks.isTrue(failure == null, () -> failure);
            Checks.isTrue(!closed, () -> new IOException("HTTP 请求已关闭"));
        }

        synchronized boolean tracksByteProgress() {
            return trackByteProgress;
        }

        synchronized void progress() {
            long now = System.nanoTime();
            boolean switchingToInterEvent = !firstEventReceived && !trackByteProgress;
            firstEventReceived = true;
            lastProgress = now;
            heartbeatWindowStart = now;
            if (switchingToInterEvent && interEventIdleNanos < firstEventNanos && !closed) {
                if (idleTimer != null) {
                    idleTimer.cancel(false);
                }
                idleTimer = HttpDeadlineScheduler.schedule(this::checkIdle, interEventIdleNanos);
            }
        }

        /**
         * 标记收到一条有效业务事件，刷新事件流空闲超时计时器并进入帧间空闲阶段
         */
        public void recordProgress() {
            progress();
        }

        /**
         * 标记收到一条 SSE 注释心跳（如 : keepalive），在心跳总上限内续命连接存活
         */
        public synchronized void recordHeartbeat() {
            if (!closed) {
                lastHeartbeat = System.nanoTime();
            }
        }

        /**
         * 切换回按原始字节刷新空闲超时（用于非 SSE 错误体或完整 JSON 回退读取）
         */
        public synchronized void enableByteProgress() {
            trackByteProgress = true;
            long now = System.nanoTime();
            lastProgress = now;
            heartbeatWindowStart = now;
        }

        private void checkIdle() {
            boolean eventStream;
            boolean heartbeatCapHit = false;
            synchronized (this) {
                if (closed) {
                    return;
                }
                long now = System.nanoTime();
                long budgetNanos = firstEventReceived || trackByteProgress ? interEventIdleNanos : firstEventNanos;
                long remaining;
                if (!trackByteProgress && lastHeartbeat > lastProgress) {
                    long activityRemaining = budgetNanos - (now - lastHeartbeat);
                    long effectiveCap = Math.max(budgetNanos, heartbeatLimitNanos);
                    long capRemaining = effectiveCap - (now - heartbeatWindowStart);
                    remaining = Math.min(activityRemaining, capRemaining);
                    heartbeatCapHit = capRemaining <= 0;
                } else {
                    remaining = budgetNanos - (now - lastProgress);
                }
                if (remaining > 0) {
                    idleTimer = HttpDeadlineScheduler.schedule(this::checkIdle, remaining);
                    return;
                }
                eventStream = !trackByteProgress;
            }
            if (heartbeatCapHit) {
                expire("HTTP SSE 流式响应空闲超时（心跳续命已达上限且未收到有效业务事件）");
                return;
            }
            expire(eventStream ? "HTTP SSE 流式响应空闲超时（未收到有效业务事件）" : "HTTP 响应空闲超时");
        }

        void abortForCancel() {
            synchronized (this) {
                if (closed) {
                    return;
                }
                if (failure == null) {
                    failure = new InterruptedIOException("HTTP 请求被中断");
                }
            }
            close();
        }

        private void expire(String message) {
            synchronized (this) {
                if (closed || failure != null) {
                    return;
                }
                failure = new HttpTimeoutException(message);
            }
            // close() 可能触发底层连接清理，不能占住所有请求共用的定时线程
            Thread.ofVirtual().name("http-timeout-close").start(this::close);
        }

        public int statusCode() {
            return response.statusCode();
        }

        public HttpHeaders headers() {
            return response.headers();
        }

        public InputStream body() {
            return body;
        }

        @Override
        public void close() {
            HttpResponse<InputStream> current;
            CompletableFuture<HttpResponse<InputStream>> request;
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                if (totalTimer != null) {
                    totalTimer.cancel(false);
                }
                if (idleTimer != null) {
                    idleTimer.cancel(false);
                }
                current = response;
                request = pending;
            }
            if (request != null) {
                request.cancel(true);
            }
            if (current != null) {
                closeBody(current.body());
            }
            HttpDeadlineScheduler.unregister(owner, this);
        }

        private static void closeBody(InputStream stream) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // 原来的超时、取消或读取异常比清理异常更有用
            }
        }
    }
}
