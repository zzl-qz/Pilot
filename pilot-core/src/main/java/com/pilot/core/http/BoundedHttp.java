package com.pilot.core.http;

import java.io.BufferedReader;
import java.io.FilterInputStream;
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
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.pilot.kit.provider.SseReader;
import com.pilot.kit.util.Checks;

/** 请求头和响应体共用一个截止时间；关闭、取消和超时都会释放底层连接。 */
public final class BoundedHttp {
    public static final int ERROR_BYTES = 64 * 1024;
    public static final int JSON_BYTES = 32 * 1024 * 1024;
    public static final int STREAM_BYTES = 64 * 1024 * 1024;
    public static final int SSE_LINE_CHARS = 1024 * 1024;
    private static final ConcurrentHashMap<Thread, Set<Exchange>> ACTIVE_BY_THREAD = new ConcurrentHashMap<>();
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();

    private BoundedHttp() {
    }

    private static ScheduledThreadPoolExecutor deadlines() {
        var executor =
            new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("http-deadline-", 0).factory());
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /** 立即中止指定工作线程上所有未结束的 HTTP 请求与流式响应，消除取消等待延迟。 */
    public static void abortThread(Thread thread) {
        if (thread == null) {
            return;
        }
        Set<Exchange> active = ACTIVE_BY_THREAD.get(thread);
        if (active == null) {
            return;
        }
        for (Exchange exchange : List.copyOf(active)) {
            exchange.abortForCancel();
        }
    }

    public static Exchange open(HttpClient client, HttpRequest request, Duration idleTimeout, int maxBytes)
        throws IOException, InterruptedException {
        return open(client, request, idleTimeout, idleTimeout, idleTimeout, maxBytes, true);
    }

    /**
     * 打开 SSE 等事件流响应：响应体原始字节不会重置空闲超时，
     * 仅在调用方收到有效业务事件调用 {@link Exchange#recordProgress()} 时刷新业务计时，
     * 或收到注释心跳调用 {@link Exchange#recordHeartbeat()} 在独立心跳上限内续命。
     */
    public static Exchange openEventStream(HttpClient client, HttpRequest request, Duration idleTimeout, int maxBytes)
        throws IOException, InterruptedException {
        return openEventStream(client, request, idleTimeout, idleTimeout, idleTimeout, maxBytes);
    }

    /**
     * 打开支持两段超时与心跳续命上限的 SSE 事件流：
     * 首有效业务事件前使用 {@code firstEventTimeout}，首字后切换为 {@code interEventIdleTimeout}；
     * 注释心跳（{@link Exchange#recordHeartbeat()}）可刷新连接存活但不突破 {@code heartbeatLimit}。
     */
    public static Exchange openEventStream(HttpClient client, HttpRequest request, Duration firstEventTimeout,
        Duration interEventIdleTimeout, Duration heartbeatLimit, int maxBytes)
        throws IOException, InterruptedException {
        return open(client, request, firstEventTimeout, interEventIdleTimeout, heartbeatLimit, maxBytes, false);
    }

    private static Exchange open(HttpClient client, HttpRequest request, Duration firstEventTimeout,
        Duration interEventIdleTimeout, Duration heartbeatLimit, int maxBytes, boolean trackByteProgress)
        throws IOException, InterruptedException {
        Duration timeout = request.timeout().orElseThrow(() -> new IllegalArgumentException("请求必须设置总超时"));
        Checks.isTrue(
            firstEventTimeout != null && !firstEventTimeout.isNegative() && !firstEventTimeout.isZero()
                && interEventIdleTimeout != null && !interEventIdleTimeout.isNegative()
                && !interEventIdleTimeout.isZero() && maxBytes > 0,
            () -> new IllegalArgumentException("空闲超时和响应大小上限必须为正数"));
        long heartbeatNanos = heartbeatLimit == null || heartbeatLimit.isNegative() || heartbeatLimit.isZero()
            ? firstEventTimeout.toNanos() : heartbeatLimit.toNanos();
        Thread owner = Thread.currentThread();
        var exchange = new Exchange(owner, firstEventTimeout.toNanos(), interEventIdleTimeout.toNanos(), heartbeatNanos,
            maxBytes, trackByteProgress);
        registerExchange(owner, exchange);
        try {
            exchange.start(client, request, timeout);
            exchange.awaitHeaders();
            return exchange;
        } catch (IOException | InterruptedException | RuntimeException e) {
            exchange.close();
            throw e;
        }
    }

    private static void registerExchange(Thread owner, Exchange exchange) {
        ACTIVE_BY_THREAD.compute(owner, (key, existing) -> {
            Set<Exchange> set = existing == null ? ConcurrentHashMap.newKeySet() : existing;
            set.add(exchange);
            return set;
        });
    }

    private static void unregisterExchange(Thread owner, Exchange exchange) {
        ACTIVE_BY_THREAD.computeIfPresent(owner, (key, existing) -> {
            existing.remove(exchange);
            return existing.isEmpty() ? null : existing;
        });
    }

