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

    /** 用单独的调试端口启动目标 JVM，等它监听后连上去。 */
    static JavaJdiDebugAdapter launch(String debugId, Path workspaceRoot, Path workdir, String classpath,
        LaunchRequest req, Map<Path, String> bpPaths) {
        String mainClass = Checks.isNotBlank(req.mainClass(), "Java Launch 模式必须提供 mainClass");
        int port = allocateFreePort();
        List<String> cmd = JavaJdiSupport.buildLaunchCommand(port, classpath, req);
        StringBuilder stderr = new StringBuilder();
        ProcessContext proc = launchProcessContext(debugId, cmd, workdir, req.env(), stderr);
        try {
            // 启动进程成功不等于虚拟机已经在监听，连接期间要留意进程有没有提前退出。
            VirtualMachine vm =
                JavaJdiSupport.attachVm("127.0.0.1", port, req.effectiveTimeoutMs(), proc.getProcess(), stderr);
            AdapterTarget meta =
                new AdapterTarget(debugId, DebugRuntime.JAVA, DebugMode.LAUNCH, workspaceRoot, mainClass,
                    "127.0.0.1:" + port);
            return startConnected(meta, proc, req.shouldStopOnEntry(), vm, req.initialBreakpoints(), bpPaths,
                ExceptionBreakpointState.NONE);
        } catch (RuntimeException e) {
            // 连接或设置初始断点失败时，会话还没交出去，自己收回刚启动的进程。
            destroyProcessTree(proc.getProcess());
            throw e;
        }
    }

    static JavaJdiDebugAdapter attach(String debugId, Path workspaceRoot, AttachRequest req,
        Map<Path, String> bpPaths) {
        return attachManaged(debugId, workspaceRoot, req, ProcessContext.detached(debugId), null, bpPaths,
            ExceptionBreakpointState.NONE);
    }

    /** 同一段连接逻辑既能接管刚启动的子进程，也能连接用户自己启动的 JVM。 */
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

    /** 在开始处理虚拟机事件前装好初始断点，避免入口一放行就错过断点。 */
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

    /** 虚拟机接受新设置之后，再更新界面看到的异常断点状态。 */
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

    /** 用户选的是继续运行，不能让上一次单步请求又把程序停住。 */
    @Override
    public void resume() {
        callJdi(() -> {
            ensureActive();
            JavaJdiSupport.deleteStepRequests(vm);
            resumeLocked();
            return null;
        }, null);
    }

    /** 先给当前暂停线程装好这一次的单步请求，再让它继续执行。 */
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

    /** 手动暂停没有对应的断点事件，要另外找出能展示调用栈的线程。 */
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

    /** 区分让目标 JVM 退出和仅断开调试连接，两条路径都要结束本地会话。 */
    @Override
    protected void doShutdown(boolean terminateTarget) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // 和单步、取变量共用一把锁，避免另一个线程查到一半断开连接。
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
        // 只有本次调试启动的进程才有这个句柄，外部进程没有。
        destroyProcessTree(launchedProcess);
        markJdiTerminated(terminateTarget ? "terminated" : "disconnected");
    }

    @Override
    public List<DebugThread> threads() {
        return callJdi(() -> state == DebugSessionState.TERMINATED || state == DebugSessionState.FAILED ? List.of()
            : JavaJdiSupport.mapThreads(vm, pausedThread), List.of());
    }

    /** 按线程查看调用栈，线程已经恢复运行时不能再读它的帧。 */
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
            // 不同线程都有第 0 帧，帧 ID 要把线程号也带上。
            String tid = String.valueOf(thread.uniqueID());
            for (int i = 0; i < raw.size(); i++) {
                out.add(breakpointRegistry.toFrameInfo(tid + ":" + i, raw.get(i).location()));
            }
            return List.copyOf(out);
        }, List.of());
    }

    /** 有对象引用就继续展开它，否则从选中的栈帧列出第一层变量。 */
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

    /** 变量属于具体栈帧，同名变量可能在别的调用层里也存在。 */
    @Override
    public SetVariableResult setVariable(String frameId, String scope, String name, String value) {
        return callJdi(() -> {
            ensurePaused();
            FrameRef ref = JavaJdiSupport.parseFrameRef(vm, pausedThread, frameId);
            return JavaJdiSupport.setFrameVariable(vm, ref.getThread(), ref.getIndex(), scope, name, value);
        }, SetVariableResult.failure(name, "目标 JVM 已断开连接"));
    }

    /** 把暂停方式一起交给求值器，手动暂停时能做的操作更少。 */
    @Override
    public EvaluateResult evaluate(String frameId, String expression) {
        return callJdi(() -> {
            ensurePaused();
            FrameRef ref = JavaJdiSupport.parseFrameRef(vm, pausedThread, frameId);
            return evaluator.evaluate(ref.getThread(), ref.getIndex(), expression, pausedByEvent);
        }, EvaluateResult.failure("目标 JVM 已断开连接"));
    }

    /** 调试操作和事件处理共用一把锁，目标已断开时按各接口约定返回。 */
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

    /** 退出、断连和事件线程异常都会中止调试，异常时还要留下原因。 */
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

    /** 等事件时不能占住调试锁，否则界面的暂停和继续请求也会跟着卡住。 */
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

    /** 虚拟机可能一批送来多条事件，整批看完再决定要不要继续跑。 */
    private boolean handleEventSetLocked(EventSet set) {
        boolean resume = true;
        for (Event event : set) {
            if (event instanceof VMStartEvent start && stopOnEntry) {
                enterPausedLocked(set, start.thread(), "entry", true, Map.of());
                resume = false;
            } else if (event instanceof ClassPrepareEvent p) {
                // 类刚加载时只补装断点，不能覆盖同一批里其他事件要求的暂停。
                breakpointRegistry.onClassPrepared(vm, p.referenceType(), events);
            } else if (event instanceof BreakpointEvent bp && !handleBreakpointEventLocked(set, bp)) {
                resume = false;
            } else if (event instanceof ExceptionEvent exc) {
                // 异常已经让程序停下，旧的单步请求要清掉，免得继续时立刻又停。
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
                // 虚拟机退出后，事件集也不能再恢复。
                markJdiTerminated("exited");
                return false;
            }
        }
        return resume;
    }

    /** 条件不满足就继续，日志断点只输出内容，普通断点才真正停下来。 */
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

    /** 条件表达式算不出来时把文件和行号写到控制台，并跳过这个断点。 */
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

    /** 先记录是哪条线程因为什么停下，再把暂停的位置通知界面。 */
    private void enterPausedLocked(EventSet set, ThreadReference thread, String reason, boolean byEvent,
        Map<String, Object> extra) {
        pausedEventSet = set;
        pausedThread = thread;
        pausedByEvent = byEvent;
        lastPauseReason = reason;
        lastPauseDescription = extra.get("description") instanceof String d ? d : null;
        // 上一次停顿时展开过的对象不能带到新的现场。
        evaluator.clearReferences();
        currentLocation = null;
        try {
            if (thread != null && thread.frameCount() > 0) {
                currentLocation = breakpointRegistry.toFrameInfo(thread.uniqueID() + ":0", thread.frame(0).location());
            }
        } catch (IncompatibleThreadStateException e) {
            log.debug("读取栈顶位置失败: {}", e.getMessage());
        }
        // 即使读不到栈顶位置，虚拟机仍是暂停的，用户得能点继续。
        state = DebugSessionState.PAUSED;
        events.emit("paused", reason, currentThreadId(), currentLocation, extra);
    }

    /** 恢复前先清掉旧的变量引用和暂停位置。 */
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
        // 被事件挂起就恢复那批事件，手动暂停则对应恢复整个虚拟机。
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
