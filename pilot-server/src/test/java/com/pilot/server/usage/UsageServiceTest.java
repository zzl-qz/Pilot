package com.pilot.server.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.ModelRequestCompleted;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.model.ModelPricing.Cost;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestReport;
import com.pilot.core.model.RequestTotals.Summary;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;

/** 用量聚合的关键语义：run.usage 是累计快照，每 run 只取末值，跨 run / 跨会话求和。 */
class UsageServiceTest {

    @Test
    void takesLastSnapshotPerRunAndSumsAcrossRuns() {
        Instant day = LocalDate.parse("2026-10-31").atStartOfDay(ZoneId.systemDefault()).toInstant();
        UsageRepository repository =
            new UsageRepository(List.of(envelope("s1", "run_a", day.plusSeconds(10), 1, 100, 10),
                envelope("s1", "run_a", day.plusSeconds(20), 2, 200, 20),
                envelope("s1", "run_a", day.plusSeconds(30), 3, 300, 30),
                envelope("s1", "run_b", day.plusSeconds(40), 5, 500, 50),
                envelope("s2", "run_c", day.plusSeconds(50), 2, 40, 4)));
        repository.create("s1", "登录修复", "/ws", Instant.now(), null, false);
        repository.create("s2", "浏览器验证", "/ws", Instant.now(), null, false);

        UsageService.UsageReport report = new UsageService(repository, sessions(repository)).report(7);

        assertEquals(10, report.totalRequests());
        assertEquals(840, report.totalInputTokens());
        assertEquals(84, report.totalOutputTokens());
        assertEquals(1, report.daily().size(), "同一天的三次运行归入同一日");
        assertEquals(10, report.daily().getFirst().requests());

        assertEquals(2, report.sessions().size());
        assertEquals("登录修复", report.sessions().getFirst().title());
        assertEquals("浏览器验证", report.sessions().get(1).title());
        assertEquals(8, report.sessions().getFirst().requests());
        assertEquals(40, report.sessions().get(1).inputTokens());
        assertEquals(0, report.totalCachedInputTokens(), "没有缓存观测的 run 命中数就是 0，不是缺失");
    }

    @Test
    void sumsCachedInputTokensAcrossRuns() {
        Instant day = LocalDate.parse("2026-10-31").atStartOfDay(ZoneId.systemDefault()).toInstant();
        UsageRepository repository =
            new UsageRepository(List.of(envelopeCached("s1", "run_a", day.plusSeconds(10), 1, 1_000, 100, 800),
                envelopeCached("s1", "run_b", day.plusSeconds(20), 2, 500, 50, 100)));
        repository.create("s1", "登录修复", "/ws", Instant.now(), null, false);

        UsageService.UsageReport report = new UsageService(repository, sessions(repository)).report(7);

        assertEquals(1_500, report.totalInputTokens());
        assertEquals(900, report.totalCachedInputTokens(), "缓存命中按与总输入相同的口径累计");
        assertEquals(900, report.daily().getFirst().cachedInputTokens());
        assertEquals(900, report.sessions().getFirst().cachedInputTokens());
    }

    @Test
    void sessionHitRateUsesOnlyObservedInputFromFinalSnapshots() {
        Instant now = Instant.now();
        var usage = new RunUsageUpdated(3, 12_000, 150, 990, 6_000, 120_000, true,
            new Summary(3, 2, 1_000, 990, 0, 0, Map.of(), true));
        UsageRepository repository = new UsageRepository(
            List.of(envelope("s1", "a", now, 1, 100, 10), new EventEnvelope(2, now, "run.usage", "s1", "a", usage),
                envelopeCached("s1", "b", now, 2, 5_000, 20, 3_000), envelope("s2", "c", now, 1, 100, 10)));

        var report = new UsageService(repository, sessions(repository)).report(7);
        Summary first = report.sessions().getFirst().details();
        assertEquals(5, first.requests());
        assertEquals(2, first.observedCacheRequests());
        assertEquals(1_000, first.observedCacheInputTokens());
        assertEquals(990, first.cacheReadTokens());
        assertEquals(0, report.sessions().getLast().details().observedCacheRequests());
        assertEquals(6, report.details().requests());
        assertEquals(990, report.details().cacheReadTokens());
    }

