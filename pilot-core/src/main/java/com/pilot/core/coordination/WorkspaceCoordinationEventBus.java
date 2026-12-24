package com.pilot.core.coordination;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.pilot.kit.util.Checks;

/**
 * 工作区协调事件的发布、有界回放与订阅分发总线。
 * 在历史锁内原子完成序号分配、有界缓存写入与非阻塞入队，确保回放与实时订阅顺序一致；
 * 每个订阅拥有独立有界队列与虚拟投递线程，慢消费者直接关闭而不拖慢发布方。
 */
public class WorkspaceCoordinationEventBus
    implements WorkspaceEventPublisher, WorkspaceEventReplay, WorkspaceEventFeed, AutoCloseable {

    private static final String REASON_CLOSED = "closed"; // 主动关闭原因码
    private static final String REASON_QUEUE_OVERFLOW = "queue_overflow"; // 慢消费者队列溢出原因码
    private static final String REASON_DELIVERY_ERROR = "delivery_error"; // 订阅回调异常原因码

    private final WorkspaceEventLimits limits; // 缓存、事件大小与订阅容量上限
    private final Clock clock; // 统一时间源
    private final Object historyLock = new Object(); // 历史缓冲与序号分配互斥锁
    private final ArrayDeque<WorkspaceCoordinationEvent> history = new ArrayDeque<>(); // 有界历史事件队列
    private final AtomicLong sequence = new AtomicLong(); // 单调递增事件序号
    private final AtomicLong deliveryIds = new AtomicLong(); // 订阅通道编号生成器
    private final AtomicLong delivered = new AtomicLong(); // 累计成功投递事件数
    private final AtomicLong dropped = new AtomicLong(); // 历史缓冲挤出淘汰的事件数
    private final ConcurrentMap<String, Long> closeReasons = new ConcurrentHashMap<>(); // 各类关闭原因计数
    private final ConcurrentMap<Long, WorkspaceEventDelivery> deliveries = new ConcurrentHashMap<>(); // 活跃订阅表
    private long historyBytes; // 当前历史缓冲估算字节数

    public WorkspaceCoordinationEventBus() {
        this(WorkspaceEventLimits.defaults(), Clock.systemUTC());
    }

    public WorkspaceCoordinationEventBus(WorkspaceEventLimits limits) {
        this(limits, Clock.systemUTC());
    }

    public WorkspaceCoordinationEventBus(WorkspaceEventLimits limits, Clock clock) {
        this.limits = Checks.isNotNull(limits, "limits 不能为空");
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
    }

    /**
     * 事件总线运行统计，便于排查订阅关闭与历史淘汰情况
     */
    public record Metrics(long published, int subscriptions, long deliveredEvents, long droppedEvents,
        Map<String, Long> closeReasons) {
    }

    @Override
    public WorkspaceCoordinationEvent publish(WorkspaceEventDraft draft) {
        Checks.isNotNull(draft, "draft 不能为空");
        WorkspaceCoordinationEvent event;
        synchronized (historyLock) {
            // 锁内分配序号、截断超长载荷并写入有界历史缓冲
            long next = sequence.incrementAndGet();
            Instant timestamp = clock.instant();
            event = new WorkspaceCoordinationEvent(next, timestamp, draft.type(), draft.projectId(), draft.sessionId(),
                draft.directory(), draft.subject(), draft.details()).compacted(limits.maxEventBytes());
            history.addLast(event);
            historyBytes += event.estimatedBytes();
            evictOverflowHistory();

            // 锁内执行非阻塞入队，保证每个订阅看到的事件顺序严格等于发布顺序
            deliveries.values().forEach(delivery -> delivery.offer(event));
        }
        return event;
    }

    @Override
    public List<WorkspaceCoordinationEvent> replay(long afterSequence, ProjectCoordinationScope scope, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<WorkspaceCoordinationEvent> page = new ArrayList<>();
        synchronized (historyLock) {
            for (WorkspaceCoordinationEvent event : history) {
                if (event.sequence() <= afterSequence || !event.visibleTo(scope)) {
                    continue;
                }
                page.add(event);
                if (page.size() >= limit) {
                    break;
                }
            }
        }
        return List.copyOf(page);
    }

    @Override
    public long latestSequence() {
        return sequence.get();
    }

    @Override
    public long earliestRetainedSequence() {
        synchronized (historyLock) {
            WorkspaceCoordinationEvent oldest = history.peekFirst();
            return oldest == null ? sequence.get() : oldest.sequence();
        }
    }

    @Override
    public WorkspaceEventSubscription subscribe(ProjectCoordinationScope scope, long afterSequence,
        Consumer<WorkspaceCoordinationEvent> listener) {
        Checks.isNotNull(scope, "scope 不能为空");
        Checks.isNotNull(listener, "listener 不能为空");
        WorkspaceEventDelivery delivery = new WorkspaceEventDelivery(deliveryIds.incrementAndGet(), scope,
            Math.max(0, afterSequence), listener);
        synchronized (deliveries) {
            Checks.isTrue(deliveries.size() < limits.maxSubscribers(),
                () -> new IllegalStateException("工作区事件订阅数量已达上限"));
            deliveries.put(delivery.id, delivery);
        }
        delivery.start();
        return delivery;
    }

    @Override
    public int subscriptionCount() {
        return deliveries.size();
    }

    public Metrics metrics() {
        Map<String, Long> reasons = new TreeMap<>();
        closeReasons.forEach(reasons::put);
        return new Metrics(sequence.get(), subscriptionCount(), delivered.get(), dropped.get(), Map.copyOf(reasons));
    }

    @Override
    public void close() {
        deliveries.values().forEach(delivery -> delivery.close(REASON_CLOSED));
    }

    private void evictOverflowHistory() {
        while (history.size() > 1 && (history.size() > limits.maxEvents() || historyBytes > limits.maxBytes())) {
            WorkspaceCoordinationEvent oldest = history.pollFirst();
            if (oldest == null) {
                break;
            }
            historyBytes -= oldest.estimatedBytes();
            dropped.incrementAndGet();
        }
    }

    private void unsubscribe(WorkspaceEventDelivery delivery) {
        deliveries.remove(delivery.id, delivery);
        closeReasons.merge(delivery.closeReason(), 1L, Long::sum);
    }

    /**
     * 单个订阅通道：有界队列配合独立虚拟投递线程，先补历史再消费实时事件并按序号去重
     */
    private class WorkspaceEventDelivery implements WorkspaceEventSubscription {

        private final long id; // 订阅通道编号
        private final ProjectCoordinationScope scope; // 订阅方协调范围
        private final Consumer<WorkspaceCoordinationEvent> listener; // 投递回调
        private final BlockingQueue<WorkspaceCoordinationEvent> queue = new ArrayBlockingQueue<>(limits.queueItems()); // 实时事件缓冲队列
        private final AtomicBoolean closed = new AtomicBoolean(); // 关闭标记
        private final AtomicLong cursor; // 已投递的最新事件序号
        private final AtomicLong deliveredCount = new AtomicLong(); // 累计投递条数
        private volatile String closeReason = REASON_CLOSED; // 通道关闭原因
        private Thread worker; // 投递虚拟线程

        WorkspaceEventDelivery(long id, ProjectCoordinationScope scope, long afterSequence,
            Consumer<WorkspaceCoordinationEvent> listener) {
            this.id = id;
            this.scope = scope;
            this.listener = listener;
            this.cursor = new AtomicLong(afterSequence);
        }

        void start() {
            worker = Thread.ofVirtual().name("workspace-event-delivery").unstarted(this::run);
            worker.start();
        }

        void offer(WorkspaceCoordinationEvent event) {
            if (closed.get() || !event.visibleTo(scope) || event.sequence() <= cursor.get()) {
                return;
            }
            if (!queue.offer(event)) {
                close(REASON_QUEUE_OVERFLOW);
            }
        }

        private void run() {
            try {
                replayHistory();
                drainLiveEvents();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException failure) {
                close(REASON_DELIVERY_ERROR);
                return;
            }
            close(REASON_CLOSED);
        }

        private void drainLiveEvents() throws InterruptedException {
            while (!closed.get()) {
                WorkspaceCoordinationEvent event = queue.poll(1, TimeUnit.SECONDS);
                if (event != null) deliver(event);
            }
        }

        private void replayHistory() {
            while (!closed.get()) {
                List<WorkspaceCoordinationEvent> page = replay(cursor.get(), scope, limits.replayPageSize());
                if (!deliverReplayPage(page) || page.size() < limits.replayPageSize()) return;
            }
        }

        private boolean deliverReplayPage(List<WorkspaceCoordinationEvent> page) {
            for (WorkspaceCoordinationEvent event : page) {
                if (closed.get()) return false;
                deliver(event);
            }
            return true;
        }

        private void deliver(WorkspaceCoordinationEvent event) {
            if (event.sequence() <= cursor.get()) {
                return;
            }
            listener.accept(event);
            cursor.set(event.sequence());
            deliveredCount.incrementAndGet();
            delivered.incrementAndGet();
        }

        @Override
        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public String closeReason() {
            return closeReason;
        }

        @Override
        public long cursor() {
            return cursor.get();
        }

        @Override
        public long deliveredCount() {
            return deliveredCount.get();
        }

        @Override
        public void close() {
            close(REASON_CLOSED);
        }

        void close(String reason) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            closeReason = reason;
            queue.clear();
            Thread current = worker;
            if (current != null && current != Thread.currentThread()) {
                current.interrupt();
            }
            unsubscribe(this);
        }
    }
}