    public static TextResponse text(HttpClient client, HttpRequest request, Duration idleTimeout, int maxBytes)
        throws IOException, InterruptedException {
        try (Exchange response = open(client, request, idleTimeout, maxBytes)) {
            byte[] bytes = response.statusCode() >= 200 && response.statusCode() < 300 ? response.body().readAllBytes()
                : response.body().readNBytes(ERROR_BYTES);
            return new TextResponse(response.statusCode(), response.headers(),
                new String(bytes, StandardCharsets.UTF_8));
        }
    }

    /** 与 readLine 相同的换行规则，但在分配完整超长行之前拒绝。 */
    public static String readLine(BufferedReader reader, int maxChars) throws IOException {
        try {
            return SseReader.readLine(reader, maxChars);
        } catch (SseReader.LimitExceededException e) {
            throw new ResponseLimitException(e.getMessage());
        }
    }

    public record TextResponse(int statusCode, HttpHeaders headers, String body) {
    }

    public static final class ResponseLimitException extends IOException {
        public ResponseLimitException(String message) {
            super(message);
        }
    }

    public static final class Exchange implements AutoCloseable {
        private final Thread owner;
        private final long firstEventNanos;
        private final long interEventIdleNanos;
        private final long heartbeatLimitNanos;
        private final int maxBytes;
        private boolean trackByteProgress;
        private boolean firstEventReceived;
        private long lastProgress = System.nanoTime();
        private long lastHeartbeat = lastProgress;
        private long heartbeatWindowStart = lastProgress;
        private boolean closed;
        private IOException failure;
        private CompletableFuture<HttpResponse<InputStream>> pending;
        private HttpResponse<InputStream> response;
        private InputStream body;
        private ScheduledFuture<?> totalTimer;
        private ScheduledFuture<?> idleTimer;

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
            totalTimer = DEADLINES.schedule(() -> expire("HTTP 请求总超时（包含响应体）"), total.toNanos(), TimeUnit.NANOSECONDS);
            idleTimer = DEADLINES.schedule(this::checkIdle, firstEventNanos, TimeUnit.NANOSECONDS);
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
                // JDK 取消可能直接抛 CancellationException，也可能包在 ExecutionException 中。
                // 自己触发的超时优先，不能因线程竞态被改写成普通网络错误。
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
                body = new FilterInputStream(value.body()) {
                    private long received;

                    @Override
                    public int read() throws IOException {
                        byte[] one = new byte[1];
                        return read(one, 0, 1) == -1 ? -1 : one[0] & 0xff;
                    }

                    @Override
                    public int read(byte[] bytes, int offset, int length) throws IOException {
                        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
                        if (length == 0) {
                            return 0;
                        }
                        if (Thread.currentThread().isInterrupted()) {
                            abortForCancel();
                        }
                        checkFailure();
                        int count;
                        try {
                            count = in.read(bytes, offset, (int)Math.min(length, limit - received + 1));
                        } catch (IOException e) {
                            checkFailure();
                            throw e;
                        }
                        checkFailure();
                        if (count > 0) {
                            received += count;
                            if (tracksByteProgress()) {
                                progress();
                            }
                            Checks.isTrue(received <= limit,
                                () -> new ResponseLimitException("HTTP 响应超过 " + limit + " 字节上限"));
                        }
                        return count;
                    }
                };
            }
        }

        private synchronized void checkFailure() throws IOException {
            Checks.isTrue(failure == null, () -> failure);
            Checks.isTrue(!closed, () -> new IOException("HTTP 请求已关闭"));
        }

        private synchronized boolean tracksByteProgress() {
            return trackByteProgress;
        }

        private synchronized void progress() {
            long now = System.nanoTime();
            boolean switchingToInterEvent = !firstEventReceived && !trackByteProgress;
            firstEventReceived = true;
            lastProgress = now;
            heartbeatWindowStart = now;
            if (switchingToInterEvent && interEventIdleNanos < firstEventNanos && !closed) {
                if (idleTimer != null) {
                    idleTimer.cancel(false);
                }
                idleTimer = DEADLINES.schedule(this::checkIdle, interEventIdleNanos, TimeUnit.NANOSECONDS);
            }
        }

        /** 标记收到一条有效业务事件，刷新事件流空闲超时计时器并进入帧间空闲阶段。 */
        public void recordProgress() {
            progress();
        }

        /** 标记收到一条 SSE 注释心跳（如 {@code : keepalive}），在心跳总上限内续命连接存活。 */
        public synchronized void recordHeartbeat() {
            if (!closed) {
                lastHeartbeat = System.nanoTime();
            }
        }

        /** 切换回按原始字节刷新空闲超时（用于非 SSE 错误体或完整 JSON 回退读取）。 */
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
                    idleTimer = DEADLINES.schedule(this::checkIdle, remaining, TimeUnit.NANOSECONDS);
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

        private void abortForCancel() {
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
            // close() 可能触发底层连接清理，不能占住所有请求共用的定时线程。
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
            unregisterExchange(owner, this);
        }

        private static void closeBody(InputStream stream) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // 原来的超时、取消或读取异常比清理异常更有用。
            }
        }
    }
}
