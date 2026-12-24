package com.pilot.server.ide.debug;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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
import com.pilot.server.ide.debug.JavaJdiBreakpointRegistry.ManagedBp;
import com.pilot.server.ide.debug.JavaJdiSupport.FrameRef;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.StepEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.event.VMStartEvent;

import lombok.extern.slf4j.Slf4j;

/**
 * 基于 JDK 内置 JDI/JDWP 的 Java 调试适配器（Launch/Attach、单步控制、事件循环、变量修改与现场求值）；
 * 断点与源码映射下沉至 {@link JavaJdiBreakpointRegistry}，线程/单步/变量辅助下沉至 {@link JavaJdiSupport}。
 */
@Slf4j
class JavaJdiDebugAdapter extends DebugAdapter {

    private static final int MAX_TCP_PORT = 65_535; // 有效 TCP 端口上限

    private final boolean stopOnEntry; // 是否在入口事件自动暂停
    private final JavaJdiEvaluator evaluator = new JavaJdiEvaluator(); // 变量展开与表达式求值器
    private final JavaJdiBreakpointRegistry breakpointRegistry; // 断点与源码路径注册表
    private final Object jdiLock = new Object(); // JDI 并发访问互斥锁
    private final VirtualMachine vm; // 目标 JVM 连接实例
    private volatile ThreadReference pausedThread; // 当前暂停线程
    private volatile EventSet pausedEventSet; // 当前挂起事件集
    private volatile boolean pausedByEvent; // 当前暂停是否来源于 JDI 事件

    private JavaJdiDebugAdapter(AdapterTarget meta, ProcessContext proc, boolean stopOnEntry, VirtualMachine vm) {
        super(meta, proc);
        this.stopOnEntry = stopOnEntry;
        this.vm = vm;
        this.breakpointRegistry = new JavaJdiBreakpointRegistry(this.workspaceRoot);
    }

    static JavaJdiDebugAdapter launch(String debugId, Path workspaceRoot, Path workdir, String classpath,
        LaunchRequest req, Map<Path, String> bpPaths) {
        String mainClass = Checks.isNotBlank(req.mainClass(), "Java Launch 模式必须提供 mainClass");
        int port = allocateFreePort();
        List<String> cmd = JavaJdiSupport.buildLaunchCommand(port, classpath, req);
        StringBuilder stderr = new StringBuilder();
        ProcessContext proc = launchProcessContext(debugId, cmd, workdir, req.env(), stderr);
        try {
            VirtualMachine vm =
                JavaJdiSupport.attachVm("127.0.0.1", port, req.effectiveTimeoutMs(), proc.getProcess(), stderr);
            AdapterTarget meta =
                new AdapterTarget(debugId, DebugRuntime.JAVA, DebugMode.LAUNCH, workspaceRoot, mainClass,
                    "127.0.0.1:" + port);
            return startConnected(meta, proc, req.shouldStopOnEntry(), vm, req.initialBreakpoints(), bpPaths,
                ExceptionBreakpointState.NONE);
        } catch (RuntimeException e) {
            destroyProcessTree(proc.getProcess());
            throw e;
        }
    }

    static JavaJdiDebugAdapter attach(String debugId, Path workspaceRoot, AttachRequest req,
        Map<Path, String> bpPaths) {
        return attachManaged(debugId, workspaceRoot, req, ProcessContext.detached(debugId), null, bpPaths,
            ExceptionBreakpointState.NONE);
    }

