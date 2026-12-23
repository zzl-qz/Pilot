package com.pilot.server.ide.debug;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.core.session.SessionService;
import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.WindowsJdkLoopbackSensitive;
import com.pilot.server.ide.debug.DebugAdapter.AdapterTarget;
import com.pilot.server.ide.debug.DebugAdapter.ProcessContext;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.DebugEvent;
import com.pilot.server.ide.debug.DebugModels.DebugMode;
import com.pilot.server.ide.debug.DebugModels.DebugRuntime;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.ExceptionBreakpointState;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.DebugModels.SetVariableResult;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;
import com.pilot.server.ide.debug.StdioDapDebugAdapter.DapInitConfig;
import com.pilot.server.security.LocalControlTestConfig;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Wave 2 Track 2D 调试深度补强测试：Stdio DAP、异常断点、运行时修改变量 setVariable 与服务端原子 Launch+Attach 清理。 */
@Slf4j
@SpringBootTest(properties = "pilot.store=memory")
@AutoConfigureMockMvc
@Import(LocalControlTestConfig.class)
@WindowsJdkLoopbackSensitive
class DebugProtocolEnhancementsTest {
    private static final String MOCK_DAP_MJS =
        """
            import fs from 'node:fs';
            const pidFile = process.argv[2];
            if (pidFile) fs.writeFileSync(pidFile, String(process.pid), 'utf8');
            let seq = 1;
            let buf = Buffer.alloc(0);
            const vars = { count: { value: '10', type: 'int' } };
            function send(obj) {
              const payload = Buffer.from(JSON.stringify(obj), 'utf8');
              process.stdout.write(`Content-Length: ${payload.length}\\r\\n\\r\\n`);
              process.stdout.write(payload);
            }
            function reply(req, body = {}, success = true, message) {
              send({ seq: seq++, type: 'response', request_seq: req.seq, command: req.command, success, message, body });
            }
            function onMessage(msg) {
              if (msg.type !== 'request') return;
              switch (msg.command) {
                case 'initialize':
                  reply(msg, { supportsConfigurationDoneRequest: true, supportsSetVariable: true });
                  send({ seq: seq++, type: 'event', event: 'initialized', body: {} });
                  break;
                case 'launch':
                  reply(msg, {});
                  break;
                case 'setBreakpoints': {
                  const bps = (msg.arguments?.breakpoints || []).map((b, i) => ({ id: i + 1, line: b.line, verified: true }));
                  reply(msg, { breakpoints: bps });
                  break;
                }
                case 'setExceptionBreakpoints':
                  reply(msg, {});
                  break;
                case 'configurationDone':
                  reply(msg, {});
                  send({ seq: seq++, type: 'event', event: 'stopped', body: { reason: 'breakpoint', threadId: 1 } });
                  break;
                case 'threads':
                  reply(msg, { threads: [{ id: 1, name: 'main' }] });
                  break;
                case 'stackTrace':
                  reply(msg, { stackFrames: [{ id: 10, name: 'main', line: 5, source: { name: 'app.py', path: 'app.py' } }] });
                  break;
                case 'scopes':
                  reply(msg, { scopes: [{ name: 'Locals', variablesReference: 100, expensive: false }] });
                  break;
                case 'variables':
                  reply(msg, { variables: Object.entries(vars).map(([name, v]) => ({ name, value: v.value, type: v.type, variablesReference: 0 })) });
                  break;
                case 'setVariable': {
                  const name = msg.arguments?.name;
                  const value = String(msg.arguments?.value ?? '');
                  if (!vars[name]) { reply(msg, {}, false, 'unknown variable'); break; }
                  vars[name].value = value;
                  reply(msg, { value, type: vars[name].type });
                  break;
                }
                case 'continue':
                  reply(msg, { allThreadsContinued: true });
                  break;
                case 'disconnect':
                  reply(msg, {});
                  break;
                default:
                  reply(msg, {});
              }
            }
            process.stdin.on('data', (chunk) => {
              buf = Buffer.concat([buf, chunk]);
              while (true) {
                const sep = buf.indexOf('\\r\\n\\r\\n');
                if (sep === -1) return;
                const head = buf.subarray(0, sep).toString('ascii');
                const m = /Content-Length:\\s*(\\d+)/i.exec(head);
                if (!m) return;
                const len = Number(m[1]);
                if (buf.length < sep + 4 + len) return;
                const body = buf.subarray(sep + 4, sep + 4 + len).toString('utf8');
                buf = buf.subarray(sep + 4 + len);
                onMessage(JSON.parse(body));
              }
            });
            setInterval(() => {}, 60000);
            """;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private SessionService sessionService;

