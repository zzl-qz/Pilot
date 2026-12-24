package com.pilot.server.session.events;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * Servlet 非阻塞 SSE 事件流：仅在容器可写时分片刷出，并对待发字节、排队帧数与最长等待施加硬上限。
 */
@Slf4j
public class AsyncEventStream implements AutoCloseable {

    static final long HEARTBEAT_INTERVAL_NANOS = Duration.ofSeconds(20).toNanos(); // 空闲心跳周期，防代理断连并喂狗 EventSource
    /**
     * 命名 SSE 心跳事件帧：W3C EventSource 会静默丢弃 {@code :comment} 注释行且不触发监听器，
     * 必须使用命名事件且不带 {@code id:}，避免覆盖前端的 {@code Last-Event-ID} 游标。
     */
    static final byte[] HEARTBEAT_FRAME = "event:heartbeat\ndata:{}\n\n".getBytes(StandardCharsets.UTF_8);

    private static final int BACKPRESSURE_QUEUE_FRAMES = 1024; // 触发发送端背压等待的排队帧数阈值
    private static final int MAX_QUEUE_FRAMES = 4096; // 单连接最大允许排队帧数
    private static final int WRITE_CHUNK_BYTES = 8192; // 单次非阻塞写入分片大小
    private static final long MONITOR_INTERVAL_MILLIS = 100L; // 超时与心跳巡检间隔（毫秒）

    private final SseStreamTransport transport; // 共享 SSE 传输调度与全局背压配额
    private final AsyncContext context; // Servlet 异步上下文
    private final ServletOutputStream output; // 非阻塞响应输出流
    private final long byteLimit; // 单连接待发字节上限
    private final long timeoutNanos; // 单帧最长排队等待纳秒数
    private final Runnable onClosed; // 连接终止回调
    private final Runnable heartbeat; // 心跳探活回调

    private final AtomicBoolean closed = new AtomicBoolean(); // 连接是否已终止
    private final AtomicBoolean heartbeatRunning = new AtomicBoolean(); // 防止重叠派发心跳虚拟线程
    private final ArrayDeque<Frame> queue = new ArrayDeque<>(); // 待写出的 SSE 帧队列
    private final Object lock = new Object(); // 保护队列、待发字节与写就绪状态

    private volatile ScheduledFuture<?> monitor; // 定时巡检任务句柄
    private long pendingBytes; // 当前排队待写出字节数
    private volatile long heartbeatAt = System.nanoTime(); // 上次心跳发送时间戳
    private boolean ending; // 是否已进入排空收尾状态
    private boolean writePossible; // 容器是否已通知可写

    @Getter
    private static class Frame {
        private final byte[] data; // 待写出的 UTF-8 帧字节
        private final long enqueued = System.nanoTime(); // 入队时间戳（纳秒）
        @Setter
        private int offset; // 当前已写出字节偏移量

        Frame(byte[] data) {
            this.data = data;
        }
    }

