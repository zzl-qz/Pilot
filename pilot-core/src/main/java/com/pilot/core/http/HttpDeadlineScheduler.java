package com.pilot.core.http;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 受限 HTTP 的共享超时调度器与线程级活跃请求注册表
 */
final class HttpDeadlineScheduler {

    private static final ConcurrentHashMap<Thread, Set<BoundedHttp.Exchange>> ACTIVE_BY_THREAD =
            new ConcurrentHashMap<>(); // 线程到当前进行中 HTTP 会话集合的映射
    private static final ScheduledThreadPoolExecutor DEADLINES = createExecutor(); // 总超时与空闲超时共享定时线程

    private HttpDeadlineScheduler() {
    }

    private static ScheduledThreadPoolExecutor createExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(
                1, Thread.ofPlatform().daemon().name("http-deadline-", 0).factory());
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    static ScheduledFuture<?> schedule(Runnable task, long delayNanos) {
        return DEADLINES.schedule(task, delayNanos, TimeUnit.NANOSECONDS);
    }

    static void register(Thread owner, BoundedHttp.Exchange exchange) {
        ACTIVE_BY_THREAD.compute(owner, (key, existing) -> {
            Set<BoundedHttp.Exchange> set = existing == null ? ConcurrentHashMap.newKeySet() : existing;
            set.add(exchange);
            return set;
        });
    }

    static void unregister(Thread owner, BoundedHttp.Exchange exchange) {
        ACTIVE_BY_THREAD.computeIfPresent(owner, (key, existing) -> {
            existing.remove(exchange);
            return existing.isEmpty() ? null : existing;
        });
    }

    static void abortThread(Thread thread) {
        if (thread == null) {
            return;
        }
        Set<BoundedHttp.Exchange> active = ACTIVE_BY_THREAD.get(thread);
        if (active == null) {
            return;
        }
        for (BoundedHttp.Exchange exchange : List.copyOf(active)) {
            exchange.abortForCancel();
        }
    }
}
