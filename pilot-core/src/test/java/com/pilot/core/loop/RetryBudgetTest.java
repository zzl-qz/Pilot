package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class RetryBudgetTest {

    private static RetryBudget budget(RetryBudget.Settings settings, AtomicLong clock, double jitter) {
        return new RetryBudget(settings, clock::get, () -> jitter);
    }

    @Test
    void backsOffExponentiallyUpToTheCap() {
        AtomicLong clock = new AtomicLong();
        RetryBudget budget = budget(new RetryBudget.Settings(10, 600_000, 1_000, 30_000, 0), clock, 1.0);

        assertEquals(1_000L, budget.afterFailure("HTTP 500").delayMs());
        assertEquals(2_000L, budget.afterFailure("HTTP 500").delayMs());
        assertEquals(4_000L, budget.afterFailure("HTTP 500").delayMs());
        assertEquals(8_000L, budget.afterFailure("HTTP 500").delayMs());
        assertEquals(16_000L, budget.afterFailure("HTTP 500").delayMs());
        assertEquals(30_000L, budget.afterFailure("HTTP 500").delayMs());
        assertEquals(30_000L, budget.afterFailure("HTTP 500").delayMs());
    }

    @Test
    void jitterOnlyShortensTheWait() {
        AtomicLong clock = new AtomicLong();
        RetryBudget budget = budget(new RetryBudget.Settings(10, 600_000, 1_000, 30_000, 0), clock, 0.0);
        // 等量抖动：下限是一半，不会出现「越抖等待越久」
        assertEquals(500L, budget.afterFailure("boom").delayMs());
        assertEquals(1_000L, budget.afterFailure("boom").delayMs());
        assertEquals(2_000L, budget.afterFailure("boom").delayMs());
    }

    @Test
    void stopsAfterTheAttemptBudget() {
        AtomicLong clock = new AtomicLong();
        RetryBudget budget = budget(new RetryBudget.Settings(2, 600_000, 1_000, 30_000, 0), clock, 1.0);

        assertTrue(budget.afterFailure("HTTP 503").retry());
        assertTrue(budget.afterFailure("HTTP 503").retry());
        RetryBudget.Decision exhausted = budget.afterFailure("HTTP 503");
        assertFalse(exhausted.retry());
        assertFalse(exhausted.circuitOpen());
        assertTrue(exhausted.reason().contains("上限"), exhausted.reason());
    }

    @Test
    void stopsWhenTheElapsedBudgetIsGone() {
        AtomicLong clock = new AtomicLong();
        RetryBudget budget = budget(new RetryBudget.Settings(100, 5_000, 1_000, 30_000, 0), clock, 1.0);

        assertTrue(budget.afterFailure("HTTP 503").retry());
        clock.addAndGet(3_000);
        RetryBudget.Decision second = budget.afterFailure("HTTP 503");
        assertTrue(second.retry());
        // 剩余预算不足以覆盖整个退避时必须缩短等待，不能等超了再停
        assertTrue(second.delayMs() <= second.remainingMs(), second.toString());

        clock.addAndGet(3_000);
        RetryBudget.Decision exhausted = budget.afterFailure("HTTP 503");
        assertFalse(exhausted.retry());
        assertEquals(0L, exhausted.remainingMs());
    }

    @Test
    void opensTheCircuitAfterConsecutiveFailures() {
        AtomicLong clock = new AtomicLong();
        RetryBudget budget = budget(new RetryBudget.Settings(100, 600_000, 1_000, 30_000, 3), clock, 1.0);

        assertTrue(budget.afterFailure("HTTP 500").retry());
        assertTrue(budget.afterFailure("HTTP 500").retry());
        RetryBudget.Decision open = budget.afterFailure("HTTP 500");
        assertFalse(open.retry());
        assertTrue(open.circuitOpen(), open.toString());
        assertTrue(open.reason().contains("熔断"), open.reason());
    }

    @Test
    void successResetsTheWholeBudget() {
        AtomicLong clock = new AtomicLong();
        RetryBudget budget = budget(new RetryBudget.Settings(2, 600_000, 1_000, 30_000, 2), clock, 1.0);

        budget.afterFailure("HTTP 500");
        budget.afterFailure("HTTP 500");
        budget.reset();

        RetryBudget.Decision afterReset = budget.afterFailure("HTTP 500");
        assertTrue(afterReset.retry());
        assertEquals(1, afterReset.attempt());
        assertEquals(1_000L, afterReset.delayMs());
    }

    @Test
    void neverShortensACooldownWhenItDoesNotFitTheRemainingBudget() {
        AtomicLong clock = new AtomicLong();
        var budget = budget(new RetryBudget.Settings(5, 10_000, 100, 1_000, 0), clock, 0.0);
        assertTrue(budget.afterFailure("HTTP 429", RetryBudget.Tier.RATE_LIMIT, 2_000).retry());
        clock.addAndGet(8_500);
        var decision = budget.afterFailure("HTTP 429", RetryBudget.Tier.RATE_LIMIT, 2_000);
        assertFalse(decision.retry());
        assertEquals(0, decision.delayMs());
        assertTrue(decision.reason().contains("冷却"));
    }

    @Test
    void hintedRateLimitRetriesStillSpreadOutAfterTheEarliestAllowedTime() {
        var settings = new RetryBudget.Settings(3, 120_000, 1_000, 30_000, 0);
        long first = budget(settings, new AtomicLong(), 0.0)
            .afterFailure("HTTP 429", RetryBudget.Tier.RATE_LIMIT, 30_000).delayMs();
        long second = budget(settings, new AtomicLong(), 0.9)
            .afterFailure("HTTP 429", RetryBudget.Tier.RATE_LIMIT, 30_000).delayMs();
        assertTrue(first >= 30_000 && second >= 30_000);
        assertTrue(first < second && second <= 31_000);
    }

    @Test
    void appliesTieredBackoffForRateLimitServerErrorAndNetworkAndRespectsRetryAfter() {
        AtomicLong clock = new AtomicLong();
        RetryBudget rateLimit = budget(new RetryBudget.Settings(10, 600_000, 1_000, 30_000, 0), clock, 1.0);
        RetryBudget serverError = budget(new RetryBudget.Settings(10, 600_000, 1_000, 30_000, 0), clock, 1.0);
        RetryBudget network = budget(new RetryBudget.Settings(10, 600_000, 1_000, 30_000, 0), clock, 1.0);

        long rate1 = rateLimit.afterFailure("HTTP 429", RetryBudget.Tier.RATE_LIMIT, -1L).delayMs();
        long server1 = serverError.afterFailure("HTTP 503", RetryBudget.Tier.SERVER_ERROR, -1L).delayMs();
        long net1 = network.afterFailure("EOF", RetryBudget.Tier.NETWORK, -1L).delayMs();
        assertEquals(2_000L, rate1, "429 限流首轮退避应为 2s");
        assertEquals(1_000L, server1, "5xx 首轮退避应从 1s 起步");
        assertEquals(1_000L, net1, "网络断连首轮重连应保持 1s 快速起步");
        // 高次退避封顶三档拉开差距：429=60s > 5xx=45s > NETWORK=30s
        assertEquals(60_000L, rateLimit.delayFor(8, RetryBudget.Tier.RATE_LIMIT));
        assertEquals(45_000L, serverError.delayFor(8, RetryBudget.Tier.SERVER_ERROR));
        assertEquals(30_000L, network.delayFor(8, RetryBudget.Tier.NETWORK));

        // Retry-After 提示优先作为退避下限，且受上限与剩余总时长约束
        RetryBudget.Decision hinted = rateLimit.afterFailure("HTTP 429", RetryBudget.Tier.RATE_LIMIT, 12_000L);
        assertTrue(hinted.retry());
        assertTrue(hinted.delayMs() >= 12_000 && hinted.delayMs() <= 13_000);

        RetryBudget.Decision hugeHint = rateLimit.afterFailure("HTTP 429", RetryBudget.Tier.RATE_LIMIT, 999_000L);
        assertFalse(hugeHint.retry(), "超过 120 秒等待上限时停止，不能提早重发");

        RetryBudget serverHint = budget(new RetryBudget.Settings(10, 600_000, 1_000, 30_000, 0), clock, 1.0);
        RetryBudget.Decision first502 = serverHint.afterFailure("HTTP 502", RetryBudget.Tier.SERVER_ERROR, 60_000L);
        assertTrue(first502.retry(), "5xx 首次带 60s 冷却提示应按 15s 封顶重试，不能 0 次重试即中断");
        assertEquals(15_000L, first502.delayMs());
        RetryBudget.Decision second504 = serverHint.afterFailure("HTTP 504", RetryBudget.Tier.SERVER_ERROR, 60_000L);
        assertTrue(second504.retry());
        assertEquals(30_000L, second504.delayMs());
        RetryBudget.Decision third504 = serverHint.afterFailure("HTTP 504", RetryBudget.Tier.SERVER_ERROR, 120_000L);
        assertTrue(third504.retry(), "5xx 超大 Retry-After 应封顶到 30s 继续重试");
        assertEquals(30_000L, third504.delayMs());
    }

    @Test
    void capsServerErrorRetryAfterEvenWhenHintExceedsRemainingBudget() {
        AtomicLong clock = new AtomicLong();
        RetryBudget serverBudget = budget(new RetryBudget.Settings(5, 10_000, 1_000, 30_000, 0), clock, 0.5);
        // 5xx 带 60s Retry-After 但剩余总预算仅 10s：按剩余预算缩短等待并尝试重试，而非 0 秒直接放弃
        RetryBudget.Decision first = serverBudget.afterFailure("HTTP 502", RetryBudget.Tier.SERVER_ERROR, 60_000L);
        assertTrue(first.retry());
        assertEquals(10_000L, first.delayMs());

        // 5xx 短 Retry-After 仍在上限内时保留前向抖动
        RetryBudget shortHint = budget(new RetryBudget.Settings(5, 60_000, 1_000, 30_000, 0), clock, 0.5);
        RetryBudget.Decision hinted = shortHint.afterFailure("HTTP 503", RetryBudget.Tier.SERVER_ERROR, 5_000L);
        assertTrue(hinted.retry());
        assertEquals(5_250L, hinted.delayMs());
    }

    @Test
    void compensateSleepPreventsOsSleepFromExhaustingBudgetOrTrippingBreaker() {
        AtomicLong clock = new AtomicLong(1_000L);
        RetryBudget budget = budget(new RetryBudget.Settings(10, 60_000, 1_000, 30_000, 3), clock, 1.0);

        assertTrue(budget.afterFailure("EOF").retry());
        assertTrue(budget.afterFailure("EOF").retry());
        // 模拟笔记本休眠 10 分钟（远超 60s 预算），唤醒后补偿休眠时长并清零连续失败计数
        clock.addAndGet(600_000L);
        budget.compensateSleep(600_000L);

        RetryBudget.Decision afterWake = budget.afterFailure("EOF", RetryBudget.Tier.NETWORK, 2_000L);
        assertTrue(afterWake.retry(), "休眠唤醒补偿后不应耗尽重试预算或立刻熔断: " + afterWake);
        assertEquals(2_000L, afterWake.delayMs());
        assertTrue(afterWake.remainingMs() >= 59_000L, "休眠时长不应计入已消耗预算: " + afterWake);
    }

    @Test
    void tripsCircuitFastAfterThreeConsecutiveNetworkFailuresWithGracefulHint() {
        AtomicLong clock = new AtomicLong();
        RetryBudget budget = budget(RetryBudget.Settings.defaults(), clock, 1.0);

        assertTrue(budget.afterFailure("connection reset", RetryBudget.Tier.NETWORK, -1L).retry());
        assertTrue(budget.afterFailure("broken pipe", RetryBudget.Tier.NETWORK, -1L).retry());
        // 中间插入非网络错误后，连续网络失败计数应清零
        assertTrue(budget.afterFailure("HTTP 504", RetryBudget.Tier.SERVER_ERROR, 120_000L).retry());

        // 普通流式 read timed out 不属于连接级中断，不应在第 3 次误触发连接熔断
        for (int i = 0; i < 4; i++) {
            assertTrue(budget.afterFailure("流式模型请求失败：read timed out", RetryBudget.Tier.NETWORK, -1L).retry(),
                "普通 read timed out 应继续走指数退避预算");
        }

        assertTrue(budget.afterFailure("EOF", RetryBudget.Tier.NETWORK, -1L).retry());
        assertTrue(budget.afterFailure("connection refused", RetryBudget.Tier.NETWORK, -1L).retry());
        RetryBudget.Decision breaker = budget.afterFailure("socket closed", RetryBudget.Tier.NETWORK, -1L);
        assertFalse(breaker.retry());
        assertTrue(breaker.circuitOpen(), breaker.toString());
        assertTrue(breaker.reason().contains("3 次连接失败"), breaker.reason());
        assertTrue(breaker.reason().contains("备用端点"), breaker.reason());
    }
}
