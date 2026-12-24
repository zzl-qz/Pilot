package com.pilot.server.interaction;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.Setter;

/**
 * 交互中心 SSE 传输与重放管理器：为每个订阅连接维护独立有界发送队列与虚拟线程写循环，
 * 慢客户端背压时直接驱逐，并维护有界提醒缓冲支持 {@code Last-Event-ID} 断线补发。
 */
class InteractionHubStreamBroker {

    private static final long HEARTBEAT_SECONDS = 25; // SSE 心跳保活周期（秒）
    private static final String EVENT_SNAPSHOT = "interactions.snapshot"; // 待处理交互快照事件名
    private static final String EVENT_RUN_ATTENTION = "run.attention"; // 运行注意力提醒事件名
    private static final String HEARTBEAT_COMMENT = "ping"; // SSE 心跳注释内容
    private static final String HEARTBEAT_THREAD_NAME = "pilot-interactions-heartbeat"; // 心跳调度线程名

    private final int maxSubscribers; // 最大同时在线 SSE 订阅数
    private final int queueCapacity; // 单连接有界发送队列容量
    private final int replayCapacity; // 断线重放环形缓冲容量
    private final ConcurrentHashMap<SseEmitter, Subscriber> subscribers = new ConcurrentHashMap<>(); // 活跃 SSE 订阅表
    private final Deque<SseFrame> attentionHistory = new ArrayDeque<>(); // 运行提醒重放环形缓冲
    private final AtomicLong eventIds = new AtomicLong(); // 全局递增 SSE 事件序号
    private final AtomicLong subscriberIds = new AtomicLong(); // 订阅接入顺序号生成器
    private final AtomicBoolean closed = new AtomicBoolean(false); // 传输器关闭标记
    private final ExecutorService delivery; // 单连接异步写帧虚拟线程执行器
    private final ScheduledExecutorService heartbeat; // 定时心跳广播调度器

