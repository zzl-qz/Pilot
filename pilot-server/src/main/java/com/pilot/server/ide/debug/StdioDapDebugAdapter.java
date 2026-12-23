package com.pilot.server.ide.debug;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import com.pilot.kit.util.Checks;
import com.pilot.server.ide.debug.DapProtocolMapper.ExceptionFilters;
import com.pilot.server.ide.debug.DapProtocolMapper.PreparedBreakpoints;
import com.pilot.server.ide.debug.DapProtocolMapper.ScopeRef;
import com.pilot.server.ide.debug.DebugAdapterSupport.ConsoleRingBuffer;
import com.pilot.server.ide.debug.DebugAdapterSupport.EventDispatcher;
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

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * 标准 Stdio Debug Adapter Protocol (DAP) 扩展适配器：无硬编码运行时接入 debugpy/dlv/lldb-dap 等外部调试器；
 * 报文构造与领域映射下沉至 {@link DapProtocolMapper}，帧传输下沉至 {@link DapStdioTransport}。
 */
@Slf4j
class StdioDapDebugAdapter extends DebugAdapter {

    private static final int DEFAULT_TIMEOUT_MS = 10_000; // 默认 DAP 请求超时毫秒数
    private static final long INITIALIZED_WAIT_MS = 1_500L; // 等待 initialized 事件的超时上限
    private static final long DISCONNECT_WAIT_MS = 1_500L; // 优雅断开连接等待上限

    private final DapStdioTransport transport; // Stdio Content-Length 帧传输层
    private final ConcurrentHashMap<String, List<BreakpointResult>> breakpointsByPath = new ConcurrentHashMap<>(); // 按文件缓存的断点结果
    private final ConcurrentHashMap<String, List<ScopeRef>> scopesByFrame = new ConcurrentHashMap<>(); // 栈帧作用域缓存
    private final ConcurrentHashMap<String, Map<String, Integer>> varScopeByFrame = new ConcurrentHashMap<>(); // 变量名 -> 作用域容器引用缓存
    private final CompletableFuture<Void> initializedEvent = new CompletableFuture<>(); // initialized 握手信号
    private final ExecutorService eventWorker; // 异步处理 stopped 事件栈顶抓取的执行器

    private volatile int pausedThreadId = 1; // 当前暂停线程 ID
    private volatile int topFrameId = -1; // 最近栈顶帧 ID
    private volatile String caughtFilterId = "caught"; // 已捕获异常过滤器名
    private volatile String uncaughtFilterId = "uncaught"; // 未捕获异常过滤器名

    @Getter
    static class DapInitConfig {

        private final Map<String, Object> launchArgs; // 透传给 launch/attach 请求的参数
        private final Map<String, List<BreakpointSpec>> initialBps; // 初始断点定义表
        private final Map<Path, String> bpPaths; // 校验后的断点绝对路径 -> 相对路径映射
        private final ExceptionBreakpointState initialExc; // 初始异常断点开关
        private final int timeoutMs; // 请求超时毫秒数

        DapInitConfig(Map<String, Object> launchArgs, Map<String, List<BreakpointSpec>> initialBps,
            Map<Path, String> bpPaths, ExceptionBreakpointState initialExc, int timeoutMs) {
            this.launchArgs = launchArgs;
            this.initialBps = initialBps;
            this.bpPaths = bpPaths;
            this.initialExc = initialExc;
            this.timeoutMs = timeoutMs;
        }

        static DapInitConfig minimal(int timeoutMs) {
            return new DapInitConfig(Map.of(), Map.of(), Map.of(), ExceptionBreakpointState.NONE, timeoutMs);
        }
    }

