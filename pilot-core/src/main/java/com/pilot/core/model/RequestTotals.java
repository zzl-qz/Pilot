package com.pilot.core.model;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单次运行内的模型请求累计器：按真实请求尝试累加用量，各币种分别汇总，不重复叠加累计事件
 */
public class RequestTotals {

    public record Summary(int requests, int observedCacheRequests, long observedCacheInputTokens, long cacheReadTokens,
            long cacheWriteTokens, int pricedRequests, Map<String, BigDecimal> costs, boolean exact) {
    }

    private int requests; // 纳入统计的请求总次数
    private int observedCacheRequests; // 观测到缓存读字段的请求次数
    private int pricedRequests; // 成功估算费用的请求次数
    private long inputTokens; // 累计输入 Token 数
    private long outputTokens; // 累计输出 Token 数
    private long cacheReadTokens; // 累计命中缓存 Token 数
    private long cacheWriteTokens; // 累计写入缓存 Token 数
    private long observedCacheInputTokens; // 观测到缓存读字段的请求输入 Token 总数
    private boolean exact = true; // 是否全部请求均为端点返回的精确用量
    private final Map<String, BigDecimal> costs = new LinkedHashMap<>(); // 按币种汇总的估算费用

    // 累加单次模型请求报告：跳过无精确计费的失败重连尝试，防 token 虚增
    public synchronized void add(RequestReport report) {
        if (report == null) {
            return;
        }
        ModelUsage usage = report.usage() == null ? ModelUsage.unknown() : report.usage();
        // 传输层失败/重连等未完成且无服务端精确计费 usage 的尝试不计入累计用量，避免虚增 token 与破坏 exact
        if ("failed".equals(report.status()) && (!usage.exact() || !usage.present())) {
            return;
        }
        requests++;
        inputTokens = saturatedAdd(inputTokens, usage.inputTokens());
        outputTokens = saturatedAdd(outputTokens, usage.outputTokens());
        cacheReadTokens = saturatedAdd(cacheReadTokens, usage.cacheReadObserved() ? usage.cachedInputTokens() : 0);
        cacheWriteTokens = saturatedAdd(cacheWriteTokens, usage.cacheWriteObserved() ? usage.cacheWriteTokens() : 0);
        exact &= usage.exact();
        if (usage.cacheReadObserved()) {
            observedCacheRequests++;
            observedCacheInputTokens = saturatedAdd(observedCacheInputTokens, usage.inputTokens());
        }
        if (report.cost() != null && report.cost().total() != null) {
            pricedRequests++;
            costs.merge(report.cost().currency(), report.cost().total(), BigDecimal::add);
        }
    }

    public synchronized long input() {
        return inputTokens;
    }

    public synchronized long output() {
        return outputTokens;
    }

    // 导出当前累计的请求数、缓存命中基数与分币种费用汇总快照
    public synchronized Summary summary() {
        return new Summary(requests, observedCacheRequests, observedCacheInputTokens, cacheReadTokens, cacheWriteTokens,
                pricedRequests, Map.copyOf(costs), exact);
    }

    private static long saturatedAdd(long total, long increment) {
        return total > Long.MAX_VALUE - increment ? Long.MAX_VALUE : total + increment;
    }
}
