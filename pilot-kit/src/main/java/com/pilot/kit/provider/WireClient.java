package com.pilot.kit.provider;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.pilot.kit.util.Copies;

/**
 * 统一 Provider 传输客户端（P3）：串联中间件链、受限 HTTP / SSE 读取、空闲超时守护与任意 {@link WireAdapter}。
 */
public final class WireClient {
    private static final int ERROR_BYTES = 64 * 1024;
    private static final ConcurrentHashMap<Thread, Set<InputStream>> ACTIVE_STREAMS = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService IDLE_WATCHDOG = Executors
        .newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("pilot-wire-idle-watchdog").factory());

    private final HttpClient httpClient;
    private final WireAdapter adapter;
    private final List<WireMiddleware> middlewares;
    private final SseReader.Limits limits;

    public WireClient(HttpClient httpClient, WireAdapter adapter, List<WireMiddleware> middlewares) {
        this(httpClient, adapter, middlewares, SseReader.DEFAULT_LIMITS);
    }

    public WireClient(HttpClient httpClient, WireAdapter adapter, List<WireMiddleware> middlewares,
        SseReader.Limits limits) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.middlewares = Copies.list(middlewares);
        this.limits = limits == null ? SseReader.DEFAULT_LIMITS : limits;
    }

    public WireAdapter adapter() {
        return adapter;
    }

    /** 走非流式通道发送请求，直接解析完整 JSON 响应。 */
    public WireResponse call(WireRequest request) {
        return runChain(request, WireResponse.DeltaSink.NOOP, (req, sink) -> execute(req, sink, false));
    }

    /** 走流式通道发送请求，若端点返回 JSON 则自动降级回填增量回调。 */
    public WireResponse stream(WireRequest request, WireResponse.DeltaSink sink) {
        WireResponse.DeltaSink safeSink = sink == null ? WireResponse.DeltaSink.NOOP : sink;
        return runChain(request, safeSink, (req, s) -> execute(req, s, true));
    }

    private WireResponse runChain(WireRequest request, WireResponse.DeltaSink sink, WireMiddleware.Next terminal) {
        WireMiddleware.Next chain = terminal;
        for (int i = middlewares.size() - 1; i >= 0; i--) {
            WireMiddleware mw = middlewares.get(i);
            WireMiddleware.Next next = chain;
            chain = (req, s) -> mw.intercept(req, s, next);
        }
        return chain.proceed(request, sink);
    }

    /** 立即关闭指定工作线程上正在读取的模型响应流，配合线程中断加速取消收尾。 */
    public static void abortThread(Thread thread) {
        if (thread == null) {
            return;
        }
        Set<InputStream> streams = ACTIVE_STREAMS.get(thread);
        if (streams == null) {
            return;
        }
        for (InputStream stream : List.copyOf(streams)) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // 主动中断读取流以唤醒阻塞线程
            }
        }
    }

    private WireResponse execute(WireRequest request, WireResponse.DeltaSink sink, boolean stream) {
        HttpRequest httpRequest = adapter.buildRequest(request, stream);
        Thread caller = Thread.currentThread();
        try {
            HttpResponse<InputStream> response =
                httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            Duration idleTimeout = request.idleTimeout();
            try (IdleGuardedStream body = new IdleGuardedStream(response.body(), idleTimeout)) {
                registerStream(caller, body);
                try {
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        String raw = new String(body.readNBytes(ERROR_BYTES), StandardCharsets.UTF_8);
                        throw adapter.translateHttpError(response.statusCode(), response.headers(), raw);
                    }
                    if (!stream || SseReader.isJsonContentType(response.headers())) {
                        return emitParsedJson(SseReader.readLimitedJson(body, limits.maxJsonBytes()), request, sink);
                    }
                    WireAdapter.StreamDecoder decoder = adapter.openStream(request, sink);
                    return SseReader.readEventStream(body, limits, decoder::onFrame,
                        raw -> emitParsedJson(raw, request, sink), decoder::finish);
                } finally {
                    unregisterStream(caller, body);
                }
            }
        } catch (InterruptedException | InterruptedIOException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("模型请求被中断", e);
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("模型请求被中断", e);
            }
            throw new IllegalStateException("模型流式传输失败：" + e.getMessage(), e);
        }
    }

    private static void registerStream(Thread thread, InputStream stream) {
        ACTIVE_STREAMS.compute(thread, (key, existing) -> {
            Set<InputStream> set = existing == null ? ConcurrentHashMap.newKeySet() : existing;
            set.add(stream);
            return set;
        });
    }

    private static void unregisterStream(Thread thread, InputStream stream) {
        ACTIVE_STREAMS.computeIfPresent(thread, (key, existing) -> {
            existing.remove(stream);
            return existing.isEmpty() ? null : existing;
        });
    }

    private WireResponse emitParsedJson(String rawJson, WireRequest request, WireResponse.DeltaSink sink) {
        WireResponse parsed = adapter.parseJson(rawJson, request);
        sink.emitReasoning(parsed.reasoning());
        sink.emitText(parsed.content());
        return parsed;
    }

    /** 监控响应流读取空闲时间；超时即关闭底层流，防止上游流式连接永久挂死。 */
    private static final class IdleGuardedStream extends FilterInputStream {
        private final long idleNanos;
        private final AtomicLong lastActivity = new AtomicLong(System.nanoTime());
        private final AtomicBoolean timedOut = new AtomicBoolean();
        private final ScheduledFuture<?> task;

        private IdleGuardedStream(InputStream delegate, Duration idleTimeout) {
            super(delegate);
            long ms = idleTimeout == null ? 0L : idleTimeout.toMillis();
            if (ms > 0L) {
                this.idleNanos = TimeUnit.MILLISECONDS.toNanos(ms);
                long checkMs = Math.max(50L, Math.min(1000L, ms / 4L));
                this.task =
                    IDLE_WATCHDOG.scheduleWithFixedDelay(this::checkIdle, checkMs, checkMs, TimeUnit.MILLISECONDS);
            } else {
                this.idleNanos = 0L;
                this.task = null;
            }
        }

        private void checkIdle() {
            if (System.nanoTime() - lastActivity.get() >= idleNanos && timedOut.compareAndSet(false, true)) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // 触发读取线程抛出 IOException
                }
            }
        }

        @Override
        public int read() throws IOException {
            if (Thread.currentThread().isInterrupted()) {
                close();
                throw new InterruptedIOException("模型请求被中断");
            }
            try {
                int b = super.read();
                lastActivity.set(System.nanoTime());
                return b;
            } catch (IOException e) {
                throw timedOut.get() ? new IOException("上游流式响应空闲超时", e) : e;
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (Thread.currentThread().isInterrupted()) {
                close();
                throw new InterruptedIOException("模型请求被中断");
            }
            try {
                int n = super.read(b, off, len);
                lastActivity.set(System.nanoTime());
                return n;
            } catch (IOException e) {
                throw timedOut.get() ? new IOException("上游流式响应空闲超时", e) : e;
            }
        }

        @Override
        public void close() throws IOException {
            if (task != null) {
                task.cancel(false);
            }
            super.close();
        }
    }
}