    @TempDir
    Path workspace;

    @TempDir
    Path unregisteredWorkspace;

    @Test
    void stdioDapAdapterFullProtocolLifecycleOverPipedStreams() throws Exception {
        Path appFile = workspace.resolve("main.py");
        Files.writeString(appFile, "x = 1\ny = 2\n", StandardCharsets.UTF_8);

        PipedOutputStream clientWrite = new PipedOutputStream();
        PipedInputStream serverRead = new PipedInputStream(clientWrite, 16_384);
        PipedOutputStream serverWrite = new PipedOutputStream();
        PipedInputStream clientRead = new PipedInputStream(serverWrite, 16_384);

        List<String> receivedCommands = new CopyOnWriteArrayList<>();
        List<String> lastExceptionFilters = new CopyOnWriteArrayList<>();
        Map<String, String> vars = new ConcurrentHashMap<>(Map.of("counter", "41"));

        Thread mockServer =
            startInProcessDapServer(serverRead, serverWrite, appFile, receivedCommands, lastExceptionFilters, vars);

        AdapterTarget meta =
            new AdapterTarget("dap-pipe", DebugRuntime.DAP, DebugMode.LAUNCH, workspace, "Mock DAP", "stdio");
        DapInitConfig cfg =
            new DapInitConfig(Map.of("program", appFile.toString()), Map.of("main.py", List.of(new BreakpointSpec(2))),
                Map.of(appFile, "main.py"), new ExceptionBreakpointState(false, true), 5_000);
        BlockingQueue<DebugEvent> events = new LinkedBlockingQueue<>();

        StdioDapDebugAdapter adapter = StdioDapDebugAdapter.connectStreams(meta, ProcessContext.detached("dap-pipe"),
            clientRead, clientWrite, cfg);
        adapter.addEventListener(events::offer);
        try {
            waitUntilPausedState(adapter, 5_000L);
            assertEquals("breakpoint", adapter.lastPauseReason());
            assertTrue(receivedCommands.containsAll(
                List.of("initialize", "launch", "setBreakpoints", "setExceptionBreakpoints", "configurationDone")));
            assertEquals(List.of("uncaught"), List.copyOf(lastExceptionFilters));

            List<BreakpointResult> bps = adapter.setBreakpoints(appFile, "main.py", List.of(new BreakpointSpec(1)));
            assertEquals(1, bps.size());
            assertTrue(bps.get(0).verified());

            List<StackFrameInfo> frames = adapter.frames(null);
            assertEquals(1, frames.size());
            assertEquals("main.py", frames.get(0).sourcePath());
            assertTrue(frames.get(0).inProject());

            List<VariableInfo> locals = adapter.variables(frames.get(0).frameId(), null);
            assertEquals("41", locals.get(0).value());

            SetVariableResult updated = adapter.setVariable(frames.get(0).frameId(), "Locals", "counter", "99");
            assertTrue(updated.ok());
            assertEquals("99", updated.value());
            assertEquals("99", adapter.variables(frames.get(0).frameId(), null).get(0).value());

            EvaluateResult eval = adapter.evaluate(frames.get(0).frameId(), "counter");
            assertTrue(eval.ok());
            assertEquals("99", eval.value());

            ExceptionBreakpointState exc = adapter.setExceptionBreakpoints(true, true);
            assertTrue(exc.caught() && exc.uncaught());
            assertEquals(List.of("raised", "uncaught"), List.copyOf(lastExceptionFilters));

            adapter.resume();
            assertEquals(DebugSessionState.RUNNING, adapter.state());
            assertTrue(receivedCommands.contains("continue"));

            adapter.disconnect();
            assertEquals(DebugSessionState.TERMINATED, adapter.state());
            assertTrue(receivedCommands.contains("disconnect"));
        } finally {
            adapter.close();
            mockServer.interrupt();
        }
    }

