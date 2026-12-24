package com.pilot.server.ide.debug;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

import com.pilot.kit.util.Checks;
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

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 调试适配器抽象基类：统一生命周期状态、控制台输出缓冲、事件分发与终止钩子；
 * 进程管理与跨平台路径规范化分别下沉至 {@link DebugProcessSupport} 与 {@link DebugPathSupport}。
 */
@Slf4j
public abstract class DebugAdapter implements AutoCloseable {

    static final int DEFAULT_CONSOLE_CAPACITY = 500; // 控制台默认环形缓冲容量

    protected final String debugId; // 调试会话唯一标识
    protected final DebugRuntime runtime; // 调试运行时类型
    protected final DebugMode mode; // 启动或附着模式
    protected final Path workspaceRoot; // 规范化后的工作区根目录
    protected final String label; // 会话展示标题
    protected final String target; // 目标连接地址或命令
    protected final long startedAt = System.currentTimeMillis(); // 启动时间戳
    protected final ConsoleRingBuffer console; // 控制台输出缓冲
    protected final EventDispatcher events; // 实时事件分发器
    protected final AtomicBoolean closed = new AtomicBoolean(false); // 关闭幂等标记
    protected final Process launchedProcess; // 启动的被调试子进程
    private final CopyOnWriteArrayList<Runnable> terminateHooks = new CopyOnWriteArrayList<>(); // 终止清理钩子

    protected volatile DebugSessionState state = DebugSessionState.STARTING; // 当前会话状态
    protected volatile Long endedAt; // 结束时间戳
    protected volatile String errorMessage; // 最近错误原因
    protected volatile String lastPauseReason; // 最近暂停原因
    protected volatile String lastPauseDescription; // 最近暂停详情描述
    protected volatile StackFrameInfo currentLocation; // 当前栈顶源码位置
    protected volatile ExceptionBreakpointState exceptionBreakpoints = ExceptionBreakpointState.NONE; // 异常断点状态

    @Getter
    static class AdapterTarget {
        private final String debugId; // 调试会话 ID
        private final DebugRuntime runtime; // 调试运行时
        private final DebugMode mode; // 启动模式
        private final Path workspaceRoot; // 工作区根目录
        private final String label; // 展示标签
        private final String target; // 调试目标

        AdapterTarget(String debugId, DebugRuntime runtime, DebugMode mode, Path workspaceRoot, String label,
            String target) {
            this.debugId = Checks.isNotBlank(debugId, "debugId 不能为空");
            this.runtime = Checks.isNotNull(runtime, "runtime 不能为空");
            this.mode = Checks.isNotNull(mode, "mode 不能为空");
            this.workspaceRoot = Checks.isNotNull(workspaceRoot, "workspaceRoot 不能为空");
            this.label = label;
            this.target = target;
        }
    }

    @Getter
    static class ProcessContext {
        private final Process process; // 关联子进程，附着模式为 null
        private final ConsoleRingBuffer console; // 控制台缓冲
        private final EventDispatcher events; // 事件分发器

        ProcessContext(Process process, ConsoleRingBuffer console, EventDispatcher events) {
            this.process = process;
            this.console = console;
            this.events = events;
        }

        /** 连接已有进程时没有自己启动的子进程，仍需要独立的控制台和事件记录。 */
        static ProcessContext detached(String debugId) {
            return new ProcessContext(null, new ConsoleRingBuffer(DEFAULT_CONSOLE_CAPACITY),
                new EventDispatcher(debugId));
        }
    }

