package com.pilot.core.browser;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Playwright sidecar 主动事件分发器
 * <p>
 * 在单线程守护执行器上保序投递主动事件，避免阻塞协议读取线程；
 * 镜像帧（{@code mirror-frame}）按会话做 latest-wins 合并，防止慢消费者积压 Base64 帧。
 */
@Slf4j
class PlaywrightBackendEvents {

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "pilot-browser-events");
        thread.setDaemon(true);
        return thread;
    });
    private final ConcurrentMap<String, JsonNode> latestMirrorFrames = new ConcurrentHashMap<>(); // 按会话保留最新一帧镜像
    private final Set<String> mirrorDrainScheduled = ConcurrentHashMap.newKeySet(); // 已排队待排空镜像帧的会话集合

    private volatile BrowserEventListener listener;
    private volatile boolean closed;

    void setListener(BrowserEventListener listener) {
        this.listener = listener;
    }

    /**
     * 派发单条 sidecar 主动事件
     */
    void dispatch(String sessionId, String kind, JsonNode node) {
        if (listener == null) return;
        if ("mirror-frame".equals(kind)) {
            enqueueMirrorFrame(sessionId, node);
            return;
        }
        try {
            executor.execute(() -> deliver(sessionId, kind, node));
        } catch (RejectedExecutionException ignored) {
            // close 之后进程退出前的尾随事件随运行时一起丢弃
        }
    }

    private void enqueueMirrorFrame(String sessionId, JsonNode node) {
        latestMirrorFrames.put(sessionId, node);
        if (!mirrorDrainScheduled.add(sessionId)) return;
        try {
            executor.execute(() -> drainMirrorFrames(sessionId));
        } catch (RejectedExecutionException ignored) {
            mirrorDrainScheduled.remove(sessionId);
        }
    }

    void clearSession(String sessionId) {
        if (sessionId != null) {
            latestMirrorFrames.remove(sessionId);
        }
    }

    void close() {
        closed = true;
        latestMirrorFrames.clear();
        mirrorDrainScheduled.clear();
        executor.shutdownNow();
    }

    private void drainMirrorFrames(String sessionId) {
        while (!closed) {
            JsonNode frame = latestMirrorFrames.remove(sessionId);
            if (frame != null) {
                deliver(sessionId, "mirror-frame", frame);
                continue;
            }
            if (tryReleaseMirrorDrain(sessionId)) return;
        }
        mirrorDrainScheduled.remove(sessionId);
    }

    private boolean tryReleaseMirrorDrain(String sessionId) {
        mirrorDrainScheduled.remove(sessionId);
        return !latestMirrorFrames.containsKey(sessionId) || !mirrorDrainScheduled.add(sessionId);
    }

    private void deliver(String sessionId, String kind, JsonNode node) {
        BrowserEventListener current = listener;
        if (current == null) {
            return;
        }
        try {
            current.onEvent(sessionId, kind, node);
        } catch (RuntimeException e) {
            log.debug("浏览器事件处理失败：{}", e.getMessage());
        }
    }
}
