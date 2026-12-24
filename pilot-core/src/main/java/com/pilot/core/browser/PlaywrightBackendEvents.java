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
 * 读浏览器回信的线程不能卡在监听器上，所以把事件交给另一个线程按顺序发。
 * 画面来得太快时，每个会话只留最新一张，面板不用排队看过时的截图。
 */
@Slf4j
class PlaywrightBackendEvents {

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "pilot-browser-events");
        thread.setDaemon(true);
        return thread;
    });
    private final ConcurrentMap<String, JsonNode> latestMirrorFrames = new ConcurrentHashMap<>(); // 按会话保留最新一帧镜像
    private final Set<String> mirrorDrainScheduled = ConcurrentHashMap.newKeySet(); // 这些会话已经有人负责发画面了

    private volatile BrowserEventListener listener;
    private volatile boolean closed;

    void setListener(BrowserEventListener listener) {
        this.listener = listener;
    }

    /**
     * 画面可以跳帧，切换页面、停止控制这类通知则要逐条送到。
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

    // 先换成最新画面，再看需不需要排任务。已有任务会自己回来取这张图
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

    // 刚才看着没图，到撤掉标记之间可能又来了一张。再看一次，没人接手就由当前任务继续发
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
