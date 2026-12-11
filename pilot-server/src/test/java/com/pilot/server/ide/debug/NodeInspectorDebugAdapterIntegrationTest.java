package com.pilot.server.ide.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;
import com.pilot.server.ide.debug.DebugModels.AiDebugSnapshot;
import com.pilot.server.ide.debug.DebugModels.AttachRequest;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.ConsoleEntry;
import com.pilot.server.ide.debug.DebugModels.DebugEvent;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

/** 真实 Node.js V8 Inspector (CDP) 端到端集成测试（无 Mock：真启动 node --inspect-brk、条件/日志断点、变量展开、求值、单步与 AI 快照）。 */
class NodeInspectorDebugAdapterIntegrationTest {
    private static final String REL_SCRIPT = "src/calc.mjs";
    private static final String SAMPLE_MJS = """
        function compute(n) {
          const doubled = n * 2;
          return doubled;
        }

        function run() {
          const order = { user: { name: 'bob' }, items: ['x', 'y'] };
          let total = 0;
          for (let i = 0; i < 5; i++) {
            const part = compute(i); // LOG_LINE
            total += part; // COND_LINE
            console.log('node-step', i, total); // STEP_LINE
          }
          console.log('node-done', total, order.user.name); // DONE_LINE
          return total;
        }

        run();
        """;

    @TempDir
    Path workspace;

