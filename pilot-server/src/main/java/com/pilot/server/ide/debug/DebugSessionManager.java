package com.pilot.server.ide.debug;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.ide.debug.DebugModels.AiDebugSnapshot;
import com.pilot.server.ide.debug.DebugModels.AttachRequest;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.BreakpointsRequest;
import com.pilot.server.ide.debug.DebugModels.DebugEvent;
import com.pilot.server.ide.debug.DebugModels.DebugRuntime;
import com.pilot.server.ide.debug.DebugModels.DebugSessionDetail;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.DebugSessionSummary;
import com.pilot.server.ide.debug.DebugModels.EvaluateRequest;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.ExceptionBreakpointState;
import com.pilot.server.ide.debug.DebugModels.LaunchDebugRequest;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.DebugModels.SetVariableRequest;
import com.pilot.server.ide.debug.DebugModels.SetVariableResult;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;
import com.pilot.server.ide.debug.StdioDapDebugAdapter.DapInitConfig;

/** 调试会话管理器：负责工作区路径安全校验、多语言适配器生命周期、原子 Launch+Attach、SSE 事件广播、AI 现场快照与关闭时进程回收。 */
@Service
public class DebugSessionManager {
    private static final Logger LOG = LoggerFactory.getLogger(DebugSessionManager.class);
    private static final int MAX_RETAINED_TERMINATED = 24;
    private static final int LAUNCH_ATTACH_TIMEOUT_MS = 12_000;
    private static final long SSE_HEARTBEAT_SECONDS = 15L;
    private static final String DIRECT_SESSION_ID = "direct";

