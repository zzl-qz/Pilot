package com.pilot.server.security;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import com.pilot.kit.util.Checks;

/**
 * 按来源限流的进程内滑动窗口：避免固定窗口在边界处放过双倍突刺流量，并限制追踪来源数防内存膨胀。
 */
public class SlidingWindowRateLimiter {

    public static final Duration DEFAULT_WINDOW = Duration.ofMinutes(1); // 未指定窗口时的默认 1 分钟窗口

    private static final int MAX_SOURCES = 2048; // 内存中同时追踪的最大来源数上限
    private static final int PRUNE_CALL_THRESHOLD = 1024; // 触发惰性清理的调用次数阈值

    private final int limit; // 单来源单窗口允许的最大请求数
    private final long windowMillis; // 滑动窗口长度（毫秒）
    private final LongSupplier clock; // 毫秒时钟提供者
    private final ConcurrentHashMap<String, Deque<Long>> hits = new ConcurrentHashMap<>(); // 来源 -> 窗口内命中时间戳队列
    private long lastPrune; // 上次清理过期来源的时间戳
    private int callsSincePrune; // 距上次清理累计的 allow 调用次数

    public SlidingWindowRateLimiter(int limitPerWindow, Duration window) {
        this(limitPerWindow, window == null ? DEFAULT_WINDOW : window, System::currentTimeMillis);
    }

    public SlidingWindowRateLimiter(int limitPerWindow, Duration window, LongSupplier clock) {
        this.limit = Math.max(1, limitPerWindow);
        this.windowMillis = Math.max(1L, (window == null ? DEFAULT_WINDOW : window).toMillis());
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
    }

    /** 校验并记录一次请求；返回 true 表示放行，false 表示超出窗口上限或追踪来源已满 */
    public boolean allow(String key) {
        long now = clock.getAsLong();
        synchronized (this) {
            callsSincePrune++;
            // 按时间或请求次数清掉过期来源，长期没人访问的地址不用一直占着位置。
            if (now - lastPrune >= windowMillis || callsSincePrune >= PRUNE_CALL_THRESHOLD) {
                pruneExpired(now);
                lastPrune = now;
                callsSincePrune = 0;
            }
        }
        String source = key == null ? "unknown" : key;
        Deque<Long> window = obtainWindow(source);
        if (window == null) return false;
        synchronized (window) {
            // 先扣掉已过期的记录，再判断这次能否通过，拒绝的请求不延长等待时间。
            evictExpired(window, now);
            if (window.size() >= limit) return false;
            window.addLast(now);
            return true;
        }
    }

    /** 来源数量达到上限就不再给新来源分配队列，已知来源仍按原窗口判断。 */
    private synchronized Deque<Long> obtainWindow(String source) {
        Deque<Long> window = hits.get(source);
        if (window != null) return window;
        if (hits.size() >= MAX_SOURCES) return null;
        Deque<Long> created = new ArrayDeque<>();
        hits.put(source, created);
        return created;
    }

    /** 查询指定来源在当前窗口内剩余的可用请求配额 */
    public int remaining(String key) {
        long now = clock.getAsLong();
        Deque<Long> window = hits.get(key == null ? "unknown" : key);
        if (window == null) {
            return limit;
        }
        synchronized (window) {
            evictExpired(window, now);
            return Math.max(0, limit - window.size());
        }
    }

    /** 清理当前已全部过期、不再活跃的来源窗口 */
    public void prune() {
        pruneExpired(clock.getAsLong());
    }

    /** 请求按发生时间排队，从最早那条开始移除已经过期的记录。 */
    private void evictExpired(Deque<Long> window, long now) {
        while (!window.isEmpty() && now - window.peekFirst() >= windowMillis) {
            window.pollFirst();
        }
    }

    /** 最后一条访问也已过期时，这个来源的整条队列就可以释放了。 */
    private void pruneExpired(long now) {
        hits.entrySet().removeIf(entry -> {
            Deque<Long> window = entry.getValue();
            synchronized (window) {
                return window.isEmpty() || now - window.peekLast() >= windowMillis;
            }
        });
    }
}