    /** 启动阶段可能已经产生了输出，沿用启动时的缓冲区才能保留这些内容。 */
    protected DebugAdapter(AdapterTarget meta, ProcessContext proc) {
        Checks.isNotNull(meta, "meta 不能为空");
        this.debugId = meta.getDebugId();
        this.runtime = meta.getRuntime();
        this.mode = meta.getMode();
        this.workspaceRoot = DebugPathSupport.canonicalPath(meta.getWorkspaceRoot());
        this.label = meta.getLabel();
        this.target = meta.getTarget();
        this.launchedProcess = proc == null ? null : proc.getProcess();
        this.console = proc != null && proc.getConsole() != null ? proc.getConsole()
            : new ConsoleRingBuffer(DEFAULT_CONSOLE_CAPACITY);
        this.events =
            proc != null && proc.getEvents() != null ? proc.getEvents() : new EventDispatcher(meta.getDebugId());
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

    /** 进程可能在登记清理动作前就退出了，遇到这种情况立即清理。 */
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

    /** 自己启动的程序随调试结束而终止，连到已有进程时只请求断开。 */
    @Override
    public void close() {
        if (mode == DebugMode.ATTACH) {
            disconnect();
        } else {
            terminate();
        }
    }

    protected void appendOutput(String stream, String text) {
        DebugProcessSupport.emitConsole(console, events, stream, text);
    }

    /** 只给已经核对过路径的文件安装断点，编辑器里仍用相对路径标识。 */
    protected void installInitialBreakpoints(Map<String, List<BreakpointSpec>> raw, Map<Path, String> resolvedToRel) {
        if (raw == null || raw.isEmpty() || resolvedToRel == null) return;
        for (Map.Entry<Path, String> entry : resolvedToRel.entrySet()) {
            List<BreakpointSpec> specs = findBreakpointSpecs(raw, entry.getValue());
            if (specs == null) continue;
            setBreakpoints(entry.getKey(), entry.getValue(), specs);
        }
    }

    /** Windows 传来的断点路径可能用了反斜杠，直接匹配不到时再统一斜杠比较。 */
    private static List<BreakpointSpec> findBreakpointSpecs(Map<String, List<BreakpointSpec>> raw,
        String relativePath) {
        List<BreakpointSpec> direct = raw.get(relativePath);
        if (direct != null) return direct;
        for (Map.Entry<String, List<BreakpointSpec>> candidate : raw.entrySet()) {
            if (relativePath.equals(candidate.getKey().replace('\\', '/'))) return candidate.getValue();
        }
        return null;
    }

    protected void ensureActive() {
        Checks.isTrue(state != DebugSessionState.TERMINATED && state != DebugSessionState.FAILED,
            () -> new IllegalStateException("调试会话已结束"));
    }

    protected void ensurePaused() {
        ensureActive();
        Checks.isTrue(state == DebugSessionState.PAUSED, () -> new IllegalStateException("当前未处于断点或单步暂停状态"));
    }

    /** 进程退出和用户停止都可能到这里，已经结束的会话不重复发结束通知。 */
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

    /** 先取走这批清理动作再执行，避免回调再次触发关闭时重复处理。 */
    private void runTerminateHooks() {
        List<Runnable> snapshot = List.copyOf(terminateHooks);
        terminateHooks.clear();
        for (Runnable hook : snapshot) {
            runHookSafely(hook);
        }
    }

    /** 某个资源清理失败也要继续执行剩下的清理动作。 */
    private void runHookSafely(Runnable hook) {
        try {
            hook.run();
        } catch (RuntimeException e) {
            log.debug("执行调试会话终止钩子异常 debugId={}: {}", debugId, e.getMessage());
        }
    }

    static ProcessContext launchProcessContext(String debugId, List<String> cmd, Path workdir, Map<String, String> env,
        StringBuilder stderrTail) {
        return DebugProcessSupport.launchProcessContext(debugId, cmd, workdir, env, stderrTail);
    }

    static int allocateFreePort() {
        return DebugProcessSupport.allocateFreePort();
    }

    static void destroyProcessTree(Process process) {
        DebugProcessSupport.destroyProcessTree(process);
    }

    static Thread startOutputPump(String threadName, InputStream input, Consumer<String> onLine) {
        return DebugProcessSupport.startOutputPump(threadName, input, onLine);
    }

    static Path canonicalPath(Path path) {
        return DebugPathSupport.canonicalPath(path);
    }

    static String toRelativePath(Path workspaceRoot, Path candidate) {
        return DebugPathSupport.toRelativePath(workspaceRoot, candidate);
    }

    static String toFileUrl(Path path) {
        return DebugPathSupport.toFileUrl(path);
    }

    static Path fromFileUrl(String rawUrl) {
        return DebugPathSupport.fromFileUrl(rawUrl);
    }

    static String buildJsUrlRegex(Path canonicalFile) {
        return DebugPathSupport.buildJsUrlRegex(canonicalFile);
    }

    static String buildJsUrlRegexFor(String fileUrl, String rawPath) {
        return DebugPathSupport.buildJsUrlRegexFor(fileUrl, rawPath);
    }

    static String interpolateLogMessage(String template, Function<String, EvaluateResult> evaluator) {
        return DebugAdapterSupport.interpolateLogMessage(template, evaluator);
    }
}
