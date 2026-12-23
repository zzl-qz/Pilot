package com.pilot.server.ide.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.ide.debug.DapProtocolMapper.ExceptionFilters;
import com.pilot.server.ide.debug.DapProtocolMapper.PreparedBreakpoints;
import com.pilot.server.ide.debug.DebugAdapter.AdapterTarget;
import com.pilot.server.ide.debug.DebugAdapter.ProcessContext;
import com.pilot.server.ide.debug.DebugModels.AiDebugSnapshot;
import com.pilot.server.ide.debug.DebugModels.AttachRequest;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.BreakpointsRequest;
import com.pilot.server.ide.debug.DebugModels.DebugMode;
import com.pilot.server.ide.debug.DebugModels.DebugRuntime;
import com.pilot.server.ide.debug.DebugModels.DebugSessionDetail;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.DebugSessionSummary;
import com.pilot.server.ide.debug.DebugModels.DebugThread;
import com.pilot.server.ide.debug.DebugModels.EvaluateRequest;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.ExceptionBreakpointState;
import com.pilot.server.ide.debug.DebugModels.LaunchDebugRequest;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.DebugModels.SetVariableRequest;
import com.pilot.server.ide.debug.DebugModels.SetVariableResult;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;
import com.pilot.server.ide.debug.JavaJdiSupport.SourceMeta;
import com.pilot.server.ide.debug.NodeCdpSupport.CachedFrame;
import com.pilot.server.ide.debug.StdioDapDebugAdapter.DapInitConfig;

import tools.jackson.databind.JsonNode;

/**
 * 跨平台无回环依赖的调试协作者单元测试：覆盖路径规范化、DAP 协议映射与管道生命周期、会话管理/SSE/控制器校验与 JDI/CDP 辅助。
 */
class DebugCollaboratorsTest {

    @TempDir
    Path workspace;

    @TempDir
    Path outsideWorkspace;

    @Test
    void debugPathSupportHandlesCrossPlatformUrlsAndRelativePaths() throws Exception {
        Path nested = workspace.resolve("sub dir/app (1).mjs");
        Files.createDirectories(nested.getParent());
        Files.writeString(nested, "export const v = 1;\n", StandardCharsets.UTF_8);

        assertEquals("sub dir/app (1).mjs", DebugPathSupport.toRelativePath(workspace, nested));
        assertNull(DebugPathSupport.toRelativePath(workspace, outsideWorkspace.resolve("escape.mjs")));
        assertNull(DebugPathSupport.fromFileUrl("node:internal/modules/cjs/loader"));
        assertNull(DebugPathSupport.fromFileUrl("https://example.com/app.js"));

        String url = DebugPathSupport.toFileUrl(nested);
        assertTrue(url.startsWith("file:///"));
        assertEquals(DebugPathSupport.canonicalPath(nested), DebugPathSupport.fromFileUrl(url));

        String winRegex = DebugPathSupport.buildJsUrlRegexFor("file:///D:/Work/my%20app.js", "D:\\Work\\my app.js");
        assertTrue(Pattern.compile(winRegex).matcher("d:/Work/my app.js").matches());
        assertTrue(Pattern.compile(winRegex).matcher("file:///D:/Work/my%20app.js").matches());
        assertFalse(Pattern.compile(winRegex).matcher("D:\\Work\\my app.jsx").matches());
    }

