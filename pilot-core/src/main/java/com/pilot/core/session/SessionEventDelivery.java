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
 * 每个订阅者有自己的队列。重连时先补上断线期间的内容，再按顺序发送新消息。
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

    // 先把订阅登记好，等外面放开会话锁再开始发，免得发消息时把会话锁占住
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

        // 刚连上就要发的草稿也会占内存，不能等真正开始发送才算进去
        reserveSnapshotBudget(snapshot);
        this.worker = Thread.ofVirtual().name("pilot-event-delivery").unstarted(this::drain);
    }

    // 多个页面同时重连时，每份草稿都得算进单个连接和所有连接的内存上限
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
     * 放开会话锁后，再开始发送和计时。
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
     * 新消息只入队，发送慢的连接不能让其他人跟着等。
     */
    void offer(EventEnvelope event, long size) {
        // 太大的历史事件可以只放一个编号，所以先看实际要往队列里放多大的内容
        PendingEvent pending = wrapPending(event, size);
        boolean accepted = false;

        // 检查和入队放在一起，免得两个线程都看见还剩最后一个空位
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

        // 队列塞不下就断开这条连接，客户端重连后再补历史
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

    // 分开看是哪一步慢了。可能卡在发送、排队，也可能一直没补完历史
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

    // 恢复顺序不能乱，否则同一段回答可能先在页面上显示后半截，再被旧内容盖回去
    private void drain() {
        try {
            // 只补到订阅那一刻已经入库的序号，后来的消息已经在队列里了
            if (!replayHistory()) {
                return;
            }
            if (!checkRevision(true)) {
                return;
            }

            // 再补当时还没写完的那段回答，这部分从历史里查不到
            deliverSnapshot();

            // 从这里开始只发订阅后新到的消息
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

    // 客户端说自己看到了 afterSequence，就从下一条开始，一直补到 highWater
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

    // 每次只申请读一页的名额，长会话也要给别人读历史的机会。-1 表示读完，-2 表示中断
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

    // 发完一页才把最后发出的序号交给下一页继续查
    private long deliverReplayPage(List<EventEnvelope> page, long cursor) {
        long current = cursor;
        for (EventEnvelope event : page) {
            if (closed.get() || !deliverReplayEvent(event)) return -2L;
            current = event.sequence();
        }
        return current;
    }

    // 历史消息没有经过实时队列，发送时也得单独算上它占的空间
    private boolean deliverReplayEvent(EventEnvelope event) {
        PendingEvent pending = wrapPending(event, EventSize.estimate(event.payload()) + ENVELOPE_OVERHEAD_BYTES);

        // 新消息可能已经排满了，这里要和入队时共用同一把锁
        synchronized (budget) {
            if (pending.getBytes() + bytes > transport.limits().queueBytes()
                    || !transport.reserveGlobalBytes(pending.getBytes())) {
                close("queue_budget");
                return false;
            }
            bytes += pending.getBytes();
        }

        // 就算对方在发送途中断开了，也要把这条消息占的空间还回来
        try {
            send(pending);
        } finally {
            release(pending);
        }
        return true;
    }

    // 重连时的草稿只用一次，发完就可以让出这块内存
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

    // 即使没新消息也会定时醒来，看看原来的历史有没有被用户改过
    private void drainLiveQueue() throws InterruptedException {
        while (checkRevision(false)) {
            PendingEvent pending = queue.poll(1, TimeUnit.SECONDS);
            if (pending == null) continue;
            deliverAndRelease(pending);
        }
    }

    // 取出队列时还在用这条消息，要等发送结束才能把空间还掉
    private void deliverAndRelease(PendingEvent pending) {
        try {
            send(pending);
        } finally {
            release(pending);
        }
    }

    // 只有存过的事件才能凭编号再去查，临时预览只能发原文
    private PendingEvent wrapPending(EventEnvelope event, long size) {
        boolean ephemeral = event.payload().type().ephemeral();
        if (!ephemeral && references != null && size > transport.limits().referenceBytes()) {
            EventReference ref = new EventReference(event.sequence(), event.sessionId(), event.runId(), event.type());
            return new PendingEvent(null, ref, REFERENCE_ITEM_BYTES, System.nanoTime());
        }
        return new PendingEvent(event, null, size, System.nanoTime());
    }

    // 真正发送前再核对一遍，排队期间用户可能已经改过历史
    private void send(PendingEvent pending) {
        if (!checkRevision(false)) {
            return;
        }

        // 从这里到回调结束才算发送耗时，不把排队时间混进来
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

    // 补历史时每页都查版本。实时输出可能每秒来很多小段，短时间内可以共用上次的检查结果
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

    // 单个连接和所有连接的占用要一起扣回去
    private void release(PendingEvent pending) {
        synchronized (budget) {
            bytes -= pending.getBytes();
            transport.releaseGlobalBytes(pending.getBytes());
        }
    }

    // 发完草稿和连接提前关闭都会走到这里，同一份空间只能还一次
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

    // 超时和主动关闭可能同时发生，只让先到的那个记下原因并做清理
    private void close(String why) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        reason = why;

        // 先停止接收新消息，再清掉还没发的。已经取出的那条由发送线程自己归还
        transport.unsubscribe(sessionId, this);
        synchronized (budget) {
            PendingEvent pending;
            while ((pending = queue.poll()) != null) {
                release(pending);
            }
        }

        // 不再检查超时，同时叫醒还在等消息的线程
        ScheduledFuture<?> scheduled = timer;
        if (scheduled != null) {
            scheduled.cancel(false);
        }
        worker.interrupt();
        transport.recordCloseReason(why);

        // 另开线程通知调用方，免得一个慢回调拖住其他连接的超时检查
        if (onClosed == null) return;
        Thread.ofVirtual().name("pilot-event-close").start(this::runCloseCallback);
    }

    // 关闭通知失败只记日志，此时连接已经结束
    private void runCloseCallback() {
        try {
            onClosed.run();
        } catch (RuntimeException failure) {
            log.debug("订阅关闭回调失败", failure);
        }
    }

    /**
     * 队列里存的是事件本身，或者一张能按序号取回大事件的凭据。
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