    private StdioDapDebugAdapter(AdapterTarget meta, ProcessContext proc, InputStream fromAdapter,
        OutputStream toAdapter, int timeoutMs) {
        super(meta, proc);
        this.eventWorker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon(true).name("pilot-dap-evt-" + meta.getDebugId()).factory());
        this.transport = new DapStdioTransport(meta.getDebugId(), fromAdapter, toAdapter, timeoutMs, this::handleEvent,
            this::finishTerminated);
    }

    static StdioDapDebugAdapter launch(String debugId, Path workspaceRoot, Path workdir, List<String> dapCommand,
        DapInitConfig cfg) {
        Checks.isTrue(dapCommand != null && !dapCommand.isEmpty(), "DAP 模式必须提供 dapCommand");
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(dapCommand);
            builder.directory(workdir.toFile());
            process = builder.start();
        } catch (IOException e) {
            throw new IllegalStateException("启动 DAP 适配器进程失败: " + e.getMessage(), e);
        }

        ConsoleRingBuffer console = new ConsoleRingBuffer(DEFAULT_CONSOLE_CAPACITY);
        EventDispatcher events = new EventDispatcher(debugId);
        startOutputPump("pilot-dap-err-" + debugId, process.getErrorStream(),
            line -> DebugProcessSupport.emitConsole(console, events, "stderr", line));
        AdapterTarget meta = new AdapterTarget(debugId, DebugRuntime.DAP, DebugMode.LAUNCH, workspaceRoot,
            "DAP " + dapCommand.get(0), String.join(" ", dapCommand));
        ProcessContext proc = new ProcessContext(process, console, events);
        try {
            return connectStreams(meta, proc, process.getInputStream(), process.getOutputStream(), cfg);
        } catch (RuntimeException e) {
            destroyProcessTree(process);
            throw e;
        }
    }

    static StdioDapDebugAdapter connectStreams(AdapterTarget meta, ProcessContext proc, InputStream fromAdapter,
        OutputStream toAdapter, DapInitConfig cfg) {
        DapInitConfig effective = cfg == null ? DapInitConfig.minimal(DEFAULT_TIMEOUT_MS) : cfg;
        StdioDapDebugAdapter adapter =
            new StdioDapDebugAdapter(meta, proc, fromAdapter, toAdapter, effective.getTimeoutMs());
        adapter.transport.startReader();
        try {
            adapter.initializeHandshake(effective);
            return adapter;
        } catch (RuntimeException e) {
            adapter.doShutdown(true);
            throw e;
        }
    }

    private void initializeHandshake(DapInitConfig cfg) {
        JsonNode caps = transport.sendRequest("initialize", DapProtocolMapper.buildInitializeArguments());
        ExceptionFilters detected = DapProtocolMapper.detectExceptionFilters(caps, caughtFilterId, uncaughtFilterId);
        this.caughtFilterId = detected.getCaughtFilterId();
        this.uncaughtFilterId = detected.getUncaughtFilterId();

        String startCmd = mode == DebugMode.ATTACH ? "attach" : "launch";
        Map<String, Object> startArgs = cfg.getLaunchArgs() == null ? Map.of() : cfg.getLaunchArgs();
        CompletableFuture<JsonNode> startFuture = transport.sendRequestAsync(startCmd, startArgs);
        CompletableFuture.anyOf(initializedEvent, startFuture)
            .completeOnTimeout(null, INITIALIZED_WAIT_MS, TimeUnit.MILLISECONDS).join();

        if (state == DebugSessionState.STARTING) {
            state = DebugSessionState.RUNNING;
        }
        installInitialBreakpoints(cfg.getInitialBps(), cfg.getBpPaths());
        if (cfg.getInitialExc() != null && (cfg.getInitialExc().caught() || cfg.getInitialExc().uncaught())) {
            setExceptionBreakpoints(cfg.getInitialExc().caught(), cfg.getInitialExc().uncaught());
        }
        try {
            transport.sendRequest("configurationDone", Map.of());
        } catch (RuntimeException e) {
            log.debug("DAP configurationDone 忽略/不支持: {}", e.getMessage());
        }
        transport.awaitResponse(startCmd, startFuture);
    }

    @Override
    public String currentThreadId() {
        return state == DebugSessionState.PAUSED ? String.valueOf(pausedThreadId) : null;
    }

    @Override
    public List<BreakpointResult> setBreakpoints(Path resolvedFile, String relativePath, List<BreakpointSpec> specs) {
        ensureActive();
        String normRel = relativePath.replace('\\', '/');
        Path canonical = canonicalPath(resolvedFile);
        PreparedBreakpoints prepared = DapProtocolMapper.prepareBreakpoints(normRel, specs);

        Map<String, Object> source = Map.of("path", canonical.toString(), "name", canonical.getFileName().toString());
        JsonNode returned =
            transport.sendRequest("setBreakpoints", Map.of("source", source, "breakpoints", prepared.getWireBreakpoints()))
                .path("breakpoints");
        List<BreakpointResult> results = DapProtocolMapper.mapBreakpointResults(normRel, prepared.getEnabledSpecs(),
            returned, prepared.getDisabledResults());
        if (results.isEmpty()) {
            breakpointsByPath.remove(normRel);
        } else {
            breakpointsByPath.put(normRel, results);
        }
        return results;
    }

    @Override
    public ExceptionBreakpointState setExceptionBreakpoints(boolean caught, boolean uncaught) {
        ensureActive();
        List<String> filters =
            DapProtocolMapper.buildExceptionFilters(caught, uncaught, caughtFilterId, uncaughtFilterId);
        transport.sendRequest("setExceptionBreakpoints", Map.of("filters", filters));
        ExceptionBreakpointState next = new ExceptionBreakpointState(caught, uncaught);
        this.exceptionBreakpoints = next;
        events.emit("exception_breakpoints", "updated", null, null, Map.of("caught", caught, "uncaught", uncaught));
        return next;
    }

    @Override
    public Map<String, List<BreakpointResult>> allBreakpoints() {
        return Map.copyOf(breakpointsByPath);
    }

    @Override
    public void resume() {
        ensureActive();
        transport.sendRequest("continue", Map.of("threadId", pausedThreadId));
        markRunning("resume");
    }

    @Override
    protected void doStep(StepKind kind) {
        ensurePaused();
        String cmd = DapProtocolMapper.mapStepCommand(kind);
        transport.sendRequest(cmd, Map.of("threadId", pausedThreadId));
        markRunning(cmd);
    }

    @Override
    public void pause() {
        ensureActive();
        transport.sendRequest("pause", Map.of("threadId", pausedThreadId));
    }

    @Override
    protected void doShutdown(boolean terminateTarget) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            transport.sendRequestAsync("disconnect", Map.of("terminateDebuggee", terminateTarget))
                .get(DISCONNECT_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.debug("DAP disconnect 收尾异常 debugId={}: {}", debugId, e.getMessage());
        }
        String reason = terminateTarget ? "terminated" : "disconnected";
        transport.close(reason);
        destroyProcessTree(launchedProcess);
        finishTerminated(reason);
    }

    @Override
    public List<DebugThread> threads() {
        if (state == DebugSessionState.TERMINATED || state == DebugSessionState.FAILED) {
            return List.of();
        }
        return DapProtocolMapper.mapThreads(transport.sendRequest("threads", Map.of()).path("threads"), pausedThreadId,
            state);
    }

    @Override
    public List<StackFrameInfo> frames(String threadId) {
        ensureActive();
        int tid = DapProtocolMapper.parseIntOrDefault(threadId, pausedThreadId);
        JsonNode arr = transport.sendRequest("stackTrace", Map.of("threadId", tid, "startFrame", 0, "levels", 50))
            .path("stackFrames");
        List<StackFrameInfo> out = DapProtocolMapper.mapFrames(arr, workspaceRoot);
        if (!out.isEmpty()) {
            topFrameId = DapProtocolMapper.parseIntOrDefault(out.get(0).frameId(), topFrameId);
        }
        return out;
    }

    @Override
    public List<VariableInfo> variables(String frameId, String variablesReference) {
        ensurePaused();
        if (variablesReference != null && !variablesReference.isBlank()) {
            int ref = DapProtocolMapper.parseIntOrDefault(variablesReference, 0);
            return ref <= 0 ? List.of() : fetchDapVariables(ref);
        }
        int fid = resolveFrameId(frameId);
        String frameKey = String.valueOf(fid);
        List<ScopeRef> scopes = fetchScopes(fid);
        scopesByFrame.put(frameKey, scopes);
        Map<String, Integer> varToScope = new ConcurrentHashMap<>();
        List<VariableInfo> out = new ArrayList<>();
        for (ScopeRef scope : scopes) {
            if (scope.getVariablesReference() <= 0 || (scope.isExpensive() && !out.isEmpty())) {
                continue;
            }
            for (VariableInfo var : fetchDapVariables(scope.getVariablesReference())) {
                out.add(var);
                varToScope.putIfAbsent(var.name(), scope.getVariablesReference());
            }
        }
        varScopeByFrame.put(frameKey, varToScope);
        return List.copyOf(out);
    }

    @Override
    public SetVariableResult setVariable(String frameId, String scope, String name, String value) {
        ensurePaused();
        if (name == null || name.isBlank()) {
            return SetVariableResult.failure(name, "变量名不能为空");
        }
        if (value == null) {
            return SetVariableResult.failure(name, "变量值不能为空");
        }
        String cleanName = name.strip();
        int containerRef = resolveVariableContainerRef(frameId, scope, cleanName);
        if (containerRef <= 0) {
            return SetVariableResult.failure(cleanName, "未找到可修改变量所属作用域");
        }
        try {
            JsonNode body = transport.sendRequest("setVariable",
                Map.of("variablesReference", containerRef, "name", cleanName, "value", value));
            return SetVariableResult.success(cleanName, body.path("value").asString(value),
                body.path("type").asString("unknown"));
        } catch (RuntimeException e) {
            return SetVariableResult.failure(cleanName, e.getMessage());
        }
    }

    @Override
    public EvaluateResult evaluate(String frameId, String expression) {
        ensurePaused();
        if (expression == null || expression.isBlank()) {
            return EvaluateResult.failure("表达式不能为空");
        }
        try {
            JsonNode body =
                transport.sendRequest("evaluate", DapProtocolMapper.buildEvaluateArguments(expression, resolveFrameId(frameId)));
            int ref = body.path("variablesReference").asInt(0);
            return EvaluateResult.success(body.path("result").asString(""), body.path("type").asString("unknown"),
                ref > 0 ? String.valueOf(ref) : null, ref > 0);
        } catch (RuntimeException e) {
            return EvaluateResult.failure(e.getMessage());
        }
    }

    private List<ScopeRef> fetchScopes(int frameId) {
        return DapProtocolMapper.mapScopes(transport.sendRequest("scopes", Map.of("frameId", frameId)).path("scopes"));
    }

    private List<VariableInfo> fetchDapVariables(int variablesReference) {
        return DapProtocolMapper.mapVariables(
            transport.sendRequest("variables", Map.of("variablesReference", variablesReference)).path("variables"));
    }

    private int resolveVariableContainerRef(String frameId, String scope, String varName) {
        int explicitRef = DapProtocolMapper.parseIntOrDefault(scope, -1);
        if (explicitRef > 0) {
            return explicitRef;
        }
        int fid = resolveFrameId(frameId);
        String frameKey = String.valueOf(fid);
        Map<String, Integer> mapped = varScopeByFrame.get(frameKey);
        if (mapped != null && mapped.containsKey(varName)) {
            return mapped.get(varName);
        }
        List<ScopeRef> scopes = scopesByFrame.computeIfAbsent(frameKey, k -> fetchScopes(fid));
        return DapProtocolMapper.findScopeRef(scopes, scope);
    }

    private int resolveFrameId(String frameId) {
        int parsed = DapProtocolMapper.parseIntOrDefault(frameId, -1);
        if (parsed >= 0) {
            return parsed;
        }
        if (topFrameId >= 0) {
            return topFrameId;
        }
        List<StackFrameInfo> frames = frames(null);
        return frames.isEmpty() ? 0 : DapProtocolMapper.parseIntOrDefault(frames.get(0).frameId(), 0);
    }

    private void markRunning(String reason) {
        scopesByFrame.clear();
        varScopeByFrame.clear();
        currentLocation = null;
        lastPauseDescription = null;
        state = DebugSessionState.RUNNING;
        events.emit("resumed", reason, String.valueOf(pausedThreadId), null, Map.of());
    }

    private void handleEvent(String eventName, JsonNode body) {
        switch (eventName) {
            case "initialized" -> initializedEvent.complete(null);
            case "stopped" -> onStoppedEvent(body);
            case "continued" -> markRunning("continued");
            case "output" -> {
                String cat = body.path("category").asString("stdout");
                appendOutput("stderr".equals(cat) ? "stderr" : "stdout", body.path("output").asString(""));
            }
            case "terminated", "exited" -> finishTerminated(eventName);
            default -> log.trace("忽略未处理 DAP 事件: {}", eventName);
        }
    }

    private void onStoppedEvent(JsonNode body) {
        pausedThreadId = body.path("threadId").asInt(pausedThreadId);
        String reason = body.path("reason").asString("paused");
        String desc = body.path("description").asString(body.path("text").asString(""));
        lastPauseReason = reason;
        lastPauseDescription = desc.isBlank() ? null : desc;
        scopesByFrame.clear();
        varScopeByFrame.clear();
        state = DebugSessionState.PAUSED;
        Map<String, Object> extra = desc.isBlank() ? Map.of() : Map.of("description", desc);
        if (closed.get() || eventWorker.isShutdown()) {
            return;
        }
        try {
            eventWorker.execute(() -> {
                try {
                    List<StackFrameInfo> frames = frames(String.valueOf(pausedThreadId));
                    currentLocation = frames.isEmpty() ? null : frames.get(0);
                } catch (RuntimeException e) {
                    log.debug("DAP stopped 后读取栈顶失败: {}", e.getMessage());
                }
                events.emit("paused", reason, String.valueOf(pausedThreadId), currentLocation, extra);
            });
        } catch (RejectedExecutionException e) {
            log.debug("DAP 事件工作线程已关闭: {}", e.getMessage());
        }
    }

    private void finishTerminated(String reason) {
        initializedEvent.completeExceptionally(new IllegalStateException("DAP 会话已结束: " + reason));
        eventWorker.shutdownNow();
        transitionTerminated(reason);
    }
}
