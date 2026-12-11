package com.pilot.server.ide.debug;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;
import com.pilot.server.ide.debug.DebugAdapterSupport.ConsoleRingBuffer;
import com.pilot.server.ide.debug.DebugAdapterSupport.EventDispatcher;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.ConsoleEntry;
import com.pilot.server.ide.debug.DebugModels.DebugEvent;
import com.pilot.server.ide.debug.DebugModels.DebugMode;
import com.pilot.server.ide.debug.DebugModels.DebugRuntime;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.DebugThread;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.ExceptionBreakpointState;
import com.pilot.server.ide.debug.DebugModels.SetVariableResult;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

/** 调试适配器抽象基类：统一生命周期状态、控制台输出缓冲、SSE 事件分发、子进程树回收与跨平台路径/URL 规范化。 */
public abstract class DebugAdapter implements AutoCloseable {
    protected static final Logger LOG = LoggerFactory.getLogger(DebugAdapter.class);
    static final int DEFAULT_CONSOLE_CAPACITY = 500;
    private static final Pattern JS_REGEX_META = Pattern.compile("([\\\\^$.*+?()\\[\\]{}|])");

    protected final String debugId;
    protected final DebugRuntime runtime;
    protected final DebugMode mode;
    protected final Path workspaceRoot;
    protected final String label;
    protected final String target;
    protected final long startedAt = System.currentTimeMillis();
    protected final ConsoleRingBuffer console;
    protected final EventDispatcher events;
    protected final AtomicBoolean closed = new AtomicBoolean(false);
    protected final Process launchedProcess;
    private final CopyOnWriteArrayList<Runnable> terminateHooks = new CopyOnWriteArrayList<>();

    protected volatile DebugSessionState state = DebugSessionState.STARTING;
    protected volatile Long endedAt;
    protected volatile String errorMessage;
    protected volatile String lastPauseReason;
    protected volatile String lastPauseDescription;
    protected volatile StackFrameInfo currentLocation;
    protected volatile ExceptionBreakpointState exceptionBreakpoints = ExceptionBreakpointState.NONE;

    record AdapterTarget(String debugId, DebugRuntime runtime, DebugMode mode, Path workspaceRoot, String label,
        String target) {
    }

    record ProcessContext(Process process, ConsoleRingBuffer console, EventDispatcher events) {
        static ProcessContext detached(String debugId) {
            return new ProcessContext(null, new ConsoleRingBuffer(DEFAULT_CONSOLE_CAPACITY),
                new EventDispatcher(debugId));
        }
    }

    protected DebugAdapter(AdapterTarget meta, ProcessContext proc) {
        this.debugId = meta.debugId();
        this.runtime = meta.runtime();
        this.mode = meta.mode();
        this.workspaceRoot = canonicalPath(meta.workspaceRoot());
        this.label = meta.label();
        this.target = meta.target();
        this.launchedProcess = proc == null ? null : proc.process();
        this.console =
            proc != null && proc.console() != null ? proc.console() : new ConsoleRingBuffer(DEFAULT_CONSOLE_CAPACITY);
        this.events = proc != null && proc.events() != null ? proc.events() : new EventDispatcher(meta.debugId());
    }

    public String debugId() {
        return debugId;
    }

    public DebugRuntime runtime() {
        return runtime;
    }

    public DebugMode mode() {
        return mode;
    }

    public DebugSessionState state() {
        return state;
    }

    public String label() {
        return label;
    }

    public String target() {
        return target;
    }

    public long startedAt() {
        return startedAt;
    }

    public Long endedAt() {
        return endedAt;
    }

    public String errorMessage() {
        return errorMessage;
    }

    public StackFrameInfo currentLocation() {
        return currentLocation;
    }

    public String lastPauseReason() {
        return lastPauseReason;
    }

    public String lastPauseDescription() {
        return lastPauseDescription;
    }

    public ExceptionBreakpointState exceptionBreakpoints() {
        return exceptionBreakpoints;
    }

    public abstract String currentThreadId();

    public abstract List<BreakpointResult> setBreakpoints(Path resolvedFile, String relativePath,
        List<BreakpointSpec> specs);

