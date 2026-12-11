package com.pilot.server.interaction;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.approval.PendingApproval;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.core.tool.runtime.QuestionBroker.PendingQuestion;
import com.pilot.server.notifications.DeliveryService;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 全局交互中心：实时汇集所有会话的待审批、待选择与运行注意力信号（完成/失败/需介入），
 * 通过全局 SSE 推向工作台与桌面独立提醒，解决切换会话或切出窗口后看不到等待事项的问题。
 *
 * <p>每个订阅连接拥有独立的有界发送队列与异步写入线程，慢客户端背压时直接驱逐断开，
 * 绝不在 Agent 主循环或审批/提问回调线程上同步阻塞写网络；同时维护有界事件缓冲支持 {@code Last-Event-ID} 断线补发。
 */
@Service
@Slf4j
public class InteractionHub {
    static final int DEFAULT_MAX_SUBSCRIBERS = 64;
    static final int DEFAULT_QUEUE_CAPACITY = 128;
    static final int DEFAULT_REPLAY_CAPACITY = 64;
    private static final long HEARTBEAT_SECONDS = 25;

    private final ApprovalBroker approvals;
    private final QuestionBroker questions;
    private final SessionService sessions;
    private final ObjectMapper objectMapper;
    private final int maxSubscribers;
    private final int queueCapacity;
    private final int replayCapacity;
    private final ConcurrentHashMap<SseEmitter, Subscriber> subscribers = new ConcurrentHashMap<>();
    private final Deque<SseFrame> attentionHistory = new ArrayDeque<>();
    private final AtomicLong eventIds = new AtomicLong();
    private final AtomicLong subscriberIds = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ExecutorService delivery;
    private final ScheduledExecutorService heartbeat;
    private final Runnable brokerListener = this::broadcastSnapshot;
    private final Set<String> notifiedInteractionKeys = ConcurrentHashMap.newKeySet();
    private volatile DeliveryService deliveryService;