    static JavaJdiDebugAdapter attachManaged(String debugId, Path workspaceRoot, AttachRequest req, ProcessContext proc,
        StringBuilder stderr, Map<Path, String> bpPaths, ExceptionBreakpointState initialExc) {
        Checks.isTrue(req.port() != null && req.port() >= 1 && req.port() <= MAX_TCP_PORT,
            "Attach 模式必须提供有效端口（1-65535）");
        String host = req.effectiveHost();
        String addr = host + ":" + req.port();
        Process child = proc == null ? null : proc.getProcess();
        VirtualMachine vm = JavaJdiSupport.attachVm(host, req.port(), req.effectiveTimeoutMs(), child, stderr);
        DebugMode mode = child != null ? DebugMode.LAUNCH : DebugMode.ATTACH;
        AdapterTarget meta = new AdapterTarget(debugId, DebugRuntime.JAVA, mode, workspaceRoot,
            (child != null ? "Launch " : "Attach ") + addr, addr);
        return startConnected(meta, proc == null ? ProcessContext.detached(debugId) : proc, false, vm,
            req.initialBreakpoints(), bpPaths, initialExc);
    }

    private static JavaJdiDebugAdapter startConnected(AdapterTarget meta, ProcessContext proc, boolean stopOnEntry,
        VirtualMachine vm, Map<String, List<BreakpointSpec>> initialBps, Map<Path, String> paths,
        ExceptionBreakpointState initialExc) {
        JavaJdiDebugAdapter adapter = new JavaJdiDebugAdapter(meta, proc, stopOnEntry, vm);
        adapter.state = DebugSessionState.RUNNING;
        adapter.installInitialBreakpoints(initialBps, paths);
        if (initialExc != null && (initialExc.caught() || initialExc.uncaught())) {
            adapter.setExceptionBreakpoints(initialExc.caught(), initialExc.uncaught());
        }
        Thread.ofPlatform().daemon(true).name("pilot-jdi-events-" + meta.getDebugId()).start(adapter::runEventLoop);
        return adapter;
    }

    @Override
    public String currentThreadId() {
        return pausedThread == null ? null : String.valueOf(pausedThread.uniqueID());
    }

    @Override
    public List<BreakpointResult> setBreakpoints(Path resolvedFile, String relativePath, List<BreakpointSpec> specs) {
        return callJdi(() -> {
            ensureActive();
            return breakpointRegistry.replaceBreakpoints(vm, resolvedFile, relativePath, specs);
        }, List.of());
    }

    @Override
    public ExceptionBreakpointState setExceptionBreakpoints(boolean caught, boolean uncaught) {
        ExceptionBreakpointState next = new ExceptionBreakpointState(caught, uncaught);
        return callJdi(() -> {
            ensureActive();
            breakpointRegistry.applyExceptionBreakpoints(vm, caught, uncaught);
            this.exceptionBreakpoints = next;
            events.emit("exception_breakpoints", "updated", null, null, Map.of("caught", caught, "uncaught", uncaught));
            return next;
        }, next);
    }

    @Override
    public Map<String, List<BreakpointResult>> allBreakpoints() {
        return breakpointRegistry.allBreakpoints();
    }

    @Override
    public void resume() {
        callJdi(() -> {
            ensureActive();
            JavaJdiSupport.deleteStepRequests(vm);
            resumeLocked();
            return null;
        }, null);
    }

    @Override
    protected void doStep(StepKind kind) {
        callJdi(() -> {
            ensurePaused();
            Checks.isNotNull(pausedThread, () -> new IllegalStateException("未定位到暂停线程"));
            JavaJdiSupport.deleteStepRequests(vm);
            JavaJdiSupport.createStepRequest(vm, pausedThread, kind);
            resumeLocked();
            return null;
        }, null);
    }

    @Override
    public void pause() {
        callJdi(() -> {
            ensureActive();
            if (state != DebugSessionState.PAUSED) {
                vm.suspend();
                enterPausedLocked(null, JavaJdiSupport.resolveThread(vm, pausedThread, null), "pause", false, Map.of());
            }
            return null;
        }, null);
    }