    @Test
    void javaJdiExceptionBreakpointsAndSetVariableEndToEnd() throws Exception {
        String rel = "src/main/java/com/demo/MutateSample.java";
        Path src = workspace.resolve(rel);
        Files.createDirectories(src.getParent());
        Files.writeString(src, """
            package com.demo;
            public class MutateSample {
                int score = 5;
                void run() {
                    int count = 10;
                    String label = "init";
                    int before = count + score; // BP_MUTATE
                    try {
                        throw new IllegalStateException("demo-boom-" + count + "-" + label + "-" + score);
                    } catch (IllegalStateException ex) {
                        System.out.println("CAUGHT:" + ex.getMessage() + ":before=" + before);
                    }
                }
                public static void main(String[] args) {
                    new MutateSample().run();
                }
            }
            """, StandardCharsets.UTF_8);
        Path classes = workspace.resolve("classes");
        Files.createDirectories(classes);
        String javac =
            Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "javac.exe" : "javac").toString();
        Process compile =
            new ProcessBuilder(javac, "-g", "-d", classes.toString(), src.toString()).redirectErrorStream(true).start();
        String compileOut = new String(compile.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(compile.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, compile.exitValue(), compileOut);

        int bpLine = findLine(src, "BP_MUTATE");
        LaunchRequest req = new LaunchRequest("java", "com.demo.MutateSample", classes.toString(), null, null, null,
            null, null, false, Map.of(rel, List.of(new BreakpointSpec(bpLine))), 10_000);
        BlockingQueue<DebugEvent> queue = new LinkedBlockingQueue<>();
        JavaJdiDebugAdapter adapter =
            JavaJdiDebugAdapter.launch("jdi-enh", workspace, workspace, classes.toString(), req, Map.of(src, rel));
        adapter.addEventListener(queue::offer);
        try {
            DebugEvent bpEvent = waitForEvent(queue, "paused", 15);
            assertEquals("breakpoint", bpEvent.reason());
            String frameId = adapter.frames(bpEvent.threadId()).get(0).frameId();

            SetVariableResult rInt = adapter.setVariable(frameId, "local", "count", "77");
            assertTrue(rInt.ok(), () -> "rInt=" + rInt);
            assertEquals("77", rInt.value());

            SetVariableResult rStr = adapter.setVariable(frameId, "local", "label", "\"patched\"");
            assertTrue(rStr.ok(), () -> "rStr=" + rStr);
            assertEquals("\"patched\"", rStr.value());

            SetVariableResult rField = adapter.setVariable(frameId, "this", "score", "500");
            assertTrue(rField.ok(), () -> "rField=" + rField);
            assertEquals("500", rField.value());
            assertFalse(adapter.setVariable(frameId, "local", "missingVar", "1").ok());

            assertEquals("77", adapter.evaluate(frameId, "count").value());
            assertEquals("\"patched\"", adapter.evaluate(frameId, "label").value());
            assertEquals("500", adapter.evaluate(frameId, "this.score").value());

            ExceptionBreakpointState excState = adapter.setExceptionBreakpoints(true, true);
            assertTrue(excState.caught() && excState.uncaught());

            adapter.resume();
            DebugEvent excEvent = waitForEvent(queue, "paused", 15);
            assertEquals("exception", excEvent.reason());
            String excDesc = String.valueOf(excEvent.payload().get("exception"));
            assertTrue(excDesc.contains("IllegalStateException"), "desc=" + excDesc);
            assertTrue(excDesc.contains("demo-boom-77-patched-500"), "desc=" + excDesc);

            adapter.resume();
            waitForEvent(queue, "terminated", 15);
            assertTrue(
                adapter.recentOutput(50).stream().anyMatch(e -> e.text().contains("CAUGHT:demo-boom-77-patched-500")));
        } finally {
            adapter.close();
        }
    }