    /** 异步发送事件，浏览器断开、写入失败和服务端超时共用一套关闭逻辑。 */
    public AsyncEventStream(SseStreamTransport transport, HttpServletRequest request, HttpServletResponse response,
        long byteLimit, Duration timeout, Runnable onClosed, Runnable heartbeat) throws IOException {
        this.transport = Checks.isNotNull(transport, "transport 不能为空");
        Checks.isNotNull(request, "request 不能为空");
        Checks.isNotNull(response, "response 不能为空");
        this.byteLimit = byteLimit;
        this.timeoutNanos = Checks.isNotNull(timeout, "timeout 不能为空").toNanos();
        this.onClosed = Checks.isNotNull(onClosed, "onClosed 不能为空");
        this.heartbeat = Checks.isNotNull(heartbeat, "heartbeat 不能为空");

        // 预设 SSE 响应头并切入 Servlet 非阻塞异步模式
        response.setStatus(200);
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        context = request.startAsync();
        context.setTimeout(0);
        output = response.getOutputStream();

        transport.opened();
        transport.register(this);
        context.addListener(new AsyncListener() {
            @Override
            public void onComplete(AsyncEvent event) {
                terminate("complete");
            }

            @Override
            public void onTimeout(AsyncEvent event) {
                terminate("servlet_timeout");
            }

            @Override
            public void onError(AsyncEvent event) {
                terminate("client_error");
            }

            @Override
            public void onStartAsync(AsyncEvent event) {
            }
        });

        // 挂载非阻塞写监听并启动超时/心跳巡检
        try {
            output.setWriteListener(new WriteListener() {
                @Override
                public void onWritePossible() {
                    synchronized (lock) {
                        writePossible = true;
                    }
                    drain();
                }

                @Override
                public void onError(Throwable failure) {
                    terminate("write_error");
                }
            });
            monitor = transport.timer().scheduleAtFixedRate(this::check, MONITOR_INTERVAL_MILLIS,
                MONITOR_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
            if (closed.get()) {
                monitor.cancel(false);
            }
        } catch (RuntimeException failure) {
            terminate("initialization_error");
            throw failure;
        }
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** 投递一条 SSE 事件帧，并在高水位时按超时上限施加背压等待 */
    public boolean send(String type, String id, String json) {
        String frame = (id == null ? "" : "id:" + id + "\n") + "event:" + type + "\ndata:" + json + "\n\n";
        if (!offer(frame.getBytes(StandardCharsets.UTF_8))) {
            return false;
        }

        // 仅暂停该连接的投递 worker，让历史分页跟随网络进度；不持有会话发布锁
        long deadline = System.nanoTime() + timeoutNanos;
        synchronized (lock) {
            while (!closed.get() && (pendingBytes > byteLimit / 2 || queue.size() > BACKPRESSURE_QUEUE_FRAMES)) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(lock, remaining);
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (!closed.get() && pendingBytes <= byteLimit / 2 && queue.size() <= BACKPRESSURE_QUEUE_FRAMES) {
                return true;
            }
        }
        terminate("send_timeout");
        return false;
    }

    /** 客户端来不及读时先排队，超过容量就断开这条流。 */
    private boolean offer(byte[] data) {
        boolean overflow;
        synchronized (lock) {
            if (closed.get() || ending) {
                return false;
            }
            // 单条连接的字节数和帧数都合格后，才申请所有连接共用的空间。
            overflow = pendingBytes + data.length > byteLimit || queue.size() >= MAX_QUEUE_FRAMES
                || !transport.reserve(data.length);
            if (!overflow) {
                queue.add(new Frame(data));
                pendingBytes += data.length;
            }
        }
        // 关闭时可能触发回调，离开队列锁再处理。
        if (overflow) {
            terminate("byte_or_count_limit");
            return false;
        }
        drain();
        return !closed.get();
    }

    /** 写队列时需要独占，结束连接放到锁外，避免关闭回调也来等这把锁。 */
    private void drain() {
        boolean complete = false;
        try {
            synchronized (lock) {
                complete = drainLocked();
            }
        } catch (IOException | RuntimeException failure) {
            log.debug("事件流写入失败", failure);
            terminate("write_error");
        }
        if (complete) terminate("complete");
    }

    /** 写完队列还得确认内容能刷出去，只有结束请求已到且队列空了才可以关闭连接。 */
    private boolean drainLocked() throws IOException {
        if (!writePossible) return false;
        boolean wroteAny = writeQueuedFramesLocked();
        if (!writePossible) return false;
        if (!flushIfNeededLocked(wroteAny)) return false;
        return ending && queue.isEmpty();
    }

    /** 写不动就先停下来，等容器再次通知可写再从原位置继续。 */
    private boolean writeQueuedFramesLocked() throws IOException {
        boolean wroteAny = false;
        while (!closed.get() && !queue.isEmpty()) {
            if (!output.isReady()) {
                writePossible = false;
                return wroteAny;
            }
            writeNextChunkLocked();
            wroteAny = true;
        }
        return wroteAny;
    }

    /** 一帧可能要分几次发完，最后一段写出去才能归还这一整帧的队列空间。 */
    private void writeNextChunkLocked() throws IOException {
        Frame frame = queue.peek();
        byte[] data = frame.getData();
        int count = Math.min(WRITE_CHUNK_BYTES, data.length - frame.getOffset());
        output.write(data, frame.getOffset(), count);
        frame.setOffset(frame.getOffset() + count);
        transport.sent(count);
        if (frame.getOffset() < data.length) return;
        pendingBytes -= data.length;
        transport.release(data.length);
        queue.remove();
        lock.notifyAll();
        transport.frameSent(System.nanoTime() - frame.getEnqueued());
    }

    /** 刷新缓冲区也可能暂时写不动，不能在这时提前结束响应。 */
    private boolean flushIfNeededLocked(boolean wroteAny) throws IOException {
        // 非阻塞 flush 仅在本次确实写出且可写时执行，避免空流无效 flush 或异步写未就绪时提前 complete
        if (closed.get() || !wroteAny) return true;
        if (!output.isReady()) {
            writePossible = false;
            return false;
        }
        output.flush();
        if (!output.isReady()) {
            writePossible = false;
            return false;
        }
        return true;
    }

    private void check() {
        checkAt(System.nanoTime());
    }

    /** 定期看最早一条消息堵了多久，连接没超时才考虑补心跳。 */
    void checkAt(long now) {
        boolean expired;
        synchronized (lock) {
            // 队首等太久才算发送超时，队列一直空着说明暂时没消息要发。
            expired = !queue.isEmpty() && now - queue.peek().getEnqueued() >= timeoutNanos;
        }
        if (expired) {
            terminate("send_timeout");
            return;
        }
        // 上一次心跳还没跑完时不要再起一个，免得慢连接堆积一串任务。
        if (closed.get() || now - heartbeatAt < HEARTBEAT_INTERVAL_NANOS
            || !heartbeatRunning.compareAndSet(false, true)) {
            return;
        }
        heartbeatAt = now;
        // 心跳单独执行，不让某条连接占住所有连接共用的定时线程。
        Thread.ofVirtual().name("pilot-stream-heartbeat").start(() -> {
            try {
                heartbeat.run();
                offer(HEARTBEAT_FRAME);
            } catch (RuntimeException failure) {
                terminate("heartbeat_error");
            } finally {
                heartbeatRunning.set(false);
            }
        });
    }

    /** 标记进入收尾阶段，允许已排队的控制帧写完后再结束连接（仍受发送超时约束） */
    public void finish() {
        synchronized (lock) {
            ending = true;
        }
        drain();
    }

    @Override
    public void close() {
        terminate("closed");
    }

    /** 幂等终止当前 SSE 连接、释放待发配额并异步触发关闭回调 */
    public void terminate(String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledFuture<?> timer = monitor;
        if (timer != null) {
            timer.cancel(false);
        }
        synchronized (lock) {
            transport.release(pendingBytes);
            pendingBytes = 0;
            queue.clear();
            lock.notifyAll();
        }
        transport.unregister(this);
        transport.closed(reason);
        try {
            context.complete();
        } catch (RuntimeException ignored) {
            // 容器可能已先完成或回收异步上下文
        }
        Thread.ofVirtual().name("pilot-stream-close").start(onClosed);
    }
}
