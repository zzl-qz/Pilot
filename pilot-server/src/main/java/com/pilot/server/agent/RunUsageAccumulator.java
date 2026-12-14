package com.pilot.server.agent;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestReport;
import com.pilot.core.model.RequestTotals;

/**
 * 一次运行的用量累计：主运行、子代理与已观测请求三路合并，输出给界面与事件。
 */
final class RunUsageAccumulator {
    private RunUsageUpdated main = new RunUsageUpdated(0, 0, 0, 0, 1, false);
    private int childRequests;
    private long childInputTokens;
    private long childOutputTokens;
    private long childCachedInputTokens;
    private boolean childExact = true;
    private final RequestTotals observed = new RequestTotals();
    private final Set<String> observedIds = new HashSet<>();
    private int latestContext;
    private RunUsageUpdated lastPublished;

    synchronized boolean shouldPublish(RunUsageUpdated candidate) {
        if (candidate == null || candidate.equals(lastPublished)) {
            return false;
        }
        lastPublished = candidate;
        return true;
    }

    synchronized RunUsageUpdated request(RequestReport report) {
        if (report.id() != null && !report.id().isBlank() && !observedIds.add(report.id())) {
            return combined();
        }
        observed.add(report);
        if ("main".equals(report.purpose()) || "planning".equals(report.purpose())
            || "execution".equals(report.purpose())) {
            latestContext = (int)Math.min(Integer.MAX_VALUE, report.context().totalTokens());
        }
        return combined();
    }

    synchronized RunUsageUpdated main(RunUsageUpdated usage) {
        main = Objects.requireNonNull(usage);
        return combined();
    }

    synchronized RunUsageUpdated child(ModelUsage usage) {
        ModelUsage value = usage == null ? ModelUsage.unknown() : usage;
        childRequests++;
        childInputTokens += value.inputTokens();
        childOutputTokens += value.outputTokens();
        childCachedInputTokens += value.cachedInputTokens();
        childExact &= value.exact();
        return combined();
    }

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

    synchronized double usdCost() {
        RequestTotals.Summary summary = observed.summary();
        RequestTotals.Summary effective = (summary != null && summary.requests() > 0) ? summary : main.details();
        if (effective == null || effective.costs() == null) {
            return 0.0;
        }
        BigDecimal usd = effective.costs().get("USD");
        return usd == null ? 0.0 : usd.doubleValue();
    }
}
