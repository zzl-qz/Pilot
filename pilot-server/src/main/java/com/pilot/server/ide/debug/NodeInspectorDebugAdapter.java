package com.pilot.server.ide.debug;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pilot.kit.util.Checks;
import com.pilot.server.ide.debug.DebugModels.AttachRequest;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.DebugMode;
import com.pilot.server.ide.debug.DebugModels.DebugRuntime;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.DebugThread;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.ExceptionBreakpointState;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.DebugModels.SetVariableResult;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;
import com.pilot.server.ide.debug.NodeBreakpointRegistry.NodeBp;
import com.pilot.server.ide.debug.NodeCdpSupport.CachedFrame;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * 基于 JDK 内置 WebSocket 的 Node.js V8 Inspector (CDP) 调试适配器；
 * 帧传输下沉至 {@link NodeCdpTransport}，断点注册与延迟绑定下沉至 {@link NodeBreakpointRegistry}。
 */
@Slf4j
class NodeInspectorDebugAdapter extends DebugAdapter {

    private static final String MAIN_THREAD_ID = "node-main"; // V8 主线程固定标识
    private static final int MAX_TCP_PORT = 65_535; // 有效 TCP 端口上限

    private final boolean stopOnEntry; // 是否在启动首行暂停
    private final AtomicBoolean awaitingInitialStartPause; // 是否等待忽略 --inspect-brk 初始暂停
    private final NodeCdpTransport transport; // CDP WebSocket 传输层
    private final NodeBreakpointRegistry breakpointRegistry = new NodeBreakpointRegistry(); // Node 断点注册表
    private final ConcurrentHashMap<String, String> scriptsById = new ConcurrentHashMap<>(); // scriptId -> URL 映射
    private final ExecutorService worker; // 暂停与退出事件异步处理单线程执行器
    private volatile int defaultContextId = 1; // 默认执行上下文 ID
    private volatile List<CachedFrame> pausedFrames = List.of(); // 当前暂停态调用栈缓存

