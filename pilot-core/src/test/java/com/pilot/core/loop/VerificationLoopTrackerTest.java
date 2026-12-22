package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.ToolCall;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;

class VerificationLoopTrackerTest {
    private static ToolExecutor.Outcome failedTest(String check, String digest, String signature) {
        return new ToolExecutor.Outcome("run_command", "ERROR: exit 1\n" + digest, List.of(), List.of(check),
            ToolExecutor.OutcomeStatus.PERMANENT_FAILURE, List.of(), digest, signature);
    }

    private static ToolExecutor.Outcome passedTest(String check) {
        return new ToolExecutor.Outcome("run_command", "OK", List.of(), List.of(check),
            ToolExecutor.OutcomeStatus.SUCCESS, List.of(), "", "");
    }

    private static ToolExecutor.Outcome edited(String path) {
        return new ToolExecutor.Outcome("edit_file", "updated", List.of(path), List.of(),
            ToolExecutor.OutcomeStatus.SUCCESS, List.of(), "", "");
    }

    @Test
    void normalEditDebugFlowNeverTriggersFalsePositiveAndResetsOnPass() {
        VerificationLoopTracker tracker = new VerificationLoopTracker();
        ToolCall run = new ToolCall("c1", "run_command", Map.of("command", "mvn test"));

        assertEquals(VerificationLoopTracker.Decision.Action.NONE, tracker
            .observeOutcome(run, failedTest("mvn test → exit 1", "1. AuthTest#login: expected 200", "sig-a"), 1_200L)
            .action());
        tracker.observeEdit();
        assertEquals(VerificationLoopTracker.Decision.Action.NONE,
            tracker.observeOutcome(run, passedTest("mvn test → exit 0"), 800L).action());
        tracker.observeEdit();
        assertEquals(VerificationLoopTracker.Decision.Action.NONE,
            tracker
                .observeOutcome(run, failedTest("mvn test → exit 1", "1. AuthTest#login: expected 200", "sig-a"), 500L)
                .action(),
            "通过验证清零后，下一次重新失败不应继承之前连击");
    }

    @Test
    void repeatedSameFileEditsWithoutVerificationTriggersChurnNudgeAndResetsAfterVerify() {
        VerificationLoopTracker tracker = new VerificationLoopTracker();
        ToolCall edit = new ToolCall("e", "edit_file", Map.of("path", "src/AdminConfigService.java"));
        ToolCall run = new ToolCall("r", "run_command", Map.of("command", "mvn test -Dtest=AdminTest"));

        for (int i = 1; i <= 4; i++) {
            assertEquals(VerificationLoopTracker.Decision.Action.NONE,
                tracker.observeBatch(List.of(edit), List.of(edited("src/AdminConfigService.java")), 50L).action(),
                "前 4 次同文件正常分步编辑不应过早打断");
        }
        VerificationLoopTracker.Decision fifth =
            tracker.observeBatch(List.of(edit), List.of(edited("src/AdminConfigService.java")), 50L);
        assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, fifth.action());
        assertTrue(fifth.guidance().contains("[同文件反复改写提醒]"), fifth.guidance());
        assertTrue(fifth.guidance().contains("src/AdminConfigService.java"), fifth.guidance());
        assertFalse(fifth.guidance().contains("凑行数"), "应移除过拟合的凑行数说教: " + fifth.guidance());

