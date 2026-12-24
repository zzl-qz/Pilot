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

    /** 这里启动的是调试适配器，真正要调的程序再由适配器接手。 */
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
        // 标准输入输出专门传调试消息，只有错误输出可以直接接到控制台。
        startOutputPump("pilot-dap-err-" + debugId, process.getErrorStream(),
            line -> DebugProcessSupport.emitConsole(console, events, "stderr", line));
        AdapterTarget meta = new AdapterTarget(debugId, DebugRuntime.DAP, DebugMode.LAUNCH, workspaceRoot,
            "DAP " + dapCommand.get(0), String.join(" ", dapCommand));
        ProcessContext proc = new ProcessContext(process, console, events);
        try {
            return connectStreams(meta, proc, process.getInputStream(), process.getOutputStream(), cfg);
        } catch (RuntimeException e) {
            // 还没建立会话就失败时，父进程要负责收掉适配器。
            destroyProcessTree(process);
            throw e;
        }
    }

    /** 先启动读消息的线程再握手，否则发出第一条命令之后就没人接收回包。 */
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

    /** 适配器可能等客户端配好断点后才回复启动命令，不能一发出启动请求就同步等它。 */
    private void initializeHandshake(DapInitConfig cfg) {
        JsonNode caps = transport.sendRequest("initialize", DapProtocolMapper.buildInitializeArguments());
        ExceptionFilters detected = DapProtocolMapper.detectExceptionFilters(caps, caughtFilterId, uncaughtFilterId);
        this.caughtFilterId = detected.getCaughtFilterId();
        this.uncaughtFilterId = detected.getUncaughtFilterId();

        String startCmd = mode == DebugMode.ATTACH ? "attach" : "launch";
        Map<String, Object> startArgs = cfg.getLaunchArgs() == null ? Map.of() : cfg.getLaunchArgs();
        CompletableFuture<JsonNode> startFuture = transport.sendRequestAsync(startCmd, startArgs);
        // 有的适配器先发 initialized，有的直接回启动结果，哪边先到都可以接着配。
        CompletableFuture.anyOf(initializedEvent, startFuture)
            .completeOnTimeout(null, INITIALIZED_WAIT_MS, TimeUnit.MILLISECONDS).join();

        if (state == DebugSessionState.STARTING) {
            state = DebugSessionState.RUNNING;
        }
        // 先把初始断点交过去，再通知调试器配置完成。
        installInitialBreakpoints(cfg.getInitialBps(), cfg.getBpPaths());
        if (cfg.getInitialExc() != null && (cfg.getInitialExc().caught() || cfg.getInitialExc().uncaught())) {
            setExceptionBreakpoints(cfg.getInitialExc().caught(), cfg.getInitialExc().uncaught());
        }
        try {
            transport.sendRequest("configurationDone", Map.of());
        } catch (RuntimeException e) {
            log.debug("DAP configurationDone 忽略/不支持: {}", e.getMessage());
        }
        // 到了这里才等启动的最终结果，确保启动失败也能传回界面。
        transport.awaitResponse(startCmd, startFuture);
    }

    @Override
    public String currentThreadId() {
        return state == DebugSessionState.PAUSED ? String.valueOf(pausedThreadId) : null;
    }

    /** 整组替换某个源文件的断点，传空列表也要通知调试器清空旧记录。 */
    @Override
    public List<BreakpointResult> setBreakpoints(Path resolvedFile, String relativePath, List<BreakpointSpec> specs) {
        ensureActive();
        String normRel = relativePath.replace('\\', '/');
        Path canonical = canonicalPath(resolvedFile);
        PreparedBreakpoints prepared = DapProtocolMapper.prepareBreakpoints(normRel, specs);

        // 调试器按真实路径定位文件，编辑器仍用项目相对路径显示。
        Map<String, Object> source = Map.of("path", canonical.toString(), "name", canonical.getFileName().toString());
        JsonNode returned =
            transport.sendRequest("setBreakpoints", Map.of("source", source, "breakpoints", prepared.getWireBreakpoints()))
                .path("breakpoints");
        // 远端只收到启用的断点，回给界面前把禁用项的状态也补上。
        List<BreakpointResult> results = DapProtocolMapper.mapBreakpointResults(normRel, prepared.getEnabledSpecs(),
            returned, prepared.getDisabledResults());
        if (results.isEmpty()) {
            breakpointsByPath.remove(normRel);
        } else {
            breakpointsByPath.put(normRel, results);
        }
        return results;
    }

    /** 沿用握手时协商出的选项名，适配器接受后才通知界面切换状态。 */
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

    /** 先请求正常断开，等不到答复也要关闭管道和本地适配器进程。 */
    @Override
    protected void doShutdown(boolean terminateTarget) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            // 是否终止被调试程序由调用方选择，和是否清理适配器是两件事。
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

    /** 未指定线程就查这次暂停的线程，顺带记住栈顶供求值使用。 */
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

    /** 展开对象时已有引用，首次显示变量时则得先查当前栈帧有哪些作用域。 */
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
        // 记下变量属于哪个作用域，用户稍后改值时还要把这个编号发回去。
        Map<String, Integer> varToScope = new ConcurrentHashMap<>();
        List<VariableInfo> out = new ArrayList<>();
        for (ScopeRef scope : scopes) {
            // 已经取到变量时就不主动展开代价高的作用域。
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

    /** 修改变量要提供它所属的作用域，只有变量名不足以区分不同层里的同名声明。 */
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
        // 这里要传父容器的编号，不能拿变量值自身的引用替代。
        int containerRef = resolveVariableContainerRef(frameId, scope, cleanName);
        if (containerRef <= 0) {
            return SetVariableResult.failure(cleanName, "未找到可修改变量所属作用域");
        }
        try {
            JsonNode body = transport.sendRequest("setVariable",
                Map.of("variablesReference", containerRef, "name", cleanName, "value", value));
            // 调试器可能把输入转成目标类型，界面优先显示写回后的值。
            return SetVariableResult.success(cleanName, body.path("value").asString(value),
                body.path("type").asString("unknown"));
        } catch (RuntimeException e) {
            return SetVariableResult.failure(cleanName, e.getMessage());
        }
    }

    /** 在指定的暂停帧求值，表达式出错时保留调试器返回的原因。 */
    @Override
    public EvaluateResult evaluate(String frameId, String expression) {
        ensurePaused();
        if (expression == null || expression.isBlank()) {
            return EvaluateResult.failure("表达式不能为空");
        }
        try {
            JsonNode body =
                transport.sendRequest("evaluate", DapProtocolMapper.buildEvaluateArguments(expression, resolveFrameId(frameId)));
            // 返回值也可能是对象，留下引用让用户像看普通变量一样展开。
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

    /** 指定了作用域编号就直接用，否则查上次列变量时记下的归属，最后再按名称找。 */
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

    /** 优先用用户选中的帧，没给帧号才从缓存或当前调用栈里找栈顶。 */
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

    /** 恢复执行后原来那批变量编号已经不可靠，下次暂停时重新查。 */
    private void markRunning(String reason) {
        scopesByFrame.clear();
        varScopeByFrame.clear();
        currentLocation = null;
        lastPauseDescription = null;
        state = DebugSessionState.RUNNING;
        events.emit("resumed", reason, String.valueOf(pausedThreadId), null, Map.of());
    }

    /** 调试命令发出去以后，程序自己继续、暂停或退出也能通过事件通知界面。 */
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

    /** 先记住暂停原因，再另起任务取栈顶，避免读消息的线程停下来等自己收回包。 */
    private void onStoppedEvent(JsonNode body) {
        pausedThreadId = body.path("threadId").asInt(pausedThreadId);
        String reason = body.path("reason").asString("paused");
        String desc = body.path("description").asString(body.path("text").asString(""));
        lastPauseReason = reason;
        lastPauseDescription = desc.isBlank() ? null : desc;
        // 同一线程再次停下也可能已进了另一个函数，旧的变量归属不能复用。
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
                // 即使拿不到源码位置也要发暂停事件，否则用户无法知道程序为什么不动了。
                events.emit("paused", reason, String.valueOf(pausedThreadId), currentLocation, extra);
            });
        } catch (RejectedExecutionException e) {
            log.debug("DAP 事件工作线程已关闭: {}", e.getMessage());
        }
    }

    /** 适配器可能在握手期间就退出，别让启动流程继续等初始化通知。 */
    private void finishTerminated(String reason) {
        initializedEvent.completeExceptionally(new IllegalStateException("DAP 会话已结束: " + reason));
        eventWorker.shutdownNow();
        transitionTerminated(reason);
    }
}