    @Test
    void launchNodeScriptHitBreakpointInspectVariablesEvaluateStepAndAiSnapshot() throws Exception {
        ScriptSample sample = writeSample(workspace);
        Map<String,
            List<BreakpointSpec>> initialBps = Map.of(REL_SCRIPT,
                List.of(new BreakpointSpec(sample.logLine, null, "node-log i={i}, total={total}", true),
                    new BreakpointSpec(sample.condLine, "i === 3", null, true),
                    new BreakpointSpec(sample.doneLine, null, null, true)));
        LaunchRequest req =
            new LaunchRequest("node", null, null, REL_SCRIPT, null, null, null, null, false, initialBps, 10_000);
        BlockingQueue<DebugEvent> queue = new LinkedBlockingQueue<>();

        NodeInspectorDebugAdapter adapter = NodeInspectorDebugAdapter.launch("node-e2e", workspace, workspace,
            sample.scriptFile, req, Map.of(sample.scriptFile, REL_SCRIPT));
        adapter.addEventListener(queue::offer);
        Process child = adapter.launchedProcess;
        try {
            DebugEvent firstPause = waitForEvent(queue, "paused", 15);
            assertNotNull(firstPause.location());
            assertEquals(sample.condLine, firstPause.location().line());
            assertEquals(REL_SCRIPT, firstPause.location().sourcePath());
            assertTrue(firstPause.location().inProject());

            List<StackFrameInfo> frames = adapter.frames(null);
            assertFalse(frames.isEmpty());
            StackFrameInfo top = frames.get(0);
            assertEquals("run", top.name());
            assertEquals(sample.condLine, top.line());
            assertTrue(top.inProject());

            assertNodeVariablesAndEval(adapter, top.frameId());
            assertNodeAiSnapshot(workspace, adapter, top.frameId(), sample.condLine);

            adapter.stepOver();
            DebugEvent stepped = waitForEvent(queue, "paused", 10);
            assertEquals(sample.stepLine, stepped.location().line());

            adapter.resume();
            DebugEvent donePause = waitForEvent(queue, "paused", 10);
            assertEquals(sample.doneLine, donePause.location().line());
            EvaluateResult finalTotal = adapter.evaluate(null, "total");
            assertTrue(finalTotal.ok());
            assertEquals("20", finalTotal.value());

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

    private static void assertNodeVariablesAndEval(DebugAdapter adapter, String frameId) {
        List<VariableInfo> locals = adapter.variables(frameId, null);
        assertEquals("3", findVar(locals, "i").value());
        assertEquals("6", findVar(locals, "total").value());
        VariableInfo orderVar = findVar(locals, "order");
        assertTrue(orderVar.expandable());
        assertNotNull(orderVar.variablesReference());

        List<VariableInfo> orderProps = adapter.variables(frameId, orderVar.variablesReference());
        VariableInfo userProp = findVar(orderProps, "user");
        assertTrue(userProp.expandable());
        List<VariableInfo> userProps = adapter.variables(frameId, userProp.variablesReference());
        assertEquals("\"bob\"", findVar(userProps, "name").value());

        EvaluateResult exprOk = adapter.evaluate(frameId, "order.user.name + ':' + (i * 10)");
        assertTrue(exprOk.ok(), "exprOk=" + exprOk);
        assertEquals("\"bob:30\"", exprOk.value());

        EvaluateResult exprErr = adapter.evaluate(frameId, "nonExistentVar.foo");
        assertFalse(exprErr.ok());
        assertNotNull(exprErr.error());

        List<String> logpoints = adapter.recentOutput(50).stream().filter(e -> "logpoint".equals(e.stream()))
            .map(ConsoleEntry::text).toList();
        assertTrue(logpoints.contains("node-log i=0, total=0"), "logpoints=" + logpoints);
        assertTrue(logpoints.contains("node-log i=3, total=6"), "logpoints=" + logpoints);
    }

    private static void assertNodeAiSnapshot(Path workspace, DebugAdapter adapter, String frameId, int condLine) {
        AiDebugSnapshot snap = DebugSessionManager.buildAiSnapshot(workspace, adapter, frameId);
        assertEquals("node", snap.runtime());
        assertTrue(snap.sourceContext().stream().anyMatch(l -> l.line() == condLine && l.current()));
        assertTrue(snap.prompt().contains(">>> "));
        assertTrue(snap.prompt().contains(REL_SCRIPT + ":" + condLine));
        assertTrue(snap.prompt().contains("`total`"));
    }

    @Test
    void attachToExternalNodeInspector() throws Exception {
        ScriptSample sample = writeSample(workspace);
        int port = DebugAdapter.allocateFreePort();
        String nodeBin = HostOs.isWindows() ? "node.exe" : "node";
        Process external = new ProcessBuilder(nodeBin, "--inspect-brk=127.0.0.1:" + port,
            DebugAdapter.canonicalPath(sample.scriptFile).toString()).directory(workspace.toFile()).start();
        NodeInspectorDebugAdapter adapter = null;
        try {
            AttachRequest req = new AttachRequest("node", "127.0.0.1", port, 10_000,
                Map.of(REL_SCRIPT, List.of(new BreakpointSpec(sample.doneLine, null, null, true))));
            BlockingQueue<DebugEvent> queue = new LinkedBlockingQueue<>();
            adapter =
                NodeInspectorDebugAdapter.attach("node-attach", workspace, req, Map.of(sample.scriptFile, REL_SCRIPT));
            adapter.addEventListener(queue::offer);

            DebugEvent hit = waitForEvent(queue, "paused", 15);
            assertEquals(sample.doneLine, hit.location().line());
            EvaluateResult res = adapter.evaluate(null, "total");
            assertTrue(res.ok());
            assertEquals("20", res.value());

            adapter.resume();
            DebugEvent terminated = waitForEvent(queue, "terminated", 10);
            assertEquals("terminated", terminated.type());
            assertEquals(DebugSessionState.TERMINATED, adapter.state());
            assertTrue(external.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, external.exitValue());
        } finally {
            if (adapter != null) {
                adapter.close();
            }
            DebugAdapter.destroyProcessTree(external);
        }
    }

    @Test
    void crossPlatformUrlRegexAndFileUrlMapping() throws Exception {
        String winRegex = DebugAdapter.buildJsUrlRegexFor("file:///C:/Users/Alice%20Smith/app%20(1).mjs",
            "C:\\Users\\Alice Smith\\app (1).mjs");
        assertFalse(winRegex.contains("\\Q"), "JS RegExp 不支持 \\Q...\\E: " + winRegex);
        Pattern winPat = Pattern.compile(winRegex);
        assertTrue(winPat.matcher("file:///C:/Users/Alice%20Smith/app%20(1).mjs").matches());
        assertTrue(winPat.matcher("file:///c:/Users/Alice%20Smith/app%20(1).mjs").matches());
        assertTrue(winPat.matcher("C:\\Users\\Alice Smith\\app (1).mjs").matches());
        assertTrue(winPat.matcher("c:/Users/Alice Smith/app (1).mjs").matches());
        assertFalse(winPat.matcher("C:\\Users\\Alice Smith\\app (1)x.mjs").matches());

        Path spaced = workspace.resolve("dir with space/demo (1).mjs");
        Files.createDirectories(spaced.getParent());
        Files.writeString(spaced, "export const x = 1;\n", StandardCharsets.UTF_8);
        String url = DebugAdapter.toFileUrl(spaced);
        assertTrue(url.startsWith("file:///"));
        assertTrue(url.contains("%20"));
        assertEquals(DebugAdapter.canonicalPath(spaced), DebugAdapter.fromFileUrl(url));
        assertTrue(
            Pattern.compile(DebugAdapter.buildJsUrlRegex(DebugAdapter.canonicalPath(spaced))).matcher(url).matches());
    }

    private static ScriptSample writeSample(Path workspace) throws IOException {
        Path file = workspace.resolve(REL_SCRIPT);
        Files.createDirectories(file.getParent());
        Files.writeString(file, SAMPLE_MJS, StandardCharsets.UTF_8);
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        return new ScriptSample(file, findLine(lines, "LOG_LINE"), findLine(lines, "COND_LINE"),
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
        throw new AssertionError("等待 Node 调试事件超时: " + type);
    }

    private static VariableInfo findVar(List<VariableInfo> vars, String name) {
        return vars.stream().filter(v -> name.equals(v.name())).findFirst()
            .orElseThrow(() -> new AssertionError("未找到变量 " + name + "，实际列表=" + vars));
    }

    private record ScriptSample(Path scriptFile, int logLine, int condLine, int stepLine, int doneLine) {
    }
}