    @Test
    void nodeControllerExceptionBreakpointsSetVariableAndAtomicCleanup() throws Exception {
        sessionService.createSession("debug-node", workspace.toString());
        Path pidFile = workspace.resolve("node-child.pid");
        Path script = workspace.resolve("mut.mjs");
        Files.writeString(script, """
            import fs from 'node:fs';
            fs.writeFileSync('node-child.pid', String(process.pid), 'utf8');
            let counter = 1;
            const marker = counter + 10; // BP_LINE
            setTimeout(() => console.log('done', counter, marker), 60000);
            """, StandardCharsets.UTF_8);
        int bpLine = findLine(script, "BP_LINE");
        String nodeBin = HostOs.isWindows() ? "node.exe" : "node";
        String launchBody = json.writeValueAsString(Map.of("runtime", "node", "workspace", workspace.toString(),
            "command", nodeBin + " --inspect-brk=127.0.0.1:{{DEBUG_PORT}} mut.mjs", "initialBreakpoints",
            List.of(Map.of("path", "mut.mjs", "line", bpLine)), "breakOnCaught", false, "breakOnUncaught", true));

        String launchResp = mvc
            .perform(post("/api/ide/debug/sessions/launch").contentType(MediaType.APPLICATION_JSON).content(launchBody))
            .andExpect(status().isOk()).andExpect(jsonPath("$.runtime").value("node"))
            .andExpect(jsonPath("$.exceptionBreakpoints.uncaught").value(true)).andReturn().getResponse()
            .getContentAsString();
        String debugId = json.readTree(launchResp).get("debugId").asString();
        assertNotNull(debugId);

        try {
            JsonNode detail = waitUntilDirectPaused(debugId);
            assertTrue(detail.path("exceptionBreakpoints").path("uncaught").asBoolean());
            String frameId = detail.path("frames").get(0).path("frameId").asString();

            mvc.perform(put("/api/ide/debug/sessions/{id}/exception-breakpoints", debugId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"caught\":true,\"uncaught\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.caught").value(true))
                .andExpect(jsonPath("$.uncaught").value(true));

            mvc.perform(get("/api/ide/debug/sessions/{id}", debugId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.exceptionBreakpoints.caught").value(true));

            String setOk = json
                .writeValueAsString(Map.of("frameId", frameId, "scope", "local", "name", "counter", "value", "123"));
            mvc.perform(post("/api/ide/debug/sessions/{id}/variables/set", debugId)
                .contentType(MediaType.APPLICATION_JSON).content(setOk)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.value").value("123"));

            String setBad = json
                .writeValueAsString(Map.of("frameId", frameId, "scope", "local", "name", "1bad;exit()", "value", "9"));
            mvc.perform(post("/api/ide/debug/sessions/{id}/variables/set", debugId)
                .contentType(MediaType.APPLICATION_JSON).content(setBad)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false));

            long childPid = Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8).strip());
            assertTrue(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false));

            mvc.perform(post("/api/ide/debug/sessions/{id}/disconnect", debugId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("terminated"));

            assertTrue(waitUntilProcessGone(childPid, 5_000L), "disconnect 必须终止 launchAndAttach 启动的子进程");
        } finally {
            mvc.perform(post("/api/ide/debug/sessions/{id}/terminate", debugId));
        }
    }