    @Test
    void dapProtocolMapperAndStdioAdapterLifecycleOverPipedStreams() throws Exception {
        Path pyFile = workspace.resolve("main.py");
        Files.writeString(pyFile, "counter = 10\nprint(counter)\n", StandardCharsets.UTF_8);

        ExceptionFilters filters = DapProtocolMapper.detectExceptionFilters(
            Jsons.readTree("{\"exceptionBreakpointFilters\":[{\"filter\":\"raised\"},{\"filter\":\"unhandled\"}]}"),
            "caught", "uncaught");
        assertEquals("raised", filters.getCaughtFilterId());
        assertEquals("unhandled", filters.getUncaughtFilterId());

        PreparedBreakpoints prepared = DapProtocolMapper.prepareBreakpoints("main.py",
            List.of(new BreakpointSpec(0), new BreakpointSpec(2, "counter > 0", null, true),
                new BreakpointSpec(3, null, null, false)));
        assertEquals(1, prepared.getEnabledSpecs().size());
        assertEquals(2, prepared.getDisabledResults().size());

        PipedOutputStream clientWrite = new PipedOutputStream();
        PipedInputStream serverRead = new PipedInputStream(clientWrite, 16_384);
        PipedOutputStream serverWrite = new PipedOutputStream();
        PipedInputStream clientRead = new PipedInputStream(serverWrite, 16_384);

        List<String> commands = new CopyOnWriteArrayList<>();
        Map<String, String> vars = new ConcurrentHashMap<>(Map.of("counter", "41"));
        Thread server = startMockDapServer(serverRead, serverWrite, pyFile, commands, vars);

        AdapterTarget meta =
            new AdapterTarget("dap-unit", DebugRuntime.DAP, DebugMode.LAUNCH, workspace, "Unit DAP", "stdio");
        DapInitConfig cfg = new DapInitConfig(Map.of("program", pyFile.toString()),
            Map.of("main.py", List.of(new BreakpointSpec(2))), Map.of(pyFile, "main.py"),
            new ExceptionBreakpointState(false, true), 5_000);

        StdioDapDebugAdapter adapter =
            StdioDapDebugAdapter.connectStreams(meta, ProcessContext.detached("dap-unit"), clientRead, clientWrite, cfg);
        try {
            waitUntilPaused(adapter);
            assertTrue(commands.containsAll(
                List.of("initialize", "launch", "setBreakpoints", "setExceptionBreakpoints", "configurationDone")));
            List<StackFrameInfo> frames = adapter.frames(null);
            assertEquals(1, frames.size());
            assertEquals("main.py", frames.get(0).sourcePath());
            assertTrue(frames.get(0).inProject());

            List<VariableInfo> locals = adapter.variables(frames.get(0).frameId(), null);
            assertEquals("41", locals.get(0).value());

            SetVariableResult updated = adapter.setVariable(frames.get(0).frameId(), "Locals", "counter", "99");
            assertTrue(updated.ok());
            assertEquals("99", updated.value());

            EvaluateResult eval = adapter.evaluate(frames.get(0).frameId(), "counter");
            assertTrue(eval.ok());
            assertEquals("99", eval.value());

            adapter.disconnect();
            assertEquals(DebugSessionState.TERMINATED, adapter.state());
        } finally {
            adapter.close();
            server.interrupt();
        }
    }

