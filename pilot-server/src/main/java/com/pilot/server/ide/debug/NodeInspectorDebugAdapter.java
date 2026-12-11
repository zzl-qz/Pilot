package com.pilot.server.ide.debug;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import com.pilot.server.ide.debug.DebugModels.ExceptionBreakpointState;
import com.pilot.server.ide.debug.DebugModels.SetVariableResult;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;
import com.pilot.server.ide.debug.NodeCdpSupport.CachedFrame;

import tools.jackson.databind.JsonNode;

/** 基于 JDK 内置 HttpClient/WebSocket 的真实 Node.js V8 Inspector (CDP) 调试适配器。 */
final class NodeInspectorDebugAdapter extends DebugAdapter {
    private static final String MAIN_THREAD_ID = "node-main";
    private static final int MAX_CHILDREN = 100;
    private static final long CDP_TIMEOUT_SECONDS = 10L;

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
            String wsUrl =
                NodeCdpSupport.discoverWsUrl("127.0.0.1", port, req.effectiveTimeoutMs(), proc.process(), stderr);
            String label = resolvedScript.getFileName() == null ? resolvedScript.toString()
                : resolvedScript.getFileName().toString();
            return connectAndInit(
                new AdapterTarget(debugId, DebugRuntime.NODE, DebugMode.LAUNCH, workspaceRoot, label,
                    "127.0.0.1:" + port),
                proc, req.shouldStopOnEntry(), wsUrl, req.initialBreakpoints(), bpPaths, ExceptionBreakpointState.NONE);
        } catch (RuntimeException e) {
            destroyProcessTree(proc.process());
            throw e;
        }
    }

    static NodeInspectorDebugAdapter attach(String debugId, Path workspaceRoot, DebugModels.AttachRequest req,
        Map<Path, String> bpPaths) {
        return attachManaged(debugId, workspaceRoot, req, ProcessContext.detached(debugId), null, bpPaths,
            ExceptionBreakpointState.NONE);
    }

    static NodeInspectorDebugAdapter attachManaged(String debugId, Path workspaceRoot, DebugModels.AttachRequest req,
        ProcessContext proc, StringBuilder stderr, Map<Path, String> bpPaths, ExceptionBreakpointState initialExc) {
        if (req.port() == null || req.port() < 1 || req.port() > 65_535) {
            throw new IllegalArgumentException("Attach 模式必须提供有效端口（1-65535）");
        }
        String host = req.effectiveHost();
        Process child = proc == null ? null : proc.process();
        String wsUrl = NodeCdpSupport.discoverWsUrl(host, req.port(), req.effectiveTimeoutMs(), child, stderr);
        String addr = host + ":" + req.port();
        DebugMode mode = child != null ? DebugMode.LAUNCH : DebugMode.ATTACH;
        String label = (child != null ? "Launch " : "Attach ") + addr;
        return connectAndInit(new AdapterTarget(debugId, DebugRuntime.NODE, mode, workspaceRoot, label, addr),
            proc == null ? ProcessContext.detached(debugId) : proc, false, wsUrl, req.initialBreakpoints(), bpPaths,
            initialExc);
    }

    private static NodeInspectorDebugAdapter connectAndInit(AdapterTarget meta, ProcessContext proc,
        boolean stopOnEntry, String wsUrl, Map<String, List<BreakpointSpec>> initialBps, Map<Path, String> paths,
        ExceptionBreakpointState initialExc) {
        NodeInspectorDebugAdapter adapter = new NodeInspectorDebugAdapter(meta, proc, stopOnEntry);
        try {
            HttpClient client = NodeCdpSupport.newInspectorHttpClient();
            adapter.webSocket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                .buildAsync(URI.create(wsUrl), adapter.new CdpSocketListener()).get(5L, TimeUnit.SECONDS);
            adapter.sendCdp("Debugger.enable", Map.of());
            adapter.sendCdp("Runtime.enable", Map.of());
            adapter.state = DebugSessionState.RUNNING;
            adapter.installInitialBreakpoints(initialBps, paths);
            if (initialExc != null && (initialExc.caught() || initialExc.uncaught())) {
                adapter.setExceptionBreakpoints(initialExc.caught(), initialExc.uncaught());
            }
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
    public ExceptionBreakpointState setExceptionBreakpoints(boolean caught, boolean uncaught) {
        ensureActive();
        String pauseState = "none";
        if (caught) {
            pauseState = "all";
        } else if (uncaught) {
            pauseState = "uncaught";
        }
        sendCdp("Debugger.setPauseOnExceptions", Map.of("state", pauseState));
        ExceptionBreakpointState next = new ExceptionBreakpointState(caught, uncaught);
        this.exceptionBreakpoints = next;
        events.emit("exception_breakpoints", "updated", null, null, Map.of("caught", caught, "uncaught", uncaught));
        return next;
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
    public SetVariableResult setVariable(String frameId, String scope, String name, String value) {
        ensurePaused();
        if (!NodeCdpSupport.isSafeJsIdentifier(name)) {
            return SetVariableResult.failure(name, "非法变量标识符: " + name);
        }
        if (value == null || value.isBlank()) {
            return SetVariableResult.failure(name, "变量值不能为空");
        }
        CachedFrame frame = findFrame(frameId);
        if (frame == null) {
            return SetVariableResult.failure(name, "当前没有可用的调用栈帧");
        }
        String cleanName = name.strip();
        EvaluateResult res = evaluateOnCallFrame(frame.info().frameId(), cleanName + " = (" + value.strip() + ")");
        if (!res.ok()) {
            return SetVariableResult.failure(cleanName, res.error());
        }
        return SetVariableResult.success(cleanName, res.value(), res.type());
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
            VariableInfo info = NodeCdpSupport.toVariableInfo("result", res.path("result"));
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
                out.add(NodeCdpSupport.toVariableInfo(name, prop.path("value")));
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
                lastPauseDescription = null;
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
        List<CachedFrame> frames =
            NodeCdpSupport.parseCallFrames(params.path("callFrames"), workspaceRoot, scriptsById);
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
        Map<String, Object> extra = Map.of();
        if ("exception".equals(reason) || "promiseRejection".equals(reason)) {
            String desc = NodeCdpSupport.formatRemoteObject(params.path("data"), true);
            if (!desc.isBlank()) {
                lastPauseDescription = desc;
                extra = Map.of("description", desc, "exception", desc);
            }
        } else {
            lastPauseDescription = null;
        }
        currentLocation = frames.isEmpty() ? null : frames.get(0).info();
        state = DebugSessionState.PAUSED;
        events.emit("paused", reason, MAIN_THREAD_ID, currentLocation, extra);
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
        params.path("args").forEach(arg -> joiner.add(NodeCdpSupport.formatRemoteObject(arg, true)));
        appendOutput("error".equals(params.path("type").asString("log")) ? "stderr" : "console", joiner.toString());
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

    private record NodeBp(String cdpId, String relativePath, BreakpointSpec spec, AtomicInteger line,
        AtomicBoolean verified) {
        BreakpointResult toResult() {
            return new BreakpointResult(cdpId, relativePath, line.get(), verified.get(),
                verified.get() ? null : "等待脚本加载后自动绑定");
        }
    }
}