        // 运行一次验证命令后同文件计数清零
        assertEquals(VerificationLoopTracker.Decision.Action.NONE, tracker
            .observeBatch(List.of(run), List.of(passedTest("mvn test -Dtest=AdminTest → exit 0")), 300L).action());
        assertEquals(VerificationLoopTracker.Decision.Action.NONE,
            tracker.observeBatch(List.of(edit), List.of(edited("src/AdminConfigService.java")), 50L).action());
    }

    @Test
    void nonMavenFailuresDoNotEmitHardcodedMavenDtestFlag() {
        VerificationLoopTracker tracker = new VerificationLoopTracker();
        ToolCall run = new ToolCall("n1", "run_command", Map.of("command", "npm test"));
        tracker.observeOutcome(run, failedTest("npm test → exit 1", "FAIL src/a.test.ts", "sig-npm"), 500L);
        tracker.observeEdit();
        VerificationLoopTracker.Decision second =
            tracker.observeOutcome(run, failedTest("npm test → exit 1", "FAIL src/a.test.ts", "sig-npm"), 500L);
        assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, second.action());
        assertFalse(second.guidance().contains("-Dtest="), second.guidance());
    }

    @Test
    void sameSignatureAcrossEditsTriggersProgressiveNudgesAndEventualAbort() {
        VerificationLoopTracker tracker = new VerificationLoopTracker();
        ToolCall run = new ToolCall("c1", "run_command", Map.of("command", "sh mvnw test"));
        ToolCall edit = new ToolCall("c2", "edit_file", Map.of("path", "src/Foo.java"));

        // 1 -> NONE
        assertEquals(VerificationLoopTracker.Decision.Action.NONE,
            tracker.observeBatch(List.of(edit, run),
                List.of(edited("src/Foo.java"), failedTest("sh mvnw test → exit 1", "1. FooTest#bar", "same-sig")),
                2_000L).action());
        // 2 -> NUDGE 1
        VerificationLoopTracker.Decision second = tracker.observeBatch(List.of(edit, run),
            List.of(edited("src/Foo.java"), failedTest("sh mvnw test → exit 1", "1. FooTest#bar", "same-sig")), 2_000L);
        assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, second.action());
        assertTrue(second.guidance().contains("[调试收敛提示]"), second.guidance());
        assertTrue(second.guidance().contains("-Dtest="), second.guidance());

        // 3 -> NONE
        tracker.observeEdit();
        assertEquals(VerificationLoopTracker.Decision.Action.NONE, tracker
            .observeOutcome(run, failedTest("sh mvnw test → exit 1", "1. FooTest#bar", "same-sig"), 2_000L).action());

        // 4 -> NUDGE 2
        tracker.observeEdit();
        VerificationLoopTracker.Decision fourth =
            tracker.observeOutcome(run, failedTest("sh mvnw test → exit 1", "1. FooTest#bar", "same-sig"), 2_000L);
        assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, fourth.action());
        assertTrue(fourth.guidance().contains("[策略重置要求]"), fourth.guidance());

        // 5..7 -> NONE
        for (int i = 5; i <= 7; i++) {
            tracker.observeEdit();
            assertEquals(VerificationLoopTracker.Decision.Action.NONE,
                tracker.observeOutcome(run, failedTest("sh mvnw test → exit 1", "1. FooTest#bar", "same-sig"), 2_000L)
                    .action());
        }

        // 8 -> ABORT
        tracker.observeEdit();
        VerificationLoopTracker.Decision eighth =
            tracker.observeOutcome(run, failedTest("sh mvnw test → exit 1", "1. FooTest#bar", "same-sig"), 2_000L);
        assertTrue(eighth.abort());
        assertTrue(eighth.abortMessage().contains("8"), eighth.abortMessage());
        assertTrue(eighth.abortMessage().contains("FooTest#bar"), eighth.abortMessage());
    }

    @Test
    void varyingFailureSignaturesOnSameCommandFamilyRespectFamilyThresholds() {
        VerificationLoopTracker tracker = new VerificationLoopTracker();
        ToolCall run = new ToolCall("c1", "run_command", Map.of("command", "npm test"));

        for (int i = 1; i <= 12; i++) {
            tracker.observeEdit();
            VerificationLoopTracker.Decision decision =
                tracker.observeOutcome(run, failedTest("npm test → exit 1", "1. Case#" + i, "sig-" + i), 1_000L);
            if (i == 3) {
                assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, decision.action());
                assertTrue(decision.guidance().contains("[调试收敛提示]"));
            } else if (i == 6) {
                assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, decision.action());
                assertTrue(decision.guidance().contains("[策略重置要求]"));
            } else if (i == 12) {
                assertTrue(decision.abort());
            } else {
                assertEquals(VerificationLoopTracker.Decision.Action.NONE, decision.action());
            }
        }
    }

    @Test
    void nestedSandboxStaleAndRunningOutcomesAreIgnored() {
        VerificationLoopTracker tracker = new VerificationLoopTracker();
        ToolCall status = new ToolCall("c1", "command_status", Map.of("taskId", "cmd_1"));

        ToolExecutor.Outcome sandbox = new ToolExecutor.Outcome("run_command",
            ToolResults.NESTED_SANDBOX_HINT_PREFIX + "\noperation not permitted", List.of(),
            List.of("mvn test → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE, List.of(), "err", "sig");
        ToolExecutor.Outcome stale = new ToolExecutor.Outcome("command_status", "stale", List.of(),
            List.of("mvn test → STALE（验证期间源码发生变化或启动版本未知）"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE);
        ToolExecutor.Outcome running = new ToolExecutor.Outcome("command_status", "running", List.of(),
            List.of("mvn test → exit 1"), ToolExecutor.OutcomeStatus.RUNNING);

        for (int i = 0; i < 10; i++) {
            assertFalse(tracker.observeOutcome(status, sandbox, 100L).hasGuidance());
            assertFalse(tracker.observeOutcome(status, stale, 100L).abort());
            assertFalse(tracker.observeOutcome(status, running, 100L).abort());
        }
    }

    @Test
    void varyingMavenFlagsAndTargetsStillTriggerNudge1AndStrategyResetByTotalFailures() {
        String keyA = VerificationCheck
            .commandKey("mvnw -o -q -pl pilot-core -Dtest=ProviderSwitchReplayTest -Dsurefire.useFile=false test");
        String keyB = VerificationCheck
            .commandKey("mvnw -o -pl pilot-core -Dtest=ProviderSwitchReplayTest -DredirectTestOutputToFile=false test");
        assertEquals(keyA, keyB, "仅切换 Maven 输出选项时 commandKey 应归一化一致");

        VerificationLoopTracker tracker = new VerificationLoopTracker();
        String[] commands = {"mvnw -o -q -pl pilot-server -Dtest=ClassA,ClassB test",
            "mvnw -o -pl pilot-server -Dtest=ClassA#m1 -Dsurefire.useFile=false test",
            "mvnw -o -pl pilot-server -Dtest=ClassA,ClassB -DredirectTestOutputToFile=false test",
            "mvnw -o -pl pilot-server -Dtest=ClassB#m2 test",
            "mvnw -o -pl pilot-server -Dtest=ClassA,ClassB,ClassC test",
            "mvnw -o -pl pilot-server -Dtest=ClassA#m2 test"};

        for (int i = 0; i < commands.length; i++) {
            tracker.observeEdit();
            ToolCall run = new ToolCall("c" + i, "run_command", Map.of("command", commands[i]));
            VerificationLoopTracker.Decision decision =
                tracker.observeOutcome(run, failedTest(commands[i] + " → exit 1", "1. Case#" + i, "sig-" + i), 1_000L);
            if (i == 3) {
                assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, decision.action(), "第 4 次总失败应触发 Nudge 1");
                assertTrue(decision.guidance().contains("[调试收敛提示]"), decision.guidance());
            } else if (i == 5) {
                assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, decision.action(),
                    "第 6 次总失败应触发策略重置 Nudge 2");
                assertTrue(decision.guidance().contains("[策略重置要求]"), decision.guidance());
                assertTrue(decision.guidance().contains("回退误改"), decision.guidance());
            } else {
                assertEquals(VerificationLoopTracker.Decision.Action.NONE, decision.action(), "step=" + (i + 1));
            }
        }
    }

    @Test
    void abortsImmediatelyOnPingPongOscillationAndWallClockLimit() {
        VerificationLoopTracker tracker = new VerificationLoopTracker();
        ToolCall run = new ToolCall("c1", "run_command", Map.of("command", "mvn test"));

        tracker.observeEdit();
        assertFalse(tracker.observeOutcome(run, failedTest("mvn test → exit 1", "1. ATest#m", "sig-A"), 500L).abort());
        tracker.observeEdit();
        assertFalse(tracker.observeOutcome(run, failedTest("mvn test → exit 1", "1. BTest#m", "sig-B"), 500L).abort());
        tracker.observeEdit();
        assertFalse(tracker.observeOutcome(run, failedTest("mvn test → exit 1", "1. ATest#m", "sig-A"), 500L).abort());
        tracker.observeEdit();
        VerificationLoopTracker.Decision fourth =
            tracker.observeOutcome(run, failedTest("mvn test → exit 1", "1. BTest#m", "sig-B"), 500L);
        assertTrue(fourth.abort(), "A -> B -> A -> B 乒乓震荡必须立即熔断中止");
        assertTrue(fourth.abortMessage().contains("乒乓震荡环"), fourth.abortMessage());

        AtomicLong nanos = new AtomicLong(0L);
        VerificationLoopTracker clockTracker =
            new VerificationLoopTracker(VerificationLoopTracker.Thresholds.defaults(), 3_000L, nanos::get);
        clockTracker.observeEdit();
        assertFalse(
            clockTracker.observeOutcome(run, failedTest("mvn test → exit 1", "1. XTest#m", "sig-1"), 500L).abort());
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(4_000L));
        clockTracker.observeEdit();
        VerificationLoopTracker.Decision timedOut =
            clockTracker.observeOutcome(run, failedTest("mvn test → exit 1", "1. YTest#m", "sig-2"), 500L);
        assertTrue(timedOut.abort(), "超过墙钟上限必须立即中止");
        assertTrue(timedOut.abortMessage().contains("墙钟时间硬上限"), timedOut.abortMessage());

        // pass <-> fail 交替活锁必须在 maxLifetimeAttempts 内确定性中止
        VerificationLoopTracker passFailTracker = new VerificationLoopTracker();
        boolean lifetimeHalted = false;
        for (int i = 1; i <= 60; i++) {
            passFailTracker.observeEdit();
            VerificationLoopTracker.Decision fail =
                passFailTracker.observeOutcome(run, failedTest("mvn test → exit 1", "1. Loop#" + i, "sig-" + i), 100L);
            if (fail.abort()) {
                assertTrue(fail.abortMessage().contains("全生命周期累计验证失败已达硬上限"), fail.abortMessage());
                lifetimeHalted = true;
                break;
            }
            passFailTracker.observeOutcome(run, passedTest("mvn test → exit 0"), 100L);
        }
        assertTrue(lifetimeHalted, "pass <-> fail 交替活锁必须在全生命周期硬上限内确定性中止");
    }

    @Test
    void defaultTrackerWallClockAllowsMultiFileCodingBeyondTenMinutes() {
        assertTrue(VerificationLoopTracker.DEFAULT_TRACKER_MAX_WALL_CLOCK_MS >= 30L * 60L * 1_000L,
            "运行级默认墙钟上限应至少 30 分钟，避免慢推理模型跨文件编码仅 2-3 次编译报错即被误熔断");
    }

    @Test
    void emitsWorktreeHypothesisBranchingGuidanceWhenSameSignatureFailsTwiceAndWorktreeSupported() {
        ToolCall run = new ToolCall("c1", "run_command", Map.of("command", "sh mvnw test"));

        VerificationLoopTracker supported = new VerificationLoopTracker().withWorktreeSubagentSupported(true);
        assertTrue(supported.isWorktreeSubagentSupported());
        assertEquals(VerificationLoopTracker.Decision.Action.NONE, supported
            .observeOutcome(run, failedTest("sh mvnw test → exit 1", "1. FooTest#x", "sig-repeat"), 500L).action());
        supported.observeEdit();
        VerificationLoopTracker.Decision second =
            supported.observeOutcome(run, failedTest("sh mvnw test → exit 1", "1. FooTest#x", "sig-repeat"), 500L);
        assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, second.action());
        assertTrue(second.guidance().contains("[Worktree 分支猜想建议]"), second.guidance());
        assertTrue(second.guidance().contains("isolation=\"worktree\""), second.guidance());
        assertTrue(second.guidance().contains("sig-repeat"), second.guidance());

        // 不支持 Worktree 时不注入分支建议
        VerificationLoopTracker unsupported = new VerificationLoopTracker().withWorktreeSubagentSupported(false);
        unsupported.observeOutcome(run, failedTest("sh mvnw test → exit 1", "1. FooTest#x", "sig-repeat"), 500L);
        unsupported.observeEdit();
        VerificationLoopTracker.Decision secondNoWorktree =
            unsupported.observeOutcome(run, failedTest("sh mvnw test → exit 1", "1. FooTest#x", "sig-repeat"), 500L);
        assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, secondNoWorktree.action());
        assertFalse(secondNoWorktree.guidance().contains("[Worktree 分支猜想建议]"), secondNoWorktree.guidance());

        // 不同失败签名（同签名连击 < 2）触发 family 提醒时也不误弹 Worktree 分支建议
        VerificationLoopTracker varying = new VerificationLoopTracker().withWorktreeSubagentSupported(true);
        for (int i = 1; i <= 3; i++) {
            varying.observeEdit();
            VerificationLoopTracker.Decision decision =
                varying.observeOutcome(run, failedTest("sh mvnw test → exit 1", "1. Case#" + i, "sig-" + i), 500L);
            if (i == 3) {
                assertEquals(VerificationLoopTracker.Decision.Action.NUDGE, decision.action());
                assertFalse(decision.guidance().contains("[Worktree 分支猜想建议]"), decision.guidance());
            }
        }
    }
}
