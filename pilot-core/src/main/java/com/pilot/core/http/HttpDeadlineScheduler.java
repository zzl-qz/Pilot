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

    /**
     * 创建单线程守护定时调度器，开启取消即移除策略防止高频超时任务堆积队列
     */
    private static ScheduledThreadPoolExecutor createExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(
                1, Thread.ofPlatform().daemon().name("http-deadline-", 0).factory());
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    static ScheduledFuture<?> schedule(Runnable task, long delayNanos) {
        return DEADLINES.schedule(task, delayNanos, TimeUnit.NANOSECONDS);
    }

    /**
     * 把刚创建的 HTTP 会话挂到所属工作线程下，便于取消时精准定位并掐断
     */
    static void register(Thread owner, BoundedHttp.Exchange exchange) {
        ACTIVE_BY_THREAD.compute(owner, (key, existing) -> {
            Set<BoundedHttp.Exchange> set = existing == null ? ConcurrentHashMap.newKeySet() : existing;
            set.add(exchange);
            return set;
        });
    }

    /**
     * 会话结束时从线程映射里摘除，集合空了顺手删掉线程键避免 Thread 对象滞留内存
     */
    static void unregister(Thread owner, BoundedHttp.Exchange exchange) {
        ACTIVE_BY_THREAD.computeIfPresent(owner, (key, existing) -> {
            existing.remove(exchange);
            return existing.isEmpty() ? null : existing;
        });
    }

    /**
     * 立即中止某条工作线程上正在跑的所有 HTTP 会话（先拷贝快照遍历，避开 close 回调反删集合引发并发修改）
     */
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
