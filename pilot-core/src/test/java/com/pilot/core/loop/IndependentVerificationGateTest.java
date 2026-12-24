package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.tool.ToolRegistry;

class IndependentVerificationGateTest {
    @TempDir
    Path workspace;

    private void initNodeTestProject() throws IOException {
        Files.writeString(workspace.resolve("package.json"), "{\"scripts\":{\"test\":\"vitest run\"}}\n");
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/app.ts"), "export const x = 1;\n");
    }

    @Test
    void haltsImmediatelyOnPingPongOscillationBeforeExhaustingMaxRetries() throws IOException {
        initNodeTestProject();
        String errA = "FAIL src/a.test.ts\nAssertionError: expected 1 to be 2\nTests: 1 failed, 1 total\n";
        String errB = "FAIL src/b.test.ts\nAssertionError: expected 'foo' to be 'bar'\nTests: 1 failed, 1 total\n";
        AtomicInteger step = new AtomicInteger(0);
        IndependentVerificationGate gate =
            IndependentVerificationGate.create(workspace, "sess-osc", "修复前后端接口", 6, 2, (dir, cmd) -> {
                int idx = step.getAndIncrement();
                String out = (idx % 2 == 0) ? errA : errB;
                return new IndependentVerificationGate.CommandExecution(1, out);
            });

        Set<String> changed = Set.of("src/app.ts");
        assertEquals(IndependentVerificationGate.Status.RETRY_FIX, gate.evaluate(changed, List.of()).status());
        gate.onCodeChanged();
        assertEquals(IndependentVerificationGate.Status.RETRY_FIX, gate.evaluate(changed, List.of()).status());
        gate.onCodeChanged();
        assertEquals(IndependentVerificationGate.Status.RETRY_FIX, gate.evaluate(changed, List.of()).status());
        gate.onCodeChanged();
        IndependentVerificationGate.Outcome fourth = gate.evaluate(changed, List.of());
        assertEquals(IndependentVerificationGate.Status.HALT_FAILED, fourth.status(),
            "A -> B -> A -> B 乒乓震荡应在 maxRetries=6 耗尽前立即熔断");
        assertTrue(fourth.reason().contains("乒乓震荡环"), fourth.reason());
    }

    @Test
    void haltsImmediatelyOnZeroEffectiveEditRerunEvenWhenSameFailureLimitIsHigher() throws IOException {
        initNodeTestProject();
        String err = "FAIL src/a.test.ts\nAssertionError: expected 1 to be 2\nTests: 1 failed, 1 total\n";
        IndependentVerificationGate gate = IndependentVerificationGate.create(workspace, "sess-zero-edit", "修复接口", 5, 4,
            (dir, cmd) -> new IndependentVerificationGate.CommandExecution(1, err));

        Set<String> changed = Set.of("src/app.ts");
        assertEquals(IndependentVerificationGate.Status.RETRY_FIX, gate.evaluate(changed, List.of()).status());
        // 不调用 onCodeChanged()，直接重跑出相同失败 -> 触发零有效改动重跑熔断
        IndependentVerificationGate.Outcome second = gate.evaluate(changed, List.of());
        assertEquals(IndependentVerificationGate.Status.HALT_FAILED, second.status());
        assertTrue(second.reason().contains("零有效改动空转"), second.reason());
    }

    @Test
    void haltsDeterministicallyWhenWallClockBudgetExpires() throws IOException {
        initNodeTestProject();
        AtomicLong clockNanos = new AtomicLong(0L);
        AtomicInteger counter = new AtomicInteger(0);
        IndependentVerificationGate gate =
            IndependentVerificationGate.create(workspace, "sess-clock", "修复接口", 10, 3, (dir, cmd) -> {
                int idx = counter.incrementAndGet();
                return new IndependentVerificationGate.CommandExecution(1,
                    "FAIL src/case" + idx + ".test.ts\nAssertionError: case " + idx + "\n");
            }).withConvergenceClock(5_000L, clockNanos::get);

        Set<String> changed = Set.of("src/app.ts");
        assertEquals(IndependentVerificationGate.Status.RETRY_FIX, gate.evaluate(changed, List.of()).status());
        gate.onCodeChanged();
        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(6_000L));
        IndependentVerificationGate.Outcome timedOut = gate.evaluate(changed, List.of());
        assertEquals(IndependentVerificationGate.Status.HALT_FAILED, timedOut.status());
        assertTrue(timedOut.reason().contains("墙钟时间硬上限"), timedOut.reason());
    }

    @Test
    void recoversCleanlyAfterFixAndInvalidatesPassedCacheOnNextCodeChange() throws IOException {
        initNodeTestProject();
        AtomicInteger run = new AtomicInteger(0);
        IndependentVerificationGate gate = IndependentVerificationGate.create(workspace, "sess-pass", "修复接口", 3, 2,
            (dir, cmd) -> run.incrementAndGet() == 1
                ? new IndependentVerificationGate.CommandExecution(1, "AssertionError: first fail")
                : new IndependentVerificationGate.CommandExecution(0, "Tests  3 passed (3)\n"));

        Set<String> changed = Set.of("src/app.ts");
        assertEquals(IndependentVerificationGate.Status.RETRY_FIX, gate.evaluate(changed, List.of()).status());
        gate.onCodeChanged();
        assertEquals(IndependentVerificationGate.Status.PASS, gate.evaluate(changed, List.of()).status());
        assertEquals(2, run.get());

        // 未改码再次评估命中缓存不重复运行
        assertEquals(IndependentVerificationGate.Status.PASS, gate.evaluate(changed, List.of()).status());
        assertEquals(2, run.get());

        // 改码后旧通过缓存失效，重新执行测试
        gate.onCodeChanged();
        assertEquals(IndependentVerificationGate.Status.PASS, gate.evaluate(changed, List.of()).status());
        assertEquals(3, run.get());
    }

    @Test
    void normalizesRelativeVerificationWorkdirSeparatorsAcrossPlatforms() {
        AgentLoopState state = new AgentLoopState((messages, tools) -> null, new ToolRegistry(),
            (call, tool) -> PermissionResult.allow(), ApprovalBroker.denyAll(), AgentLoop.Config.defaults(),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {});
        Path normalizedRoot = workspace.toAbsolutePath().normalize();
        state.configureQualityWorkspace(normalizedRoot);

        AtomicReference<ToolCall> recordedCall = new AtomicReference<>();
        state.setExecutionPolicy(new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public boolean permits(ToolCall call) {
                recordedCall.set(call);
                return false;
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        });

        AgentLoopVerificationGate verificationGate = new AgentLoopVerificationGate(state, null, null);
        List<Message> messages = new ArrayList<>();
        messages.add(Message.assistant("draft", List.of()));
        LoopContext context = new LoopContext(messages, event -> {}, history -> {}, new LinkedHashSet<>(),
            new ArrayList<>(), new RuntimeGuidance(), Set.of());
        ToolStartGuard guard = new ToolStartGuard(Cancellation.none(), () -> null);

        // 模拟 Windows 反斜杠相对路径，验证一律标准化为正斜杠
        verificationGate.runVerificationCommand(normalizedRoot.resolve("sub\\mod"), "mvn test", context, guard);
        assertEquals("sub/mod", recordedCall.get().args().get("workdir"));

        // 根目录本身相对路径为空时，不注入多余 workdir 参数
        verificationGate.runVerificationCommand(normalizedRoot, "mvn test", context, guard);
        assertFalse(recordedCall.get().args().containsKey("workdir"));
    }
}
