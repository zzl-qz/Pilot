package com.pilot.core.session;

import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.EventType;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 会话事件传输中心：统一管理预览聚合、实时快照缓存、订阅注册表、全局字节预算与回放并发槽位
 */
class SessionEventTransport implements AutoCloseable {

    private static final long REPLAY_SLOT_UNIT_BYTES = 16L * 1024 * 1024; // 每 16 MiB 全局预算分配 1 个并发回放槽位
    private static final int MIN_REPLAY_SLOTS = 1; // 最少并发回放槽位
    private static final int MAX_REPLAY_SLOTS = 16; // 最多并发回放槽位

    private final SessionRepository repository; // 事件回放与历史修订号查询存储
    private final EventStreamLimits limits; // 连接数、队列字节与回放超时配置
    private final LiveOutputCache liveOutputs; // 实时未定稿输出快照缓存
    private final ScheduledExecutorService monitor; // 预览刷出与投递看门狗共享守护调度器
    private final BlockPreviewAggregator blockPreviews; // 临时流式预览聚合器
    private final Semaphore replaySlots; // 限制同时执行分页回放的并发槽位

    private final AtomicInteger replayPages = new AtomicInteger(); // 当前在途回放页数
    private final AtomicInteger peakReplayPages = new AtomicInteger(); // 峰值在途回放页数
    private final AtomicLong previewInputs = new AtomicLong(); // 接收的预览帧总数
    private final AtomicLong previewOutputs = new AtomicLong(); // 合并刷出后的预览帧总数
    private final AtomicInteger workers = new AtomicInteger(); // 当前存活投递线程数
    private final AtomicLong queuedBytes = new AtomicLong(); // 全局待投递队列已占字节
    private final AtomicLong peakBytes = new AtomicLong(); // 全局待投递队列峰值字节
    private final AtomicLong delivered = new AtomicLong(); // 累计成功投递事件数
    private final AtomicLong replayNanos = new AtomicLong(); // 累计历史回放耗时（纳秒）
    private final ConcurrentMap<String, AtomicLong> closedReasons = new ConcurrentHashMap<>(); // 关闭原因 -> 次数
    private final ConcurrentMap<String, CopyOnWriteArrayList<SessionEventDelivery>> subscribers =
            new ConcurrentHashMap<>(); // sessionId -> 活跃订阅投递管道列表