    @Override
    protected void doShutdown(boolean terminateTarget) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (jdiLock) {
            try {
                if (terminateTarget) {
                    vm.exit(0);
                } else {
                    vm.dispose();
                }
            } catch (RuntimeException e) {
                log.debug("关闭 JDI VM 异常 debugId={}: {}", debugId, e.getMessage());
            }
        }
        destroyProcessTree(launchedProcess);
        markJdiTerminated(terminateTarget ? "terminated" : "disconnected");
    }

    @Override
    public List<DebugThread> threads() {
        return callJdi(() -> state == DebugSessionState.TERMINATED || state == DebugSessionState.FAILED ? List.of()
            : JavaJdiSupport.mapThreads(vm, pausedThread), List.of());
    }

    @Override
    public List<StackFrameInfo> frames(String threadId) {
        return callJdi(() -> {
            ensureActive();
            ThreadReference thread = JavaJdiSupport.resolveThread(vm, pausedThread, threadId);
            if (thread == null || !thread.isSuspended()) {
                return List.of();
            }
            List<StackFrame> raw = thread.frames();
            List<StackFrameInfo> out = new ArrayList<>(raw.size());
            String tid = String.valueOf(thread.uniqueID());
            for (int i = 0; i < raw.size(); i++) {
                out.add(breakpointRegistry.toFrameInfo(tid + ":" + i, raw.get(i).location()));
            }
            return List.copyOf(out);
        }, List.of());
    }

    @Override
    public List<VariableInfo> variables(String frameId, String variablesReference) {
        return callJdi(() -> {
            ensurePaused();
            if (variablesReference != null && !variablesReference.isBlank()) {
                return evaluator.expandReference(pausedThread, variablesReference, pausedByEvent);
            }
            FrameRef ref = JavaJdiSupport.parseFrameRef(vm, pausedThread, frameId);
            return evaluator.inspectFrameVariables(ref.getThread(), ref.getIndex());
        }, List.of());
    }

    @Override
    public SetVariableResult setVariable(String frameId, String scope, String name, String value) {
        return callJdi(() -> {
            ensurePaused();
            FrameRef ref = JavaJdiSupport.parseFrameRef(vm, pausedThread, frameId);
            return JavaJdiSupport.setFrameVariable(vm, ref.getThread(), ref.getIndex(), scope, name, value);
        }, SetVariableResult.failure(name, "目标 JVM 已断开连接"));
    }

    @Override
    public EvaluateResult evaluate(String frameId, String expression) {
        return callJdi(() -> {
            ensurePaused();
            FrameRef ref = JavaJdiSupport.parseFrameRef(vm, pausedThread, frameId);
            return evaluator.evaluate(ref.getThread(), ref.getIndex(), expression, pausedByEvent);
        }, EvaluateResult.failure("目标 JVM 已断开连接"));
    }

    private <T> T callJdi(JdiAction<T> action, T disconnectedFallback) {
        synchronized (jdiLock) {
            try {
                return action.run();
            } catch (VMDisconnectedException e) {
                markJdiTerminated("vm_disconnected");
                return disconnectedFallback;
            } catch (IncompatibleThreadStateException e) {
                throw new IllegalStateException("目标线程未处于暂停态，无法执行调试查询", e);
            }
        }
    }

    private void runEventLoop() {
        try {
            drainEventQueue();
        } catch (VMDisconnectedException e) {
            markJdiTerminated("vm_disconnected");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            markJdiTerminated("interrupted");
        } catch (RuntimeException e) {
            log.warn("JDI 事件循环异常 debugId={}: {}", debugId, e.getMessage());
            errorMessage = e.getMessage();
            markJdiTerminated("error");
        }
    }

    private void drainEventQueue() throws InterruptedException {
        while (!closed.get()) {
            EventSet set = vm.eventQueue().remove();
            boolean resume;
            synchronized (jdiLock) {
                resume = handleEventSetLocked(set);
            }
            if (resume) set.resume();
        }
    }

    private boolean handleEventSetLocked(EventSet set) {
        boolean resume = true;
        for (Event event : set) {
            if (event instanceof VMStartEvent start && stopOnEntry) {
                enterPausedLocked(set, start.thread(), "entry", true, Map.of());
                resume = false;
            } else if (event instanceof ClassPrepareEvent p) {
                breakpointRegistry.onClassPrepared(vm, p.referenceType(), events);
            } else if (event instanceof BreakpointEvent bp && !handleBreakpointEventLocked(set, bp)) {
                resume = false;
            } else if (event instanceof ExceptionEvent exc) {
                JavaJdiSupport.deleteStepRequests(vm);
                String desc = JavaJdiSupport.describeException(exc);
                appendOutput("stderr", "[异常中断] " + desc);
                enterPausedLocked(set, exc.thread(), "exception", true,
                    Map.of("description", desc, "exception", desc, "caught", exc.catchLocation() != null));
                resume = false;
            } else if (event instanceof StepEvent step) {
                JavaJdiSupport.deleteStepRequests(vm);
                enterPausedLocked(set, step.thread(), "step", true, Map.of());
                resume = false;
            } else if (event instanceof VMDeathEvent || event instanceof VMDisconnectEvent) {
                markJdiTerminated("exited");
                return false;
            }
        }
        return resume;
    }

    private boolean handleBreakpointEventLocked(EventSet set, BreakpointEvent event) {
        ManagedBp bp = breakpointRegistry.resolveEventBreakpoint(event);
        if (!passesBreakpointCondition(bp, event)) return true;
        if (bp != null && bp.getSpec().hasLogMessage()) {
            appendOutput("logpoint", interpolateLogMessage(bp.getSpec().logMessage(),
                expr -> evaluator.evaluate(event.thread(), 0, expr, true)));
            return true;
        }
        JavaJdiSupport.deleteStepRequests(vm);
        enterPausedLocked(set, event.thread(), "breakpoint", true, Map.of());
        return false;
    }

    private boolean passesBreakpointCondition(ManagedBp bp, BreakpointEvent event) {
        if (bp == null || !bp.getSpec().hasCondition()) return true;
        try {
            return evaluator.evaluateCondition(event.thread(), 0, bp.getSpec().condition(), true);
        } catch (RuntimeException e) {
            appendOutput("stderr",
                "[断点条件求值失败 " + bp.getRelativePath() + ":" + bp.getSpec().line() + "] " + e.getMessage());
            return false;
        }
    }

    private void enterPausedLocked(EventSet set, ThreadReference thread, String reason, boolean byEvent,
        Map<String, Object> extra) {
        pausedEventSet = set;
        pausedThread = thread;
        pausedByEvent = byEvent;
        lastPauseReason = reason;
        lastPauseDescription = extra.get("description") instanceof String d ? d : null;
        evaluator.clearReferences();
        currentLocation = null;
        try {
            if (thread != null && thread.frameCount() > 0) {
                currentLocation = breakpointRegistry.toFrameInfo(thread.uniqueID() + ":0", thread.frame(0).location());
            }
        } catch (IncompatibleThreadStateException e) {
            log.debug("读取栈顶位置失败: {}", e.getMessage());
        }
        state = DebugSessionState.PAUSED;
        events.emit("paused", reason, currentThreadId(), currentLocation, extra);
    }

    private void resumeLocked() {
        evaluator.clearReferences();
        String tid = currentThreadId();
        EventSet set = pausedEventSet;
        pausedEventSet = null;
        pausedThread = null;
        pausedByEvent = false;
        lastPauseDescription = null;
        currentLocation = null;
        state = DebugSessionState.RUNNING;
        if (set != null) {
            set.resume();
        } else {
            vm.resume();
        }
        events.emit("resumed", "resume", tid, null, Map.of());
    }

    private void markJdiTerminated(String reason) {
        pausedEventSet = null;
        pausedThread = null;
        evaluator.clearReferences();
        transitionTerminated(reason);
    }

    @FunctionalInterface
    private interface JdiAction<T> {
        T run() throws IncompatibleThreadStateException;
    }
}
