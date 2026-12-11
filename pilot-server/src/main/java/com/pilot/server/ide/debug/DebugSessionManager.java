package com.pilot.server.ide.debug;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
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
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.ide.debug.DebugModels.AiDebugSnapshot;
import com.pilot.server.ide.debug.DebugModels.AttachRequest;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.BreakpointsRequest;
import com.pilot.server.ide.debug.DebugModels.ConsoleEntry;
import com.pilot.server.ide.debug.DebugModels.DebugEvent;
import com.pilot.server.ide.debug.DebugModels.DebugRuntime;
import com.pilot.server.ide.debug.DebugModels.DebugSessionDetail;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.DebugSessionSummary;
import com.pilot.server.ide.debug.DebugModels.EvaluateRequest;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.DebugModels.SourceContextLine;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

/** 调试会话管理器：负责工作区路径安全校验、多语言适配器生命周期、SSE 事件广播、AI 现场快照与关闭时进程回收。 */
@Service
public class DebugSessionManager {
    private static final Logger LOG = LoggerFactory.getLogger(DebugSessionManager.class);
    private static final int MAX_RETAINED_TERMINATED = 24;
    private static final int SNAPSHOT_CONTEXT_RADIUS = 30;
    private static final int SNAPSHOT_OUTPUT_LINES = 40;
    private static final long SSE_HEARTBEAT_SECONDS = 15L;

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
        Path workdir = resolveDirectory(validator, request.workdir());
        Map<Path, String> bpPaths = validateBreakpointPaths(validator, request.initialBreakpoints());
        String debugId = "dbg-" + UUID.randomUUID().toString().substring(0, 8);

        DebugAdapter adapter = switch (runtime) {
            case JAVA -> {
                String classpath = resolveValidatedClasspath(validator, request.classpath());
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
        };
        return registerSession(sessionId, validator.root(), adapter).summary();
    }

    /** Attach 模式附着到运行中的 JVM 或 Node.js 进程。 */
    public DebugSessionSummary attach(String sessionId, Path workspaceRoot, AttachRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("缺少附着参数");
        }
        DebugRuntime runtime = DebugRuntime.parse(request.runtime());
        PathValidator validator = new PathValidator(workspaceRoot);
        Map<Path, String> bpPaths = validateBreakpointPaths(validator, request.initialBreakpoints());
        String debugId = "dbg-" + UUID.randomUUID().toString().substring(0, 8);

