package com.pilot.server.ide.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;
import com.pilot.server.ide.debug.DebugModels.AiDebugSnapshot;
import com.pilot.server.ide.debug.DebugModels.AttachRequest;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.ConsoleEntry;
import com.pilot.server.ide.debug.DebugModels.DebugEvent;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.DebugThread;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.DebugModels.SourceContextLine;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

/** 真实 JDK 25 javac + JDI/JDWP 端到端集成测试（无 Mock：编译运行真实 JVM、条件/日志断点、求值、变量展开、单步与 AI 快照）。 */
class JavaJdiDebugAdapterIntegrationTest {
    private static final String REL_SOURCE = "src/main/java/com/demo/DebugSample.java";
    private static final String SAMPLE_SOURCE =
        """
            package com.demo;

            import java.util.LinkedHashMap;
            import java.util.List;
            import java.util.Map;

            public class DebugSample {
                static class User {
                    final String name;
                    User(String name) { this.name = name; }
                }

                static class Order {
                    final User user;
                    final int amount;
                    final List<String> items;
                    final Map<String, Integer> scores;

                    Order(User user, int amount, List<String> items, Map<String, Integer> scores) {
                        this.user = user;
                        this.amount = amount;
                        this.items = items;
                        this.scores = scores;
                    }

                    @Override
                    public String toString() {
                        return "Order[" + amount + "]";
                    }
                }

                static int compute(int value) {
                    int doubled = value * 2;
                    return doubled;
                }

                public static void main(String[] args) {
                    Map<String, Integer> scores = new LinkedHashMap<>();
                    scores.put("k1", 10);
                    Order order = new Order(new User("alice"), 42, List.of("alpha", "beta"), scores);
                    Order nullOrder = null;
                    String[] tags = new String[] {"t0", "t1"};
                    int sum = 0;
                    for (int i = 0; i < 6; i++) {
                        int doubled = compute(i); // LOG_LINE
                        sum += doubled; // COND_LINE
                        System.out.println("step=" + i + ",sum=" + sum); // STEP_LINE
                    }
                    System.out.println("done=" + sum + ",order=" + order + ",null=" + nullOrder + ",t=" + tags[0]); // DONE_LINE
                }
            }
            """;

    @TempDir
    Path workspace;

    @Test
    void launchConditionalBreakpointLogpointEvaluateStepAndAiSnapshot() throws Exception {
        CompiledSample sample = compileSample(workspace);
        Map<String,
            List<BreakpointSpec>> initialBps = Map.of(REL_SOURCE,
                List.of(new BreakpointSpec(sample.logLine, null, "log: i={i}, sum={sum}", true),
                    new BreakpointSpec(sample.condLine, "i == 3", null, true),
                    new BreakpointSpec(sample.doneLine, null, null, true)));
        LaunchRequest req = new LaunchRequest("java", "com.demo.DebugSample", sample.classesDir.toString(), null, null,
            null, null, null, false, initialBps, 10_000);
        BlockingQueue<DebugEvent> queue = new LinkedBlockingQueue<>();

        JavaJdiDebugAdapter adapter = JavaJdiDebugAdapter.launch("jdi-e2e", workspace, workspace,
            sample.classesDir.toString(), req, Map.of(sample.sourceFile, REL_SOURCE));
        adapter.addEventListener(queue::offer);
        Process child = adapter.launchedProcess;
        try {
            DebugEvent firstPause = waitForEvent(queue, "paused", 15);
            assertEquals("breakpoint", firstPause.reason());
            assertNotNull(firstPause.location());
            assertEquals(sample.condLine, firstPause.location().line());
            assertEquals(REL_SOURCE, firstPause.location().sourcePath());
            assertTrue(firstPause.location().inProject());

            List<DebugThread> threads = adapter.threads();
            assertTrue(threads.stream().anyMatch(t -> "main".equals(t.name()) && t.current() && t.suspended()));

            List<StackFrameInfo> frames = adapter.frames(firstPause.threadId());
            assertFalse(frames.isEmpty());
            StackFrameInfo top = frames.get(0);
            assertEquals("main", top.name());
            assertEquals("com.demo.DebugSample", top.className());
            assertEquals(sample.condLine, top.line());
            assertTrue(top.inProject());

            assertJavaVariablesExpanded(adapter, top.frameId());
            assertJavaExpressionsAndLogpoints(adapter, top.frameId());
            assertJavaAiSnapshot(workspace, adapter, top.frameId(), sample.condLine);

            adapter.stepOver();
            DebugEvent stepped = waitForEvent(queue, "paused", 10);
            assertEquals("step", stepped.reason());
            assertEquals(sample.stepLine, stepped.location().line());

            adapter.resume();
            DebugEvent donePause = waitForEvent(queue, "paused", 10);
            assertEquals("breakpoint", donePause.reason());
            assertEquals(sample.doneLine, donePause.location().line());
            assertEvalOk(adapter, null, "sum", "30");

            adapter.resume();
            DebugEvent terminated = waitForEvent(queue, "terminated", 10);
            assertEquals("terminated", terminated.type());
            assertEquals(DebugSessionState.TERMINATED, adapter.state());
            assertNotNull(child);
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            assertFalse(child.isAlive());
        } finally {
            adapter.close();
        }
    }