    private final ConcurrentHashMap<String, ManagedSession> sessions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "pilot-debug-sse-heartbeat");
        thread.setDaemon(true);
        return thread;
    });

    /** 列出指定会话关联的全部调试会话（按启动时间倒序）。 */
    public List<DebugSessionSummary> listSessions(String sessionId) {
        return sessions.values().stream().filter(s -> sessionId.equals(s.sessionId))
            .sorted(Comparator.comparingLong((ManagedSession s) -> s.adapter.startedAt()).reversed())
            .map(ManagedSession::summary).toList();
    }

    /** Launch 模式启动调试会话（严格校验 workdir、script、classpath 与初始断点路径均位于工作区内）。 */
    public DebugSessionSummary launch(String sessionId, Path workspaceRoot, LaunchRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("缺少启动参数");
        }
        DebugRuntime runtime = DebugRuntime.parse(request.runtime());
        PathValidator validator = new PathValidator(workspaceRoot);
        Path workdir = DebugAdapterSupport.resolveDirectory(validator, request.workdir());
        Map<Path, String> bpPaths =
            DebugAdapterSupport.validateBreakpointPaths(validator, request.initialBreakpoints());
        String debugId = "dbg-" + UUID.randomUUID().toString().substring(0, 8);

        DebugAdapter adapter = switch (runtime) {
            case JAVA -> {
                String classpath = DebugAdapterSupport.resolveValidatedClasspath(validator, request.classpath());
                yield JavaJdiDebugAdapter.launch(debugId, validator.root(), workdir, classpath, request, bpPaths);
            }
            case NODE -> {
                if (request.script() == null || request.script().isBlank()) {
                    throw new IllegalArgumentException("Node Launch 模式必须提供 script 路径");
                }
                Path script = validator.resolve(request.script().strip());
                if (!Files.isRegularFile(script)) {
                    throw new IllegalArgumentException("Node 脚本文件不存在: " + request.script());
                }
                yield NodeInspectorDebugAdapter.launch(debugId, validator.root(), workdir, script, request, bpPaths);
            }
            case DAP -> {
                if (request.args() == null || request.args().isEmpty()) {
                    throw new IllegalArgumentException("DAP Launch 模式必须提供适配器命令 args");
                }
                DapInitConfig cfg = new DapInitConfig(Map.of("cwd", workdir.toString()), request.initialBreakpoints(),
                    bpPaths, ExceptionBreakpointState.NONE, request.effectiveTimeoutMs());
                yield StdioDapDebugAdapter.launch(debugId, validator.root(), workdir, request.args(), cfg);
            }
        };
        return registerSession(sessionId, validator.root(), adapter).summary();
    }

    /** 原子化服务端 Launch + Attach：启动目标进程、轮询本机调试端口并附着，安装初始断点与异常断点，并注册子进程回收钩子。 */
    public DebugSessionSummary launchAndAttach(LaunchDebugRequest request) {
        if (request == null || request.workspace() == null || request.workspace().isBlank()) {
            throw new IllegalArgumentException("缺少启动工作区 workspace");
        }
        Path root = Path.of(request.workspace().strip()).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("工作区目录不存在: " + request.workspace());
        }
        return launchAndAttach(DIRECT_SESSION_ID, root, request);
    }

    public DebugSessionSummary launchAndAttach(String sessionId, Path workspaceRoot, LaunchDebugRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("缺少启动参数");
        }
        DebugRuntime runtime = DebugRuntime.parse(request.runtime());
        PathValidator validator = new PathValidator(workspaceRoot);
        Map<String, List<BreakpointSpec>> groupedBps =
            DebugAdapterSupport.groupAndValidateBreakpoints(validator, request.initialBreakpoints());
        Map<Path, String> bpPaths = DebugAdapterSupport.validateBreakpointPaths(validator, groupedBps);
        ExceptionBreakpointState initialExc =
            new ExceptionBreakpointState(request.shouldBreakOnCaught(), request.shouldBreakOnUncaught());
        String debugId = "dbg-" + UUID.randomUUID().toString().substring(0, 8);

        DebugAdapter adapter = runtime == DebugRuntime.DAP
            ? launchDapAtomic(debugId, validator.root(), request, groupedBps, bpPaths, initialExc)
            : launchPortAtomic(debugId, validator.root(), runtime, request, groupedBps, bpPaths, initialExc);
        return registerSession(sessionId, validator.root(), adapter).summary();
    }

    private DebugAdapter launchDapAtomic(String debugId, Path root, LaunchDebugRequest req,
        Map<String, List<BreakpointSpec>> groupedBps, Map<Path, String> bpPaths, ExceptionBreakpointState initialExc) {
        List<String> dapCmd = DebugAdapterSupport.resolveDapCommand(req);
        DapInitConfig cfg = new DapInitConfig(Map.of("cwd", root.toString()), groupedBps, bpPaths, initialExc,
            LAUNCH_ATTACH_TIMEOUT_MS);
        StdioDapDebugAdapter adapter = StdioDapDebugAdapter.launch(debugId, root, root, dapCmd, cfg);
        Process child = adapter.launchedProcess;
        adapter.addTerminateHook(() -> ProcessSupport.terminate(child));
        return adapter;
    }

    private DebugAdapter launchPortAtomic(String debugId, Path root, DebugRuntime runtime, LaunchDebugRequest req,
        Map<String, List<BreakpointSpec>> groupedBps, Map<Path, String> bpPaths, ExceptionBreakpointState initialExc) {
        if (req.command() == null || req.command().isBlank()) {
            throw new IllegalArgumentException("Launch+Attach 必须提供启动命令 command");
        }
        int port = req.port() != null && req.port() > 0 ? req.port() : DebugAdapter.allocateFreePort();
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("调试端口超出有效范围（1-65535）: " + port);
        }
        String expanded = req.command().strip().replace("{{DEBUG_PORT}}", String.valueOf(port));
        StringBuilder stderr = new StringBuilder();
        DebugAdapter.ProcessContext proc =
            DebugAdapter.launchProcessContext(debugId, ProcessSupport.shell(expanded), root, null, stderr);
        try {
            AttachRequest attachReq =
                new AttachRequest(runtime.wire(), "127.0.0.1", port, LAUNCH_ATTACH_TIMEOUT_MS, groupedBps);
            DebugAdapter adapter = runtime == DebugRuntime.JAVA
                ? JavaJdiDebugAdapter.attachManaged(debugId, root, attachReq, proc, stderr, bpPaths, initialExc)
                : NodeInspectorDebugAdapter.attachManaged(debugId, root, attachReq, proc, stderr, bpPaths, initialExc);
            Process child = proc.process();
            adapter.addTerminateHook(() -> ProcessSupport.terminate(child));
            return adapter;
        } catch (RuntimeException e) {
            ProcessSupport.terminate(proc.process());
            throw e;
        }
    }

    /** Attach 模式附着到运行中的 JVM 或 Node.js 进程。 */
    public DebugSessionSummary attach(String sessionId, Path workspaceRoot, AttachRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("缺少附着参数");
        }
        DebugRuntime runtime = DebugRuntime.parse(request.runtime());
        PathValidator validator = new PathValidator(workspaceRoot);
        Map<Path, String> bpPaths =
            DebugAdapterSupport.validateBreakpointPaths(validator, request.initialBreakpoints());
        String debugId = "dbg-" + UUID.randomUUID().toString().substring(0, 8);

        DebugAdapter adapter = switch (runtime) {
            case JAVA -> JavaJdiDebugAdapter.attach(debugId, validator.root(), request, bpPaths);
            case NODE -> NodeInspectorDebugAdapter.attach(debugId, validator.root(), request, bpPaths);
            case DAP -> throw new IllegalArgumentException("Stdio DAP 适配器请使用 Launch 模式启动");
        };
        return registerSession(sessionId, validator.root(), adapter).summary();
    }

    /** 查询单个调试会话的完整状态（摘要、线程、栈帧、断点、异常断点与近期输出）。 */
    public DebugSessionDetail detail(String sessionId, String debugId) {
        return toDetail(requireSession(sessionId, debugId));
    }

    public DebugSessionDetail detailByDebugId(String debugId) {
        return toDetail(requireByDebugId(debugId));
    }

    private DebugSessionDetail toDetail(ManagedSession managed) {
        DebugAdapter adapter = managed.adapter;
        List<StackFrameInfo> frames =
            adapter.state() == DebugSessionState.PAUSED ? adapter.frames(adapter.currentThreadId()) : List.of();
        return new DebugSessionDetail(managed.summary(), adapter.threads(), frames, adapter.allBreakpoints(),
            adapter.recentOutput(80), adapter.exceptionBreakpoints());
    }

    /** 订阅实时调试事件流（SSE）；支持心跳保活、断线自动摘除与会话终止自动收尾。 */
    public SseEmitter subscribeEvents(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        SseEmitter emitter = new SseEmitter(0L);
        EmitterClient client = new EmitterClient(emitter);
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> pingRef = new AtomicReference<>();

        Runnable cleanup = () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            ScheduledFuture<?> ping = pingRef.get();
            if (ping != null) {
                ping.cancel(false);
            }
            managed.clients.remove(client);
            try {
                emitter.complete();
            } catch (IllegalStateException e) {
                LOG.debug("SSE emitter 已完成: {}", e.getMessage());
            }
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(err -> cleanup.run());
        managed.clients.add(client);

        sendInitialSnapshot(managed, client, cleanup);
        if (!closed.get()) {
            ScheduledFuture<?> scheduled = heartbeat.scheduleAtFixedRate(() -> {
                if (closed.get() || !client.sendComment("ping")) {
                    cleanup.run();
                }
            }, SSE_HEARTBEAT_SECONDS, SSE_HEARTBEAT_SECONDS, TimeUnit.SECONDS);
            pingRef.set(scheduled);
            if (closed.get()) {
                scheduled.cancel(false);
            }
        }
        return emitter;
    }

    /** 按工作区文件批量同步断点（路径经 {@link PathValidator} 严格校验）。 */
    public List<BreakpointResult> setBreakpoints(String sessionId, String debugId, BreakpointsRequest request) {
        if (request == null || request.path() == null || request.path().isBlank()) {
            throw new IllegalArgumentException("缺少断点文件路径 path");
        }
        ManagedSession managed = requireSession(sessionId, debugId);
        PathValidator validator = new PathValidator(managed.workspaceRoot);
        Path resolved = validator.resolve(request.path().strip());
        String relative = validator.display(resolved);
        return managed.adapter.setBreakpoints(resolved, relative, request.breakpoints());
    }

    /** 配置当前调试会话的异常断点开关（已捕获 / 未捕获异常）。 */
    public ExceptionBreakpointState setExceptionBreakpoints(String sessionId, String debugId,
        ExceptionBreakpointState state) {
        ExceptionBreakpointState req = state == null ? ExceptionBreakpointState.NONE : state;
        return requireSession(sessionId, debugId).adapter.setExceptionBreakpoints(req.caught(), req.uncaught());
    }

    public ExceptionBreakpointState setExceptionBreakpointsByDebugId(String debugId, ExceptionBreakpointState state) {
        ExceptionBreakpointState req = state == null ? ExceptionBreakpointState.NONE : state;
        return requireByDebugId(debugId).adapter.setExceptionBreakpoints(req.caught(), req.uncaught());
    }

    public DebugSessionSummary resume(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.adapter.resume();
        return managed.summary();
    }

    public DebugSessionSummary stepOver(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.adapter.stepOver();
        return managed.summary();
    }

    public DebugSessionSummary stepInto(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.adapter.stepInto();
        return managed.summary();
    }

    public DebugSessionSummary stepOut(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.adapter.stepOut();
        return managed.summary();
    }

    public DebugSessionSummary pause(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.adapter.pause();
        return managed.summary();
    }

    public DebugSessionSummary terminate(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.adapter.terminate();
        return managed.summary();
    }

    public DebugSessionSummary terminateByDebugId(String debugId) {
        ManagedSession managed = requireByDebugId(debugId);
        managed.adapter.terminate();
        return managed.summary();
    }

    public DebugSessionSummary disconnect(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.adapter.disconnect();
        return managed.summary();
    }

    public DebugSessionSummary disconnectByDebugId(String debugId) {
        ManagedSession managed = requireByDebugId(debugId);
        managed.adapter.disconnect();
        return managed.summary();
    }

    public List<StackFrameInfo> frames(String sessionId, String debugId, String threadId) {
        return requireSession(sessionId, debugId).adapter.frames(threadId);
    }

    public List<VariableInfo> variables(String sessionId, String debugId, String frameId, String variablesReference) {
        return requireSession(sessionId, debugId).adapter.variables(frameId, variablesReference);
    }

    /** 运行暂停态修改指定栈帧或作用域内的变量值。 */
    public SetVariableResult setVariable(String sessionId, String debugId, SetVariableRequest request) {
        return applySetVariable(requireSession(sessionId, debugId), request);
    }

    public SetVariableResult setVariableByDebugId(String debugId, SetVariableRequest request) {
        return applySetVariable(requireByDebugId(debugId), request);
    }

    private static SetVariableResult applySetVariable(ManagedSession managed, SetVariableRequest request) {
        if (request == null || request.name() == null || request.name().isBlank()) {
            throw new IllegalArgumentException("缺少变量名 name");
        }
        return managed.adapter.setVariable(request.frameId(), request.scope(), request.name(), request.value());
    }

    public EvaluateResult evaluate(String sessionId, String debugId, EvaluateRequest request) {
        if (request == null || request.expression() == null || request.expression().isBlank()) {
            throw new IllegalArgumentException("缺少待求值表达式 expression");
        }
        return requireSession(sessionId, debugId).adapter.evaluate(request.frameId(), request.expression());
    }

    /** 一键采集当前暂停现场快照（前后 30 行源码 + 调用栈 + 局部变量 + 最近 40 行输出 + Agent 提示词）。 */
    public AiDebugSnapshot aiSnapshot(String sessionId, String debugId, String frameId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        return buildAiSnapshot(managed.workspaceRoot, managed.adapter, frameId);
    }

    /** 构造可直接发给 Pilot Agent 的断点现场快照（同时可供集成测试直接复用）。 */
    static AiDebugSnapshot buildAiSnapshot(Path workspaceRoot, DebugAdapter adapter, String frameId) {
        return DebugSnapshotBuilder.build(workspaceRoot, adapter, frameId);
    }

    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void shutdownAll() {
        for (ManagedSession managed : sessions.values()) {
            try {
                managed.adapter.close();
            } catch (RuntimeException e) {
                LOG.debug("关闭调试会话异常 debugId={}: {}", managed.debugId, e.getMessage());
            }
            managed.completeAllClients();
        }
        sessions.clear();
        heartbeat.shutdownNow();
    }

    /** 包内注册测试或外部创建的适配器实例，便于测试覆盖生命周期与控制面接口。 */
    DebugSessionSummary registerAdapter(String sessionId, Path workspaceRoot, DebugAdapter adapter) {
        return registerSession(sessionId, workspaceRoot, adapter).summary();
    }

    private ManagedSession registerSession(String sessionId, Path workspaceRoot, DebugAdapter adapter) {
        ManagedSession managed = new ManagedSession(adapter.debugId(), sessionId, workspaceRoot, adapter);
        adapter.addEventListener(event -> {
            managed.broadcast(event);
            if ("terminated".equals(event.type())) {
                managed.completeAllClients();
                pruneTerminatedSessions();
            }
        });
        sessions.put(managed.debugId, managed);
        pruneTerminatedSessions();
        return managed;
    }

    private ManagedSession requireSession(String sessionId, String debugId) {
        ManagedSession managed = sessions.get(debugId);
        if (managed == null || !managed.sessionId.equals(sessionId)) {
            throw new NoSuchElementException("调试会话不存在: " + debugId);
        }
        return managed;
    }

    private ManagedSession requireByDebugId(String debugId) {
        ManagedSession managed = sessions.get(debugId);
        if (managed == null) {
            throw new NoSuchElementException("调试会话不存在: " + debugId);
        }
        return managed;
    }

    private void pruneTerminatedSessions() {
        List<ManagedSession> ended = sessions.values().stream()
            .filter(
                s -> s.adapter.state() == DebugSessionState.TERMINATED || s.adapter.state() == DebugSessionState.FAILED)
            .sorted(Comparator.comparingLong((ManagedSession s) -> s.adapter.startedAt()).reversed()).toList();
        for (int i = MAX_RETAINED_TERMINATED; i < ended.size(); i++) {
            sessions.remove(ended.get(i).debugId);
        }
    }

    private static void sendInitialSnapshot(ManagedSession managed, EmitterClient client, Runnable cleanup) {
        DebugAdapter adapter = managed.adapter;
        if (adapter.state() == DebugSessionState.PAUSED) {
            DebugEvent synthetic = new DebugEvent(0L, "paused", System.currentTimeMillis(), adapter.debugId(),
                adapter.lastPauseReason() == null ? "paused" : adapter.lastPauseReason(), adapter.currentThreadId(),
                adapter.currentLocation(), Map.of("replay", true));
            if (!client.sendEvent("paused", Jsons.toJson(synthetic))) {
                cleanup.run();
            }
        } else if (adapter.state() == DebugSessionState.TERMINATED) {
            DebugEvent synthetic = new DebugEvent(0L, "terminated", System.currentTimeMillis(), adapter.debugId(),
                "terminated", null, null, Map.of("replay", true));
            client.sendEvent("terminated", Jsons.toJson(synthetic));
            cleanup.run();
        } else if (!client.sendComment("connected")) {
            cleanup.run();
        }
    }

    private static final class ManagedSession {
        final String debugId;
        final String sessionId;
        final Path workspaceRoot;
        final DebugAdapter adapter;
        final CopyOnWriteArrayList<EmitterClient> clients = new CopyOnWriteArrayList<>();

        ManagedSession(String debugId, String sessionId, Path workspaceRoot, DebugAdapter adapter) {
            this.debugId = debugId;
            this.sessionId = sessionId;
            this.workspaceRoot = workspaceRoot;
            this.adapter = adapter;
        }

        DebugSessionSummary summary() {
            return new DebugSessionSummary(debugId, sessionId, adapter.runtime().wire(), adapter.mode().wire(),
                adapter.state().wire(), adapter.label(), adapter.target(), adapter.currentThreadId(),
                adapter.currentLocation(), adapter.startedAt(), adapter.endedAt(), adapter.errorMessage(),
                adapter.exceptionBreakpoints());
        }

        void broadcast(DebugEvent event) {
            String json = Jsons.toJson(event);
            for (EmitterClient client : clients) {
                if (!client.sendEvent(event.type(), json)) {
                    clients.remove(client);
                }
            }
        }

        void completeAllClients() {
            for (EmitterClient client : clients) {
                clients.remove(client);
                client.complete();
            }
        }
    }

    private static final class EmitterClient {
        private final SseEmitter emitter;
        private final Object lock = new Object();

        EmitterClient(SseEmitter emitter) {
            this.emitter = emitter;
        }

        boolean sendEvent(String name, String data) {
            synchronized (lock) {
                try {
                    emitter.send(SseEmitter.event().name(name).data(data));
                    return true;
                } catch (Exception e) {
                    LOG.debug("推送调试 SSE 事件失败 name={}: {}", name, e.getMessage());
                    return false;
                }
            }
        }

        boolean sendComment(String comment) {
            synchronized (lock) {
                try {
                    emitter.send(SseEmitter.event().comment(comment));
                    return true;
                } catch (Exception e) {
                    LOG.debug("推送调试 SSE 心跳失败: {}", e.getMessage());
                    return false;
                }
            }
        }

        void complete() {
            synchronized (lock) {
                try {
                    emitter.complete();
                } catch (IllegalStateException e) {
                    LOG.debug("关闭 SSE 连接时已完成: {}", e.getMessage());
                }
            }
        }
    }
}
