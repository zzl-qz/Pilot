package com.pilot.server.ide.debug;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.DebugMode;
import com.pilot.server.ide.debug.DebugModels.DebugRuntime;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.DebugThread;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

import tools.jackson.databind.JsonNode;

/** 基于 JDK 内置 HttpClient/WebSocket 的真实 Node.js V8 Inspector (CDP) 调试适配器。 */
final class NodeInspectorDebugAdapter extends DebugAdapter {
    private static final String MAIN_THREAD_ID = "node-main";
    private static final int MAX_CHILDREN = 100;
    private static final long CDP_TIMEOUT_SECONDS = 10L;
    private static final Set<String> LOCAL_SCOPES = Set.of("local", "block", "closure", "catch", "module", "script");

    private final boolean stopOnEntry;
    private final AtomicBoolean awaitingInitialStartPause;
    private final AtomicInteger cdpId = new AtomicInteger();
    private final ConcurrentHashMap<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> scriptsById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<NodeBp>> breakpointsByPath = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, NodeBp> breakpointsByCdpId = new ConcurrentHashMap<>();
    private final ExecutorService worker;
    private volatile WebSocket webSocket;
    private volatile int defaultContextId = 1;
    private volatile List<CachedFrame> pausedFrames = List.of();

    private NodeInspectorDebugAdapter(AdapterTarget meta, ProcessContext proc, boolean stopOnEntry) {
        super(meta, proc);
        this.stopOnEntry = stopOnEntry;
        this.awaitingInitialStartPause = new AtomicBoolean(!stopOnEntry);
        this.worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon(true).name("pilot-node-cdp-" + meta.debugId()).factory());
    }

    static NodeInspectorDebugAdapter launch(String debugId, Path workspaceRoot, Path workdir, Path resolvedScript,
        DebugModels.LaunchRequest req, Map<Path, String> bpPaths) {
        int port = allocateFreePort();
        List<String> cmd =
            new ArrayList<>(List.of(HostOs.isWindows() ? "node.exe" : "node", "--inspect-brk=127.0.0.1:" + port));
        if (req.vmArgs() != null) {
            req.vmArgs().stream().filter(a -> a != null && !a.isBlank()).forEach(cmd::add);
        }
        cmd.add(canonicalPath(resolvedScript).toString());
        if (req.args() != null) {
            req.args().stream().filter(a -> a != null).forEach(cmd::add);
        }
        StringBuilder stderr = new StringBuilder();
        ProcessContext proc = launchProcessContext(debugId, cmd, workdir, req.env(), stderr);
        try {
            String wsUrl = discoverWsUrl("127.0.0.1", port, req.effectiveTimeoutMs(), proc.process(), stderr);
            String label = resolvedScript.getFileName() == null ? resolvedScript.toString()
                : resolvedScript.getFileName().toString();
            return connectAndInit(new AdapterTarget(debugId, DebugRuntime.NODE, DebugMode.LAUNCH, workspaceRoot, label,
                "127.0.0.1:" + port), proc, req.shouldStopOnEntry(), wsUrl, req.initialBreakpoints(), bpPaths);
        } catch (RuntimeException e) {
            destroyProcessTree(proc.process());
            throw e;
        }
    }

    static NodeInspectorDebugAdapter attach(String debugId, Path workspaceRoot, DebugModels.AttachRequest req,
        Map<Path, String> bpPaths) {
        if (req.port() == null || req.port() < 1 || req.port() > 65_535) {
            throw new IllegalArgumentException("Attach 模式必须提供有效端口（1-65535）");
        }
        String host = req.effectiveHost();
        String wsUrl = discoverWsUrl(host, req.port(), req.effectiveTimeoutMs(), null, null);
        String addr = host + ":" + req.port();
        return connectAndInit(
            new AdapterTarget(debugId, DebugRuntime.NODE, DebugMode.ATTACH, workspaceRoot, "Attach " + addr, addr),
            ProcessContext.detached(debugId), false, wsUrl, req.initialBreakpoints(), bpPaths);
    }

    private static NodeInspectorDebugAdapter connectAndInit(AdapterTarget meta, ProcessContext proc,
        boolean stopOnEntry, String wsUrl, Map<String, List<BreakpointSpec>> initialBps, Map<Path, String> paths) {
        NodeInspectorDebugAdapter adapter = new NodeInspectorDebugAdapter(meta, proc, stopOnEntry);
        try {
            HttpClient client = newInspectorHttpClient();
            adapter.webSocket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                .buildAsync(URI.create(wsUrl), adapter.new CdpSocketListener()).get(5L, TimeUnit.SECONDS);
            adapter.sendCdp("Debugger.enable", Map.of());
            adapter.sendCdp("Runtime.enable", Map.of());
            adapter.state = DebugSessionState.RUNNING;
            adapter.installInitialBreakpoints(initialBps, paths);
            adapter.sendCdp("Runtime.runIfWaitingForDebugger", Map.of());
            return adapter;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            adapter.doShutdown(meta.mode() == DebugMode.LAUNCH);
            throw new IllegalStateException("初始化 Node Inspector 会话失败: " + e.getMessage(), e);
        }
    }

    private static HttpClient newInspectorHttpClient() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private static String discoverWsUrl(String host, int port, int timeoutMs, Process proc, StringBuilder stderr) {
        HttpClient client = newInspectorHttpClient();
        return waitWithRetry("Node Inspector " + host + ":" + port, timeoutMs, proc, stderr, () -> {
            for (String ep : List.of("/json/list", "/json")) {
                HttpResponse<String> resp =
                    client.send(HttpRequest.newBuilder(URI.create("http://" + host + ":" + port + ep))
                        .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    JsonNode root = Jsons.readTree(resp.body());
                    String url =
                        root.isArray() && !root.isEmpty() ? root.get(0).path("webSocketDebuggerUrl").asString("") : "";
                    if (!url.isBlank()) {
                        return url;
                    }
                }
            }
            return null;
        });
    }

    @Override
    public String currentThreadId() {
        return state == DebugSessionState.PAUSED ? MAIN_THREAD_ID : null;
    }

    @Override
    public List<BreakpointResult> setBreakpoints(Path resolvedFile, String relativePath, List<BreakpointSpec> specs) {
        ensureActive();
        String normRel = relativePath.replace('\\', '/');
        List<NodeBp> prev = breakpointsByPath.remove(normRel);
        if (prev != null) {
            prev.forEach(old -> {
                breakpointsByCdpId.remove(old.cdpId());
                try {
                    sendCdp("Debugger.removeBreakpoint", Map.of("breakpointId", old.cdpId()));
                } catch (RuntimeException e) {
                    LOG.debug("移除旧 Node 断点失败 {}: {}", old.cdpId(), e.getMessage());
                }
            });
        }
        List<NodeBp> created = new ArrayList<>();
        List<BreakpointResult> results = new ArrayList<>();
        String urlRegex = buildJsUrlRegex(canonicalPath(resolvedFile));
        for (BreakpointSpec spec : specs == null ? List.<BreakpointSpec>of() : specs) {
            if (spec.line() < 1 || !spec.isEnabled()) {
                results.add(new BreakpointResult("nbp-disabled-" + spec.line(), normRel, spec.line(), false,
                    spec.line() < 1 ? "无效行号" : "已禁用"));
                continue;
            }
            Map<String, Object> params =
                new LinkedHashMap<>(Map.of("lineNumber", spec.line() - 1, "urlRegex", urlRegex));
            if (spec.hasCondition()) {
                params.put("condition", spec.condition());
            }
            JsonNode res = sendCdp("Debugger.setBreakpointByUrl", params);
            String cdpBpId = res.path("breakpointId").asString("");
            JsonNode locs = res.path("locations");
            boolean verified = locs.isArray() && !locs.isEmpty();
            int line = verified ? locs.get(0).path("lineNumber").asInt(spec.line() - 1) + 1 : spec.line();
            NodeBp bp = new NodeBp(cdpBpId, normRel, spec, new AtomicInteger(line), new AtomicBoolean(verified));
            created.add(bp);
            if (!cdpBpId.isEmpty()) {
                breakpointsByCdpId.put(cdpBpId, bp);
            }
            results.add(bp.toResult());
        }
        if (!created.isEmpty()) {
            breakpointsByPath.put(normRel, created);
        }
        return List.copyOf(results);
    }

    @Override
    public Map<String, List<BreakpointResult>> allBreakpoints() {
        Map<String, List<BreakpointResult>> out = new LinkedHashMap<>();
        breakpointsByPath.forEach((p, list) -> out.put(p, list.stream().map(NodeBp::toResult).toList()));
        return Map.copyOf(out);
    }

    @Override
    public void resume() {
        ensureActive();
        sendCdp("Debugger.resume", Map.of());
    }

    @Override
    protected void doStep(StepKind kind) {
        ensurePaused();
        sendCdp(switch (kind) {
            case OVER -> "Debugger.stepOver";
            case INTO -> "Debugger.stepInto";
            case OUT -> "Debugger.stepOut";
        }, Map.of());
    }

    @Override
    public void pause() {
        ensureActive();
        if (state != DebugSessionState.PAUSED) {
            sendCdp("Debugger.pause", Map.of());
        }
    }

    @Override
    protected void doShutdown(boolean terminateTarget) {
        closeAndCleanup(terminateTarget, terminateTarget ? "terminated" : "disconnected", "Node 调试会话已关闭");
    }

    private void closeAndCleanup(boolean terminateTarget, String reason, String message) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        WebSocket ws = webSocket;
        webSocket = null;
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(1L, TimeUnit.SECONDS);
            } catch (Exception e) {
                LOG.debug("关闭 Node WebSocket 异常: {}", e.getMessage());
                ws.abort();
            }
        }
        if (terminateTarget && launchedProcess != null) {
            destroyProcessTree(launchedProcess);
        }
        cleanupAndTerminate(reason, new IllegalStateException(message));
    }

    @Override
    public List<DebugThread> threads() {
        return state == DebugSessionState.TERMINATED || state == DebugSessionState.FAILED ? List.of()
            : List.of(new DebugThread(MAIN_THREAD_ID, "main", state.wire(), state == DebugSessionState.PAUSED, true));
    }

    @Override
    public List<StackFrameInfo> frames(String threadId) {
        ensureActive();
        return pausedFrames.stream().map(CachedFrame::info).toList();
    }

    @Override
    public List<VariableInfo> variables(String frameId, String variablesReference) {
        ensurePaused();
        if (variablesReference != null && !variablesReference.isBlank()) {
            return fetchProperties(variablesReference);
        }
        CachedFrame frame = findFrame(frameId);
        if (frame == null) {
            return List.of();
        }
        Map<String, VariableInfo> merged = new LinkedHashMap<>();
        if (frame.thisObjectId() != null && !"global".equals(frame.thisClassName())) {
            merged.put("this",
                new VariableInfo("this", frame.thisSummary(), frame.thisType(), frame.thisObjectId(), true));
        }
        frame.scopeObjectIds().forEach(oid -> fetchProperties(oid).forEach(v -> merged.putIfAbsent(v.name(), v)));
        return List.copyOf(merged.values());
    }

    @Override
    public EvaluateResult evaluate(String frameId, String expression) {
        ensurePaused();
        if (expression == null || expression.isBlank()) {
            return EvaluateResult.failure("表达式不能为空");
        }
        CachedFrame frame = findFrame(frameId);
        return frame == null ? EvaluateResult.failure("当前没有可用的调用栈帧")
            : evaluateOnCallFrame(frame.info().frameId(), expression);
    }

    private EvaluateResult evaluateOnCallFrame(String callFrameId, String expression) {
        try {
            JsonNode res = sendCdp("Debugger.evaluateOnCallFrame", Map.of("callFrameId", callFrameId, "expression",
                expression, "returnByValue", false, "generatePreview", true));
            JsonNode exc = res.path("exceptionDetails");
            if (!exc.isMissingNode() && !exc.isNull()) {
                return EvaluateResult
                    .failure(exc.path("exception").path("description").asString(exc.path("text").asString("表达式求值异常")));
            }
            VariableInfo info = toVariableInfo("result", res.path("result"));
            return EvaluateResult.success(info.value(), info.type(), info.variablesReference(), info.expandable());
        } catch (RuntimeException e) {
            return EvaluateResult.failure(e.getMessage());
        }
    }

    private List<VariableInfo> fetchProperties(String objectId) {
        JsonNode list = sendCdp("Runtime.getProperties", Map.of("objectId", objectId, "ownProperties", true,
            "accessorPropertiesOnly", false, "generatePreview", true)).path("result");
        if (!list.isArray()) {
            return List.of();
        }
        List<VariableInfo> out = new ArrayList<>();
        for (int i = 0; i < list.size() && out.size() < MAX_CHILDREN; i++) {
            JsonNode prop = list.get(i);
            String name = prop.path("name").asString("");
            if (!name.isEmpty() && !"__proto__".equals(name) && !prop.path("value").isMissingNode()) {
                out.add(toVariableInfo(name, prop.path("value")));
            }
        }
        if (list.size() > MAX_CHILDREN) {
            out.add(
                new VariableInfo("...", "(" + (list.size() - MAX_CHILDREN) + " more properties)", "meta", null, false));
        }
        return List.copyOf(out);
    }

    private CachedFrame findFrame(String frameId) {
        List<CachedFrame> current = pausedFrames;
        if (current.isEmpty()) {
            return null;
        }
        return current.stream().filter(f -> f.info().frameId().equals(frameId)).findFirst().orElse(current.get(0));
    }

    private JsonNode sendCdp(String method, Map<String, Object> params) {
        WebSocket ws = webSocket;
        if (ws == null || closed.get()) {
            throw new IllegalStateException("Node Inspector WebSocket 未连接");
        }
        int id = cdpId.incrementAndGet();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        ws.sendText(Jsons.toJson(Map.of("id", id, "method", method, "params", params == null ? Map.of() : params)),
            true).whenComplete((ignored, err) -> {
                if (err != null) {
                    pending.remove(id);
                    future.completeExceptionally(err);
                }
            });
        try {
            return future.get(CDP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            pending.remove(id);
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("CDP 调用失败 " + method + ": " + e.getMessage(), e);
        }
    }

    private void onMessage(String rawJson) {
        JsonNode msg;
        try {
            msg = Jsons.readTree(rawJson);
        } catch (RuntimeException e) {
            LOG.debug("忽略无法解析的 CDP 消息: {}", e.getMessage());
            return;
        }
        if (msg.has("id")) {
            CompletableFuture<JsonNode> f = pending.remove(msg.path("id").asInt());
            if (f != null && msg.has("error")) {
                f.completeExceptionally(
                    new IllegalStateException(msg.path("error").path("message").asString("CDP 错误")));
            } else if (f != null) {
                f.complete(msg.path("result"));
            }
            return;
        }
        JsonNode p = msg.path("params");
        switch (msg.path("method").asString("")) {
            case "Debugger.scriptParsed" -> {
                if (!p.path("scriptId").asString("").isEmpty() && !p.path("url").asString("").isEmpty()) {
                    scriptsById.put(p.path("scriptId").asString(), p.path("url").asString());
                }
            }
            case "Debugger.breakpointResolved" -> onBreakpointResolved(p);
            case "Debugger.paused" -> submitWorker(() -> handlePaused(p));
            case "Debugger.resumed" -> {
                pausedFrames = List.of();
                currentLocation = null;
                if (state != DebugSessionState.TERMINATED) {
                    state = DebugSessionState.RUNNING;
                    events.emit("resumed", "resume", MAIN_THREAD_ID, null, Map.of());
                }
            }
            case "Runtime.consoleAPICalled" -> onConsoleApi(p);
            case "Runtime.executionContextCreated" -> {
                if (p.path("context").path("auxData").path("isDefault").asBoolean(false)) {
                    defaultContextId = p.path("context").path("id").asInt(1);
                }
            }
            case "Runtime.executionContextDestroyed" -> {
                if (p.path("executionContextId").asInt(-1) == defaultContextId) {
                    submitWorker(() -> closeAndCleanup(false, "exited", "Node 脚本执行完毕"));
                }
            }
            default -> LOG.trace("忽略未处理的 CDP 事件: {}", msg.path("method").asString(""));
        }
    }

    private void submitWorker(Runnable task) {
        if (closed.get() || worker.isShutdown()) {
            return;
        }
        try {
            worker.execute(task);
        } catch (RejectedExecutionException e) {
            LOG.debug("Node CDP 工作线程已关闭，忽略后续事件: {}", e.getMessage());
        }
    }

    private void onBreakpointResolved(JsonNode params) {
        NodeBp bp = breakpointsByCdpId.get(params.path("breakpointId").asString(""));
        if (bp != null && bp.verified().compareAndSet(false, true)) {
            int resolvedLine = params.path("location").path("lineNumber").asInt(bp.line().get() - 1) + 1;
            bp.line().set(resolvedLine);
            events.emit("breakpoint_verified", "script_parsed", null, null,
                Map.of("id", bp.cdpId(), "path", bp.relativePath(), "line", resolvedLine, "verified", true));
        }
    }

    private void handlePaused(JsonNode params) {
        String reason = params.path("reason").asString("other");
        List<String> hitIds = new ArrayList<>();
        params.path("hitBreakpoints").forEach(n -> hitIds.add(n.asString("")));
        boolean initialPause = awaitingInitialStartPause.getAndSet(false);
        if (!stopOnEntry && initialPause && hitIds.isEmpty()
            && ("Break on start".equals(reason) || (mode == DebugMode.LAUNCH && "other".equals(reason)))) {
            resumeQuietly("自动恢复 --inspect-brk 初始暂停失败");
            return;
        }
        List<CachedFrame> frames = parseCallFrames(params.path("callFrames"));
        List<NodeBp> hitBps = hitIds.stream().map(breakpointsByCdpId::get).filter(bp -> bp != null).toList();
        if (!hitBps.isEmpty() && hitBps.stream().allMatch(bp -> bp.spec().hasLogMessage()) && !frames.isEmpty()) {
            String topId = frames.get(0).info().frameId();
            hitBps.forEach(bp -> appendOutput("logpoint",
                interpolateLogMessage(bp.spec().logMessage(), expr -> evaluateOnCallFrame(topId, expr))));
            resumeQuietly("日志断点自动继续失败");
            return;
        }
        pausedFrames = frames;
        lastPauseReason = reason;
        currentLocation = frames.isEmpty() ? null : frames.get(0).info();
        state = DebugSessionState.PAUSED;
        events.emit("paused", reason, MAIN_THREAD_ID, currentLocation, Map.of());
    }

    private void resumeQuietly(String errContext) {
        try {
            sendCdp("Debugger.resume", Map.of());
        } catch (RuntimeException e) {
            LOG.debug("{}: {}", errContext, e.getMessage());
        }
    }

    private void onConsoleApi(JsonNode params) {
        StringJoiner joiner = new StringJoiner(" ");
        params.path("args").forEach(arg -> joiner.add(formatRemoteObject(arg, true)));
        appendOutput("error".equals(params.path("type").asString("log")) ? "stderr" : "console", joiner.toString());
    }

    private List<CachedFrame> parseCallFrames(JsonNode array) {
        if (!array.isArray()) {
            return List.of();
        }
        List<CachedFrame> out = new ArrayList<>(array.size());
        for (JsonNode cf : array) {
            String fn = cf.path("functionName").asString("");
            JsonNode loc = cf.path("location");
            String url = cf.path("url").asString("");
            url = url.isBlank() ? scriptsById.getOrDefault(loc.path("scriptId").asString(""), "") : url;
            Path resolved = fromFileUrl(url);
            String rel = resolved == null ? null : toRelativePath(workspaceRoot, resolved);
            StackFrameInfo info =
                new StackFrameInfo(cf.path("callFrameId").asString(""), fn.isBlank() ? "(anonymous)" : fn, "",
                    rel != null ? rel : url, loc.path("lineNumber").asInt(0) + 1, rel != null);
            List<String> scopeIds = new ArrayList<>();
            cf.path("scopeChain").forEach(s -> {
                String oid = s.path("object").path("objectId").asString("");
                if (LOCAL_SCOPES.contains(s.path("type").asString("")) && !oid.isEmpty()) {
                    scopeIds.add(oid);
                }
            });
            JsonNode self = cf.path("this");
            out.add(new CachedFrame(info, List.copyOf(scopeIds), self.path("objectId").asString(null),
                self.path("className").asString(""), formatRemoteObject(self, false),
                self.path("type").asString("object")));
        }
        return List.copyOf(out);
    }

    private static VariableInfo toVariableInfo(String name, JsonNode obj) {
        String sub = obj.path("subtype").asString("");
        String type = sub.isEmpty() ? obj.path("type").asString("unknown") : sub;
        String oid = obj.path("objectId").asString(null);
        boolean expandable = oid != null && !oid.isBlank() && !"function".equals(obj.path("type").asString());
        return new VariableInfo(name, formatRemoteObject(obj, false), type, expandable ? oid : null, expandable);
    }

    private static String formatRemoteObject(JsonNode obj, boolean rawString) {
        String type = obj.path("type").asString("");
        if ("undefined".equals(type) || "null".equals(obj.path("subtype").asString(""))) {
            return "undefined".equals(type) ? "undefined" : "null";
        }
        if ("string".equals(type)) {
            String s = obj.path("value").asString("");
            return rawString ? s : "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        if ("number".equals(type) || "boolean".equals(type)) {
            return obj.path("description").asString(obj.path("value").asString(""));
        }
        String desc = obj.path("description").asString("");
        return desc.isBlank() ? obj.path("className").asString(type) : desc;
    }

    private void cleanupAndTerminate(String reason, Throwable error) {
        pending.forEach((id, future) -> {
            pending.remove(id);
            future.completeExceptionally(error);
        });
        pausedFrames = List.of();
        worker.shutdownNow();
        transitionTerminated(reason);
    }

    private final class CdpSocketListener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String msg = buffer.toString();
                buffer.setLength(0);
                onMessage(msg);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            cleanupAndTerminate("exited", new IllegalStateException("Node Inspector 连接已关闭: " + statusCode));
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            LOG.debug("Node Inspector WebSocket 错误 debugId={}: {}", debugId, error.getMessage());
            cleanupAndTerminate("disconnected", error);
        }
    }

    private record CachedFrame(StackFrameInfo info, List<String> scopeObjectIds, String thisObjectId,
        String thisClassName, String thisSummary, String thisType) {
    }

    private record NodeBp(String cdpId, String relativePath, BreakpointSpec spec, AtomicInteger line,
        AtomicBoolean verified) {
        BreakpointResult toResult() {
            return new BreakpointResult(cdpId, relativePath, line.get(), verified.get(),
                verified.get() ? null : "等待脚本加载后自动绑定");
        }
    }
}
