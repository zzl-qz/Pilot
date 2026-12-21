package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class ConvergenceGuardTest {
    @Test
    void detectsSameNormalizedErrorStagnationAcrossEdits() {
        ConvergenceGuard guard = new ConvergenceGuard();
        guard.onCodeChanged("rev-1");
        ConvergenceGuard.Verdict first = guard.recordFailure("  AssertionError:   Expected 200  ");
        assertFalse(first.shouldHalt());
        assertEquals(1, first.sameSignatureStreak());

        guard.onCodeChanged("rev-2");
        ConvergenceGuard.Verdict second = guard.recordFailure("assertionerror: expected 200");
        assertTrue(second.shouldHalt());
        assertEquals(ConvergenceGuard.Reason.STAGNATION_SAME_ERROR, second.reason());
        assertEquals(2, second.sameSignatureStreak());
    }

    @Test
    void detectsZeroEffectiveEditRerunImmediately() {
        ConvergenceGuard.Config cfg = new ConvergenceGuard.Config(4, 2, 3, 12, 10, 30, 60_000L);
        ConvergenceGuard guard = new ConvergenceGuard(cfg);
        guard.onCodeChanged("sha-abc");

        assertFalse(guard.recordFailure("sig-login-500").shouldHalt());
        // 源码指纹未变却重跑出相同错误 -> 即使 sameErrorLimit=4 也立即熔断
        ConvergenceGuard.Verdict rerun = guard.recordFailure("sig-login-500");
        assertTrue(rerun.shouldHalt());
        assertEquals(ConvergenceGuard.Reason.ZERO_EDIT_RERUN, rerun.reason());
        assertTrue(rerun.summary().contains("sha-abc"), rerun.summary());
    }

    @Test
    void detectsTwoCycleAndThreeCyclePingPongOscillationAcrossEdits() {
        ConvergenceGuard twoCycle = new ConvergenceGuard(ConvergenceGuard.Config.forGate(2, 10, 60_000L));
        twoCycle.onCodeChanged("rev-1");
        assertFalse(twoCycle.recordFailure("sig-A").shouldHalt());
        twoCycle.onCodeChanged("rev-2");
        assertFalse(twoCycle.recordFailure("sig-B").shouldHalt());
        twoCycle.onCodeChanged("rev-3");
        assertFalse(twoCycle.recordFailure("sig-A").shouldHalt());
        twoCycle.onCodeChanged("rev-4");
        ConvergenceGuard.Verdict pingPong = twoCycle.recordFailure("sig-B");
        assertTrue(pingPong.shouldHalt());
        assertEquals(ConvergenceGuard.Reason.OSCILLATION_CYCLE, pingPong.reason());
        assertEquals(List.of("sig-a", "sig-b"), pingPong.cycleSignatures());
        assertTrue(pingPong.summary().contains("sig-a -> sig-b -> sig-a -> sig-b"), pingPong.summary());

        ConvergenceGuard threeCycle = new ConvergenceGuard(ConvergenceGuard.Config.forGate(2, 12, 60_000L));
        String[] seq = {"err-A", "err-B", "err-C", "err-A", "err-B"};
        for (int i = 0; i < seq.length; i++) {
            threeCycle.onCodeChanged("rev-" + i);
            assertFalse(threeCycle.recordFailure(seq[i]).shouldHalt(), "step=" + i);
        }
        threeCycle.onCodeChanged("rev-5");
        ConvergenceGuard.Verdict tri = threeCycle.recordFailure("err-C");
        assertTrue(tri.shouldHalt());
        assertEquals(ConvergenceGuard.Reason.OSCILLATION_CYCLE, tri.reason());
        assertEquals(List.of("err-a", "err-b", "err-c"), tri.cycleSignatures());
    }

    @Test
    void guaranteesMonotonicTerminationUnderDistinctErrorsLifetimePassFailLoopAndWallClock() {
        // 1. 每次不同错误也必然在 maxTotalAttempts 内严格终止
        ConvergenceGuard distinctGuard = new ConvergenceGuard(ConvergenceGuard.Config.forGate(2, 5, 60_000L));
        ConvergenceGuard.Verdict last = null;
        for (int i = 1; i <= 5; i++) {
            distinctGuard.onCodeChanged("rev-" + i);
            last = distinctGuard.recordFailure("unique-err-" + i);
            if (i < 5) {
                assertFalse(last.shouldHalt());
            }
        }
        assertTrue(last.shouldHalt());
        assertEquals(ConvergenceGuard.Reason.MAX_ATTEMPTS_EXCEEDED, last.reason());

        // 2. 即使不断 pass -> fail 交替，全生命周期上限仍保证严格终止
        ConvergenceGuard lifetimeGuard = new ConvergenceGuard(new ConvergenceGuard.Config(2, 2, 3, 12, 3, 6, 60_000L));
        boolean halted = false;
        for (int i = 1; i <= 10; i++) {
            lifetimeGuard.onCodeChanged("rev-" + i);
            ConvergenceGuard.Verdict v = lifetimeGuard.recordFailure("err-" + i);
            if (v.shouldHalt()) {
                assertEquals(ConvergenceGuard.Reason.MAX_ATTEMPTS_EXCEEDED, v.reason());
                assertEquals(6, i);
                halted = true;
                break;
            }
            lifetimeGuard.recordPass();
        }
        assertTrue(halted, "pass-fail 交替环必须在 maxLifetimeAttempts 内硬终止");

        // 3. 墙钟时间硬上限从首次验证失败开始计时，且绝不在第 1 次验证失败时直接熔断（注入确定性时钟，零 sleep）
        AtomicLong nanos = new AtomicLong(0L);
        ConvergenceGuard clockGuard = new ConvergenceGuard(ConvergenceGuard.Config.forGate(2, 20, 5_000L), nanos::get);
        // 即使探索与编码阶段已耗时远超 maxWallClockMs，首次验证失败也必须给模型修复机会
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(60_000L));
        clockGuard.onCodeChanged("rev-1");
        assertFalse(clockGuard.recordFailure("err-1").shouldHalt());
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(5_001L));
        clockGuard.onCodeChanged("rev-2");
        ConvergenceGuard.Verdict timeout = clockGuard.recordFailure("err-2");
        assertTrue(timeout.shouldHalt());
        assertEquals(ConvergenceGuard.Reason.WALL_CLOCK_EXCEEDED, timeout.reason());
    }

    @Test
    void passingVerificationResetsActiveFailureWallClockForLongGoalRuns() {
        AtomicLong nanos = new AtomicLong(0L);
        ConvergenceGuard guard = new ConvergenceGuard(ConvergenceGuard.Config.forGate(3, 20, 5_000L), nanos::get);

        // 早期一次失败并迅速修通
        guard.onCodeChanged("rev-1");
        assertFalse(guard.recordFailure("early-err").shouldHalt());
        guard.onCodeChanged("rev-2");
        guard.recordPass();

        // 随后长任务正常推进了远超 maxWallClockMs 的时间后，首次遇到新报错不得被早期旧计时器误杀
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(60_000L));
        guard.onCodeChanged("rev-3");
        ConvergenceGuard.Verdict laterFirst = guard.recordFailure("late-checkstyle-err");
        assertFalse(laterFirst.shouldHalt(), "验证通过后开启的新阶段首次失败不应继承旧失败段墙钟而误熔断");

        // 若新阶段继续卡在同一失败段超过 maxWallClockMs，仍须正常触发 WALL_CLOCK_EXCEEDED
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(5_001L));
        guard.onCodeChanged("rev-4");
        ConvergenceGuard.Verdict laterStuck = guard.recordFailure("late-checkstyle-err-2");
        assertTrue(laterStuck.shouldHalt());
        assertEquals(ConvergenceGuard.Reason.WALL_CLOCK_EXCEEDED, laterStuck.reason());

        // 即使 JVM nanoTime 起点为负数（合法单调时钟值），墙钟上限仍须正常生效
        AtomicLong negativeNanos = new AtomicLong(-TimeUnit.SECONDS.toNanos(100L));
        ConvergenceGuard negGuard =
            new ConvergenceGuard(ConvergenceGuard.Config.forGate(3, 20, 5_000L), negativeNanos::get);
        negGuard.onCodeChanged("n-1");
        assertFalse(negGuard.recordFailure("neg-err-1").shouldHalt());
        negativeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(5_001L));
        negGuard.onCodeChanged("n-2");
        ConvergenceGuard.Verdict negTimeout = negGuard.recordFailure("neg-err-2");
        assertTrue(negTimeout.shouldHalt());
        assertEquals(ConvergenceGuard.Reason.WALL_CLOCK_EXCEEDED, negTimeout.reason());
    }

    @Test
    void goalModeAllowsThreeZeroEditRerunsAndNarrowingCommandScopeDoesNotFalseTrip() {
        ConvergenceGuard guard = new ConvergenceGuard(ConvergenceGuard.Config.forGate(4, 3, 16, 60_000L));
        guard.onCodeChanged("rev-1");

        // 全量失败 -> 未改码缩窄到单测同签名复现：命令作用域不同，不应触发 ZERO_EDIT_RERUN
        assertFalse(guard.recordFailure("sig-x", "rev-1", "npm test").shouldHalt());
        ConvergenceGuard.Verdict narrowed = guard.recordFailure("sig-x", "rev-1", "npm test -- Foo.test.ts");
        assertFalse(narrowed.shouldHalt(), "缩窄单测复现同失败签名不应被误杀为 ZERO_EDIT_RERUN");
        // 同命令第 2 次仍低于 zeroEditRerunLimit=3
        ConvergenceGuard.Verdict secondSameCmd = guard.recordFailure("sig-x", "rev-1", "npm test -- Foo.test.ts");
        assertFalse(secondSameCmd.shouldHalt());
        // 同命令第 3 次命中 zeroEditRerunLimit=3
        ConvergenceGuard.Verdict thirdSameCmd = guard.recordFailure("sig-x", "rev-1", "npm test -- Foo.test.ts");
        assertTrue(thirdSameCmd.shouldHalt());
        assertEquals(ConvergenceGuard.Reason.ZERO_EDIT_RERUN, thirdSameCmd.reason());
    }
}
