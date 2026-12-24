package com.pilot.core.session;

import com.pilot.core.event.EventEnvelope;
import com.pilot.kit.util.Checks;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 单个事件订阅者的有界投递管道：负责历史分页回放、实时快照衔接、超时看门狗与预算释放
 */
@Slf4j
class SessionEventDelivery implements EventSubscription {

    static final long ENVELOPE_OVERHEAD_BYTES = 1024L; // 单条信封元数据固定字节估算
    private static final long REFERENCE_ITEM_BYTES = 512L; // 超大事件定位引用的队列字节估算
    private static final long MONITOR_PERIOD_MILLIS = 50L; // 投递看门狗检查周期（毫秒）
    private static final long REVISION_CHECK_INTERVAL_MILLIS = 100L; // 空闲/活跃态历史修订号巡检周期（毫秒）

    private final SessionEventTransport transport; // 所属传输中心，提供全局预算与回放并发槽位
    private final String sessionId; // 订阅的目标会话 ID
    private final Consumer<EventEnvelope> downstream; // 普通事件投递回调
    private final Consumer<EventReference> references; // 超大持久化事件定位引用回调（可空）
    private final Consumer<LiveOutput> snapshots; // 实时未定稿输出快照回调（可空）
    private final Runnable onClosed; // 订阅结束后的异步清理回调（可空）
    private final BlockingQueue<PendingEvent> queue; // 订阅者专属有界实时事件队列
    private final AtomicBoolean closed = new AtomicBoolean(); // 关闭幂等标记
    private final Object budget = new Object(); // 保护单订阅者已占字节与队列出/入队原子性
    private final Thread worker; // 独立消费虚拟线程，避免慢订阅者拖垮发布线程
    private final long afterSequence; // 客户端已知游标序号
    private final long highWater; // 注册瞬间捕获的已落库高水位序号
    private final long revision; // 注册瞬间绑定的历史修订号

    private LiveOutput snapshot; // 待发送的实时未定稿快照（发完即置空）
    private long snapshotBytes; // 实时快照占用的全局与队列字节预算
    private volatile long sendingAt; // 当前正在执行回调的开始时间（纳秒，0 表示未在发送）
    private long revisionCheckedAt; // 上次核验历史修订号的时间（纳秒）
    private volatile boolean replaying = true; // 是否仍处于历史分页回放阶段
    private volatile String reason = "closed"; // 最终关闭原因，供上层诊断与监控统计
    private volatile ScheduledFuture<?> timer; // 超时看门狗调度句柄
    private long bytes; // 本订阅者当前占用的字节预算

    SessionEventDelivery(SessionEventTransport transport, String sessionId, Consumer<EventEnvelope> downstream,
                         Consumer<EventReference> references, Runnable onClosed, long afterSequence, long highWater,
                         long revision, Consumer<LiveOutput> snapshots, LiveOutput snapshot) {
        this.transport = Checks.isNotNull(transport, "transport 不能为空");
        this.sessionId = sessionId;
        this.downstream = downstream;
        this.references = references;
        this.onClosed = onClosed;
        this.afterSequence = afterSequence;
        this.highWater = highWater;
        this.revision = revision;
        this.snapshots = snapshots;
        this.snapshot = snapshot;
        this.queue = new ArrayBlockingQueue<>(transport.limits().queueItems());

        reserveSnapshotBudget(snapshot);
        this.worker = Thread.ofVirtual().name("pilot-event-delivery").unstarted(this::drain);
    }

    private void reserveSnapshotBudget(LiveOutput initialSnapshot) {
        if (initialSnapshot == null) return;
        long blocksBytes = initialSnapshot.blocks().stream().mapToLong(EventSize::estimate).sum();
        snapshotBytes = ENVELOPE_OVERHEAD_BYTES + blocksBytes;
        Checks.isTrue(snapshotBytes <= transport.limits().queueBytes(),
                () -> new IllegalStateException("临时输出交付预算不足"));
        boolean reserved = transport.reserveGlobalBytes(snapshotBytes);
        Checks.isTrue(reserved, () -> new IllegalStateException("临时输出交付预算不足"));
        bytes = snapshotBytes;
    }

