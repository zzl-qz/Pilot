package com.pilot.server.usage;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.EventType;
import com.pilot.core.event.ModelRequestCompleted;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestReport;
import com.pilot.core.model.RequestTotals.Summary;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;

import lombok.RequiredArgsConstructor;

/**
 * 用量聚合：把落库的 {@code run.usage} 累计快照聚成日/会话两个视角，供设置页成本面板展示。
 *
 * <p>{@code run.usage} 是 run 内累计快照（每请求更新一次、含子代理归集），直接求和会把同一
 * run 的中间快照重复计入——必须每个 run 只取最后一条。事件按时间有序读入，Map 覆盖即得末值。
 *
 * <p>只覆盖主 Agent 与已归集的子 Agent（spawn/dispatch 都注入同一 run 级 sink）；
 * 中断 run 的最后快照也计入（已发生的成本不该因为中断就消失）。
 */
@Service
@RequiredArgsConstructor
public class UsageService {

    /** 单个 run 的末值快照。 */
    record RunTotal(String sessionId, String runId, Instant timestamp, RunUsageUpdated usage) {
    }

    /** 聚合结果：日序列 + 会话 Top + 合计。cachedInputTokens 与 inputTokens 同口径（总输入含缓存）。 */
    record DayTotal(LocalDate date, int requests, long inputTokens, long outputTokens, long cachedInputTokens) {
    }

    record SessionTotal(String sessionId, String title, int requests, long inputTokens, long outputTokens,
        long cachedInputTokens, Summary details) {
    }

    record ModelTotal(String model, String provider, int requests, long inputTokens, long outputTokens,
        long cachedInputTokens, long cacheWriteTokens, Map<String, BigDecimal> costs) {
    }

    record UsageReport(int days, List<DayTotal> daily, List<SessionTotal> sessions, long totalRequests,
        long totalInputTokens, long totalOutputTokens, long totalCachedInputTokens, Summary details,
        List<ModelTotal> byModel) {
        UsageReport(int days, List<DayTotal> daily, List<SessionTotal> sessions, long totalRequests,
            long totalInputTokens, long totalOutputTokens, long totalCachedInputTokens, Summary details) {
            this(days, daily, sessions, totalRequests, totalInputTokens, totalOutputTokens, totalCachedInputTokens,
                details, List.of());
        }
    }

    private static final int MAX_SESSION_ROWS = 10;
    private static final ZoneId ZONE = ZoneId.systemDefault();

    private final SessionRepository repository;
    private final SessionService sessions;