    SessionEventTransport(SessionRepository repository, EventStreamLimits limits, PreviewLimits previewLimits) {
        this.repository = Checks.isNotNull(repository, "repository 不能为空");
        this.limits = Checks.isNotNull(limits, "limits 不能为空");
        Checks.isNotNull(previewLimits, "previewLimits 不能为空");
        this.monitor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "pilot-event-monitor");
            thread.setDaemon(true);
            return thread;
        });
        this.blockPreviews = new BlockPreviewAggregator(previewLimits, monitor);
        this.liveOutputs = new LiveOutputCache(previewLimits);
        this.replaySlots = new Semaphore(
                Math.clamp(limits.totalBytes() / REPLAY_SLOT_UNIT_BYTES, MIN_REPLAY_SLOTS, MAX_REPLAY_SLOTS), true);
    }

    void acceptPreview(String sessionId, String runId, SessionEvent event, Instant timestamp,
                       LongSupplier sequenceWithoutPending, Consumer<Runnable> sessionLock) {
        Checks.isTrue(event instanceof AssistantBlockPreview, "preview 只接收块预览增量");
        AssistantBlockPreview blockPreview = (AssistantBlockPreview) event;
        BlockPreviewAggregator.Input input = new BlockPreviewAggregator.Input(sessionId, runId, blockPreview, timestamp);
        boolean accepted = blockPreviews.accept(input, sequenceWithoutPending, this::deliverBlockPreview,
                task -> Thread.ofVirtual().name("pilot-preview-flush").start(() -> sessionLock.accept(task)));
        if (accepted) {
            previewInputs.incrementAndGet();
        }
    }

    void finishPreview(String sessionId, boolean discard) {
        blockPreviews.finish(sessionId, this::deliverBlockPreview, discard);
    }

    void eventAppended(EventEnvelope envelope, boolean terminal) {
        if (envelope.payload().type() == EventType.RUN_STARTED) {
            liveOutputs.begin(envelope.sessionId(), envelope.runId());
        } else if (envelope.payload() instanceof AssistantBlockEvent block && (block.settled() || block.isAborted())) {
            liveOutputs.settleBlock(envelope.sessionId(), envelope.runId(), block.blockId(), block.kind(),
                    envelope.timestamp());
        }
        if (terminal) {
            liveOutputs.clear(envelope.sessionId());
        }
        deliver(envelope.sessionId(), envelope,
                EventSize.estimate(envelope.payload()) + SessionEventDelivery.ENVELOPE_OVERHEAD_BYTES);
    }

    void clearSession(String sessionId) {
        liveOutputs.clear(sessionId);
        CopyOnWriteArrayList<SessionEventDelivery> current = subscribers.get(sessionId);
        if (current != null) {
            current.forEach(SessionEventDelivery::close);
        }
    }

    LiveOutput snapshot(String sessionId, String runId, long sequence, long revision, boolean active) {
        return liveOutputs.snapshot(sessionId, runId, sequence, revision, active);
    }

    /**
     * 在会话锁内校验连接配额并注册订阅投递管道；调用方释放锁后再调用返回对象的 {@link SessionEventDelivery#start()}
     */
    SessionEventDelivery register(String sessionId, Consumer<EventEnvelope> listener,
                                  Consumer<EventReference> references, Runnable onClosed, long afterSequence,
                                  long highWater, long revision, Consumer<LiveOutput> snapshots, LiveOutput snapshot) {
        Checks.isTrue(listeners(sessionId).size() < limits.subscribersPerSession(),
                () -> new IllegalStateException("会话订阅数量已达上限"));
        if (workers.incrementAndGet() > limits.subscribers()) {
            workers.decrementAndGet();
            throw new IllegalStateException("事件流连接数量已达上限");
        }
        SessionEventDelivery delivery;
        try {
            delivery = new SessionEventDelivery(this, sessionId, listener, references, onClosed, afterSequence,
                    highWater, revision, snapshots, snapshot);
        } catch (RuntimeException failure) {
            workers.decrementAndGet();
            throw failure;
        }
        listeners(sessionId).add(delivery);
        return delivery;
    }

    int subscriberCount() {
        return subscribers.values().stream().mapToInt(List::size).sum();
    }

    SessionService.StreamMetrics metrics() {
        Map<String, Long> reasons = new TreeMap<>();
        closedReasons.forEach((key, value) -> reasons.put(key, value.get()));
        return new SessionService.StreamMetrics(subscriberCount(), workers.get(), queuedBytes.get(), peakBytes.get(),
                delivered.get(), replayNanos.get(), previewInputs.get(), previewOutputs.get(),
                blockPreviews.pendingSessions(), liveOutputs.blockBytes(), liveOutputs.size(), replayPages.get(),
                peakReplayPages.get(), Map.copyOf(reasons));
    }

    SessionRepository repository() {
        return repository;
    }

    EventStreamLimits limits() {
        return limits;
    }

    ScheduledExecutorService monitor() {
        return monitor;
    }

    boolean reserveGlobalBytes(long size) {
        long current;
        do {
            current = queuedBytes.get();
            if (size > limits.totalBytes() - current) {
                return false;
            }
        } while (!queuedBytes.compareAndSet(current, current + size));
        peakBytes.accumulateAndGet(current + size, Math::max);
        return true;
    }

    void releaseGlobalBytes(long size) {
        queuedBytes.addAndGet(-size);
    }

    void acquireReplaySlot() throws InterruptedException {
        replaySlots.acquire();
        peakReplayPages.accumulateAndGet(replayPages.incrementAndGet(), Math::max);
    }

    void releaseReplaySlot() {
        replayPages.decrementAndGet();
        replaySlots.release();
    }

    void recordDelivered() {
        delivered.incrementAndGet();
    }

    void recordReplayNanos(long nanos) {
        replayNanos.addAndGet(nanos);
    }

    void recordCloseReason(String why) {
        closedReasons.computeIfAbsent(why, ignored -> new AtomicLong()).incrementAndGet();
    }

    void workerExited() {
        workers.decrementAndGet();
    }

    void unsubscribe(String sessionId, SessionEventDelivery delivery) {
        subscribers.compute(sessionId, (key, current) -> {
            if (current == null) {
                return null;
            }
            current.remove(delivery);
            return current.isEmpty() ? null : current;
        });
    }

    @Override
    public void close() {
        subscribers.values().forEach(deliveries -> deliveries.forEach(SessionEventDelivery::close));
        monitor.shutdownNow();
    }

    private void deliverBlockPreview(BlockPreviewAggregator.Output preview) {
        previewOutputs.incrementAndGet();
        EventEnvelope envelope = liveOutputs.update(EventEnvelope.of(preview.getSequence(), preview.getTimestamp(),
                preview.getSessionId(), preview.getRunId(), preview.getPreview()));
        deliver(preview.getSessionId(), envelope,
                EventSize.estimate(preview.getPreview()) + SessionEventDelivery.ENVELOPE_OVERHEAD_BYTES);
    }

    private void deliver(String sessionId, EventEnvelope envelope, long size) {
        CopyOnWriteArrayList<SessionEventDelivery> current = subscribers.get(sessionId);
        if (current != null) {
            current.forEach(delivery -> delivery.offer(envelope, size));
        }
    }

    private CopyOnWriteArrayList<SessionEventDelivery> listeners(String sessionId) {
        return subscribers.computeIfAbsent(sessionId, key -> new CopyOnWriteArrayList<>());
    }
}