    /** 启动时 Node 会先停一下，记住是否要替用户自动跳过这次暂停。 */
    private NodeInspectorDebugAdapter(AdapterTarget meta, ProcessContext proc, boolean stopOnEntry) {
        super(meta, proc);
        this.stopOnEntry = stopOnEntry;
        this.awaitingInitialStartPause = new AtomicBoolean(!stopOnEntry);
        this.worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon(true).name("pilot-node-cdp-" + meta.getDebugId()).factory());
        this.transport = new NodeCdpTransport(meta.getDebugId(), this::onCdpEvent, this::cleanupAndTerminate);
    }

    /** 启动脚本后先向本机调试端口询问连接地址，再按用户选择决定要不要停在入口。 */
    static NodeInspectorDebugAdapter launch(String debugId, Path workspaceRoot, Path workdir, Path resolvedScript,
        LaunchRequest req, Map<Path, String> bpPaths) {
        int port = allocateFreePort();
        List<String> cmd = NodeCdpSupport.buildLaunchCommand(port, resolvedScript, req);
        StringBuilder stderr = new StringBuilder();
        ProcessContext proc = launchProcessContext(debugId, cmd, workdir, req.env(), stderr);
        try {
            // 启动脚本不代表调试服务已就绪，还得等它给出实际的 WebSocket 地址。
            String wsUrl =
                NodeCdpSupport.discoverWsUrl("127.0.0.1", port, req.effectiveTimeoutMs(), proc.getProcess(), stderr);
            String label = resolvedScript.getFileName() == null ? resolvedScript.toString()
                : resolvedScript.getFileName().toString();
            return connectAndInit(
                new AdapterTarget(debugId, DebugRuntime.NODE, DebugMode.LAUNCH, workspaceRoot, label,
                    "127.0.0.1:" + port),
                proc, req.shouldStopOnEntry(), wsUrl, req.initialBreakpoints(), bpPaths, ExceptionBreakpointState.NONE);
        } catch (RuntimeException e) {
            // 初始化没完成就没有会话可以点停止，这里得收回子进程。
            destroyProcessTree(proc.getProcess());
            throw e;
        }
    }

    static NodeInspectorDebugAdapter attach(String debugId, Path workspaceRoot, AttachRequest req,
        Map<Path, String> bpPaths) {
        return attachManaged(debugId, workspaceRoot, req, ProcessContext.detached(debugId), null, bpPaths,
            ExceptionBreakpointState.NONE);
    }

    /** 外部进程和服务端刚启动的进程都能连接，但结束时只有后者归我们清理。 */
    static NodeInspectorDebugAdapter attachManaged(String debugId, Path workspaceRoot, AttachRequest req,
        ProcessContext proc, StringBuilder stderr, Map<Path, String> bpPaths, ExceptionBreakpointState initialExc) {
        Checks.isTrue(req.port() != null && req.port() >= 1 && req.port() <= MAX_TCP_PORT,
            "Attach 模式必须提供有效端口（1-65535）");
        String host = req.effectiveHost();
        Process child = proc == null ? null : proc.getProcess();
        String wsUrl = NodeCdpSupport.discoverWsUrl(host, req.port(), req.effectiveTimeoutMs(), child, stderr);
        String addr = host + ":" + req.port();
        DebugMode mode = child != null ? DebugMode.LAUNCH : DebugMode.ATTACH;
        String label = (child != null ? "Launch " : "Attach ") + addr;
        return connectAndInit(new AdapterTarget(debugId, DebugRuntime.NODE, mode, workspaceRoot, label, addr),
            proc == null ? ProcessContext.detached(debugId) : proc, false, wsUrl, req.initialBreakpoints(), bpPaths,
            initialExc);
    }

    /** 连上 Inspector 后先配置断点，再让等待调试器的脚本开始运行。 */
    private static NodeInspectorDebugAdapter connectAndInit(AdapterTarget meta, ProcessContext proc,
        boolean stopOnEntry, String wsUrl, Map<String, List<BreakpointSpec>> initialBps, Map<Path, String> paths,
        ExceptionBreakpointState initialExc) {
        NodeInspectorDebugAdapter adapter = new NodeInspectorDebugAdapter(meta, proc, stopOnEntry);
        try {
            adapter.transport.connect(wsUrl);
            adapter.transport.send("Debugger.enable", Map.of());
            adapter.transport.send("Runtime.enable", Map.of());
            adapter.state = DebugSessionState.RUNNING;
            // 脚本一放行就可能执行到第一行，普通断点和异常断点都得提前装好。
            adapter.installInitialBreakpoints(initialBps, paths);
            if (initialExc != null && (initialExc.caught() || initialExc.uncaught())) {
                adapter.setExceptionBreakpoints(initialExc.caught(), initialExc.uncaught());
            }
            adapter.transport.send("Runtime.runIfWaitingForDebugger", Map.of());
            return adapter;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // 初始化失败也要关闭连接，不能顺带终止用户原本就在跑的程序。
            adapter.doShutdown(meta.getMode() == DebugMode.LAUNCH);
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
        return breakpointRegistry.replaceBreakpoints(transport, resolvedFile, relativePath, specs);
    }

    /** Node 不能单独选择仅捕获的异常，要求捕获时暂停就得监听全部异常。 */
    @Override
    public ExceptionBreakpointState setExceptionBreakpoints(boolean caught, boolean uncaught) {
        ensureActive();
        String pauseState = "none";
        if (caught) {
            pauseState = "all";
        } else if (uncaught) {
            pauseState = "uncaught";
        }
        transport.send("Debugger.setPauseOnExceptions", Map.of("state", pauseState));
        ExceptionBreakpointState next = new ExceptionBreakpointState(caught, uncaught);
        this.exceptionBreakpoints = next;
        events.emit("exception_breakpoints", "updated", null, null, Map.of("caught", caught, "uncaught", uncaught));
        return next;
    }

    @Override
    public Map<String, List<BreakpointResult>> allBreakpoints() {
        return breakpointRegistry.allBreakpoints();
    }

    @Override
    public void resume() {
        ensureActive();
        transport.send("Debugger.resume", Map.of());
    }

    @Override
    protected void doStep(StepKind kind) {
        ensurePaused();
        transport.send(switch (kind) {
            case OVER -> "Debugger.stepOver";
            case INTO -> "Debugger.stepInto";
            case OUT -> "Debugger.stepOut";
        }, Map.of());
    }

    @Override
    public void pause() {
        ensureActive();
        if (state != DebugSessionState.PAUSED) {
            transport.send("Debugger.pause", Map.of());
        }
    }

    @Override
    protected void doShutdown(boolean terminateTarget) {
        closeAndCleanup(terminateTarget, terminateTarget ? "terminated" : "disconnected", "Node 调试会话已关闭");
    }

    /** 收到结束事件和用户主动断开可能同时发生，只让先到的一方清理。 */
    private void closeAndCleanup(boolean terminateTarget, String reason, String message) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        IllegalStateException err = new IllegalStateException(message);
        transport.close(err);
        if (terminateTarget && launchedProcess != null) {
            destroyProcessTree(launchedProcess);
        }
        cleanupAndTerminate(reason, err);
    }

    @Override
    public List<DebugThread> threads() {
        return state == DebugSessionState.TERMINATED || state == DebugSessionState.FAILED ? List.of()
            : List.of(new DebugThread(MAIN_THREAD_ID, "main", state.wire(), state == DebugSessionState.PAUSED, true));
    }

    @Override
    public List<StackFrameInfo> frames(String threadId) {
        ensureActive();
        return pausedFrames.stream().map(CachedFrame::getInfo).toList();
    }

    /** 展开对象按引用取属性，首次打开变量面板则把当前栈帧的作用域合起来。 */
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
        // 普通调用里的 this 可以展开，全局对象就不把它塞进局部变量列表了。
        if (frame.getThisObjectId() != null && !"global".equals(frame.getThisClassName())) {
            merged.put("this", new VariableInfo("this", frame.getThisSummary(), frame.getThisType(),
                frame.getThisObjectId(), true));
        }
        // 同名变量保留最先遇到的那一个，避免外层声明把内层值盖掉。
        frame.getScopeObjectIds().forEach(oid -> fetchProperties(oid).forEach(v -> merged.putIfAbsent(v.name(), v)));
        return List.copyOf(merged.values());
    }

    /** 在选中的调用位置执行赋值，避免改到另一个函数里的同名变量。 */
    @Override
    public SetVariableResult setVariable(String frameId, String scope, String name, String value) {
        ensurePaused();
        // 变量名要拼到赋值号左边，只允许单个标识符。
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
        // 右边可能是整段表达式，加括号后交给当前帧计算。
        EvaluateResult res = evaluateOnCallFrame(frame.getInfo().frameId(), cleanName + " = (" + value.strip() + ")");
        if (!res.ok()) {
            return SetVariableResult.failure(cleanName, res.error());
        }
        return SetVariableResult.success(cleanName, res.value(), res.type());
    }

    /** 没有可用的暂停帧时不要退到全局求值，两处能看到的变量可能不同。 */
    @Override
    public EvaluateResult evaluate(String frameId, String expression) {
        ensurePaused();
        if (expression == null || expression.isBlank()) {
            return EvaluateResult.failure("表达式不能为空");
        }
        CachedFrame frame = findFrame(frameId);
        return frame == null ? EvaluateResult.failure("当前没有可用的调用栈帧")
            : evaluateOnCallFrame(frame.getInfo().frameId(), expression);
    }

    /** 让 Node 在指定栈帧中计算，返回对象引用以便继续展开。 */
    private EvaluateResult evaluateOnCallFrame(String callFrameId, String expression) {
        try {
            JsonNode res = transport.send("Debugger.evaluateOnCallFrame", Map.of("callFrameId", callFrameId,
                "expression", expression, "returnByValue", false, "generatePreview", true));
            // 命令收到了回复，表达式本身仍可能抛出异常。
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

    /** 只查对象自己拥有的属性，不沿原型链把继承成员都拉回来。 */
    private List<VariableInfo> fetchProperties(String objectId) {
        JsonNode list = transport.send("Runtime.getProperties", Map.of("objectId", objectId, "ownProperties", true,
            "accessorPropertiesOnly", false, "generatePreview", true)).path("result");
        return NodeCdpSupport.parseProperties(list);
    }

    /** 没指定位置或原帧已找不到时，优先展示这次暂停的栈顶。 */
    private CachedFrame findFrame(String frameId) {
        List<CachedFrame> current = pausedFrames;
        if (current.isEmpty()) {
            return null;
        }
        return current.stream().filter(f -> f.getInfo().frameId().equals(frameId)).findFirst().orElse(current.get(0));
    }

    /** 处理 Node 主动上报的脚本加载、执行状态和控制台输出。 */
    private void onCdpEvent(String method, JsonNode params) {
        switch (method) {
            case "Debugger.scriptParsed" -> {
                // 后面暂停时可能只给脚本编号，先把它对应的地址记下来。
                if (!params.path("scriptId").asString("").isEmpty() && !params.path("url").asString("").isEmpty()) {
                    scriptsById.put(params.path("scriptId").asString(), params.path("url").asString());
                }
            }
            case "Debugger.breakpointResolved" -> breakpointRegistry.onBreakpointResolved(params, events);
            // 暂停后可能还要请求求值，把这一步移出接收消息的线程才能继续收回包。
            case "Debugger.paused" -> submitWorker(() -> handlePaused(params));
            case "Debugger.resumed" -> {
                pausedFrames = List.of();
                currentLocation = null;
                lastPauseDescription = null;
                if (state != DebugSessionState.TERMINATED) {
                    state = DebugSessionState.RUNNING;
                    events.emit("resumed", "resume", MAIN_THREAD_ID, null, Map.of());
                }
            }
            case "Runtime.consoleAPICalled" ->
                appendOutput("error".equals(params.path("type").asString("log")) ? "stderr" : "console",
                    NodeCdpSupport.formatConsoleArgs(params.path("args")));
            case "Runtime.executionContextCreated" -> {
                if (params.path("context").path("auxData").path("isDefault").asBoolean(false)) {
                    defaultContextId = params.path("context").path("id").asInt(1);
                }
            }
            case "Runtime.executionContextDestroyed" -> {
                // 辅助执行环境也会销毁，只有默认环境结束才按脚本退出处理。
                if (params.path("executionContextId").asInt(-1) == defaultContextId) {
                    submitWorker(() -> closeAndCleanup(false, "exited", "Node 脚本执行完毕"));
                }
            }
            default -> log.trace("忽略未处理的 CDP 事件: {}", method);
        }
    }

    /** 检查之后线程池也可能刚好关掉，这时迟到的事件可以忽略。 */
    private void submitWorker(Runnable task) {
        if (closed.get() || worker.isShutdown()) {
            return;
        }
        try {
            worker.execute(task);
        } catch (RejectedExecutionException e) {
            log.debug("Node CDP 工作线程已关闭，忽略后续事件: {}", e.getMessage());
        }
    }

    /** 启动时的停顿和纯日志断点可以自动继续，真正需要用户处理的暂停才显示在界面上。 */
    private void handlePaused(JsonNode params) {
        String reason = params.path("reason").asString("other");
        List<String> hitIds = new ArrayList<>();
        params.path("hitBreakpoints").forEach(n -> hitIds.add(n.asString("")));
        // 第一次停下时也可能正好命中用户断点，有命中记录就不能自动跳过。
        boolean initialPause = awaitingInitialStartPause.getAndSet(false);
        if (!stopOnEntry && initialPause && hitIds.isEmpty()
            && ("Break on start".equals(reason) || (mode == DebugMode.LAUNCH && "other".equals(reason)))) {
            resumeQuietly("自动恢复 --inspect-brk 初始暂停失败");
            return;
        }
        List<CachedFrame> frames =
            NodeCdpSupport.parseCallFrames(params.path("callFrames"), workspaceRoot, scriptsById);
        List<NodeBp> hitBps = breakpointRegistry.findHitBreakpoints(hitIds);
        // 所有命中项都是日志断点时才输出后继续，不能跳过同一行的普通断点。
        if (!hitBps.isEmpty() && hitBps.stream().allMatch(bp -> bp.getSpec().hasLogMessage()) && !frames.isEmpty()) {
            String topId = frames.get(0).getInfo().frameId();
            hitBps.forEach(bp -> appendOutput("logpoint",
                interpolateLogMessage(bp.getSpec().logMessage(), expr -> evaluateOnCallFrame(topId, expr))));
            resumeQuietly("日志断点自动继续失败");
            return;
        }
        pausedFrames = frames;
        lastPauseReason = reason;
        Map<String, Object> extra = Map.of();
        // 同步异常和未处理的 Promise 拒绝都可能附带具体出错对象。
        if ("exception".equals(reason) || "promiseRejection".equals(reason)) {
            String desc = NodeCdpSupport.formatRemoteObject(params.path("data"), true);
            if (!desc.isBlank()) {
                lastPauseDescription = desc;
                extra = Map.of("description", desc, "exception", desc);
            }
        } else {
            lastPauseDescription = null;
        }
        currentLocation = frames.isEmpty() ? null : frames.get(0).getInfo();
        state = DebugSessionState.PAUSED;
        events.emit("paused", reason, MAIN_THREAD_ID, currentLocation, extra);
    }

    private void resumeQuietly(String errContext) {
        try {
            transport.send("Debugger.resume", Map.of());
        } catch (RuntimeException e) {
            log.debug("{}: {}", errContext, e.getMessage());
        }
    }

    /** 断线后不能再读取旧的栈帧，也没必要让在途的命令等到超时。 */
    private void cleanupAndTerminate(String reason, Throwable error) {
        transport.failPending(error);
        pausedFrames = List.of();
        worker.shutdownNow();
        transitionTerminated(reason);
    }
}
