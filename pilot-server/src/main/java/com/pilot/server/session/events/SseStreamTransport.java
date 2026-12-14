package com.pilot.server.session.events;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.pilot.core.session.EventStreamLimits;

/** SSE 连接共享的调度资源与聚合指标。 */
@Component
public final class SseStreamTransport {
    private final long maxQueuedBytes;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "pilot-stream-monitor");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong active = new AtomicLong();
    private final AtomicLong queuedBytes = new AtomicLong();
    private final AtomicLong peakQueuedBytes = new AtomicLong();
    private final AtomicLong sentBytes = new AtomicLong();
    private final AtomicLong sentFrames = new AtomicLong();
    private final AtomicLong maxSendNanos = new AtomicLong();
    private final Map<String, AtomicLong> closed = new ConcurrentHashMap<>();
    private final Set<AutoCloseable> activeStreams = ConcurrentHashMap.newKeySet();

    @Autowired
    public SseStreamTransport(EventStreamLimits limits) {
        this.maxQueuedBytes = limits == null ? EventStreamLimits.defaults().totalBytes() : limits.totalBytes();
    }

    SseStreamTransport() {
        this(EventStreamLimits.defaults());
    }

    public record Metrics(long connections, long queuedBytes, long peakQueuedBytes, long sentBytes, long sentFrames,
        long maxSendNanos, Map<String, Long> closed) {
    }

    public ScheduledExecutorService timer() {
        return timer;
    }

    public void opened() {
        active.incrementAndGet();
    }

    public void register(AutoCloseable stream) {
        if (stream != null) {
            activeStreams.add(stream);
        }
    }

    public void unregister(AutoCloseable stream) {
        if (stream != null) {
            activeStreams.remove(stream);
        }
    }

    /** 容器开始关闭时立即结束所有活跃 SSE 连接，避免 Tomcat 优雅停机空等。 */
    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        for (AutoCloseable stream : Set.copyOf(activeStreams)) {
            activeStreams.remove(stream);
            try {
                stream.close();
            } catch (Exception failure) {
                // 停机收尾阶段逐一关闭连接，单个连接异常不影响其余连接释放
                LoggerFactory.getLogger(SseStreamTransport.class).debug("停机关闭 SSE 流失败: {}", failure.getMessage());
            }
        }
    }

    public boolean reserve(long bytes) {
        long current;
        do {
            current = queuedBytes.get();
            if (bytes > maxQueuedBytes - current) {
                return false;
            }
        } while (!queuedBytes.compareAndSet(current, current + bytes));
        peakQueuedBytes.accumulateAndGet(current + bytes, Math::max);
        return true;
    }

    public void release(long bytes) {
        queuedBytes.addAndGet(-bytes);
    }

    public void sent(long bytes) {
        sentBytes.addAndGet(bytes);
    }

    public void frameSent(long elapsedNanos) {
        sentFrames.incrementAndGet();
        maxSendNanos.accumulateAndGet(elapsedNanos, Math::max);
    }

    public void closed(String reason) {
        active.decrementAndGet();
        closed.computeIfAbsent(reason, ignored -> new AtomicLong()).incrementAndGet();
    }

    public Metrics metrics() {
        Map<String, Long> reasons = new TreeMap<>();
        closed.forEach((key, value) -> reasons.put(key, value.get()));
        return new Metrics(active.get(), queuedBytes.get(), peakQueuedBytes.get(), sentBytes.get(), sentFrames.get(),
            maxSendNanos.get(), Map.copyOf(reasons));
    }

    @PreDestroy
    void shutdown() {
        timer.shutdownNow();
    }
}
