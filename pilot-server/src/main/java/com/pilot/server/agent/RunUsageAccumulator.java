package com.pilot.server.agent;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;

import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestReport;
import com.pilot.core.model.RequestTotals;
import com.pilot.kit.util.Checks;

/**
 * 一次运行的用量累计器：合并主运行、子代理与逐请求观测报告三路用量并去重发布。
 */
class RunUsageAccumulator {

    private static final Set<String> MAIN_CONTEXT_PURPOSES = Set.of("main", "planning", "execution"); // 用于更新主上下文水位的请求用途
    private static final String USD_CURRENCY = "USD"; // 费用预算统计币种

    private RunUsageUpdated main = new RunUsageUpdated(0, 0, 0, 0, 1, false); // 主循环最新用量快照
    private int childRequests; // 子代理累计请求数
    private long childInputTokens; // 子代理累计输入 Token
    private long childOutputTokens; // 子代理累计输出 Token
    private long childCachedInputTokens; // 子代理累计缓存命中 Token
    private boolean childExact = true; // 子代理用量是否全部为精确值
    private final RequestTotals observed = new RequestTotals(); // 逐请求观测总计
    private final Set<String> observedIds = new HashSet<>(); // 已去重计入的请求 ID 集合
    private int latestContext; // 最近一次主上下文窗口 Token 数
    private RunUsageUpdated lastPublished; // 上一次对外发布的合并快照

    /** 多个地方都可能更新用量，合计没有变化就不必重复通知界面。 */
    synchronized boolean shouldPublish(RunUsageUpdated candidate) {
        if (candidate == null || candidate.equals(lastPublished)) {
            return false;
        }
        lastPublished = candidate;
        return true;
    }

    /** 一份请求报告可能被多处转发，带相同编号的只记一次。 */
    synchronized RunUsageUpdated request(RequestReport report) {
        RequestReport checked = Checks.isNotNull(report, "report 不能为空");
        if (checked.id() != null && !checked.id().isBlank() && !observedIds.add(checked.id())) {
            return combined();
        }
        observed.add(checked);
        if (checked.purpose() != null && MAIN_CONTEXT_PURPOSES.contains(checked.purpose())) {
            latestContext = (int)Math.min(Integer.MAX_VALUE, checked.context().totalTokens());
        }
        return combined();
    }

    synchronized RunUsageUpdated main(RunUsageUpdated usage) {
        main = Checks.isNotNull(usage, "usage 不能为空");
        return combined();
    }

    /** 子任务逐次追加用量，有一次是估算值，最后的合计也不能标为精确。 */
    synchronized RunUsageUpdated child(ModelUsage usage) {
        ModelUsage value = usage == null ? ModelUsage.unknown() : usage;
        childRequests++;
        childInputTokens += value.inputTokens();
        childOutputTokens += value.outputTokens();
        childCachedInputTokens += value.cachedInputTokens();
        childExact &= value.exact();
        return combined();
    }

    /** 有逐次请求记录就以它为准，不能再加一遍主任务和子任务各自的合计。 */
    private RunUsageUpdated combined() {
        RequestTotals.Summary summary = observed.summary();
        if (summary.requests() > 0) {
            return new RunUsageUpdated(summary.requests(), observed.input(), observed.output(),
                summary.cacheReadTokens(), latestContext > 0 ? latestContext : main.contextTokens(),
                main.contextLimit(), summary.exact(), summary);
        }
        return new RunUsageUpdated(main.modelRequests() + childRequests, main.inputTokens() + childInputTokens,
            main.outputTokens() + childOutputTokens, main.cachedInputTokens() + childCachedInputTokens,
            main.contextTokens(), main.contextLimit(), main.exact() && childExact);
    }

    /** 费用上限按美元计算，优先从逐次请求汇总里取，拿不到时再看主任务。 */
    synchronized double usdCost() {
        RequestTotals.Summary summary = observed.summary();
        RequestTotals.Summary effective = (summary != null && summary.requests() > 0) ? summary : main.details();
        if (effective == null || effective.costs() == null) {
            return 0.0;
        }
        BigDecimal usd = effective.costs().get(USD_CURRENCY);
        return usd == null ? 0.0 : usd.doubleValue();
    }
}