    @Test
    void atomicLaunchRealStdioDapProcessAndTerminateOnDisconnect() throws Exception {
        sessionService.createSession("debug-dap", workspace.toString());
        Path dapScript = workspace.resolve("mock-dap.mjs");
        Path pidFile = workspace.resolve("dap-child.pid");
        Files.writeString(dapScript, MOCK_DAP_MJS, StandardCharsets.UTF_8);
        String nodeBin = HostOs.isWindows() ? "node.exe" : "node";

        String launchBody = json.writeValueAsString(Map.of("runtime", "dap", "workspace", workspace.toString(),
            "dapCommand", List.of(nodeBin, dapScript.toString(), pidFile.toString()), "breakOnCaught", true,
            "breakOnUncaught", true));
        String resp = mvc
            .perform(post("/api/ide/debug/sessions/launch").contentType(MediaType.APPLICATION_JSON).content(launchBody))
            .andExpect(status().isOk()).andExpect(jsonPath("$.runtime").value("dap"))
            .andExpect(jsonPath("$.exceptionBreakpoints.caught").value(true)).andReturn().getResponse()
            .getContentAsString();
        String debugId = json.readTree(resp).get("debugId").asString();

        try {
            JsonNode detail = waitUntilDirectPaused(debugId);
            String frameId = detail.path("frames").get(0).path("frameId").asString();

            String setVar = json
                .writeValueAsString(Map.of("frameId", frameId, "scope", "Locals", "name", "count", "value", "2026"));
            mvc.perform(post("/api/ide/debug/sessions/{id}/variables/set", debugId)
                .contentType(MediaType.APPLICATION_JSON).content(setVar)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.value").value("2026"));

            long dapPid = Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8).strip());
            assertTrue(ProcessHandle.of(dapPid).map(ProcessHandle::isAlive).orElse(false));

            mvc.perform(post("/api/ide/debug/sessions/{id}/disconnect", debugId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("terminated"));

            assertTrue(waitUntilProcessGone(dapPid, 5_000L), "DAP disconnect 必须清理子进程，不能残留孤儿进程");
        } finally {
            mvc.perform(post("/api/ide/debug/sessions/{id}/terminate", debugId));
        }
    }

    @Test
    void rejectsDirectLaunchForUnregisteredWorkspace() throws Exception {
        String launchBody = json.writeValueAsString(
            Map.of("runtime", "node", "workspace", unregisteredWorkspace.toString(), "command", "node -e 1"));
        mvc.perform(post("/api/ide/debug/sessions/launch").contentType(MediaType.APPLICATION_JSON).content(launchBody))
            .andExpect(status().isForbidden());
    }

