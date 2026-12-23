package com.pilot.server.observability;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.LongAdder;

import org.springframework.stereotype.Component;

/**
 * 进程内运行指标累计器（重启归零）：按运行状态、事件类型和失败码累加计数与耗时。
 */
@Component
public class RunMetrics {

    private final ConcurrentMap<String, LongAdder> counters = new ConcurrentHashMap<>(); // 指标名到累计次数的映射
    private final LongAdder runs = new LongAdder(); // 已结束的运行总次数
    private final LongAdder runDurationMs = new LongAdder(); // 已结束运行的累计耗时毫秒数

    /** 记一次事件或结果计数。 */
    public void count(String name) {
        counters.computeIfAbsent(name, key -> new LongAdder()).increment();
    }

    /** 记一次运行结束：累加状态计数与耗时。 */
    public void recordRun(String status, long durationMs) {
        runs.increment();
        runDurationMs.add(Math.max(0L, durationMs));
        count("run." + status);
    }

    public Snapshot snapshot() {
        Map<String, Long> values = new TreeMap<>();
        counters.forEach((name, adder) -> values.put(name, adder.sum()));
        long total = runs.sum();
        long duration = runDurationMs.sum();
        return new Snapshot(values, total, duration, total == 0 ? 0 : duration / total);
    }

    public record Snapshot(Map<String, Long> counters, long runs, long totalRunMs, long averageRunMs) {
    }
}