    /**
     * @param days 聚合窗口天数；夹在 1-90，超大窗口会拖慢启动页
     */
    public UsageReport report(int days) {
        int window = Math.max(1, Math.min(90, days));
        Instant since = Instant.now().minusSeconds((long)window * 24 * 3600);
        Map<LocalDate, Totals> byDay = new LinkedHashMap<>();
        Map<String, Totals> bySession = new LinkedHashMap<>();
        Totals all = new Totals();
        for (EventEnvelope event : lastSnapshots(since)) {
            RunUsageUpdated usage = (RunUsageUpdated)event.payload();
            LocalDate date = LocalDate.ofInstant(event.timestamp(), ZONE);
            byDay.computeIfAbsent(date, ignored -> new Totals()).add(usage);
            bySession.computeIfAbsent(event.sessionId(), ignored -> new Totals()).add(usage);
            all.add(usage);
        }

        List<DayTotal> daily = byDay.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
            Totals day = entry.getValue();
            return new DayTotal(entry.getKey(), day.requestCount(), day.input, day.output, day.cached);
        }).toList();
        List<SessionTotal> sessionTotals =
            bySession.entrySet().stream().sorted(Comparator.comparingLong((Map.Entry<String, Totals> entry) -> {
                Totals total = entry.getValue();
                return total.input + total.output;
            }).reversed()).limit(MAX_SESSION_ROWS).map(entry -> {
                String id = entry.getKey();
                Totals total = entry.getValue();
                return new SessionTotal(id, sessions.find(id).map(Session::title).orElse("已删除的会话"),
                    total.requestCount(), total.input, total.output, total.cached, total.details());
            }).toList();

        List<ModelTotal> byModel = aggregateByModel(since);

        return new UsageReport(window, daily, sessionTotals, all.requests, all.input, all.output, all.cached,
            all.details(), byModel);
    }

    private List<ModelTotal> aggregateByModel(Instant since) {
        List<EventEnvelope> events = repository.eventsOfType(EventType.MODEL_REQUEST_COMPLETED.wireName(), since);
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        Map<String, ModelTotals> acc = new LinkedHashMap<>();
        for (EventEnvelope event : events) {
            if (!(event.payload() instanceof ModelRequestCompleted completed) || completed.report() == null) {
                continue;
            }
            RequestReport report = completed.report();
            String model = report.model() == null || report.model().isBlank() ? "unknown" : report.model().strip();
            String provider =
                report.provider() == null || report.provider().isBlank() ? "unknown" : report.provider().strip();
            String key = provider + "\0" + model;
            acc.computeIfAbsent(key, ignored -> new ModelTotals(model, provider)).add(report);
        }
        return acc.values().stream().sorted(Comparator.comparingLong((ModelTotals t) -> t.input + t.output).reversed()
            .thenComparingInt(t -> -t.requests).thenComparing(t -> t.model)).map(ModelTotals::toRecord).toList();
    }

    /** 今日预算和用量面板按同一规则去重，日期边界使用系统本地时区。 */
    public double todayUsdCost() {
        Instant startOfDay = LocalDate.now(ZONE).atStartOfDay(ZONE).toInstant();
        Totals today = new Totals();
        for (EventEnvelope event : lastSnapshots(startOfDay)) {
            today.add((RunUsageUpdated)event.payload());
        }
        return today.costs.getOrDefault("USD", BigDecimal.ZERO).doubleValue();
    }

    private Collection<EventEnvelope> lastSnapshots(Instant since) {
        List<EventEnvelope> events = repository.eventsOfType(EventType.RUN_USAGE_UPDATED.wireName(), since);

        // 每 run 取最后一条快照（事件升序读入，覆盖即末值）
        Map<String, EventEnvelope> lastByRun = new LinkedHashMap<>();
        for (EventEnvelope event : events) {
            if (event.payload() instanceof RunUsageUpdated) {
                lastByRun.put(event.runId(), event);
            }
        }
        return lastByRun.values();
    }

    /** 历史快照可能只记命中数。总量保留它们，命中率只使用同时有分子和分母的快照。 */
    private static final class Totals {
        long requests;
        long input;
        long output;
        long cached;
        int observedRequests;
        int pricedRequests;
        long observedInput;
        long writes;
        long observedCached;
        boolean exact = true;
        final Map<String, BigDecimal> costs = new LinkedHashMap<>();

        void add(RunUsageUpdated usage) {
            requests += usage.modelRequests();
            input += usage.inputTokens();
            output += usage.outputTokens();
            cached += usage.cachedInputTokens();
            exact &= usage.exact();
            var detail = usage.details();
            if (detail == null) {
                return;
            }
            observedRequests += detail.observedCacheRequests();
            pricedRequests += detail.pricedRequests();
            observedInput += detail.observedCacheInputTokens();
            writes += detail.cacheWriteTokens();
            observedCached += detail.cacheReadTokens();
            if (detail.costs() != null) {
                detail.costs().forEach((currency, cost) -> costs.merge(currency, cost, BigDecimal::add));
            }
        }

        int requestCount() {
            return (int)Math.min(Integer.MAX_VALUE, requests);
        }

        Summary details() {
            return new Summary(requestCount(), observedRequests, observedInput, observedCached, writes, pricedRequests,
                Map.copyOf(costs), exact);
        }
    }

    private static final class ModelTotals {
        final String model;
        final String provider;
        int requests;
        long input;
        long output;
        long cached;
        long cacheWrite;
        final Map<String, BigDecimal> costs = new LinkedHashMap<>();

        private ModelTotals(String model, String provider) {
            this.model = model;
            this.provider = provider;
        }

        void add(RequestReport report) {
            requests++;
            ModelUsage usage = report.usage();
            if (usage != null) {
                input += Math.max(0L, usage.inputTokens());
                output += Math.max(0L, usage.outputTokens());
                cached += Math.max(0L, usage.cachedInputTokens());
                cacheWrite += Math.max(0L, usage.cacheWriteTokens());
            }
            if (report.cost() != null && report.cost().currency() != null && report.cost().total() != null) {
                costs.merge(report.cost().currency(), report.cost().total(), BigDecimal::add);
            }
        }

        ModelTotal toRecord() {
            return new ModelTotal(model, provider, requests, input, output, cached, cacheWrite, Map.copyOf(costs));
        }
    }
}