    public ExceptionBreakpointState setExceptionBreakpoints(boolean caught, boolean uncaught) {
        this.exceptionBreakpoints = new ExceptionBreakpointState(caught, uncaught);
        return this.exceptionBreakpoints;
    }

    public abstract Map<String, List<BreakpointResult>> allBreakpoints();

    protected enum StepKind {
        OVER, INTO, OUT
    }

    public abstract void resume();

    public final void stepOver() {
        doStep(StepKind.OVER);
    }

    public final void stepInto() {
        doStep(StepKind.INTO);
    }

    public final void stepOut() {
        doStep(StepKind.OUT);
    }

    protected abstract void doStep(StepKind kind);

    public abstract void pause();

    public final void terminate() {
        doShutdown(true);
    }

    public final void disconnect() {
        doShutdown(false);
    }

    protected abstract void doShutdown(boolean terminateTarget);

    public abstract List<DebugThread> threads();

    public abstract List<StackFrameInfo> frames(String threadId);

    public abstract List<VariableInfo> variables(String frameId, String variablesReference);

    public SetVariableResult setVariable(String frameId, String scope, String name, String value) {
        return SetVariableResult.failure(name, "当前调试适配器不支持运行时修改变量");
    }

    public abstract EvaluateResult evaluate(String frameId, String expression);

    public void addTerminateHook(Runnable hook) {
        if (hook == null) {
            return;
        }
        if (state == DebugSessionState.TERMINATED || state == DebugSessionState.FAILED) {
            runHookSafely(hook);
            return;
        }
        terminateHooks.addIfAbsent(hook);
    }

    public List<ConsoleEntry> recentOutput(int limit) {
        return console.tail(limit);
    }

    public void addEventListener(Consumer<DebugEvent> listener) {
        events.addListener(listener);
    }

    public void removeEventListener(Consumer<DebugEvent> listener) {
        events.removeListener(listener);
    }

    @Override
    public void close() {
        if (mode == DebugMode.ATTACH) {
            disconnect();
        } else {
            terminate();
        }
    }

    protected void appendOutput(String stream, String text) {
        ConsoleEntry entry = console.append(stream, text);
        events.emit("output", stream, null, null, Map.of("seq", entry.seq(), "stream", stream, "text", entry.text()));
    }

    protected void installInitialBreakpoints(Map<String, List<BreakpointSpec>> raw, Map<Path, String> resolvedToRel) {
        if (raw == null || raw.isEmpty() || resolvedToRel == null) {
            return;
        }
        for (Map.Entry<Path, String> entry : resolvedToRel.entrySet()) {
            List<BreakpointSpec> specs = raw.get(entry.getValue());
            if (specs == null) {
                for (Map.Entry<String, List<BreakpointSpec>> candidate : raw.entrySet()) {
                    if (entry.getValue().equals(candidate.getKey().replace('\\', '/'))) {
                        specs = candidate.getValue();
                        break;
                    }
                }
            }
            if (specs != null) {
                setBreakpoints(entry.getKey(), entry.getValue(), specs);
            }
        }
    }

    protected void ensureActive() {
        if (state == DebugSessionState.TERMINATED || state == DebugSessionState.FAILED) {
            throw new IllegalStateException("调试会话已结束");
        }
    }

    protected void ensurePaused() {
        ensureActive();
        if (state != DebugSessionState.PAUSED) {
            throw new IllegalStateException("当前未处于断点或单步暂停状态");
        }
    }

    protected boolean transitionTerminated(String reason) {
        closed.set(true);
        boolean notify = state != DebugSessionState.TERMINATED;
        state = DebugSessionState.TERMINATED;
        endedAt = System.currentTimeMillis();
        currentLocation = null;
        runTerminateHooks();
        if (notify) {
            events.emit("terminated", reason, null, null, Map.of());
        }
        return notify;
    }

    private void runTerminateHooks() {
        List<Runnable> snapshot = List.copyOf(terminateHooks);
        terminateHooks.clear();
        for (Runnable hook : snapshot) {
            runHookSafely(hook);
        }
    }