    /**
     * 在释放会话锁后启动看门狗与虚拟投递线程
     */
    void start() {
        long startedAt = System.nanoTime();
        timer = transport.monitor().scheduleAtFixedRate(
                () -> checkDeadlines(startedAt), MONITOR_PERIOD_MILLIS, MONITOR_PERIOD_MILLIS, TimeUnit.MILLISECONDS);
        if (closed.get()) {
            timer.cancel(false);
        }
        worker.start();
    }

    /**
     * 将实时事件压入订阅者有界队列；预算或容量不足时主动断开慢消费者
     */
    void offer(EventEnvelope event, long size) {
        PendingEvent pending = wrapPending(event, size);
        boolean accepted = false;
        synchronized (budget) {
            if (closed.get()) {
                return;
            }
            if (bytes + pending.getBytes() <= transport.limits().queueBytes()
                    && queue.remainingCapacity() > 0
                    && transport.reserveGlobalBytes(pending.getBytes())) {
                bytes += pending.getBytes();
                queue.add(pending);
                accepted = true;
            }
        }
        if (!accepted) {
            close("queue_budget");
        }
    }

    @Override
    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public String closeReason() {
        return reason;
    }

    @Override
    public void close() {
        close("closed");
    }

    private void checkDeadlines(long startedAt) {
        long now = System.nanoTime();
        PendingEvent oldest = queue.peek();
        long sending = sendingAt;
        EventStreamLimits limits = transport.limits();
        if (sending != 0 && now - sending > TimeUnit.MILLISECONDS.toNanos(limits.sendMillis())) {
            close("send_timeout");
        } else if (oldest != null && now - oldest.getEnqueued() > TimeUnit.MILLISECONDS.toNanos(limits.queueWaitMillis())) {
            close("queue_timeout");
        } else if (replaying && now - startedAt > TimeUnit.MILLISECONDS.toNanos(limits.replayMillis())) {
            close("replay_timeout");
        }
    }

    private void drain() {
        try {
            // 1. 分页回放高水位以内的持久化历史事件
            if (!replayHistory()) {
                return;
            }
            if (!checkRevision(true)) {
                return;
            }

            // 2. 投递捕获的实时未定稿输出快照并释放其预算
            deliverSnapshot();

            // 3. 持续消费后续实时队列，同时周期巡检历史修订号
            drainLiveQueue();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            log.debug("订阅交付失败：{}", failure.getClass().getSimpleName());
            close(failure instanceof EventTooLargeException ? "event_too_large" : "delivery_error");
        } finally {
            releaseSnapshot();
            close();
            transport.workerExited();
        }
    }

    private boolean replayHistory() throws InterruptedException {
        long began = System.nanoTime();
        long cursor = afterSequence;
        while (!closed.get() && cursor < highWater) {
            if (!checkRevision(true)) return false;
            long next = replayNextPage(cursor);
            if (next == -2L) return false;
            if (next == -1L) break;
            cursor = next;
        }
        replaying = false;
        transport.recordReplayNanos(System.nanoTime() - began);
        return true;
    }

    private long replayNextPage(long cursor) throws InterruptedException {
        transport.acquireReplaySlot();
        try {
            List<EventEnvelope> page = transport.repository()
                    .replayPage(sessionId, cursor, highWater, transport.limits().pageSize());
            if (page.isEmpty()) return -1L;
            return deliverReplayPage(page, cursor);
        } finally {
            transport.releaseReplaySlot();
        }
    }

    private long deliverReplayPage(List<EventEnvelope> page, long cursor) {
        long current = cursor;
        for (EventEnvelope event : page) {
            if (closed.get() || !deliverReplayEvent(event)) return -2L;
            current = event.sequence();
        }
        return current;
    }

