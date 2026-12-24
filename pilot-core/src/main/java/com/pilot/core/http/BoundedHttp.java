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

    public static final int ERROR_BYTES = 64 * 1024; // 非 2xx 错误响应体的最大读取字节数
    public static final int JSON_BYTES = 32 * 1024 * 1024; // 普通 JSON 响应体的最大读取字节数
    public static final int STREAM_BYTES = 64 * 1024 * 1024; // 流式响应（如 SSE）的累计读取字节上限
    public static final int SSE_LINE_CHARS = 1024 * 1024; // 单行 SSE 文本允许的最大字符数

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

    /**
     * 统一发请求入口：校验超时与字节上限、把会话挂到当前线程注册表、发出异步请求并等待响应头
     */
    private static Exchange open(HttpClient client, HttpRequest request, Duration firstEventTimeout,
                                 Duration interEventIdleTimeout, Duration heartbeatLimit, int maxBytes,
                                 boolean trackByteProgress) throws IOException, InterruptedException {
        // 先校验总超时、两段空闲超时和字节上限都是正数，心跳上限没配时默认对齐首帧超时
        Duration timeout = request.timeout().orElseThrow(() -> new IllegalArgumentException("请求必须设置总超时"));
        Checks.isTrue(
                firstEventTimeout != null && !firstEventTimeout.isNegative() && !firstEventTimeout.isZero()
                        && interEventIdleTimeout != null && !interEventIdleTimeout.isNegative()
                        && !interEventIdleTimeout.isZero() && maxBytes > 0,
                "空闲超时和响应大小上限必须为正数");
        long heartbeatNanos = heartbeatLimit == null || heartbeatLimit.isNegative() || heartbeatLimit.isZero()
                ? firstEventTimeout.toNanos()
                : heartbeatLimit.toNanos();

        // 顺序不能乱：先注册到线程活跃表再发请求，确保任意时刻外部调 abortThread 都能立刻掐断；失败时必 close 清理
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

    /**
     * 一次性读取完整 UTF-8 文本响应：2xx 按 maxBytes 读全量，错误状态码最多读 ERROR_BYTES 防大报错页撑爆内存
     */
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

        /**
         * 启动总超时与首帧空闲定时器，再异步发出 HTTP 请求
         */
        private synchronized void start(HttpClient client, HttpRequest request, Duration total) {
            totalTimer = HttpDeadlineScheduler.schedule(() -> expire("HTTP 请求总超时（包含响应体）"), total.toNanos());
            idleTimer = HttpDeadlineScheduler.schedule(this::checkIdle, firstEventNanos);
            pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
            pending.thenAccept(this::acceptAsyncResponse);
        }

        /**
         * 异步回调里收下响应流；如果在这之前会话已经关了，立刻把底层流关掉防连接泄漏
         */
        private void acceptAsyncResponse(HttpResponse<InputStream> value) {
            if (attachAsyncResponse(value)) return;
            closeBody(value.body());
        }

        /**
         * 持锁绑定异步返回的响应头，会话已关闭时返回 false 让外层关流
         */
        private synchronized boolean attachAsyncResponse(HttpResponse<InputStream> value) {
            if (closed) return false;
            response = value;
            if (trackByteProgress) lastProgress = System.nanoTime();
            return true;
        }

        /**
         * 阻塞等待响应头回来，再把原始 InputStream 包成带字节上限的 BoundedBodyInputStream
         */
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

        /**
         * 优先抛出已记录的超时/中断异常，其次拦截已关闭状态
         */
        synchronized void checkFailure() throws IOException {
            Checks.isTrue(failure == null, () -> failure);
            Checks.isTrue(!closed, () -> new IOException("HTTP 请求已关闭"));
        }

        synchronized boolean tracksByteProgress() {
            return trackByteProgress;
        }

        /**
         * 刷新有效业务进度时间戳；SSE 收到首帧且帧间超时比首帧超时更短时，立刻收紧空闲定时器
         */
        synchronized void progress() {
            long now = System.nanoTime();
            boolean switchingToInterEvent = !firstEventReceived && !trackByteProgress;
            firstEventReceived = true;
            lastProgress = now;
            heartbeatWindowStart = now;
            if (!switchingToInterEvent || interEventIdleNanos >= firstEventNanos || closed) return;
            if (idleTimer != null) idleTimer.cancel(false);
            idleTimer = HttpDeadlineScheduler.schedule(this::checkIdle, interEventIdleNanos);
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

        /**
         * 空闲超时定时检查：算出距下次超时还剩多久，没到期就续约定时器，到期就按原因断开连接
         */
        private void checkIdle() {
            boolean eventStream;
            boolean heartbeatCapHit = false;

            // 持锁算剩余空闲预算：SSE 收到注释心跳时可短暂续命，但受 heartbeatLimitNanos 总天花板限制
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

            // 锁外触发超时关闭，并区分心跳续命耗尽和完全静默两种报错文案
            if (heartbeatCapHit) {
                expire("HTTP SSE 流式响应空闲超时（心跳续命已达上限且未收到有效业务事件）");
                return;
            }
            expire(eventStream ? "HTTP SSE 流式响应空闲超时（未收到有效业务事件）" : "HTTP 响应空闲超时");
        }

        /**
         * 被外部取消或线程中断时记下中断异常并立刻关闭底层连接
         */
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

        /**
         * 标记超时失败并交给独立虚拟线程去关闭连接，避免阻塞全局共享的定时器线程
         */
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

        /**
         * 幂等关闭会话：先持锁停掉两个定时器并摘出引用，再在锁外取消请求、关响应流并从线程注册表注销
         */
        @Override
        public void close() {
            // 第一步持锁只做状态切换和定时器取消，防止在锁里关流引发死锁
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

            // 第二步锁外取消未完成的异步请求、关闭响应流，最后从活跃线程表摘掉自己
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