    private Thread startInProcessDapServer(PipedInputStream in, PipedOutputStream out, Path sourceFile,
        List<String> commands, List<String> exceptionFilters, Map<String, String> vars) {
        return Thread.ofPlatform().daemon(true).name("test-mock-dap").start(() -> {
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
                    handleMockDapRequest(cmd, req, out, seq, sourceFile, exceptionFilters, vars);
                }
            } catch (IOException e) {
                log.debug("测试 Mock DAP 服务结束: {}", e.getMessage());
            }
        });
    }

    private static void handleMockDapRequest(String cmd, JsonNode req, OutputStream out, AtomicInteger seq,
        Path sourceFile, List<String> exceptionFilters, Map<String, String> vars) throws IOException {
        JsonNode args = req.path("arguments");
        switch (cmd) {
            case "initialize" -> {
                writeDap(out,
                    dapResp(seq, req, true,
                        Map.of("supportsConfigurationDoneRequest", true, "supportsSetVariable", true,
                            "exceptionBreakpointFilters", List.of(Map.of("filter", "raised", "label", "Raised"),
                                Map.of("filter", "uncaught", "label", "Uncaught")))));
                writeDap(out, dapEvent(seq, "initialized", Map.of()));
            }
            case "setBreakpoints" -> {
                List<Map<String, Object>> bps = new ArrayList<>();
                args.path("breakpoints").forEach(
                    b -> bps.add(Map.of("id", bps.size() + 1, "line", b.path("line").asInt(1), "verified", true)));
                writeDap(out, dapResp(seq, req, true, Map.of("breakpoints", bps)));
            }
            case "setExceptionBreakpoints" -> {
                exceptionFilters.clear();
                args.path("filters").forEach(f -> exceptionFilters.add(f.asString("")));
                writeDap(out, dapResp(seq, req, true, Map.of()));
            }
            case "configurationDone" -> {
                writeDap(out, dapResp(seq, req, true, Map.of()));
                writeDap(out, dapEvent(seq, "stopped", Map.of("reason", "breakpoint", "threadId", 1)));
            }
            case "threads" ->
                writeDap(out, dapResp(seq, req, true, Map.of("threads", List.of(Map.of("id", 1, "name", "main")))));
            case "stackTrace" -> writeDap(out, dapResp(seq, req, true, Map.of("stackFrames", List.of(Map.of("id", 7,
                "name", "run", "line", 2, "source", Map.of("name", "main.py", "path", sourceFile.toString()))))));
            case "scopes" -> writeDap(out, dapResp(seq, req, true,
                Map.of("scopes", List.of(Map.of("name", "Locals", "variablesReference", 50, "expensive", false)))));
            case "variables" -> {
                List<Map<String, Object>> list = new ArrayList<>();
                vars.forEach((k, v) -> list.add(Map.of("name", k, "value", v, "type", "int", "variablesReference", 0)));
                writeDap(out, dapResp(seq, req, true, Map.of("variables", list)));
            }
            case "setVariable" -> {
                String name = args.path("name").asString("");
                String val = args.path("value").asString("");
                vars.put(name, val);
                writeDap(out, dapResp(seq, req, true, Map.of("value", val, "type", "int")));
            }
            case "evaluate" -> writeDap(out, dapResp(seq, req, true, Map.of("result",
                vars.getOrDefault(args.path("expression").asString(""), "0"), "type", "int", "variablesReference", 0)));
            default -> writeDap(out, dapResp(seq, req, true, Map.of()));
        }
    }

    private static Map<String, Object> dapResp(AtomicInteger seq, JsonNode req, boolean ok, Map<String, Object> body) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("seq", seq.incrementAndGet());
        map.put("type", "response");
        map.put("request_seq", req.path("seq").asInt(0));
        map.put("command", req.path("command").asString(""));
        map.put("success", ok);
        map.put("body", body);
        return map;
    }

    private static Map<String, Object> dapEvent(AtomicInteger seq, String event, Map<String, Object> body) {
        return Map.of("seq", seq.incrementAndGet(), "type", "event", "event", event, "body", body);
    }

    private static void writeDap(OutputStream out, Map<String, Object> msg) throws IOException {
        byte[] body = Jsons.toJson(msg).getBytes(StandardCharsets.UTF_8);
        out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private JsonNode waitUntilDirectPaused(String debugId) throws Exception {
        long deadline = System.currentTimeMillis() + 12_000L;
        while (System.currentTimeMillis() < deadline) {
            String body = mvc.perform(get("/api/ide/debug/sessions/{id}", debugId)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
            JsonNode detail = json.readTree(body);
            if ("paused".equals(detail.path("summary").path("state").asString()) && detail.path("frames").size() > 0) {
                return detail;
            }
            Thread.sleep(60L);
        }
        throw new AssertionError("等待调试会话进入 paused 超时: " + debugId);
    }

    private static void waitUntilPausedState(DebugAdapter adapter, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (adapter.state() == DebugSessionState.PAUSED) {
                return;
            }
            Thread.sleep(30L);
        }
        throw new AssertionError("等待适配器进入 paused 超时");
    }

    private static boolean waitUntilProcessGone(long pid, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                return true;
            }
            Thread.sleep(50L);
        }
        return !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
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

    private static int findLine(Path file, String marker) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(marker)) {
                return i + 1;
            }
        }
        throw new IOException("未找到源码标记: " + marker);
    }
}