    @Autowired(required = false)
    public void setDeliveryService(DeliveryService deliveryService) {
        this.deliveryService = deliveryService;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public InteractionHub(ApprovalBroker approvals, QuestionBroker questions, SessionService sessions,
        ObjectMapper objectMapper) {
        this(approvals, questions, sessions, objectMapper, DEFAULT_MAX_SUBSCRIBERS, DEFAULT_QUEUE_CAPACITY,
            DEFAULT_REPLAY_CAPACITY);
    }

    InteractionHub(ApprovalBroker approvals, QuestionBroker questions, SessionService sessions,
        ObjectMapper objectMapper, int maxSubscribers, int queueCapacity, int replayCapacity) {
        this.approvals = Objects.requireNonNull(approvals, "approvals must not be null");
        this.questions = Objects.requireNonNull(questions, "questions must not be null");
        this.sessions = Objects.requireNonNull(sessions, "sessions must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.maxSubscribers = Math.max(1, maxSubscribers);
        this.queueCapacity = Math.max(4, queueCapacity);
        this.replayCapacity = Math.max(1, replayCapacity);
        if (approvals instanceof InMemoryApprovalBroker memory) {
            memory.addListener(brokerListener);
        }
        questions.addListener(brokerListener);
        this.delivery = Executors.newVirtualThreadPerTaskExecutor();
        this.heartbeat = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pilot-interactions-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        this.heartbeat.scheduleAtFixedRate(this::sendHeartbeat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
    }

    public PendingSnapshot snapshot() {
        List<PendingApproval> rawApprovals = approvals.pending();
        List<PendingQuestion> rawQuestions = questions.pending();
        Map<String, String> titles = new HashMap<>();
        List<PendingApprovalView> approvalViews = rawApprovals.stream().map(item -> {
            String sid = clean(item.sessionId());
            return new PendingApprovalView(item.callId(), sid, sessionTitle(sid, titles), item.toolName(),
                item.argsSummary(), item.args(), item.requestedAt(), item.expiresAt());
        }).toList();
        List<PendingQuestionView> questionViews = rawQuestions.stream().map(item -> {
            String sid = clean(item.sessionId());
            return new PendingQuestionView(item.callId(), sid, sessionTitle(sid, titles), item.question(),
                item.options(), item.requestedAt(), item.expiresAt(), item.recommendedIndex(), item.rationales(),
                item.multiSelect(), item.stepHint());
        }).toList();
        return new PendingSnapshot(approvalViews, questionViews);
    }

    public SseEmitter subscribe() {
        return subscribe(null);
    }

    public SseEmitter subscribe(String lastEventId) {
        return subscribe(lastEventId, new SseEmitter(0L));
    }

    SseEmitter subscribe(String lastEventId, SseEmitter emitter) {
        if (closed.get()) {
            completeQuietly(emitter);
            return emitter;
        }
        evictOverflowSubscribers();
        Subscriber subscriber = new Subscriber(subscriberIds.incrementAndGet(), emitter, queueCapacity);
        emitter.onCompletion(() -> closeSubscriber(subscriber, false));
        emitter.onTimeout(() -> closeSubscriber(subscriber, true));
        emitter.onError(ignored -> closeSubscriber(subscriber, true));
        String snapshotJson = toJson(snapshot());
        synchronized (attentionHistory) {
            long latest = eventIds.get();
            Long parsedLast = parseLastEventId(lastEventId, latest);
            List<SseFrame> replay = new ArrayList<>();
            if (parsedLast != null) {
                for (SseFrame frame : attentionHistory) {
                    if (frame.id > parsedLast) {
                        replay.add(frame);
                    }
                }
            }
            long snapshotWatermark = parsedLast != null && !replay.isEmpty() ? parsedLast : latest;
            enqueue(subscriber, SseFrame.event(snapshotWatermark, "interactions.snapshot", snapshotJson));
            for (SseFrame frame : replay) {
                enqueue(subscriber, frame);
            }
            if (subscriber.closed.get()) {
                return emitter;
            }
            subscribers.put(emitter, subscriber);
        }
        startWriter(subscriber);
        return emitter;
    }

    int subscriberCount() {
        return subscribers.size();
    }

    public void broadcastSnapshot() {
        if (closed.get()) {
            return;
        }
        DeliveryService notifier = this.deliveryService;
        if (subscribers.isEmpty() && notifier == null) {
            return;
        }
        PendingSnapshot current = snapshot();
        if (notifier != null) {
            notifyDeliveryForPending(notifier, current);
        }
        if (subscribers.isEmpty()) {
            return;
        }
        String payload = toJson(current);
        long watermark = eventIds.get();
        enqueueAll(SseFrame.event(watermark, "interactions.snapshot", payload));
    }

    private void notifyDeliveryForPending(DeliveryService notifier, PendingSnapshot current) {
        try {
            Set<String> activeKeys = new HashSet<>();
            for (PendingApprovalView item : current.approvals()) {
                String key = "approval:" + clean(item.callId());
                activeKeys.add(key);
                if (notifiedInteractionKeys.add(key)) {
                    String scope = item.sessionTitle().isBlank() ? "后台任务" : item.sessionTitle();
                    String detail = item.argsSummary().isBlank() ? "等待批准调用工具 " + item.toolName()
                        : "工具 " + item.toolName() + "：" + item.argsSummary();
                    notifier.notifyAttention(key, "需要审批 · " + scope, detail, "NEED_APPROVAL");
                }
            }
            for (PendingQuestionView item : current.questions()) {
                String key = "question:" + clean(item.callId());
                activeKeys.add(key);
                if (notifiedInteractionKeys.add(key)) {
                    String scope = item.sessionTitle().isBlank() ? "后台任务" : item.sessionTitle();
                    String opts = item.options() == null || item.options().isEmpty() ? ""
                        : "（可选：" + String.join(" / ", item.options()) + "）";
                    notifier.notifyAttention(key, "需要输入 · " + scope, item.question() + opts, "NEED_INPUT");
                }
            }
            notifiedInteractionKeys.retainAll(activeKeys);
        } catch (RuntimeException e) {
            log.warn("待处理审批/提问写入外发通知队列失败", e);
        }
    }

    public void publishRunAttention(String sessionId, String runId, String kind, String outcome, String title,
        String summary) {
        if (closed.get()) {
            return;
        }
        String sid = clean(sessionId);
        String resolvedTitle = title != null && !title.isBlank() ? title.strip()
            : sid.isEmpty() ? "当前对话" : sessions.find(sid).map(Session::title).orElse("当前对话");
        String cleanedKind = clean(kind);
        String cleanedOutcome = clean(outcome);
        String cleanedSummary = summary == null ? "" : summary.strip();
        RunAttentionEvent payload = new RunAttentionEvent(sid, clean(runId), cleanedKind, cleanedOutcome, resolvedTitle,
            cleanedSummary, Instant.now());
        String json = toJson(payload);
        SseFrame frame;
        List<Subscriber> targets;
        synchronized (attentionHistory) {
            long id = eventIds.incrementAndGet();
            frame = SseFrame.event(id, "run.attention", json);
            attentionHistory.addLast(frame);
            while (attentionHistory.size() > replayCapacity) {
                attentionHistory.removeFirst();
            }
            targets = List.copyOf(subscribers.values());
        }
        for (Subscriber subscriber : targets) {
            enqueue(subscriber, frame);
        }
        DeliveryService notifier = this.deliveryService;
        if (notifier != null && requiresInputAttention(cleanedKind, cleanedOutcome) && !clean(runId).isEmpty()) {
            try {
                notifier.notifyAttention("attention:" + clean(runId) + ":" + cleanedKind, "需要介入 · " + resolvedTitle,
                    cleanedSummary, cleanedOutcome.isEmpty() ? "NEED_INPUT" : cleanedOutcome);
            } catch (RuntimeException e) {
                log.warn("运行需介入信号写入外发通知队列失败", e);
            }
        }
    }

    private static boolean requiresInputAttention(String kind, String outcome) {
        return "attention".equalsIgnoreCase(kind) || "handoff".equalsIgnoreCase(kind)
            || "NEED_INPUT".equalsIgnoreCase(outcome) || "HANDOFF".equalsIgnoreCase(outcome);
    }

    String sessionTitle(String sessionId) {
        return sessionTitle(sessionId, new HashMap<>());
    }

    private String sessionTitle(String sessionId, Map<String, String> cache) {
        if (sessionId.isEmpty()) {
            return "";
        }
        return cache.computeIfAbsent(sessionId, id -> sessions.find(id).map(Session::title).orElse("当前对话"));
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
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

    private String toJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    private void evictOverflowSubscribers() {
        while (subscribers.size() >= maxSubscribers) {
            Subscriber oldest = subscribers.values().stream().min(Comparator.comparingLong(s -> s.order)).orElse(null);
            if (oldest == null) {
                break;
            }
            closeSubscriber(oldest, true);
        }
    }

    private void enqueueAll(SseFrame frame) {
        for (Subscriber subscriber : subscribers.values()) {
            enqueue(subscriber, frame);
        }
    }

    private void enqueue(Subscriber subscriber, SseFrame frame) {
        if (subscriber.closed.get()) {
            return;
        }
        if (!subscriber.queue.offer(frame)) {
            closeSubscriber(subscriber, true);
        }
    }

    private void startWriter(Subscriber subscriber) {
        try {
            subscriber.writer = delivery.submit(() -> drain(subscriber));
        } catch (RuntimeException rejected) {
            closeSubscriber(subscriber, true);
        }
    }

    private void drain(Subscriber subscriber) {
        try {
            while (!subscriber.closed.get()) {
                SseFrame frame = subscriber.queue.take();
                if (frame.close || subscriber.closed.get()) {
                    break;
                }
                sendFrame(subscriber, frame);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            boolean shouldComplete = subscriber.closed.compareAndSet(false, true);
            subscribers.remove(subscriber.emitter, subscriber);
            subscriber.queue.clear();
            if (shouldComplete) {
                completeQuietly(subscriber.emitter);
            }
        }
    }

    private void sendFrame(Subscriber subscriber, SseFrame frame) {
        try {
            if (frame.heartbeat) {
                subscriber.emitter.send(SseEmitter.event().comment("ping"));
            } else {
                var builder = SseEmitter.event();
                if (frame.id >= 0) {
                    builder.id(Long.toString(frame.id));
                }
                builder.name(frame.name).data(frame.data);
                subscriber.emitter.send(builder);
            }
        } catch (IOException | IllegalStateException error) {
            closeSubscriber(subscriber, false);
        }
    }

    private void sendHeartbeat() {
        if (closed.get() || subscribers.isEmpty()) {
            return;
        }
        enqueueAll(SseFrame.HEARTBEAT);
    }

    private void closeSubscriber(Subscriber subscriber, boolean completeEmitter) {
        if (!subscriber.closed.compareAndSet(false, true)) {
            subscribers.remove(subscriber.emitter, subscriber);
            return;
        }
        subscribers.remove(subscriber.emitter, subscriber);
        subscriber.queue.clear();
        subscriber.queue.offer(SseFrame.CLOSE);
        Future<?> task = subscriber.writer;
        if (task != null) {
            task.cancel(true);
        }
        if (completeEmitter) {
            completeQuietly(subscriber.emitter);
        }
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (IllegalStateException ignored) {
            // 已断开的连接无需重复结束
        }
    }

    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void shutdown() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (approvals instanceof InMemoryApprovalBroker memory) {
            memory.removeListener(brokerListener);
        }
        questions.removeListener(brokerListener);
        heartbeat.shutdownNow();
        for (Subscriber subscriber : List.copyOf(subscribers.values())) {
            closeSubscriber(subscriber, true);
        }
        delivery.shutdownNow();
    }

    private static final class Subscriber {
        final long order;
        final SseEmitter emitter;
        final BlockingQueue<SseFrame> queue;
        final AtomicBoolean closed = new AtomicBoolean(false);
        volatile Future<?> writer;

        Subscriber(long order, SseEmitter emitter, int capacity) {
            this.order = order;
            this.emitter = emitter;
            this.queue = new ArrayBlockingQueue<>(capacity);
        }
    }

    private static final class SseFrame {
        static final SseFrame HEARTBEAT = new SseFrame(-1, null, null, true, false);
        static final SseFrame CLOSE = new SseFrame(-1, null, null, false, true);

        final long id;
        final String name;
        final String data;
        final boolean heartbeat;
        final boolean close;

        private SseFrame(long id, String name, String data, boolean heartbeat, boolean close) {
            this.id = id;
            this.name = name;
            this.data = data;
            this.heartbeat = heartbeat;
            this.close = close;
        }

        static SseFrame event(long id, String name, String data) {
            return new SseFrame(id, name, data, false, false);
        }
    }

    public record PendingApprovalView(String callId, String sessionId, String sessionTitle, String toolName,
        String argsSummary, Map<String, Object> structuredArgs, Instant requestedAt, Instant expiresAt) {
    }

    public record PendingQuestionView(String callId, String sessionId, String sessionTitle, String question,
        List<String> options, Instant requestedAt, Instant expiresAt, Integer recommendedIndex, List<String> rationales,
        boolean multiSelect, String stepHint) {
        public PendingQuestionView(String callId, String sessionId, String sessionTitle, String question,
            List<String> options, Instant requestedAt, Instant expiresAt) {
            this(callId, sessionId, sessionTitle, question, options, requestedAt, expiresAt, null, List.of(), false,
                "");
        }
    }

    public record PendingSnapshot(List<PendingApprovalView> approvals, List<PendingQuestionView> questions) {
    }

    public record RunAttentionEvent(String sessionId, String runId, String kind, String outcome, String title,
        String summary, Instant at) {
    }
}