    private static void assertJavaVariablesExpanded(DebugAdapter adapter, String frameId) {
        List<VariableInfo> locals = adapter.variables(frameId, null);
        assertEquals("3", findVar(locals, "i").value());
        assertEquals("6", findVar(locals, "sum").value());
        VariableInfo orderVar = findVar(locals, "order");
        assertTrue(orderVar.expandable());
        assertNotNull(orderVar.variablesReference());

        List<VariableInfo> orderFields = adapter.variables(frameId, orderVar.variablesReference());
        assertEquals("42", findVar(orderFields, "amount").value());
        List<VariableInfo> itemsExpanded =
            adapter.variables(frameId, findVar(orderFields, "items").variablesReference());
        assertEquals("\"alpha\"", findVar(itemsExpanded, "[0]").value());
        assertEquals("\"beta\"", findVar(itemsExpanded, "[1]").value());
        List<VariableInfo> scoresExpanded =
            adapter.variables(frameId, findVar(orderFields, "scores").variablesReference());
        assertEquals("10", findVar(scoresExpanded, "[\"k1\"]").value());

        List<VariableInfo> tagsExpanded = adapter.variables(frameId, findVar(locals, "tags").variablesReference());
        assertEquals("\"t0\"", findVar(tagsExpanded, "[0]").value());
        assertEquals("\"t1\"", findVar(tagsExpanded, "[1]").value());
    }

    private static void assertJavaExpressionsAndLogpoints(DebugAdapter adapter, String frameId) {
        assertEvalOk(adapter, frameId, "i", "3");
        assertEvalOk(adapter, frameId, "order.user.name", "\"alice\"");
        assertEvalOk(adapter, frameId, "order.items[1]", "\"beta\"");
        assertEvalOk(adapter, frameId, "order.scores[\"k1\"]", "10");
        assertEvalOk(adapter, frameId, "tags[0]", "\"t0\"");
        assertEvalOk(adapter, frameId, "order.items.size()", "2");
        assertEvalOk(adapter, frameId, "order.user.name.length()", "5");
        assertEvalOk(adapter, frameId, "order.items.isEmpty()", "false");
        assertEvalOk(adapter, frameId, "order.toString()", "\"Order[42]\"");
        assertEvalOk(adapter, frameId, "i == 3 && order != null && order.user.name == \"alice\"", "true");
        assertEvalOk(adapter, frameId, "nullOrder != null && nullOrder.user.name == \"x\"", "false");
        assertEvalOk(adapter, frameId, "!(i < 2) || i > 10", "true");
        assertEvalOk(adapter, frameId, "(i + 1) * 2 == 8", "true");
        assertEvalOk(adapter, frameId, "i + 1", "4");
        assertEvalOk(adapter, frameId, "-i", "-3");
        assertFalse(adapter.evaluate(frameId, "1 / 0").ok());

        List<String> logpoints = adapter.recentOutput(50).stream().filter(e -> "logpoint".equals(e.stream()))
            .map(ConsoleEntry::text).toList();
        assertTrue(logpoints.contains("log: i=0, sum=0"), "logpoints=" + logpoints);
        assertTrue(logpoints.contains("log: i=3, sum=6"), "logpoints=" + logpoints);
    }

    private static void assertJavaAiSnapshot(Path workspace, DebugAdapter adapter, String frameId, int condLine) {
        AiDebugSnapshot snap = DebugSessionManager.buildAiSnapshot(workspace, adapter, frameId);
        assertEquals("java", snap.runtime());
        assertTrue(snap.sourceContext().stream().anyMatch(l -> l.line() == condLine && l.current()));
        assertTrue(
            snap.sourceContext().stream().map(SourceContextLine::text).anyMatch(text -> text.contains("COND_LINE")));
        assertTrue(snap.prompt().contains(">>> "));
        assertTrue(snap.prompt().contains(REL_SOURCE + ":" + condLine));
        assertTrue(snap.prompt().contains("`i`"));
        assertTrue(snap.prompt().contains("Call Stack"));
    }

