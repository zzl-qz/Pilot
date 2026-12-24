package com.pilot.server.ide.debug;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.kit.wire.Jsons;
import com.pilot.server.ide.debug.DebugModels.DebugEvent;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;

import lombok.extern.slf4j.Slf4j;

/**
 * 调试会话 SSE 订阅与事件广播中心：负责初始状态回放、心跳保活、断线自动摘除与会话终止收尾。
 */
@Slf4j
class DebugSseHub {

    private static final long SSE_HEARTBEAT_SECONDS = 15L; // SSE 心跳保活周期

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<EmitterClient>> channels = new ConcurrentHashMap<>(); // 按调试会话分组的订阅者
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "pilot-debug-sse-heartbeat");
        thread.setDaemon(true);
        return thread;
    }); // 定时心跳调度器

    /** 订阅指定调试会话的实时 SSE 事件流，建立连接时自动回放暂停/终止快照 */
    SseEmitter subscribe(DebugAdapter adapter) {
        SseEmitter emitter = new SseEmitter(0L);
        EmitterClient client = new EmitterClient(emitter);
        CopyOnWriteArrayList<EmitterClient> clients =
            channels.computeIfAbsent(adapter.debugId(), k -> new CopyOnWriteArrayList<>());
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> pingRef = new AtomicReference<>();

        // 超时、异常和主动关闭可能接连发生，只让第一个回调清理连接。
        Runnable cleanup = () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            ScheduledFuture<?> ping = pingRef.get();
            if (ping != null) {
                ping.cancel(false);
            }
            clients.remove(client);
            client.complete();
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(err -> cleanup.run());
        clients.add(client);

        // 刚打开调试面板时程序可能早已暂停，不能等下次断点才更新画面。
        sendInitialSnapshot(adapter, client, cleanup);
        if (closed.get()) return emitter;
        ScheduledFuture<?> scheduled = heartbeat.scheduleAtFixedRate(() -> {
            if (closed.get() || !client.sendComment("ping")) cleanup.run();
        }, SSE_HEARTBEAT_SECONDS, SSE_HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        pingRef.set(scheduled);
        // 发送首条消息后可能立刻断线，当时清理回调还拿不到刚创建的心跳任务。
        if (closed.get()) scheduled.cancel(false);
        return emitter;
    }

    /** 向指定会话的全部活跃订阅者广播调试事件 */
    void broadcast(String debugId, DebugEvent event) {
        CopyOnWriteArrayList<EmitterClient> clients = channels.get(debugId);
        if (clients == null || clients.isEmpty()) {
            return;
        }
        String json = Jsons.toJson(event);
        for (EmitterClient client : clients) {
            if (!client.sendEvent(event.type(), json)) {
                clients.remove(client);
            }
        }
    }

    /** 结束指定会话的全部 SSE 订阅连接 */
    void completeAll(String debugId) {
        CopyOnWriteArrayList<EmitterClient> clients = channels.remove(debugId);
        if (clients == null) {
            return;
        }
        for (EmitterClient client : clients) {
            clients.remove(client);
            client.complete();
        }
    }

    /** 关闭全部订阅通道并停止心跳线程 */
    void shutdown() {
        for (String debugId : channels.keySet()) {
            completeAll(debugId);
        }
        heartbeat.shutdownNow();
    }

    /** 根据当前状态补一条消息给新订阅者，补发的事件用 replay 标明。 */
    private static void sendInitialSnapshot(DebugAdapter adapter, EmitterClient client, Runnable cleanup) {
        if (adapter.state() == DebugSessionState.PAUSED) {
            DebugEvent synthetic = new DebugEvent(0L, "paused", System.currentTimeMillis(), adapter.debugId(),
                adapter.lastPauseReason() == null ? "paused" : adapter.lastPauseReason(), adapter.currentThreadId(),
                adapter.currentLocation(), Map.of("replay", true));
            if (!client.sendEvent("paused", Jsons.toJson(synthetic))) {
                cleanup.run();
            }
        } else if (adapter.state() == DebugSessionState.TERMINATED) {
            // 终止后不会再有下一条事件，通知一次就关闭连接。
            DebugEvent synthetic = new DebugEvent(0L, "terminated", System.currentTimeMillis(), adapter.debugId(),
                "terminated", null, null, Map.of("replay", true));
            client.sendEvent("terminated", Jsons.toJson(synthetic));
            cleanup.run();
        } else if (!client.sendComment("connected")) {
            cleanup.run();
        }
    }

    private static class EmitterClient {

        private final SseEmitter emitter; // 底层 Spring SSE 发射器
        private final Object lock = new Object(); // 串行化写入与关闭锁

        EmitterClient(SseEmitter emitter) {
            this.emitter = emitter;
        }

        /** 心跳和调试事件可能由不同线程推送，同一条连接要排队写。 */
        boolean sendEvent(String name, String data) {
            synchronized (lock) {
                try {
                    emitter.send(SseEmitter.event().name(name).data(data));
                    return true;
                } catch (Exception e) {
                    log.debug("推送调试 SSE 事件失败 name={}: {}", name, e.getMessage());
                    return false;
                }
            }
        }

        /** 心跳只发注释，让连接保持活跃，也不会被编辑器当成调试事件。 */
        boolean sendComment(String comment) {
            synchronized (lock) {
                try {
                    emitter.send(SseEmitter.event().comment(comment));
                    return true;
                } catch (Exception e) {
                    log.debug("推送调试 SSE 心跳失败: {}", e.getMessage());
                    return false;
                }
            }
        }

        void complete() {
            synchronized (lock) {
                try {
                    emitter.complete();
                } catch (IllegalStateException e) {
                    log.debug("关闭 SSE 连接时已完成: {}", e.getMessage());
                }
            }
        }
    }
}