    InteractionHubStreamBroker(int maxSubscribers, int queueCapacity, int replayCapacity) {
        this.maxSubscribers = Math.max(1, maxSubscribers);
        this.queueCapacity = Math.max(4, queueCapacity);
        this.replayCapacity = Math.max(1, replayCapacity);
        this.delivery = Executors.newVirtualThreadPerTaskExecutor();
        this.heartbeat = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, HEARTBEAT_THREAD_NAME);
            thread.setDaemon(true);
            return thread;
        });
        this.heartbeat.scheduleAtFixedRate(this::sendHeartbeat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
    }

    boolean isClosed() {
        return closed.get();
    }

    boolean hasSubscribers() {
        return !subscribers.isEmpty();
    }

    int subscriberCount() {
        return subscribers.size();
    }

    SseEmitter subscribe(String lastEventId, SseEmitter emitter, Supplier<String> snapshotJsonSupplier) {
        Checks.isNotNull(emitter, "SseEmitter 不能为空");
        Checks.isNotNull(snapshotJsonSupplier, "快照生成器不能为空");
        if (closed.get()) {
            completeQuietly(emitter);
            return emitter;
        }
        Subscriber subscriber = new Subscriber(subscriberIds.incrementAndGet(), emitter, queueCapacity);
        emitter.onCompletion(() -> closeSubscriber(subscriber, false));
        emitter.onTimeout(() -> closeSubscriber(subscriber, true));
        emitter.onError(ignored -> closeSubscriber(subscriber, true));

        // 快照组装放在重放锁外，避免会话/协调器查询阻塞事件发布
        String snapshotJson = snapshotJsonSupplier.get();
        List<Subscriber> evicted = new ArrayList<>();
        boolean registered;
        synchronized (attentionHistory) {
            registered = registerSubscriberLocked(lastEventId, emitter, subscriber, snapshotJson, evicted);
        }
        // 在锁外完成被驱逐连接的回调清理，避免 Servlet 容器回调引发锁顺序反转
        for (Subscriber oldest : evicted) {
            closeSubscriber(oldest, true);
        }
        if (!registered) {
            closeSubscriber(subscriber, true);
            return emitter;
        }
        startWriter(subscriber);
        return emitter;
    }

    void broadcastSnapshot(String payload) {
        if (closed.get() || subscribers.isEmpty()) {
            return;
        }
        long watermark = eventIds.get();
        enqueueAll(SseFrame.event(watermark, EVENT_SNAPSHOT, payload));
    }

    void publishRunAttention(String payload) {
        if (closed.get()) {
            return;
        }
        SseFrame frame;
        List<Subscriber> targets;
        synchronized (attentionHistory) {
            long id = eventIds.incrementAndGet();
            frame = SseFrame.event(id, EVENT_RUN_ATTENTION, payload);
            attentionHistory.addLast(frame);
            while (attentionHistory.size() > replayCapacity) {
                attentionHistory.removeFirst();
            }
            targets = List.copyOf(subscribers.values());
        }
        for (Subscriber subscriber : targets) {
            enqueue(subscriber, frame);
        }
    }

    boolean shutdown() {
        if (!closed.compareAndSet(false, true)) {
            return false;
        }
        heartbeat.shutdownNow();
        for (Subscriber subscriber : List.copyOf(subscribers.values())) {
            closeSubscriber(subscriber, true);
        }
        delivery.shutdownNow();
        return true;
    }

    private boolean registerSubscriberLocked(String lastEventId, SseEmitter emitter, Subscriber subscriber,
        String snapshotJson, List<Subscriber> evicted) {
        if (closed.get()) return false;
        long latest = eventIds.get();
        Long parsedLast = parseLastEventId(lastEventId, latest);
        List<SseFrame> replay = collectReplayFrames(parsedLast);
        long snapshotWatermark = parsedLast != null && !replay.isEmpty() ? parsedLast : latest;
        enqueue(subscriber, SseFrame.event(snapshotWatermark, EVENT_SNAPSHOT, snapshotJson));
        for (SseFrame frame : replay) {
            enqueue(subscriber, frame);
        }
        if (subscriber.isClosed()) return false;
        collectOverflowSubscribers(evicted);
        subscribers.put(emitter, subscriber);
        return true;
    }

    private List<SseFrame> collectReplayFrames(Long parsedLast) {
        List<SseFrame> replay = new ArrayList<>();
        if (parsedLast == null) {
            return replay;
        }
        for (SseFrame frame : attentionHistory) {
            if (frame.getId() > parsedLast) {
                replay.add(frame);
            }
        }
        return replay;
    }

    private void collectOverflowSubscribers(List<Subscriber> evicted) {
        while (subscribers.size() >= maxSubscribers) {
            Subscriber oldest =
                subscribers.values().stream().min(Comparator.comparingLong(Subscriber::getOrder)).orElse(null);
            if (oldest == null) {
                break;
            }
            if (subscribers.remove(oldest.getEmitter(), oldest)) {
                evicted.add(oldest);
            }
        }
    }

    private void enqueueAll(SseFrame frame) {
        for (Subscriber subscriber : subscribers.values()) {
            enqueue(subscriber, frame);
        }
    }

    private void enqueue(Subscriber subscriber, SseFrame frame) {
        if (subscriber.isClosed()) {
            return;
        }
        if (!subscriber.getQueue().offer(frame)) {
            closeSubscriber(subscriber, true);
        }
    }

    private void startWriter(Subscriber subscriber) {
        if (subscriber.isClosed()) {
            return;
        }
        try {
            Future<?> task = delivery.submit(() -> drain(subscriber));
            subscriber.setWriter(task);
            if (subscriber.isClosed()) {
                task.cancel(true);
            }
        } catch (RuntimeException rejected) {
            closeSubscriber(subscriber, true);
        }
    }

    private void drain(Subscriber subscriber) {
        try {
            drainQueue(subscriber);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            boolean shouldComplete = subscriber.markClosed();
            subscribers.remove(subscriber.getEmitter(), subscriber);
            subscriber.getQueue().clear();
            if (shouldComplete) completeQuietly(subscriber.getEmitter());
        }
    }

    private void drainQueue(Subscriber subscriber) throws InterruptedException {
        while (!subscriber.isClosed()) {
            SseFrame frame = subscriber.getQueue().take();
            if (frame.isClose() || subscriber.isClosed()) break;
            sendFrame(subscriber, frame);
        }
    }

    private void sendFrame(Subscriber subscriber, SseFrame frame) {
        try {
            SseEmitter.SseEventBuilder event =
                frame.isHeartbeat() ? SseEmitter.event().comment(HEARTBEAT_COMMENT) : buildEventFrame(frame);
            subscriber.getEmitter().send(event);
        } catch (IOException | IllegalStateException error) {
            closeSubscriber(subscriber, false);
        }
    }

    private static SseEmitter.SseEventBuilder buildEventFrame(SseFrame frame) {
        SseEmitter.SseEventBuilder builder = SseEmitter.event();
        if (frame.getId() >= 0) builder.id(Long.toString(frame.getId()));
        return builder.name(frame.getName()).data(frame.getData());
    }

    private void sendHeartbeat() {
        if (closed.get() || subscribers.isEmpty()) {
            return;
        }
        enqueueAll(SseFrame.HEARTBEAT);
    }

    private void closeSubscriber(Subscriber subscriber, boolean completeEmitter) {
        if (!subscriber.markClosed()) {
            subscribers.remove(subscriber.getEmitter(), subscriber);
            return;
        }
        subscribers.remove(subscriber.getEmitter(), subscriber);
        subscriber.getQueue().clear();
        subscriber.getQueue().offer(SseFrame.CLOSE);
        Future<?> task = subscriber.getWriter();
        if (task != null) {
            task.cancel(true);
        }
        if (completeEmitter) {
            completeQuietly(subscriber.getEmitter());
        }
    }

    private static Long parseLastEventId(String raw, long latest) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(raw.strip());
            return parsed >= 0 && parsed <= latest ? parsed : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (IllegalStateException ignored) {
            // 已断开的连接无需重复结束
        }
    }

    @Getter
    private static class Subscriber {

        private final long order; // 订阅接入顺序，用于超出上限时驱逐最早连接
        private final SseEmitter emitter; // 底层 SSE 响应通道
        private final BlockingQueue<SseFrame> queue; // 该连接独占的有界发送队列
        private final AtomicBoolean closed = new AtomicBoolean(false); // 连接关闭状态标记
        @Setter
        private volatile Future<?> writer; // 异步写帧任务句柄

        Subscriber(long order, SseEmitter emitter, int capacity) {
            this.order = order;
            this.emitter = emitter;
            this.queue = new ArrayBlockingQueue<>(capacity);
        }

        boolean isClosed() {
            return closed.get();
        }

        boolean markClosed() {
            return closed.compareAndSet(false, true);
        }
    }

    @Getter
    private static class SseFrame {

        private static final SseFrame HEARTBEAT = new SseFrame(-1, null, null, true, false); // 心跳注释帧
        private static final SseFrame CLOSE = new SseFrame(-1, null, null, false, true); // 写线程退出哨兵帧

        private final long id; // 事件序号，非事件帧为 -1
        private final String name; // SSE 事件名
        private final String data; // 序列化后的 JSON 载荷
        private final boolean heartbeat; // 是否为心跳保活帧
        private final boolean close; // 是否为关闭哨兵帧

        private SseFrame(long id, String name, String data, boolean heartbeat, boolean close) {
            this.id = id;
            this.name = name;
            this.data = data;
            this.heartbeat = heartbeat;
            this.close = close;
        }

        private static SseFrame event(long id, String name, String data) {
            return new SseFrame(id, name, data, false, false);
        }
    }
}