    private boolean deliverReplayEvent(EventEnvelope event) {
        PendingEvent pending = wrapPending(event, EventSize.estimate(event.payload()) + ENVELOPE_OVERHEAD_BYTES);
        synchronized (budget) {
            if (pending.getBytes() + bytes > transport.limits().queueBytes()
                    || !transport.reserveGlobalBytes(pending.getBytes())) {
                close("queue_budget");
                return false;
            }
            bytes += pending.getBytes();
        }
        try {
            send(pending);
        } finally {
            release(pending);
        }
        return true;
    }

    private void deliverSnapshot() {
        if (snapshots == null || closed.get()) {
            return;
        }
        sendingAt = System.nanoTime();
        try {
            snapshots.accept(snapshot);
        } finally {
            releaseSnapshot();
            sendingAt = 0;
        }
    }

    private void drainLiveQueue() throws InterruptedException {
        while (checkRevision(false)) {
            PendingEvent pending = queue.poll(1, TimeUnit.SECONDS);
            if (pending == null) continue;
            deliverAndRelease(pending);
        }
    }

    private void deliverAndRelease(PendingEvent pending) {
        try {
            send(pending);
        } finally {
            release(pending);
        }
    }

    private PendingEvent wrapPending(EventEnvelope event, long size) {
        boolean ephemeral = event.payload().type().ephemeral();
        if (!ephemeral && references != null && size > transport.limits().referenceBytes()) {
            EventReference ref = new EventReference(event.sequence(), event.sessionId(), event.runId(), event.type());
            return new PendingEvent(null, ref, REFERENCE_ITEM_BYTES, System.nanoTime());
        }
        return new PendingEvent(event, null, size, System.nanoTime());
    }

    private void send(PendingEvent pending) {
        if (!checkRevision(false)) {
            return;
        }
        sendingAt = System.nanoTime();
        try {
            if (pending.getReference() != null) {
                references.accept(pending.getReference());
            } else {
                downstream.accept(pending.getEvent());
            }
            transport.recordDelivered();
        } finally {
            sendingAt = 0;
        }
    }

    private boolean checkRevision(boolean force) {
        if (closed.get()) return false;
        long now = System.nanoTime();
        if (!force && now - revisionCheckedAt < TimeUnit.MILLISECONDS.toNanos(REVISION_CHECK_INTERVAL_MILLIS)) {
            return !closed.get();
        }
        revisionCheckedAt = now;
        if (transport.repository().historyRevision(sessionId) != revision) {
            close("history_changed");
            return false;
        }
        return !closed.get();
    }

    private void release(PendingEvent pending) {
        synchronized (budget) {
            bytes -= pending.getBytes();
            transport.releaseGlobalBytes(pending.getBytes());
        }
    }

    private void releaseSnapshot() {
        if (snapshotBytes != 0) {
            synchronized (budget) {
                bytes -= snapshotBytes;
                transport.releaseGlobalBytes(snapshotBytes);
                snapshotBytes = 0;
            }
        }
        snapshot = null;
    }

    private void close(String why) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        reason = why;
        transport.unsubscribe(sessionId, this);
        synchronized (budget) {
            PendingEvent pending;
            while ((pending = queue.poll()) != null) {
                release(pending);
            }
        }
        ScheduledFuture<?> scheduled = timer;
        if (scheduled != null) {
            scheduled.cancel(false);
        }
        worker.interrupt();
        transport.recordCloseReason(why);
        if (onClosed == null) return;
        Thread.ofVirtual().name("pilot-event-close").start(this::runCloseCallback);
    }

    private void runCloseCallback() {
        try {
            onClosed.run();
        } catch (RuntimeException failure) {
            log.debug("订阅关闭回调失败", failure);
        }
    }

    /**
     * 待投递队列元素：直传事件或超大事件定位引用二选一
     */
    @Getter
    private static class PendingEvent {

        private final EventEnvelope event; // 完整事件信封（引用模式时为 null）
        private final EventReference reference; // 超大事件定位引用（直传模式时为 null）
        private final long bytes; // 占用的字节预算
        private final long enqueued; // 入队时间戳（纳秒）

        private PendingEvent(EventEnvelope event, EventReference reference, long bytes, long enqueued) {
            this.event = event;
            this.reference = reference;
            this.bytes = bytes;
            this.enqueued = enqueued;
        }
    }
}