    @Test
    void dailyBudgetAndCacheReportUseTheSameLastSnapshot() {
        Instant now = Instant.now();
        var first = new RunUsageUpdated(1, 100, 20, 50, 100, 120_000, true,
            new Summary(1, 1, 100, 50, 0, 1, Map.of("USD", new BigDecimal("0.05")), true));
        var last = new RunUsageUpdated(2, 300, 30, 200, 200, 120_000, true,
            new Summary(2, 2, 300, 200, 0, 2, Map.of("USD", new BigDecimal("0.12")), true));
        UsageRepository repository =
            new UsageRepository(List.of(new EventEnvelope(1, now, "run.usage", "s1", "a", first),
                new EventEnvelope(2, now, "run.usage", "s1", "a", last), envelope("s2", "b", now, 1, 10, 1)));
        var service = new UsageService(repository, sessions(repository));

        assertEquals(0.12, service.todayUsdCost());
        Summary total = service.report(7).details();
        assertEquals(new BigDecimal("0.12"), total.costs().get("USD"));
        assertEquals(200, total.cacheReadTokens());
        assertEquals(300, total.observedCacheInputTokens());
    }

    @Test
    void missingSessionsFallBackToPlaceholderTitle() {
        UsageRepository repository = new UsageRepository(List.of(envelope("gone", "run_x", Instant.now(), 1, 10, 1)));

        UsageService.UsageReport report = new UsageService(repository, sessions(repository)).report(30);

        assertEquals("已删除的会话", report.sessions().getFirst().title());
    }

    @Test
    void aggregatesByModelAcrossProvidersWithCostsAndCacheTokens() {
        Instant now = Instant.now();
        var r1 = new RequestReport("req-1", "main", "gpt-5", "openai", now.toEpochMilli(), 500L, 120L, "completed",
            new ModelUsage(1_000, 200, 0, 800, 100, true, true, true), null, new Cost("USD", new BigDecimal("0.04"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "test", ""),
            null, "high", "PLANNING");
        var r2 = new RequestReport("req-2", "main", "gpt-5", "openai", now.toEpochMilli(), 400L, 100L, "completed",
            new ModelUsage(2_000, 300, 0, 1_500, 0, true, true, false), null, new Cost("USD", new BigDecimal("0.06"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "test", ""),
            null, "high", "REPLAN");
        var r3 = new RequestReport("req-3", "main", "claude-sonnet-4", "anthropic", now.toEpochMilli(), 300L, 80L,
            "completed", new ModelUsage(500, 100, 0, 200, 50, true, true, true), null, new Cost("USD",
                new BigDecimal("0.02"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "test", ""),
            null, null, "EXECUTION");

        UsageRepository repository = new UsageRepository(List.of(envelope("s1", "run_1", now, 3, 3_500, 600)),
            List.of(new EventEnvelope(1, now, "model.request", "s1", "run_1", new ModelRequestCompleted(r1)),
                new EventEnvelope(2, now, "model.request", "s1", "run_1", new ModelRequestCompleted(r2)),
                new EventEnvelope(3, now, "model.request", "s1", "run_1", new ModelRequestCompleted(r3))));

        UsageService.UsageReport report = new UsageService(repository, sessions(repository)).report(7);
        assertEquals(2, report.byModel().size());
        var top = report.byModel().getFirst();
        assertEquals("gpt-5", top.model());
        assertEquals("openai", top.provider());
        assertEquals(2, top.requests());
        assertEquals(3_000, top.inputTokens());
        assertEquals(500, top.outputTokens());
        assertEquals(2_300, top.cachedInputTokens());
        assertEquals(100, top.cacheWriteTokens());
        assertEquals(new BigDecimal("0.10"), top.costs().get("USD"));

        var second = report.byModel().get(1);
        assertEquals("claude-sonnet-4", second.model());
        assertEquals(1, second.requests());
        assertEquals(new BigDecimal("0.02"), second.costs().get("USD"));
    }

    private static SessionService sessions(UsageRepository repository) {
        return new SessionService(Clock.systemUTC(), repository);
    }

    private static EventEnvelope envelope(String sessionId, String runId, Instant timestamp, int requests, long input,
        long output) {
        return new EventEnvelope(1, timestamp, "run.usage", sessionId, runId,
            new RunUsageUpdated(requests, input, output, 100, 120_000, true));
    }

    private static EventEnvelope envelopeCached(String sessionId, String runId, Instant timestamp, int requests,
        long input, long output, long cached) {
        return new EventEnvelope(1, timestamp, "run.usage", sessionId, runId,
            new RunUsageUpdated(requests, input, output, cached, 100, 120_000, true));
    }

    /** 测试只关心用量事件，不把 Mockito 桩到接口默认方法上。 */
    private static final class UsageRepository extends InMemorySessionRepository {
        private final List<EventEnvelope> usage;
        private final List<EventEnvelope> modelRequests;

        private UsageRepository(List<EventEnvelope> usage) {
            this(usage, List.of());
        }

        private UsageRepository(List<EventEnvelope> usage, List<EventEnvelope> modelRequests) {
            this.usage = usage;
            this.modelRequests = modelRequests;
        }

        @Override
        public List<EventEnvelope> eventsOfType(String type, Instant since) {
            return "model.request".equals(type) ? modelRequests : usage;
        }
    }
}
