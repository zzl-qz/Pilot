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
 * 通用模型请求客户端：把重试等中间件、HTTP 收发、SSE/JSON 限长读取和空闲超时看门狗串在一起，
 * 屏蔽掉底层网络和中断取消的脏活，各厂商只需实现 WireAdapter 负责拼装和解包即可
 */
public class WireClient {

    private static final int ERROR_BYTES = 64 * 1024; // 错误响应体最多读 64KB，够报错排障又不怕被超大错误页撑爆内存
    private static final ConcurrentHashMap<Thread, Set<InputStream>> ACTIVE_STREAMS = new ConcurrentHashMap<>(); // 记录每个线程当前正在读的响应流，用于外部强制取消
    private static final ScheduledExecutorService IDLE_WATCHDOG = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("pilot-wire-idle-watchdog").factory()); // 全局共享的守护线程，定期巡检流式读有没有卡死

    private final HttpClient httpClient; // JDK HttpClient 实例
    private final WireAdapter adapter; // 当前对接的模型厂商协议翻译器
    private final List<WireMiddleware> middlewares; // 按顺序包在请求外层的中间件列表（如重试）
    private final SseReader.Limits limits; // 单行字符数和整包 JSON 字节上限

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
     * 走非流式通道发请求，直接读取并解析完整 JSON 响应
     */
    public WireResponse call(WireRequest request) {
        return runChain(request, WireDeltaSink.NOOP, (req, sink) -> execute(req, sink, false));
    }

    /**
     * 走流式通道发请求；如果上游意外返回了完整 JSON，会自动降级解析并补推增量回调
     */
    public WireResponse stream(WireRequest request, WireDeltaSink sink) {
        WireDeltaSink safeSink = sink == null ? WireDeltaSink.NOOP : sink;
        return runChain(request, safeSink, (req, s) -> execute(req, s, true));
    }

    /**
     * 从后往前把中间件串成洋葱链，保证列表里靠前的中间件最先进入、最后退出
     */
    private WireResponse runChain(WireRequest request, WireDeltaSink sink, WireMiddleware.Next terminal) {
        WireMiddleware.Next chain = terminal;
        for (int i = middlewares.size() - 1; i >= 0; i--) {
            WireMiddleware middleware = middlewares.get(i);
            WireMiddleware.Next next = chain;
            chain = (req, s) -> middleware.intercept(req, s, next);
        }
        return chain.proceed(request, sink);
    }

    /**
     * 真正发起一次 HTTP 请求并消费响应流，把中断异常和网络 I/O 异常统一转成可读的运行时异常
     */
    private WireResponse execute(WireRequest request, WireDeltaSink sink, boolean stream) {
        // 先让厂商适配器拼出 HTTP 请求，并记下当前线程，方便后面绑定活动流支持取消
        HttpRequest httpRequest = adapter.buildRequest(request, stream);
        Thread caller = Thread.currentThread();

        try {
            // 用 InputStream 模式拿响应头，后面边读边受空闲超时与字节上限保护
            HttpResponse<InputStream> response =
                    httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            return readGuardedResponse(response, request, sink, stream, caller);
        } catch (InterruptedException | InterruptedIOException e) {
            // 捕到中断必须马上恢复中断标记，让上层调用链知道任务已被取消
            Thread.currentThread().interrupt();
            throw new IllegalStateException("模型请求被中断", e);
        } catch (IOException e) {
            // abortThread 主动关流时往往会触发普通 IOException，顺手看一眼中断位区分“用户取消”还是“网络故障”
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("模型请求被中断", e);
            throw new IllegalStateException("模型流式传输失败：" + e.getMessage(), e);
        }
    }

    /**
     * 给响应流套上空闲超时看门狗并登记到当前线程的活动流表，保证退出或报错时一定摘除并关流
     */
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

    /**
     * 按状态码和 Content-Type 分流响应：非 2xx 读错误体抛异常；非流式或纯 JSON 整包解析；其余走 SSE 逐帧解码
     */
    private WireResponse handleHttpResponse(HttpResponse<InputStream> response, InputStream body,
                                            WireRequest request, WireDeltaSink sink, boolean stream)
            throws IOException {
        // 1. 非 2xx 先截断读前 64KB 错误正文，交给厂商适配器翻译成带状态码和退避时间的异常
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String rawError = new String(body.readNBytes(ERROR_BYTES), StandardCharsets.UTF_8);
            throw adapter.translateHttpError(response.statusCode(), response.headers(), rawError);
        }

        // 2. 调用方要非流式，或者上游虽然收了流式请求但直接回了 application/json，直接按整包 JSON 解析
        if (!stream || SseReader.isJsonContentType(response.headers())) {
            String rawJson = SseReader.readLimitedJson(body, limits.getMaxJsonBytes());
            return emitParsedJson(rawJson, request, sink);
        }

        // 3. 标准 SSE 流式读取：逐帧喂给解码器；万一首行直接冒出 '{'，再由 SseReader 降级走整包 JSON 回调
        WireAdapter.StreamDecoder decoder = adapter.openStream(request, sink);
        return SseReader.readEventStream(body, limits, decoder::onFrame,
                raw -> emitParsedJson(raw, request, sink), decoder::finish);
    }

    /**
     * 解析整包 JSON 后顺手把思考过程和正文补推给增量回调，让流式调用方降级时也能收到输出
     */
    private WireResponse emitParsedJson(String rawJson, WireRequest request, WireDeltaSink sink) {
        WireResponse parsed = adapter.parseJson(rawJson, request);
        sink.emitReasoning(parsed.getReasoning());
        sink.emitText(parsed.getContent());
        return parsed;
    }

    /**
     * 立即关闭指定工作线程上所有正在读的模型响应流，配合线程中断快速打断阻塞读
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

    /**
     * 把正在读的响应流挂到当前线程名下，供 abortThread 精准定位关闭
     */
    private static void registerStream(Thread thread, InputStream stream) {
        ACTIVE_STREAMS.compute(thread, (key, existing) -> {
            Set<InputStream> set = existing == null ? ConcurrentHashMap.newKeySet() : existing;
            set.add(stream);
            return set;
        });
    }

    /**
     * 响应读完后从当前线程名下摘掉该流；集合空了就整条删掉，防止线程对象长期残留在静态 Map 里
     */
    private static void unregisterStream(Thread thread, InputStream stream) {
        ACTIVE_STREAMS.computeIfPresent(thread, (key, existing) -> {
            existing.remove(stream);
            return existing.isEmpty() ? null : existing;
        });
    }

    /**
     * 给响应流套一层“读空闲超时”看门狗：太久没读到任何字节就主动关掉底层流，防止上游半开连接永久挂死
     */
    private static class IdleGuardedStream extends FilterInputStream {

        private final long idleNanos; // 允许的最大空闲纳秒数（0 表示不启用）
        private final AtomicLong lastActivity = new AtomicLong(System.nanoTime()); // 最近一次读到数据的单调时间戳
        private final AtomicBoolean timedOut = new AtomicBoolean(); // 标记是否是由看门狗超时主动关流
        private final ScheduledFuture<?> watchdogTask; // 定期巡检任务句柄，关流时一并取消

        private IdleGuardedStream(InputStream delegate, Duration idleTimeout) {
            super(delegate);
            // 没配超时或 <= 0 就不挂定时巡检，零额外开销
            long timeoutMillis = idleTimeout == null ? 0L : idleTimeout.toMillis();
            if (timeoutMillis <= 0L) {
                this.idleNanos = 0L;
                this.watchdogTask = null;
                return;
            }

            // 巡检周期取超时的 1/4 并夹在 50ms~1s 之间，既能及时掐断卡死连接又不浪费 CPU
            this.idleNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            long checkMillis = Math.max(50L, Math.min(1000L, timeoutMillis / 4L));
            this.watchdogTask = IDLE_WATCHDOG.scheduleWithFixedDelay(
                    this::checkIdle, checkMillis, checkMillis, TimeUnit.MILLISECONDS);
        }

        /**
         * 定时巡检：超过 idleNanos 没收到新数据就打超时标记并强关底层流，让卡住的 read 立刻抛异常退出
         */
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
                // 如果是被看门狗超时掐断的，把底层 socket 关闭报错换成更明确的空闲超时提示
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
                // 如果是被看门狗超时掐断的，把底层 socket 关闭报错换成更明确的空闲超时提示
                throw timedOut.get() ? new IOException("上游流式响应空闲超时", e) : e;
            }
        }

        /**
         * 每次读数据前先看线程是否已被中断，已中断就立刻关流并抛出 InterruptedIOException
         */
        private void ensureNotInterrupted() throws IOException {
            if (!Thread.currentThread().isInterrupted()) return;
            close();
            throw new InterruptedIOException("模型请求被中断");
        }

        @Override
        public void close() throws IOException {
            // 关流时务必把看门狗定时任务一并取消，避免旧连接还在后台空转巡检
            if (watchdogTask != null) watchdogTask.cancel(false);
            super.close();
        }
    }
}
