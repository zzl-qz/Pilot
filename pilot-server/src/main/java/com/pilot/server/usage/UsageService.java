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
import com.pilot.kit.util.Checks;

/**
 * 用量聚合服务：将落库的 {@code run.usage} 累计快照按日、会话与模型维度汇总。
 * 每次运行仅取最后一条累计快照去重，覆盖主代理、已归集子代理以及中途中断运行的已发生成本
 */
@Service
public class UsageService {

    /** 按日汇总条目（受 schema-types.json 协议契约保护） */
    record DayTotal(LocalDate date, int requests, long inputTokens, long outputTokens, long cachedInputTokens) {
    }

    /** 按会话汇总条目（受 schema-types.json 协议契约保护） */
    record SessionTotal(String sessionId, String title, int requests, long inputTokens, long outputTokens,
        long cachedInputTokens, Summary details) {
    }

    /** 按模型与服务商汇总条目（/api/usage 响应内嵌项） */
    record ModelTotal(String model, String provider, int requests, long inputTokens, long outputTokens,
        long cachedInputTokens, long cacheWriteTokens, Map<String, BigDecimal> costs) {
    }

    /** 用量聚合报告（受 schema-types.json 协议契约保护） */
    record UsageReport(int days, List<DayTotal> daily, List<SessionTotal> sessions, long totalRequests,
        long totalInputTokens, long totalOutputTokens, long totalCachedInputTokens, Summary details,
        List<ModelTotal> byModel) {
    }

    private static final int MAX_SESSION_ROWS = 10; // 会话 Top 展示上限
    private static final ZoneId ZONE = ZoneId.systemDefault(); // 按本地时区划分统计日边界

    private final SessionRepository repository; // 会话事件仓储
    private final SessionService sessions; // 会话元数据查询服务

    public UsageService(SessionRepository repository, SessionService sessions) {
        this.repository = Checks.isNotNull(repository, "repository 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
    }

    /** 汇总指定天数窗口（夹在 1-90 天）内的日序列、会话 Top、模型分布与总用量 */
    public UsageReport report(int days) {
        int window = Math.max(1, Math.min(90, days));
        Instant since = Instant.now().minusSeconds((long)window * 24 * 3600);

        // 逐个 run 取末值快照，分别累加至日、会话与全局维度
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

    /** 按服务商和模型统计实际请求，先列出输入输出总量最大的模型。 */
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
            // 不同服务商可能使用相同的模型名，分组时要把两者一起算上。
            String model = report.model() == null || report.model().isBlank() ? "unknown" : report.model().strip();
            String provider =
                report.provider() == null || report.provider().isBlank() ? "unknown" : report.provider().strip();
            String key = provider + "\0" + model;
            acc.computeIfAbsent(key, ignored -> new ModelTotals(model, provider)).add(report);
        }
        // 用量相同时按请求次数、模型名排序，方便在列表里逐行对照。
        return acc.values().stream().sorted(Comparator.comparingLong((ModelTotals t) -> t.input + t.output).reversed()
            .thenComparingInt(t -> -t.requests).thenComparing(t -> t.model)).map(ModelTotals::toRecord).toList();
    }

    /** 统计本地时区今日已发生的美元费用，与用量面板按同一末值快照规则去重 */
    public double todayUsdCost() {
        Instant startOfDay = LocalDate.now(ZONE).atStartOfDay(ZONE).toInstant();
        Totals today = new Totals();
        for (EventEnvelope event : lastSnapshots(startOfDay)) {
            today.add((RunUsageUpdated)event.payload());
        }
        return today.costs.getOrDefault("USD", BigDecimal.ZERO).doubleValue();
    }

    /** 一次运行会反复上报累计用量，只能取最后一次，全部相加会重复计费。 */
    private Collection<EventEnvelope> lastSnapshots(Instant since) {
        List<EventEnvelope> events = repository.eventsOfType(EventType.RUN_USAGE_UPDATED.wireName(), since);
        if (events == null || events.isEmpty()) {
            return List.of();
        }

        // 每 run 取最后一条快照（事件升序读入，覆盖即末值）
        Map<String, EventEnvelope> lastByRun = new LinkedHashMap<>();
        for (EventEnvelope event : events) {
            if (event.payload() instanceof RunUsageUpdated) {
                lastByRun.put(event.runId(), event);
            }
        }
        return lastByRun.values();
    }

    // 累计统计桶：总量保留全部快照，缓存命中率仅统计同时具分子与分母的观测样本
    private static class Totals {
        long requests; // 模型请求总次数
        long input; // 总输入 token
        long output; // 总输出 token
        long cached; // 总缓存命中 token
        int observedRequests; // 有缓存观测的请求数
        int pricedRequests; // 有计费记录的请求数
        long observedInput; // 有缓存观测的输入 token
        long writes; // 缓存写入 token
        long observedCached; // 观测到的缓存读取 token
        boolean exact = true; // 全部快照是否均为精确计量
        final Map<String, BigDecimal> costs = new LinkedHashMap<>(); // 分币种累计费用

        /** 把一次运行的用量和费用并入总计，保留各币种的金额。 */
        void add(RunUsageUpdated usage) {
            requests += usage.modelRequests();
            input += usage.inputTokens();
            output += usage.outputTokens();
            cached += usage.cachedInputTokens();
            // 有一次用量是估算的，汇总值也只能标为估算。
            exact &= usage.exact();
            // 旧记录可能只有用量总数，缺少明细时也要把总数算进去。
            Summary detail = usage.details();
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

    private static class ModelTotals {
        final String model; // 模型名称
        final String provider; // 服务商标识
        int requests; // 请求次数
        long input; // 输入 token
        long output; // 输出 token
        long cached; // 缓存命中 token
        long cacheWrite; // 缓存写入 token
        final Map<String, BigDecimal> costs = new LinkedHashMap<>(); // 分币种累计费用

        private ModelTotals(String model, String provider) {
            this.model = model;
            this.provider = provider;
        }

        /** 缺少用量或报价的请求也算调用一次，能取得的数字分别累加。 */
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