    @Test
    void debugSessionManagerControllerAndLauncherValidation() throws Exception {
        Path src = workspace.resolve("demo.js");
        Files.writeString(src, "const a = 1;\nconst b = a + 1;\nconsole.log(b);\n", StandardCharsets.UTF_8);

        try (SessionService sessions = new SessionService()) {
            DebugSessionManager manager = new DebugSessionManager();
            try {
                assertThrows(IllegalArgumentException.class, () -> new DebugController(null, manager));
                assertThrows(IllegalArgumentException.class, () -> new DebugController(sessions, null));

                DebugController controller = new DebugController(sessions, manager);
                String sessionId = sessions.createSession("dbg", workspace.toString()).id();

                StubDebugAdapter stub = new StubDebugAdapter("dbg-stub1", workspace);
                DebugSessionSummary summary = manager.registerAdapter(sessionId, workspace, stub);
                assertEquals("dbg-stub1", summary.debugId());
                assertEquals(1, controller.listSessions(sessionId).size());

                DebugSessionDetail detail = controller.detail(sessionId, "dbg-stub1");
                assertEquals("paused", detail.summary().state());
                assertNotNull(controller.events(sessionId, "dbg-stub1").getBody());

                List<BreakpointResult> bps = controller.breakpoints(sessionId, "dbg-stub1",
                    new BreakpointsRequest("demo.js", List.of(new BreakpointSpec(2))));
                assertEquals(1, bps.size());
                assertThrows(WorkspaceViolationException.class, () -> controller.breakpoints(sessionId, "dbg-stub1",
                    new BreakpointsRequest("../escape.js", List.of(new BreakpointSpec(1)))));

                AiDebugSnapshot snap = controller.aiSnapshot(sessionId, "dbg-stub1", null);
                assertTrue(snap.prompt().contains("demo.js:2"));
                assertTrue(snap.prompt().contains("`b`"));

                assertTrue(controller.evaluate(sessionId, "dbg-stub1", new EvaluateRequest("f0", "b")).ok());
                assertTrue(
                    controller.setVariable(sessionId, "dbg-stub1", new SetVariableRequest("f0", "local", "b", "7")).ok());
                assertTrue(controller
                    .exceptionBreakpoints(sessionId, "dbg-stub1", new ExceptionBreakpointState(true, false)).caught());

                ResponseStatusException forbidden = assertThrows(ResponseStatusException.class,
                    () -> controller.launchDirectAtomic(new LaunchDebugRequest("node", "node -e 1",
                        outsideWorkspace.toString(), null, null, null, false, false)));
                assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());

                assertThrows(IllegalArgumentException.class, () -> manager.attach(sessionId, workspace,
                    new AttachRequest("dap", "127.0.0.1", 9229, 2000, null)));
                assertThrows(IllegalArgumentException.class, () -> manager.launch(sessionId, workspace,
                    new LaunchRequest("node", null, null, "missing.mjs", null, null, null, null, false, null, 2000)));

                controller.terminate(sessionId, "dbg-stub1");
                assertEquals(DebugSessionState.TERMINATED, stub.state());
                assertThrows(IllegalStateException.class, () -> controller.aiSnapshot(sessionId, "dbg-stub1", null));
            } finally {
                manager.shutdownAll();
            }
        }
    }

    @Test
    void jdiAndNodeSupportHelpersValidateMetadataAndPayloads() throws Exception {
        Path javaFile = workspace.resolve("src/main/java/com/acme/Demo.java");
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, "package com.acme;\nclass Demo {}\n", StandardCharsets.UTF_8);

        SourceMeta meta = JavaJdiSupport.parseJavaSourceMeta(javaFile);
        assertEquals("com.acme.Demo", meta.getFqn());
        assertEquals("com.acme.", meta.getPkgPrefix());
        assertEquals("Demo.java", meta.getFileName());
        assertThrows(IllegalArgumentException.class, () -> JavaJdiSupport.toJdiValue(null, "int", "null"));

        assertTrue(NodeCdpSupport.isSafeJsIdentifier("_count$1"));
        assertFalse(NodeCdpSupport.isSafeJsIdentifier("1bad;exit()"));

        Path script = workspace.resolve("app.mjs");
        Files.writeString(script, "console.log(1);\n", StandardCharsets.UTF_8);
        String scriptUrl = DebugPathSupport.toFileUrl(script);
        JsonNode framesJson = Jsons.readTree("""
            [{"callFrameId":"cf-1","functionName":"run","url":"","location":{"scriptId":"s1","lineNumber":4},
              "scopeChain":[{"type":"local","object":{"objectId":"scope-1"}}],
              "this":{"type":"object","className":"App","description":"App","objectId":"this-1"}}]
            """);
        List<CachedFrame> frames = NodeCdpSupport.parseCallFrames(framesJson, workspace, Map.of("s1", scriptUrl));
        assertEquals(1, frames.size());
        assertEquals("app.mjs", frames.get(0).getInfo().sourcePath());
        assertEquals(5, frames.get(0).getInfo().line());
        assertEquals(List.of("scope-1"), frames.get(0).getScopeObjectIds());
    }

    private static Thread startMockDapServer(PipedInputStream in, PipedOutputStream out, Path sourceFile,
        List<String> commands, Map<String, String> vars) {
        return Thread.ofPlatform().daemon(true).name("unit-mock-dap").start(() -> {
            AtomicInteger seq = new AtomicInteger();
            try {
                while (true) {
                    byte[] raw = DapStdioTransport.readFrame(in);
                    if (raw == null) {
                        break;
                    }
                    JsonNode req = Jsons.readTree(new String(raw, StandardCharsets.UTF_8));
                    String cmd = req.path("command").asString("");
                    commands.add(cmd);
                    replyDap(cmd, req, out, seq, sourceFile, vars);
                }
            } catch (IOException ignored) {
                // 管道关闭表示测试收尾
            }
        });
    }

    private static void replyDap(String cmd, JsonNode req, OutputStream out, AtomicInteger seq, Path sourceFile,
        Map<String, String> vars) throws IOException {
        JsonNode args = req.path("arguments");
        switch (cmd) {
            case "initialize" -> {
                writeDap(out, dapResp(seq, req, Map.of("supportsConfigurationDoneRequest", true, "supportsSetVariable",
                    true, "exceptionBreakpointFilters", List.of(Map.of("filter", "raised"), Map.of("filter", "uncaught")))));
                writeDap(out, Map.of("seq", seq.incrementAndGet(), "type", "event", "event", "initialized", "body",
                    Map.of()));
            }
            case "setBreakpoints" -> {
                List<Map<String, Object>> bps = new ArrayList<>();
                args.path("breakpoints").forEach(
                    b -> bps.add(Map.of("id", bps.size() + 1, "line", b.path("line").asInt(1), "verified", true)));
                writeDap(out, dapResp(seq, req, Map.of("breakpoints", bps)));
            }
            case "configurationDone" -> {
                writeDap(out, dapResp(seq, req, Map.of()));
                writeDap(out, Map.of("seq", seq.incrementAndGet(), "type", "event", "event", "stopped", "body",
                    Map.of("reason", "breakpoint", "threadId", 1)));
            }
            case "stackTrace" -> writeDap(out, dapResp(seq, req, Map.of("stackFrames", List.of(Map.of("id", 7, "name",
                "run", "line", 2, "source", Map.of("name", "main.py", "path", sourceFile.toString()))))));
            case "scopes" -> writeDap(out, dapResp(seq, req,
                Map.of("scopes", List.of(Map.of("name", "Locals", "variablesReference", 50, "expensive", false)))));
            case "variables" -> {
                List<Map<String, Object>> list = new ArrayList<>();
                vars.forEach((k, v) -> list.add(Map.of("name", k, "value", v, "type", "int", "variablesReference", 0)));
                writeDap(out, dapResp(seq, req, Map.of("variables", list)));
            }
            case "setVariable" -> {
                String name = args.path("name").asString("");
                String val = args.path("value").asString("");
                vars.put(name, val);
                writeDap(out, dapResp(seq, req, Map.of("value", val, "type", "int")));
            }
            case "evaluate" -> writeDap(out, dapResp(seq, req, Map.of("result",
                vars.getOrDefault(args.path("expression").asString(""), "0"), "type", "int", "variablesReference", 0)));
            default -> writeDap(out, dapResp(seq, req, Map.of()));
        }
    }

    private static Map<String, Object> dapResp(AtomicInteger seq, JsonNode req, Map<String, Object> body) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("seq", seq.incrementAndGet());
        map.put("type", "response");
        map.put("request_seq", req.path("seq").asInt(0));
        map.put("command", req.path("command").asString(""));
        map.put("success", true);
        map.put("body", body);
        return map;
    }

    private static void writeDap(OutputStream out, Map<String, Object> msg) throws IOException {
        byte[] body = Jsons.toJson(msg).getBytes(StandardCharsets.UTF_8);
        out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static void waitUntilPaused(DebugAdapter adapter) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            if (adapter.state() == DebugSessionState.PAUSED) {
                return;
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("等待 DAP 适配器进入 paused 超时");
    }

    private static class StubDebugAdapter extends DebugAdapter {

        private final Map<String, List<BreakpointResult>> bps = new ConcurrentHashMap<>();

        StubDebugAdapter(String debugId, Path workspaceRoot) {
            super(new AdapterTarget(debugId, DebugRuntime.NODE, DebugMode.LAUNCH, workspaceRoot, "stub", "local"),
                ProcessContext.detached(debugId));
            this.state = DebugSessionState.PAUSED;
            this.lastPauseReason = "breakpoint";
            this.currentLocation = new StackFrameInfo("f0", "main", "", "demo.js", 2, true);
            appendOutput("stdout", "ready");
        }

        @Override
        public String currentThreadId() {
            return "t1";
        }

        @Override
        public List<BreakpointResult> setBreakpoints(Path resolvedFile, String relativePath, List<BreakpointSpec> specs) {
            List<BreakpointResult> res = specs == null ? List.of()
                : specs.stream().map(s -> new BreakpointResult("bp-" + s.line(), relativePath, s.line(), true, null))
                    .toList();
            bps.put(relativePath, res);
            return res;
        }

        @Override
        public Map<String, List<BreakpointResult>> allBreakpoints() {
            return Map.copyOf(bps);
        }

        @Override
        public void resume() {
            state = DebugSessionState.RUNNING;
        }

        @Override
        protected void doStep(StepKind kind) {
            state = DebugSessionState.PAUSED;
        }

        @Override
        public void pause() {
            state = DebugSessionState.PAUSED;
        }

        @Override
        protected void doShutdown(boolean terminateTarget) {
            transitionTerminated(terminateTarget ? "terminated" : "disconnected");
        }

        @Override
        public List<DebugThread> threads() {
            return List.of(new DebugThread("t1", "main", state.wire(), state == DebugSessionState.PAUSED, true));
        }

        @Override
        public List<StackFrameInfo> frames(String threadId) {
            return currentLocation == null ? List.of() : List.of(currentLocation);
        }

        @Override
        public List<VariableInfo> variables(String frameId, String variablesReference) {
            return List.of(new VariableInfo("b", "2", "number", null, false));
        }

        @Override
        public SetVariableResult setVariable(String frameId, String scope, String name, String value) {
            return SetVariableResult.success(name, value, "number");
        }

        @Override
        public EvaluateResult evaluate(String frameId, String expression) {
            return EvaluateResult.success("2", "number", null, false);
        }
    }
}
