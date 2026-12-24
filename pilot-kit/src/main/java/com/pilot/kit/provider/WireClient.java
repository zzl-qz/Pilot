package com.pilot.kit.provider;

import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireResponse;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 统一 Provider 传输客户端：串联中间件链、受限 HTTP/SSE 读取、空闲超时守护与厂商适配器
 */
public class WireClient {

    private static final int ERROR_BYTES = 64 * 1024;
    private static final ConcurrentHashMap<Thread, Set<InputStream>> ACTIVE_STREAMS = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService IDLE_WATCHDOG = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("pilot-wire-idle-watchdog").factory());

    private final HttpClient httpClient;
    private final WireAdapter adapter;
    private final List<WireMiddleware> middlewares;
    private final SseReader.Limits limits;

    public WireClient(HttpClient httpClient, WireAdapter adapter, List<WireMiddleware> middlewares) {
        this(httpClient, adapter, middlewares, SseReader.DEFAULT_LIMITS);
    }

    public WireClient(HttpClient httpClient, WireAdapter adapter, List<WireMiddleware> middlewares,
                      SseReader.Limits limits) {
        this.httpClient = Checks.isNotNull(httpClient, "httpClient 不能为空");
        this.adapter = Checks.isNotNull(adapter, "adapter 不能为空");
        this.middlewares = Copies.list(middlewares);
        this.limits = limits == null ? SseReader.DEFAULT_LIMITS : limits;
    }

    public WireAdapter adapter() {
        return adapter;
    }

    /**
     * 走非流式通道发送请求，直接解析完整 JSON 响应
     */
    public WireResponse call(WireRequest request) {
        return runChain(request, WireDeltaSink.NOOP, (req, sink) -> execute(req, sink, false));
    }

    /**
     * 走流式通道发送请求；若上游返回完整 JSON 则自动降级并回填增量回调
     */
    public WireResponse stream(WireRequest request, WireDeltaSink sink) {
        WireDeltaSink safeSink = sink == null ? WireDeltaSink.NOOP : sink;
        return runChain(request, safeSink, (req, s) -> execute(req, s, true));
    }

    private WireResponse runChain(WireRequest request, WireDeltaSink sink, WireMiddleware.Next terminal) {
        WireMiddleware.Next chain = terminal;
        for (int i = middlewares.size() - 1; i >= 0; i--) {
            WireMiddleware middleware = middlewares.get(i);
            WireMiddleware.Next next = chain;
            chain = (req, s) -> middleware.intercept(req, s, next);
        }
        return chain.proceed(request, sink);
    }

    private WireResponse execute(WireRequest request, WireDeltaSink sink, boolean stream) {
        HttpRequest httpRequest = adapter.buildRequest(request, stream);
        Thread caller = Thread.currentThread();

        try {
            HttpResponse<InputStream> response =
                    httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            return readGuardedResponse(response, request, sink, stream, caller);
        } catch (InterruptedException | InterruptedIOException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("模型请求被中断", e);
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("模型请求被中断", e);
            throw new IllegalStateException("模型流式传输失败：" + e.getMessage(), e);
        }
    }

    private WireResponse readGuardedResponse(HttpResponse<InputStream> response, WireRequest request,
                                             WireDeltaSink sink, boolean stream, Thread caller) throws IOException {
        try (IdleGuardedStream body = new IdleGuardedStream(response.body(), request.getIdleTimeout())) {
            registerStream(caller, body);
            try {
                return handleHttpResponse(response, body, request, sink, stream);
            } finally {
                unregisterStream(caller, body);
            }
        }
    }

    private WireResponse handleHttpResponse(HttpResponse<InputStream> response, InputStream body,
                                            WireRequest request, WireDeltaSink sink, boolean stream)
            throws IOException {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String rawError = new String(body.readNBytes(ERROR_BYTES), StandardCharsets.UTF_8);
            throw adapter.translateHttpError(response.statusCode(), response.headers(), rawError);
        }

        if (!stream || SseReader.isJsonContentType(response.headers())) {
            String rawJson = SseReader.readLimitedJson(body, limits.getMaxJsonBytes());
            return emitParsedJson(rawJson, request, sink);
        }

        WireAdapter.StreamDecoder decoder = adapter.openStream(request, sink);
        return SseReader.readEventStream(body, limits, decoder::onFrame,
                raw -> emitParsedJson(raw, request, sink), decoder::finish);
    }

    private WireResponse emitParsedJson(String rawJson, WireRequest request, WireDeltaSink sink) {
        WireResponse parsed = adapter.parseJson(rawJson, request);
        sink.emitReasoning(parsed.getReasoning());
        sink.emitText(parsed.getContent());
        return parsed;
    }

    /**
     * 立即关闭指定工作线程上正在读取的模型响应流，配合线程中断加速取消收尾
     */
    public static void abortThread(Thread thread) {
        if (thread == null) return;
        Set<InputStream> streams = ACTIVE_STREAMS.get(thread);
        if (streams == null) return;
        for (InputStream stream : List.copyOf(streams)) {
            closeQuietly(stream);
        }
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // 主动关闭底层流以唤醒阻塞读取线程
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

    /**
     * 监控响应流读取空闲时间，超时即主动关闭底层流以防止上游连接永久挂死
     */
    private static class IdleGuardedStream extends FilterInputStream {

        private final long idleNanos;
        private final AtomicLong lastActivity = new AtomicLong(System.nanoTime());
        private final AtomicBoolean timedOut = new AtomicBoolean();
        private final ScheduledFuture<?> watchdogTask;

        private IdleGuardedStream(InputStream delegate, Duration idleTimeout) {
            super(delegate);
            long timeoutMillis = idleTimeout == null ? 0L : idleTimeout.toMillis();
            if (timeoutMillis <= 0L) {
                this.idleNanos = 0L;
                this.watchdogTask = null;
                return;
            }
            this.idleNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            long checkMillis = Math.max(50L, Math.min(1000L, timeoutMillis / 4L));
            this.watchdogTask = IDLE_WATCHDOG.scheduleWithFixedDelay(
                    this::checkIdle, checkMillis, checkMillis, TimeUnit.MILLISECONDS);
        }

        private void checkIdle() {
            if (System.nanoTime() - lastActivity.get() < idleNanos) return;
            if (!timedOut.compareAndSet(false, true)) return;
            closeQuietly(in);
        }

        @Override
        public int read() throws IOException {
            ensureNotInterrupted();
            try {
                int byteVal = super.read();
                lastActivity.set(System.nanoTime());
                return byteVal;
            } catch (IOException e) {
                throw timedOut.get() ? new IOException("上游流式响应空闲超时", e) : e;
            }
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            ensureNotInterrupted();
            try {
                int count = super.read(buf, off, len);
                lastActivity.set(System.nanoTime());
                return count;
            } catch (IOException e) {
                throw timedOut.get() ? new IOException("上游流式响应空闲超时", e) : e;
            }
        }

        private void ensureNotInterrupted() throws IOException {
            if (!Thread.currentThread().isInterrupted()) return;
            close();
            throw new InterruptedIOException("模型请求被中断");
        }

        @Override
        public void close() throws IOException {
            if (watchdogTask != null) watchdogTask.cancel(false);
            super.close();
        }
    }
}
