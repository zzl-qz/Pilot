package com.pilot.server.browser;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Predicate;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器镜像 SSE 订阅枢纽：维护会话状态表、每连接串行 FIFO 背压队列、截屏开关联动与优雅停机清理。
 */
@Slf4j
class BrowserControlServiceStreamHub {

    private static final int MAX_QUEUED_EVENTS = 16; // 单订阅者待发队列上限，超限时优先丢弃过期截图帧

    private final BrowserRuntime runtime; // 浏览器运行时（用于下发 mirrorControl 与 mirrorCapture）
    private final BrowserControlServiceNavState navState; // 导航缓存（首连恢复泳道与导航快照）
    private final int maxWidth; // 镜像帧最大宽度
    private final int quality; // 镜像帧 JPEG 画质
    private final Predicate<String> hasPendingHandoff; // 断连时检查是否仍有待处理人工接管
    private final ConcurrentMap<String, SessionState> states = new ConcurrentHashMap<>(); // 会话级镜像状态表
    private final ConcurrentMap<SseEmitter, Object> emitterLocks = new ConcurrentHashMap<>(); // 单连接串行发送锁
    private final ConcurrentMap<SseEmitter, EmitterQueue> emitterQueues = new ConcurrentHashMap<>(); // 单连接异步保序队列
    private final ExecutorService controls = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "pilot-browser-control");
        thread.setDaemon(true);
        return thread;
    }); // 串行执行开/关镜像与置前等控制动作，避免并发重复请求
    private final ExecutorService broadcastExecutor = Executors.newVirtualThreadPerTaskExecutor(); // 异步投递 SSE 广播，防止慢客户端阻塞事件流

    BrowserControlServiceStreamHub(BrowserRuntime runtime, BrowserControlServiceNavState navState, int maxWidth,
        int quality, Predicate<String> hasPendingHandoff) {
        this.runtime = Checks.isNotNull(runtime, "runtime 不能为空");
        this.navState = Checks.isNotNull(navState, "navState 不能为空");
        this.maxWidth = maxWidth;
        this.quality = quality;
        this.hasPendingHandoff = Checks.isNotNull(hasPendingHandoff, "hasPendingHandoff 不能为空");
    }

    SessionState stateOf(String sessionId) {
        return sessionId == null ? null : states.get(sessionId);
    }

    boolean hasActiveSubscribers(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        SessionState state = states.get(sessionId.strip());
        if (state == null) {
            return false;
        }
        synchronized (state) {
            return !state.subscribers.isEmpty();
        }
    }

    int trackedEmitterLocks() {
        return emitterLocks.size();
    }

    int trackedEmitterQueues() {
        return emitterQueues.size();
    }

    Object sendLock(SseEmitter emitter) {
        return emitterLocks.computeIfAbsent(emitter, ignored -> new Object());
    }

    void submitControl(Runnable task) {
        controls.execute(task);
    }

    /** 订阅成功就补发当前画面和待接管请求，不用等浏览器再操作一次。 */
    SseEmitter subscribe(String sessionId, SseEmitter emitter, boolean capture,
        Function<String, String> statePayloadSupplier, Function<String, String> pendingHandoffSupplier) {
        while (true) {
            SessionState state = states.computeIfAbsent(sessionId, SessionState::new);
            synchronized (state) {
                // 最后一个订阅者可能刚移除了旧 state，不能把新连接挂在失效对象上
                if (states.get(sessionId) != state) {
                    continue;
                }
                boolean first = state.subscribers.isEmpty();
                boolean wasCapturing = state.capturing();
                if (first) {
                    navState.restoreCachedNavs(sessionId, state);
                }
                state.subscribers.put(emitter, capture);
                if (first || wasCapturing != state.capturing()) {
                    controlCapture(state);
                }
                replayInitialSnapshot(state, sessionId, emitter, capture, statePayloadSupplier, pendingHandoffSupplier);
                return emitter;
            }
        }
    }

    /** 断开的连接不能再占着待发画面和发送锁。 */
    void unsubscribe(String sessionId, SseEmitter emitter) {
        emitterLocks.remove(emitter);
        clearEmitterQueue(emitter);
        SessionState state = states.get(sessionId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            drop(state, emitter);
        }
    }

    /** 真正需要采集画面的状态发生变化时，才通知浏览器切换。 */
    void setCapture(String sessionId, boolean capture) {
        SessionState state = states.get(sessionId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            boolean before = state.capturing();
            state.captureEnabled = capture;
            if (before != state.capturing()) {
                controlCapture(state);
            }
        }
    }

    /** 先停掉原来的画面采集，再打开目标浏览器的采集。 */
    void switchMirrorLane(SessionState state, String previous, String target) {
        if (previous.equals(target) || !state.capturing()) return;
        controls.execute(() -> {
            runtime.mirrorControl(previous, false, maxWidth, quality);
            runtime.mirrorControl(target, true, maxWidth, quality);
        });
    }

    /** 浏览器关了就清掉各页缓存，免得重连时看见上次的画面。 */
    void clearAllOnBrowserClosed(JsonNode payload) {
        String encoded = payload.toString();
        for (SessionState state : states.values()) {
            synchronized (state) {
                state.frame = null;
                state.navigation = null;
                state.laneFrames.clear();
                state.laneNavs.clear();
                state.laneActions.clear();
                state.laneTabs.clear();
                broadcast(state, "closed", encoded);
            }
        }
    }

    /** 只给订了画面的连接发图，其他状态通知所有订阅者。 */
    void broadcast(SessionState state, String name, String data) {
        List<SseEmitter> targets;
        synchronized (state) {
            targets = state.subscribers.entrySet().stream()
                .filter(entry -> !name.equals("frame") || Boolean.TRUE.equals(entry.getValue())).map(Map.Entry::getKey)
                .toList();
        }
        for (SseEmitter emitter : targets) {
            enqueueDelivery(emitter, new QueuedEvent(state, name, data));
        }
    }

    /** 停机时先断开订阅，再丢掉来不及发出去的事件。 */
    void onContextClosed() {
        for (SessionState state : List.copyOf(states.values())) {
            List<SseEmitter> emitters;
            synchronized (state) {
                // 锁内只取走连接，关闭时可能触发注销回调，放到锁外做。
                emitters = List.copyOf(state.subscribers.keySet());
                state.subscribers.clear();
            }
            for (SseEmitter emitter : emitters) {
                completeQuietly(emitter);
            }
        }
        states.clear();
        for (SseEmitter emitter : List.copyOf(emitterQueues.keySet())) {
            clearEmitterQueue(emitter);
        }
        emitterLocks.clear();
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (RuntimeException failure) {
            log.debug("停机关闭浏览器 SSE 失败: {}", failure.getMessage());
        }
    }

    void shutdown() {
        onContextClosed();
        controls.shutdownNow();
        broadcastExecutor.shutdownNow();
    }

    /** 新连接先拿当前状态，再补齐它正在看的那一页。 */
    private void replayInitialSnapshot(SessionState state, String sessionId, SseEmitter emitter, boolean capture,
        Function<String, String> statePayloadSupplier, Function<String, String> pendingHandoffSupplier) {
        push(state, emitter, "state", statePayloadSupplier.apply(sessionId));
        JsonNode activeNav = state.laneNavs.getOrDefault(state.activeLane, state.navigation);
        // 每次发送都可能发现对端已经断线，后续就不用再发了。
        if (state.subscribers.containsKey(emitter) && activeNav != null) {
            push(state, emitter, "nav", activeNav.toString());
        }
        JsonNode activeAction = state.laneActions.get(state.activeLane);
        if (state.subscribers.containsKey(emitter) && activeAction != null) {
            push(state, emitter, "action", activeAction.toString());
        }
        JsonNode activeTabs = state.laneTabs.get(state.activeLane);
        if (state.subscribers.containsKey(emitter) && activeTabs != null) {
            push(state, emitter, "tabs", activeTabs.toString());
        }
        if (!state.subscribers.containsKey(emitter)) return;
        // 即使不看实时画面，也要能收到等待人工接管的提示。
        String handoffJson = pendingHandoffSupplier.apply(sessionId);
        if (handoffJson != null) push(state, emitter, "handoff", handoffJson);
        JsonNode activeFrame = state.laneFrames.getOrDefault(state.activeLane, state.frame);
        if (state.subscribers.containsKey(emitter) && capture && activeFrame != null) {
            push(state, emitter, "frame", activeFrame.toString());
        }
    }

    /** 每个连接独立排队，慢连接只保留最新画面，尽量给操作事件留位置。 */
    private void enqueueDelivery(SseEmitter emitter, QueuedEvent event) {
        if (broadcastExecutor.isShutdown()) {
            return;
        }
        EmitterQueue queue = emitterQueues.computeIfAbsent(emitter, ignored -> new EmitterQueue());
        boolean shouldSchedule;
        synchronized (queue) {
            boolean isFrame = "frame".equals(event.getName());
            if (isFrame) {
                // 画面可以跳帧，队里已经排满其他消息时这帧就不发了。
                queue.pending.removeIf(existing -> "frame".equals(existing.getName()));
                if (queue.pending.size() >= MAX_QUEUED_EVENTS) {
                    return;
                }
            } else if (queue.pending.size() >= MAX_QUEUED_EVENTS
                && !queue.pending.removeIf(existing -> "frame".equals(existing.getName()))) {
                // 没有旧画面可以让位，才丢掉最早的事件。
                queue.pending.pollFirst();
            }
            queue.pending.addLast(event);
            // 同一个队列只派一个人顺序发送，避免后来的消息先到。
            shouldSchedule = !queue.draining;
            if (shouldSchedule) {
                queue.draining = true;
            }
        }
        if (shouldSchedule) {
            broadcastExecutor.execute(() -> drainEmitterQueue(emitter, queue));
        }
    }

    /** 从同一条连接的队列里依次取消息，在锁外发送。 */
    private void drainEmitterQueue(SseEmitter emitter, EmitterQueue queue) {
        while (true) {
            QueuedEvent next;
            synchronized (queue) {
                next = queue.pending.pollFirst();
                // 队列见空和释放发送标记必须一起做，避免漏掉刚排进来的消息。
                if (next == null) {
                    queue.draining = false;
                    return;
                }
            }
            if (pushAsync(next.getState(), emitter, next.getName(), next.getData())) continue;
            // 发送失败后不再重试，剩下的都是给这条旧连接的。
            synchronized (queue) {
                queue.pending.clear();
                queue.draining = false;
            }
            emitterQueues.remove(emitter, queue);
            return;
        }
    }

    /** 初始订阅同步推送快照（持 state 锁调用），实时广播走异步有序队列投递。 */
    private void push(SessionState state, SseEmitter emitter, String name, String data) {
        synchronized (sendLock(emitter)) {
            try {
                emitter.send(SseEmitter.event().name(name).data(data));
            } catch (IOException | IllegalStateException error) {
                log.debug("Browser SSE initial {} push failed: {}", name, error.getMessage());
                drop(state, emitter);
            }
        }
    }

    /** 先结束这次发送再清理断开的连接，避免和取消订阅互相等锁。 */
    private boolean pushAsync(SessionState state, SseEmitter emitter, String name, String data) {
        boolean disconnected = false;
        synchronized (sendLock(emitter)) {
            try {
                emitter.send(SseEmitter.event().name(name).data(data));
            } catch (IOException | IllegalStateException error) {
                log.debug("Browser SSE client disconnected during {} push: {}", name, error.getMessage());
                disconnected = true;
            }
        }
        // 必须在释放 sendLock 后再获取 state 锁，彻底消除与 subscribe/push 的 state -> sendLock AB-BA 死锁
        if (!disconnected) return true;
        synchronized (state) {
            drop(state, emitter);
        }
        return false;
    }

    private void clearEmitterQueue(SseEmitter emitter) {
        EmitterQueue removed = emitterQueues.remove(emitter);
        if (removed == null) {
            return;
        }
        synchronized (removed) {
            removed.pending.clear();
        }
    }

    /** 必须持有 state 锁。 */
    private void drop(SessionState state, SseEmitter emitter) {
        clearEmitterQueue(emitter);
        emitterLocks.remove(emitter);
        boolean wasCapturing = state.capturing();
        if (state.subscribers.remove(emitter) == null) {
            return;
        }
        if (!state.subscribers.isEmpty()) {
            if (wasCapturing != state.capturing()) {
                controlCapture(state);
            }
            return;
        }
        // 订阅断开不代表用户完成接管；仍有待处理 handoff 或用户接管时保留暂停状态
        boolean pendingHandoff = hasPendingHandoff.test(state.id);
        boolean userTakeover = runtime.interactionsPaused(state.id);
        if (!pendingHandoff && !userTakeover) {
            runtime.setInteractionsPaused(state.id, false);
        }
        state.frame = null;
        state.laneFrames.clear();
        String active = state.activeLane;
        controls.execute(() -> runtime.mirrorControl(active, false, maxWidth, quality));
        // 先排入旧连接的停止命令，再移除 state，避免旧停止命令覆盖紧随其后的新订阅
        states.remove(state.id, state);
    }

    /** 必须持有 state 锁，保证订阅切换和控制命令顺序一致。 */
    private void controlCapture(SessionState state) {
        boolean capture = state.capturing();
        String target = state.activeLane;
        // 停采后不能再给新连接推送上一次留下的画面。
        if (!capture) {
            state.frame = null;
            state.laneFrames.remove(target);
        }
        controls.execute(() -> {
            if (capture) {
                runtime.mirrorControl(target, true, maxWidth, quality);
            } else {
                runtime.mirrorCapture(target, false, maxWidth, quality);
            }
        });
    }

    @Getter
    private static class QueuedEvent {

        private final SessionState state; // 事件所属会话镜像状态
        private final String name; // SSE 事件名
        private final String data; // 序列化后的事件数据

        private QueuedEvent(SessionState state, String name, String data) {
            this.state = state;
            this.name = name;
            this.data = data;
        }
    }

    /** 每个订阅者独立的串行 FIFO 队列：严格保序并按需丢弃过期旧帧实现背压。 */
    private static class EmitterQueue {

        private final ArrayDeque<QueuedEvent> pending = new ArrayDeque<>(); // 待发送事件队列
        private boolean draining; // 是否已有虚拟线程正在排空该队列
    }

    /** 每个会话的镜像状态：最新一帧、订阅者表与子泳道瞬态缓存。 */
    static class SessionState {

        final String id; // 主会话编号
        final Map<SseEmitter, Boolean> subscribers = new LinkedHashMap<>(); // 订阅者及其是否接收截图帧
        final Map<String, JsonNode> laneFrames = new LinkedHashMap<>(); // 各泳道最新截图帧
        final Map<String, JsonNode> laneNavs = new LinkedHashMap<>(); // 各泳道最新导航事件
        final Map<String, JsonNode> laneActions = new LinkedHashMap<>(); // 各泳道最新动作事件
        final Map<String, JsonNode> laneTabs = new LinkedHashMap<>(); // 各泳道最新标签页快照
        String activeLane; // 当前聚焦展示的泳道
        JsonNode frame; // 当前聚焦泳道最新帧
        JsonNode navigation; // 当前聚焦泳道最新导航事件
        boolean captureEnabled = true; // 面板是否开启截图推帧

        SessionState(String id) {
            this.id = id;
            this.activeLane = id;
        }

        boolean capturing() {
            return captureEnabled && subscribers.containsValue(true);
        }
    }
}