        DebugAdapter adapter = switch (runtime) {
            case JAVA -> JavaJdiDebugAdapter.attach(debugId, validator.root(), request, bpPaths);
            case NODE -> NodeInspectorDebugAdapter.attach(debugId, validator.root(), request, bpPaths);
        };
        return registerSession(sessionId, validator.root(), adapter).summary();
    }

    /** 查询单个调试会话的完整状态（摘要、线程、栈帧、断点与近期输出）。 */
    public DebugSessionDetail detail(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        DebugAdapter adapter = managed.adapter;
        List<StackFrameInfo> frames =
            adapter.state() == DebugSessionState.PAUSED ? adapter.frames(adapter.currentThreadId()) : List.of();
        return new DebugSessionDetail(managed.summary(), adapter.threads(), frames, adapter.allBreakpoints(),
            adapter.recentOutput(80));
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

    public DebugSessionSummary disconnect(String sessionId, String debugId) {
        ManagedSession managed = requireSession(sessionId, debugId);
        managed.adapter.disconnect();
        return managed.summary();
    }

    public List<StackFrameInfo> frames(String sessionId, String debugId, String threadId) {
        return requireSession(sessionId, debugId).adapter.frames(threadId);
    }

    public List<VariableInfo> variables(String sessionId, String debugId, String frameId, String variablesReference) {
        return requireSession(sessionId, debugId).adapter.variables(frameId, variablesReference);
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
        if (adapter.state() != DebugSessionState.PAUSED) {
            throw new IllegalStateException("仅支持在断点或单步暂停态生成 AI 现场快照");
        }
        String threadId = adapter.currentThreadId();
        List<StackFrameInfo> callStack = adapter.frames(threadId);
        StackFrameInfo target = pickFrame(callStack, frameId, adapter.currentLocation());
        List<VariableInfo> locals = target == null ? List.of() : adapter.variables(target.frameId(), null);
        List<ConsoleEntry> recentOutput = adapter.recentOutput(SNAPSHOT_OUTPUT_LINES);
        List<SourceContextLine> sourceContext = readSourceContext(workspaceRoot, target);
        String reason = adapter.lastPauseReason() == null ? "paused" : adapter.lastPauseReason();
        AiDebugSnapshot draft = new AiDebugSnapshot(adapter.debugId(), adapter.runtime().wire(), adapter.state().wire(),
            reason, threadId, target, sourceContext, callStack, locals, recentOutput, "");
        String prompt = buildAgentPrompt(adapter.mode().wire(), draft);
        return new AiDebugSnapshot(draft.debugId(), draft.runtime(), draft.state(), draft.reason(), draft.threadId(),
            draft.location(), draft.sourceContext(), draft.callStack(), draft.locals(), draft.recentOutput(), prompt);
    }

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

    private static Path resolveDirectory(PathValidator validator, String rawDir) {
        if (rawDir == null || rawDir.isBlank()) {
            return validator.root();
        }
        Path dir = validator.resolve(rawDir.strip());
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("工作目录不存在或不是目录: " + rawDir);
        }
        return dir;
    }

    private static String resolveValidatedClasspath(PathValidator validator, String rawClasspath) {
        if (rawClasspath == null || rawClasspath.isBlank()) {
            return validator.root().toString();
        }
        List<String> entries = new ArrayList<>();
        for (String part : rawClasspath.split(Pattern.quote(File.pathSeparator))) {
            String trimmed = part.strip();
            if (!trimmed.isEmpty()) {
                entries.add(validator.resolve(trimmed).toString());
            }
        }
        return entries.isEmpty() ? validator.root().toString() : String.join(File.pathSeparator, entries);
    }

    private static Map<Path, String> validateBreakpointPaths(PathValidator validator,
        Map<String, List<BreakpointSpec>> initialBreakpoints) {
        if (initialBreakpoints == null || initialBreakpoints.isEmpty()) {
            return Map.of();
        }
        Map<Path, String> map = new LinkedHashMap<>();
        for (String rawPath : initialBreakpoints.keySet()) {
            Path resolved = validator.resolve(rawPath);
            map.put(resolved, validator.display(resolved));
        }
        return map;
    }

    private static StackFrameInfo pickFrame(List<StackFrameInfo> frames, String frameId, StackFrameInfo fallback) {
        if (frames == null || frames.isEmpty()) {
            return fallback;
        }
        if (frameId != null && !frameId.isBlank()) {
            return frames.stream().filter(f -> frameId.equals(f.frameId())).findFirst().orElse(frames.get(0));
        }
        return frames.get(0);
    }

    private static List<SourceContextLine> readSourceContext(Path workspaceRoot, StackFrameInfo location) {
        if (location == null || !location.inProject() || location.sourcePath() == null || location.line() < 1) {
            return List.of();
        }
        try {
            Path file = new PathValidator(workspaceRoot).resolve(location.sourcePath());
            if (!Files.isRegularFile(file)) {
                return List.of();
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int start = Math.max(1, location.line() - SNAPSHOT_CONTEXT_RADIUS);
            int end = Math.min(lines.size(), location.line() + SNAPSHOT_CONTEXT_RADIUS);
            List<SourceContextLine> out = new ArrayList<>(Math.max(0, end - start + 1));
            for (int lineNo = start; lineNo <= end; lineNo++) {
                out.add(new SourceContextLine(lineNo, lines.get(lineNo - 1), lineNo == location.line()));
            }
            return List.copyOf(out);
        } catch (IOException | RuntimeException e) {
            LOG.debug("读取断点源码上下文失败 {}: {}", location.sourcePath(), e.getMessage());
            return List.of();
        }
    }

    private static String buildAgentPrompt(String mode, AiDebugSnapshot snap) {
        StringBuilder sb = new StringBuilder();
        sb.append("### Debug Breakpoint Snapshot\n");
        sb.append("- Runtime: ").append(snap.runtime()).append(" (").append(mode).append(")\n");
        sb.append("- Pause Reason: ").append(snap.reason()).append(" | Thread: ")
            .append(snap.threadId() == null ? "unknown" : snap.threadId()).append('\n');
        StackFrameInfo location = snap.location();
        if (location != null) {
            sb.append("- Location: `").append(location.sourcePath()).append(':').append(location.line())
                .append("` in `").append(location.name()).append("`\n");
        }
        if (!snap.sourceContext().isEmpty()) {
            sb.append("\n#### Source Context\n```\n");
            for (SourceContextLine line : snap.sourceContext()) {
                sb.append(line.current() ? ">>> " : "    ")
                    .append(String.format("%4d | %s%n", line.line(), line.text()));
            }
            sb.append("```\n");
        }
        if (!snap.locals().isEmpty()) {
            sb.append("\n#### Local Variables\n");
            for (VariableInfo var : snap.locals()) {
                sb.append("- `").append(var.name()).append("` (").append(var.type()).append(") = ").append(var.value())
                    .append('\n');
            }
        }
        if (!snap.callStack().isEmpty()) {
            sb.append("\n#### Call Stack\n");
            for (int i = 0; i < Math.min(snap.callStack().size(), 15); i++) {
                StackFrameInfo f = snap.callStack().get(i);
                sb.append(i).append(". `").append(f.name()).append("` at `").append(f.sourcePath()).append(':')
                    .append(f.line()).append("`\n");
            }
        }
        if (!snap.recentOutput().isEmpty()) {
            sb.append("\n#### Recent Console Output\n```\n");
            for (ConsoleEntry entry : snap.recentOutput()) {
                sb.append('[').append(entry.stream()).append("] ").append(entry.text()).append('\n');
            }
            sb.append("```\n");
        }
        sb.append("\n请结合上述断点现场、局部变量与调用栈分析当前执行状态并给出排查或修复建议。");
        return sb.toString();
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
                adapter.currentLocation(), adapter.startedAt(), adapter.endedAt(), adapter.errorMessage());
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