    private void runHookSafely(Runnable hook) {
        try {
            hook.run();
        } catch (RuntimeException e) {
            LOG.debug("执行调试会话终止钩子异常 debugId={}: {}", debugId, e.getMessage());
        }
    }

    /** 启动调试子进程并把 stdout/stderr 实时接入控制台缓冲、SSE 事件与启动阶段错误尾部。 */
    static ProcessContext launchProcessContext(String debugId, List<String> cmd, Path workdir, Map<String, String> env,
        StringBuilder stderrTail) {
        ConsoleRingBuffer console = new ConsoleRingBuffer(DEFAULT_CONSOLE_CAPACITY);
        EventDispatcher events = new EventDispatcher(debugId);
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(cmd);
            builder.directory(workdir.toFile());
            if (env != null && !env.isEmpty()) {
                builder.environment().putAll(env);
            }
            process = builder.start();
        } catch (IOException e) {
            throw new IllegalStateException("启动调试子进程失败: " + e.getMessage(), e);
        }
        startOutputPump("pilot-dbg-" + debugId + "-out", process.getInputStream(),
            line -> emitConsole(console, events, "stdout", line));
        startOutputPump("pilot-dbg-" + debugId + "-err", process.getErrorStream(), line -> {
            emitConsole(console, events, "stderr", line);
            if (stderrTail != null) {
                synchronized (stderrTail) {
                    if (stderrTail.length() < 2_000) {
                        stderrTail.append(line).append('\n');
                    }
                }
            }
        });
        return new ProcessContext(process, console, events);
    }

    private static void emitConsole(ConsoleRingBuffer console, EventDispatcher events, String stream, String text) {
        ConsoleEntry entry = console.append(stream, text);
        events.emit("output", stream, null, null, Map.of("seq", entry.seq(), "stream", stream, "text", entry.text()));
    }

    /** 在本机回环地址分配一个临时空闲 TCP 端口。 */
    static int allocateFreePort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("无法分配本地调试端口: " + e.getMessage(), e);
        }
    }

    /** 彻底销毁调试目标子进程及其全部后代进程，避免跨平台僵尸进程残留。 */
    static void destroyProcessTree(Process process) {
        ProcessSupport.terminate(process);
    }

    /** 启动守护线程持续读取子进程输出流并转发给行处理器。 */
    static Thread startOutputPump(String threadName, InputStream input, Consumer<String> onLine) {
        return Thread.ofPlatform().daemon(true).name(threadName).start(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    onLine.accept(line);
                }
            } catch (IOException e) {
                LOG.debug("调试输出流读取结束 ({}): {}", threadName, e.getMessage());
            }
        });
    }

    static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @FunctionalInterface
    interface RetryProbe<T> {
        T attempt() throws Exception;
    }

    /** 带短退避重试的连接探测：若关联子进程提前退出则立即失败，超时返回详细原因。 */
    static <T> T waitWithRetry(String label, int timeoutMs, Process proc, StringBuilder stderr, RetryProbe<T> probe) {
        long deadline = System.currentTimeMillis() + Math.max(500, timeoutMs);
        long delayMs = 80L;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            if (proc != null && !proc.isAlive()) {
                String tail = stderr == null ? "" : stderr.toString().strip();
                throw new IllegalStateException(
                    label + " 调试进程提前退出（exit=" + proc.exitValue() + "）" + (tail.isEmpty() ? "" : ": " + tail));
            }
            try {
                T result = probe.attempt();
                if (result != null) {
                    return result;
                }
            } catch (Exception e) {
                last = e;
            }
            sleepQuietly(Math.min(delayMs, Math.max(20L, deadline - System.currentTimeMillis())));
            delayMs = Math.min(delayMs + 60L, 300L);
        }
        String detail = "timeout";
        if (last != null) {
            detail = last.getMessage() == null ? last.getClass().getSimpleName() : last.getMessage();
        }
        throw new IllegalStateException(label + " 连接超时（" + timeoutMs + "ms）: " + detail, last);
    }

    /** 将本地路径安全规范为 realPath（若存在），避免 macOS /var 符号链或 Windows 8.3 短名导致路径失配。 */
    static Path canonicalPath(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (Files.exists(normalized)) {
            try {
                return normalized.toRealPath();
            } catch (IOException e) {
                LOG.debug("解析真实路径失败 {}: {}", normalized, e.getMessage());
            }
        }
        return normalized;
    }

    /** 将绝对路径转换为工作区内以 {@code /} 分隔的相对路径；越出工作区时返回 {@code null}。 */
    static String toRelativePath(Path workspaceRoot, Path candidate) {
        if (workspaceRoot == null || candidate == null) {
            return null;
        }
        Path root = canonicalPath(workspaceRoot);
        Path target = canonicalPath(candidate);
        if (target.startsWith(root)) {
            return root.relativize(target).toString().replace('\\', '/');
        }
        if (HostOs.isWindows()) {
            String rootText = root.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
            String targetText = target.toString().replace('\\', '/');
            String prefix = rootText.endsWith("/") ? rootText : rootText + "/";
            if (targetText.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                return targetText.substring(prefix.length());
            }
        }
        return null;
    }

    /** 将本地文件路径规范为标准三斜杠 {@code file:///...} URI（兼容 Windows 盘符与 POSIX 路径）。 */
    static String toFileUrl(Path path) {
        String ascii = canonicalPath(path).toUri().toASCIIString();
        if (ascii.startsWith("file:/") && !ascii.startsWith("file:///")) {
            return "file:///" + ascii.substring("file:/".length());
        }
        return ascii;
    }

    /** 将 {@code file://} URI 或普通本地路径解析为 {@link Path}；不可解析时返回 {@code null}。 */
    static Path fromFileUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = rawUrl.strip();
        if (trimmed.regionMatches(true, 0, "file:", 0, 5)) {
            try {
                String normalized = trimmed.startsWith("file:/") && !trimmed.startsWith("file:///")
                    ? "file:///" + trimmed.substring("file:/".length()) : trimmed;
                return canonicalPath(Path.of(URI.create(normalized)));
            } catch (IllegalArgumentException e) {
                LOG.debug("无法解析 file URL {}: {}", trimmed, e.getMessage());
                return null;
            }
        }
        if (trimmed.contains("://") || trimmed.startsWith("node:") || trimmed.startsWith("internal/")) {
            return null;
        }
        try {
            return canonicalPath(Path.of(trimmed));
        } catch (InvalidPathException e) {
            LOG.debug("无法解析源码路径 {}: {}", trimmed, e.getMessage());
            return null;
        }
    }

    /** 生成兼容 POSIX/Windows {@code file:///} URL（含空格与编码）与原生路径的 JS RegExp {@code urlRegex}。 */
    static String buildJsUrlRegex(Path canonicalFile) {
        return buildJsUrlRegexFor(toFileUrl(canonicalFile), canonicalFile.toString());
    }

    static String buildJsUrlRegexFor(String fileUrl, String rawPath) {
        return "^(?:" + escapeJsPathRegex(fileUrl) + "|" + escapeJsPathRegex(rawPath.replace('\\', '/')) + ")$";
    }

    private static String escapeJsPathRegex(String text) {
        String prefix = text.startsWith("file:///") ? "file:///" : "";
        String body = text.substring(prefix.length());
        String drive = "";
        if (body.length() >= 2 && Character.isLetter(body.charAt(0)) && body.charAt(1) == ':') {
            drive = "[" + Character.toUpperCase(body.charAt(0)) + Character.toLowerCase(body.charAt(0)) + "]:";
            body = body.substring(2);
        }
        return prefix + drive + Arrays.stream(body.split("/", -1))
            .map(seg -> JS_REGEX_META.matcher(seg).replaceAll("\\\\$1")).collect(Collectors.joining("[/\\\\]"));
    }

    /** 跨运行时日志断点插值：将模板中的 {@code {expr}} 交给求值回调并替换为文本。 */
    static String interpolateLogMessage(String template, Function<String, EvaluateResult> evaluator) {
        return DebugAdapterSupport.interpolateLogMessage(template, evaluator);
    }
}