    @Test
    void attachToRunningJdwpJvmAndStepIntoOut() throws Exception {
        CompiledSample sample = compileSample(workspace);
        int port = DebugAdapter.allocateFreePort();
        String javaBin =
            Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java").toString();
        Process target = new ProcessBuilder(javaBin,
            "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:" + port, "-cp",
            sample.classesDir.toString(), "com.demo.DebugSample").directory(workspace.toFile()).start();
        JavaJdiDebugAdapter adapter = null;
        try {
            AttachRequest req = new AttachRequest("java", "127.0.0.1", port, 10_000,
                Map.of(REL_SOURCE, List.of(new BreakpointSpec(sample.logLine, null, null, true))));
            BlockingQueue<DebugEvent> queue = new LinkedBlockingQueue<>();
            adapter = JavaJdiDebugAdapter.attach("jdi-attach", workspace, req, Map.of(sample.sourceFile, REL_SOURCE));
            adapter.addEventListener(queue::offer);

            DebugEvent hit = waitForEvent(queue, "paused", 15);
            assertEquals(sample.logLine, hit.location().line());

            adapter.stepInto();
            DebugEvent into = waitForEvent(queue, "paused", 10);
            assertEquals("compute", into.location().name());

            adapter.stepOut();
            DebugEvent out = waitForEvent(queue, "paused", 10);
            assertEquals("main", out.location().name());

            adapter.disconnect();
            assertEquals(DebugSessionState.TERMINATED, adapter.state());
            assertTrue(target.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, target.exitValue());
        } finally {
            if (adapter != null) {
                adapter.close();
            }
            DebugAdapter.destroyProcessTree(target);
        }
    }

    @Test
    void failsFastWhenJvmExitsBeforeJdwpReady() {
        LaunchRequest req = new LaunchRequest("java", "com.demo.DebugSample", workspace.toString(), null, null, null,
            List.of("-XX:+InvalidPilotDebugFlag"), null, false, Map.of(), 8_000);
        long start = System.currentTimeMillis();
        IllegalStateException err = assertThrows(IllegalStateException.class,
            () -> JavaJdiDebugAdapter.launch("jdi-fail", workspace, workspace, workspace.toString(), req, Map.of()));
        assertTrue(System.currentTimeMillis() - start < 5_000L, "应快速失败而非等满超时");
        assertTrue(err.getMessage().contains("提前退出"), "err=" + err.getMessage());
    }

    private static CompiledSample compileSample(Path workspace) throws Exception {
        Path sourceFile = workspace.resolve(REL_SOURCE);
        Files.createDirectories(sourceFile.getParent());
        Files.writeString(sourceFile, SAMPLE_SOURCE, StandardCharsets.UTF_8);
        Path classesDir = workspace.resolve("out");
        Files.createDirectories(classesDir);

        String javacBin =
            Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "javac.exe" : "javac").toString();
        Process proc = new ProcessBuilder(javacBin, "-g", "-d", classesDir.toString(), sourceFile.toString())
            .redirectErrorStream(true).start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "javac 超时");
        assertEquals(0, proc.exitValue(), "javac 编译失败: " + output);

        List<String> lines = Files.readAllLines(sourceFile, StandardCharsets.UTF_8);
        return new CompiledSample(sourceFile, classesDir, findLine(lines, "LOG_LINE"), findLine(lines, "COND_LINE"),
            findLine(lines, "STEP_LINE"), findLine(lines, "DONE_LINE"));
    }

    private static int findLine(List<String> lines, String marker) throws IOException {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(marker)) {
                return i + 1;
            }
        }
        throw new IOException("未找到源码标记: " + marker);
    }

    private static DebugEvent waitForEvent(BlockingQueue<DebugEvent> queue, String type, int timeoutSeconds)
        throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            long rem = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            DebugEvent event = queue.poll(rem, TimeUnit.MILLISECONDS);
            if (event != null && type.equals(event.type())) {
                return event;
            }
        }
        throw new AssertionError("等待调试事件超时: " + type);
    }

    private static VariableInfo findVar(List<VariableInfo> vars, String name) {
        return vars.stream().filter(v -> name.equals(v.name())).findFirst()
            .orElseThrow(() -> new AssertionError("未找到变量 " + name + "，实际列表=" + vars));
    }

    private static void assertEvalOk(DebugAdapter adapter, String frameId, String expr, String expected) {
        EvaluateResult res = adapter.evaluate(frameId, expr);
        assertTrue(res.ok(), "表达式求值失败 [" + expr + "]: " + res.error());
        assertEquals(expected, res.value(), "表达式求值不匹配: " + expr);
    }

    private record CompiledSample(Path sourceFile, Path classesDir, int logLine, int condLine, int stepLine,
        int doneLine) {
    }
}
