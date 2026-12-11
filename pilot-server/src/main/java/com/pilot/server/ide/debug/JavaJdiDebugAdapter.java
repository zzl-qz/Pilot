package com.pilot.server.ide.debug;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.util.HostOs;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.DebugSessionState;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.Location;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.AttachingConnector;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.StepEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.event.VMStartEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.StepRequest;

/** 基于 JDK 内置 JDI/JDWP 的真实 Java 调试适配器（Launch/Attach、延迟类加载断点、条件与日志断点、单步与现场求值）。 */
final class JavaJdiDebugAdapter extends DebugAdapter {
    private static final Pattern PACKAGE_DECL = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");
    private static final List<String> STEP_EXCLUDES = List.of("java.*", "javax.*", "jdk.*", "sun.*", "com.sun.*");
    private static final Map<Integer,
        String> THREAD_STATES = Map.of(ThreadReference.THREAD_STATUS_RUNNING, "running",
            ThreadReference.THREAD_STATUS_SLEEPING, "sleeping", ThreadReference.THREAD_STATUS_WAIT, "waiting",
            ThreadReference.THREAD_STATUS_MONITOR, "monitor", ThreadReference.THREAD_STATUS_NOT_STARTED, "not_started",
            ThreadReference.THREAD_STATUS_ZOMBIE, "zombie");
    private static final String BP_PROP = "pilot.bp";

    private final boolean stopOnEntry;
    private final JavaJdiEvaluator evaluator = new JavaJdiEvaluator();
    private final List<Path> sourceRoots;
    private final Object jdiLock = new Object();
    private final AtomicInteger bpSeq = new AtomicInteger();
    private final Map<String, List<ManagedBp>> breakpointsByPath = new ConcurrentHashMap<>();
    private final Map<String, ClassPrepareRequest> prepareByPath = new ConcurrentHashMap<>();
    private final VirtualMachine vm;
    private volatile ThreadReference pausedThread;
    private volatile EventSet pausedEventSet;
    private volatile boolean pausedByEvent;

    private JavaJdiDebugAdapter(AdapterTarget meta, ProcessContext proc, boolean stopOnEntry, VirtualMachine vm) {
        super(meta, proc);
        this.stopOnEntry = stopOnEntry;
        this.vm = vm;
        this.sourceRoots = discoverSourceRoots(this.workspaceRoot);
    }

    static JavaJdiDebugAdapter launch(String debugId, Path workspaceRoot, Path workdir, String classpath,
        DebugModels.LaunchRequest req, Map<Path, String> bpPaths) {
        if (req.mainClass() == null || req.mainClass().isBlank()) {
            throw new IllegalArgumentException("Java Launch 模式必须提供 mainClass");
        }
        int port = allocateFreePort();
        String javaBin =
            Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java").toString();
        List<String> cmd = new ArrayList<>(
            List.of(javaBin, "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:" + port));
        if (req.vmArgs() != null) {
            req.vmArgs().stream().filter(a -> a != null && !a.isBlank()).forEach(cmd::add);
        }
        if (classpath != null && !classpath.isBlank()) {
            cmd.addAll(List.of("-cp", classpath));
        }
        cmd.add(req.mainClass().strip());
        if (req.args() != null) {
            req.args().stream().filter(a -> a != null).forEach(cmd::add);
        }
        StringBuilder stderr = new StringBuilder();
        ProcessContext proc = launchProcessContext(debugId, cmd, workdir, req.env(), stderr);
        try {
            VirtualMachine vm = attachVm("127.0.0.1", port, req.effectiveTimeoutMs(), proc.process(), stderr);
            AdapterTarget meta = new AdapterTarget(debugId, DebugModels.DebugRuntime.JAVA, DebugModels.DebugMode.LAUNCH,
                workspaceRoot, req.mainClass().strip(), "127.0.0.1:" + port);
            return startConnected(meta, proc, req.shouldStopOnEntry(), vm, req.initialBreakpoints(), bpPaths);
        } catch (RuntimeException e) {
            destroyProcessTree(proc.process());
            throw e;
        }
    }

    static JavaJdiDebugAdapter attach(String debugId, Path workspaceRoot, DebugModels.AttachRequest req,
        Map<Path, String> bpPaths) {
        if (req.port() == null || req.port() < 1 || req.port() > 65_535) {
            throw new IllegalArgumentException("Attach 模式必须提供有效端口（1-65535）");
        }
        String host = req.effectiveHost();
        String addr = host + ":" + req.port();
        VirtualMachine vm = attachVm(host, req.port(), req.effectiveTimeoutMs(), null, null);
        AdapterTarget meta = new AdapterTarget(debugId, DebugModels.DebugRuntime.JAVA, DebugModels.DebugMode.ATTACH,
            workspaceRoot, "Attach " + addr, addr);
        return startConnected(meta, ProcessContext.detached(debugId), false, vm, req.initialBreakpoints(), bpPaths);
    }

    private static JavaJdiDebugAdapter startConnected(AdapterTarget meta, ProcessContext proc, boolean stopOnEntry,
        VirtualMachine vm, Map<String, List<BreakpointSpec>> initialBps, Map<Path, String> paths) {
        JavaJdiDebugAdapter adapter = new JavaJdiDebugAdapter(meta, proc, stopOnEntry, vm);
        adapter.installInitialBreakpoints(initialBps, paths);
        adapter.state = DebugSessionState.RUNNING;
        Thread.ofPlatform().daemon(true).name("pilot-jdi-events-" + meta.debugId()).start(adapter::runEventLoop);
        return adapter;
    }

    private static VirtualMachine attachVm(String host, int port, int timeoutMs, Process proc, StringBuilder stderr) {
        AttachingConnector conn = Bootstrap.virtualMachineManager().attachingConnectors().stream()
            .filter(c -> "com.sun.jdi.SocketAttach".equals(c.name())
                || (c.transport() != null && "dt_socket".equals(c.transport().name())))
            .findFirst().orElseThrow(() -> new IllegalStateException("当前 JDK 未提供 JDI SocketAttachingConnector"));
        return waitWithRetry("JDWP " + host + ":" + port, timeoutMs, proc, stderr, () -> {
            Map<String, Connector.Argument> args = conn.defaultArguments();
            args.get("hostname").setValue(host);
            args.get("port").setValue(String.valueOf(port));
            if (args.containsKey("timeout")) {
                args.get("timeout").setValue("1500");
            }
            return conn.attach(args);
        });
    }

    @Override
    public String currentThreadId() {
        return pausedThread == null ? null : String.valueOf(pausedThread.uniqueID());
    }

    @Override
    public List<BreakpointResult> setBreakpoints(Path resolvedFile, String relativePath, List<BreakpointSpec> specs) {
        String normRel = relativePath.replace('\\', '/');
        SourceMeta meta = parseJavaSourceMeta(canonicalPath(resolvedFile));
        return callJdi(() -> {
            ensureActive();
            EventRequestManager erm = vm.eventRequestManager();
            List<ManagedBp> old = breakpointsByPath.remove(normRel);
            if (old != null) {
                old.forEach(b -> erm.deleteEventRequests(List.copyOf(b.requests)));
            }
            ClassPrepareRequest oldPrep = prepareByPath.remove(normRel);
            if (oldPrep != null) {
                erm.deleteEventRequest(oldPrep);
            }
            List<ManagedBp> created = new ArrayList<>();
            List<BreakpointResult> results = new ArrayList<>();
            List<ReferenceType> loaded = vm.allClasses();
            for (BreakpointSpec spec : specs == null ? List.<BreakpointSpec>of() : specs) {
                String bpId = "jbp-" + bpSeq.incrementAndGet();
                if (spec.line() < 1 || !spec.isEnabled()) {
                    results
                        .add(new BreakpointResult(bpId, normRel, spec.line(), false, spec.line() < 1 ? "无效行号" : "已禁用"));
                    continue;
                }
                ManagedBp bp = ManagedBp.create(bpId, normRel, meta, spec);
                created.add(bp);
                loaded.stream().filter(ref -> matchesType(bp, ref)).forEach(ref -> bindBreakpointLocked(bp, ref));
                results.add(bp.toResult());
            }
            if (!created.isEmpty()) {
                breakpointsByPath.put(normRel, created);
                ClassPrepareRequest req = erm.createClassPrepareRequest();
                if (vm.canUseSourceNameFilters()) {
                    req.addSourceNameFilter(meta.fileName());
                } else {
                    req.addClassFilter(meta.fqn() + "*");
                }
                req.setSuspendPolicy(EventRequest.SUSPEND_ALL);
                req.enable();
                prepareByPath.put(normRel, req);
            }
            return List.copyOf(results);
        }, List.of());
    }

    @Override
    public Map<String, List<BreakpointResult>> allBreakpoints() {
        Map<String, List<BreakpointResult>> out = new LinkedHashMap<>();
        breakpointsByPath.forEach((p, list) -> out.put(p, list.stream().map(ManagedBp::toResult).toList()));
        return Map.copyOf(out);
    }

    @Override
    public void resume() {
        callJdi(() -> {
            ensureActive();
            deleteStepRequestsLocked();
            resumeLocked();
            return null;
        }, null);
    }

    @Override
    protected void doStep(StepKind kind) {
        int depth = switch (kind) {
            case OVER -> StepRequest.STEP_OVER;
            case INTO -> StepRequest.STEP_INTO;
            case OUT -> StepRequest.STEP_OUT;
        };
        callJdi(() -> {
            ensurePaused();
            if (pausedThread == null) {
                throw new IllegalStateException("未定位到暂停线程");
            }
            deleteStepRequestsLocked();
            StepRequest req = vm.eventRequestManager().createStepRequest(pausedThread, StepRequest.STEP_LINE, depth);
            req.setSuspendPolicy(EventRequest.SUSPEND_ALL);
            req.addCountFilter(1);
            if (kind == StepKind.INTO) {
                STEP_EXCLUDES.forEach(req::addClassExclusionFilter);
            }
            req.enable();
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
                enterPausedLocked(null, resolveThreadLocked(null), "pause", false);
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
                LOG.debug("关闭 JDI VM 异常 debugId={}: {}", debugId, e.getMessage());
            }
        }
        destroyProcessTree(launchedProcess);
        markJdiTerminated(terminateTarget ? "terminated" : "disconnected");
    }

    @Override
    public List<DebugModels.DebugThread> threads() {
        return callJdi(() -> {
            if (state == DebugSessionState.TERMINATED || state == DebugSessionState.FAILED) {
                return List.of();
            }
            return vm.allThreads().stream()
                .map(t -> new DebugModels.DebugThread(String.valueOf(t.uniqueID()), t.name(),
                    THREAD_STATES.getOrDefault(t.status(), "unknown"), t.isSuspended(), t.equals(pausedThread)))
                .toList();
        }, List.of());
    }

    @Override
    public List<StackFrameInfo> frames(String threadId) {
        return callJdi(() -> {
            ensureActive();
            ThreadReference thread = resolveThreadLocked(threadId);
            if (thread == null || !thread.isSuspended()) {
                return List.of();
            }
            List<StackFrame> raw = thread.frames();
            List<StackFrameInfo> out = new ArrayList<>(raw.size());
            String tid = String.valueOf(thread.uniqueID());
            for (int i = 0; i < raw.size(); i++) {
                out.add(toFrameInfo(tid + ":" + i, raw.get(i).location()));
            }
            return List.copyOf(out);
        }, List.of());
    }

    @Override
    public List<DebugModels.VariableInfo> variables(String frameId, String variablesReference) {
        return callJdi(() -> {
            ensurePaused();
            if (variablesReference != null && !variablesReference.isBlank()) {
                return evaluator.expandReference(pausedThread, variablesReference, pausedByEvent);
            }
            FrameRef ref = parseFrameRefLocked(frameId);
            return evaluator.inspectFrameVariables(ref.thread(), ref.index());
        }, List.of());
    }

    @Override
    public DebugModels.EvaluateResult evaluate(String frameId, String expression) {
        return callJdi(() -> {
            ensurePaused();
            FrameRef ref = parseFrameRefLocked(frameId);
            return evaluator.evaluate(ref.thread(), ref.index(), expression, pausedByEvent);
        }, DebugModels.EvaluateResult.failure("目标 JVM 已断开连接"));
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
            while (!closed.get()) {
                EventSet set = vm.eventQueue().remove();
                boolean resume;
                synchronized (jdiLock) {
                    resume = handleEventSetLocked(set);
                }
                if (resume) {
                    set.resume();
                }
            }
        } catch (VMDisconnectedException e) {
            markJdiTerminated("vm_disconnected");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            markJdiTerminated("interrupted");
        } catch (RuntimeException e) {
            LOG.warn("JDI 事件循环异常 debugId={}: {}", debugId, e.getMessage());
            errorMessage = e.getMessage();
            markJdiTerminated("error");
        }
    }

    private boolean handleEventSetLocked(EventSet set) {
        boolean resume = true;
        for (Event event : set) {
            if (event instanceof VMStartEvent start && stopOnEntry) {
                enterPausedLocked(set, start.thread(), "entry", true);
                resume = false;
            } else if (event instanceof ClassPrepareEvent p) {
                onClassPreparedLocked(p.referenceType());
            } else if (event instanceof BreakpointEvent bp && !handleBreakpointEventLocked(set, bp)) {
                resume = false;
            } else if (event instanceof StepEvent step) {
                deleteStepRequestsLocked();
                enterPausedLocked(set, step.thread(), "step", true);
                resume = false;
            } else if (event instanceof VMDeathEvent || event instanceof VMDisconnectEvent) {
                markJdiTerminated("exited");
                return false;
            }
        }
        return resume;
    }

    private void onClassPreparedLocked(ReferenceType refType) {
        breakpointsByPath.values().stream().flatMap(List::stream)
            .filter(bp -> matchesType(bp, refType) && !bp.boundTypes.contains(refType)).forEach(bp -> {
                boolean wasVerified = bp.verified.get();
                bindBreakpointLocked(bp, refType);
                if (!wasVerified && bp.verified.get()) {
                    events.emit("breakpoint_verified", "class_prepare", null, null,
                        Map.of("id", bp.id, "path", bp.relativePath, "line", bp.spec.line(), "verified", true));
                }
            });
    }

    private boolean handleBreakpointEventLocked(EventSet set, BreakpointEvent event) {
        ManagedBp bp =
            event.request() != null && event.request().getProperty(BP_PROP) instanceof ManagedBp m ? m : null;
        if (bp != null && bp.spec.hasCondition()) {
            try {
                if (!evaluator.evaluateCondition(event.thread(), 0, bp.spec.condition(), true)) {
                    return true;
                }
            } catch (RuntimeException e) {
                appendOutput("stderr", "[断点条件求值失败 " + bp.relativePath + ":" + bp.spec.line() + "] " + e.getMessage());
                return true;
            }
        }
        if (bp != null && bp.spec.hasLogMessage()) {
            appendOutput("logpoint",
                interpolateLogMessage(bp.spec.logMessage(), expr -> evaluator.evaluate(event.thread(), 0, expr, true)));
            return true;
        }
        deleteStepRequestsLocked();
        enterPausedLocked(set, event.thread(), "breakpoint", true);
        return false;
    }

    private void enterPausedLocked(EventSet set, ThreadReference thread, String reason, boolean byEvent) {
        pausedEventSet = set;
        pausedThread = thread;
        pausedByEvent = byEvent;
        lastPauseReason = reason;
        evaluator.clearReferences();
        currentLocation = null;
        try {
            if (thread != null && thread.frameCount() > 0) {
                currentLocation = toFrameInfo(thread.uniqueID() + ":0", thread.frame(0).location());
            }
        } catch (IncompatibleThreadStateException e) {
            LOG.debug("读取栈顶位置失败: {}", e.getMessage());
        }
        state = DebugSessionState.PAUSED;
        events.emit("paused", reason, currentThreadId(), currentLocation, Map.of());
    }

    private void resumeLocked() {
        evaluator.clearReferences();
        String tid = currentThreadId();
        EventSet set = pausedEventSet;
        pausedEventSet = null;
        pausedThread = null;
        pausedByEvent = false;
        currentLocation = null;
        state = DebugSessionState.RUNNING;
        if (set != null) {
            set.resume();
        } else {
            vm.resume();
        }
        events.emit("resumed", "resume", tid, null, Map.of());
    }

    private void deleteStepRequestsLocked() {
        List<StepRequest> existing = List.copyOf(vm.eventRequestManager().stepRequests());
        if (!existing.isEmpty()) {
            vm.eventRequestManager().deleteEventRequests(existing);
        }
    }

    private void bindBreakpointLocked(ManagedBp bp, ReferenceType ref) {
        try {
            List<Location> locs = ref.locationsOfLine(bp.spec.line());
            if (locs.isEmpty()) {
                return;
            }
            BreakpointRequest req = vm.eventRequestManager().createBreakpointRequest(locs.get(0));
            req.setSuspendPolicy(EventRequest.SUSPEND_ALL);
            req.putProperty(BP_PROP, bp);
            req.enable();
            bp.requests.add(req);
            bp.boundTypes.add(ref);
            bp.verified.set(true);
            bp.message.set(null);
        } catch (AbsentInformationException e) {
            bp.message.set("类缺少行号调试信息（请使用 javac -g 编译）");
        }
    }

    private static boolean matchesType(ManagedBp bp, ReferenceType ref) {
        String name = ref.name();
        if (name.equals(bp.meta.fqn()) || name.startsWith(bp.meta.fqn() + "$")) {
            return true;
        }
        int dot = name.lastIndexOf('.');
        String refPkg = dot < 0 ? "" : name.substring(0, dot + 1);
        if (bp.meta.pkgPrefix().equals(refPkg)) {
            try {
                return bp.meta.fileName().equals(ref.sourceName());
            } catch (AbsentInformationException e) {
                LOG.debug("类型缺少 sourceName {}: {}", name, e.getMessage());
            }
        }
        return false;
    }

    private StackFrameInfo toFrameInfo(String frameId, Location loc) {
        String className = loc.declaringType().name();
        String rawSource;
        try {
            rawSource = loc.sourcePath().replace('\\', '/');
        } catch (AbsentInformationException e) {
            String outer = className.contains("$") ? className.substring(0, className.indexOf('$')) : className;
            rawSource = outer.replace('.', '/') + ".java";
        }
        String srcPath = rawSource;
        String mapped = sourceRoots.stream().map(r -> r.resolve(srcPath)).filter(Files::isRegularFile)
            .map(p -> toRelativePath(workspaceRoot, p)).filter(r -> r != null).findFirst()
            .orElseGet(() -> breakpointsByPath.values().stream().flatMap(List::stream)
                .filter(bp -> className.equals(bp.meta.fqn()) || className.startsWith(bp.meta.fqn() + "$"))
                .map(bp -> bp.relativePath).findFirst().orElse(null));
        return new StackFrameInfo(frameId, loc.method().name(), className, mapped != null ? mapped : srcPath,
            loc.lineNumber(), mapped != null);
    }

    private FrameRef parseFrameRefLocked(String frameId) {
        if (frameId == null || frameId.isBlank()) {
            return new FrameRef(pausedThread, 0);
        }
        int sep = frameId.lastIndexOf(':');
        ThreadReference t = sep > 0 ? resolveThreadLocked(frameId.substring(0, sep)) : pausedThread;
        int idx = Integer.parseInt(sep > 0 ? frameId.substring(sep + 1) : frameId);
        return new FrameRef(t != null ? t : pausedThread, Math.max(0, idx));
    }

    private ThreadReference resolveThreadLocked(String threadId) {
        if (threadId != null && !threadId.isBlank()) {
            return vm.allThreads().stream().filter(t -> String.valueOf(t.uniqueID()).equals(threadId)).findFirst()
                .orElse(pausedThread);
        }
        return pausedThread != null ? pausedThread : vm.allThreads().stream().filter(t -> "main".equals(t.name()))
            .findFirst().orElseGet(() -> vm.allThreads().isEmpty() ? null : vm.allThreads().get(0));
    }

    private void markJdiTerminated(String reason) {
        pausedEventSet = null;
        pausedThread = null;
        evaluator.clearReferences();
        transitionTerminated(reason);
    }

    private static List<Path> discoverSourceRoots(Path root) {
        List<Path> roots = new ArrayList<>(List.of(root));
        Stream.of("src/main/java", "src/test/java", "src").map(root::resolve).filter(Files::isDirectory)
            .forEach(roots::add);
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory).limit(32)
                .flatMap(sub -> Stream.of(sub.resolve("src/main/java"), sub.resolve("src/test/java")))
                .filter(Files::isDirectory).forEach(roots::add);
        } catch (IOException e) {
            LOG.debug("扫描 Java 源码根目录失败: {}", e.getMessage());
        }
        return List.copyOf(roots);
    }

    private static SourceMeta parseJavaSourceMeta(Path file) {
        String name = file.getFileName().toString();
        String stem = name.endsWith(".java") ? name.substring(0, name.length() - 5) : name;
        String pkg = "";
        if (Files.isRegularFile(file)) {
            try {
                Matcher m = PACKAGE_DECL.matcher(Files.readString(file, StandardCharsets.UTF_8));
                pkg = m.find() ? m.group(1).strip() : "";
            } catch (IOException e) {
                LOG.debug("读取 Java 包名失败 {}: {}", file, e.getMessage());
            }
        }
        return new SourceMeta(pkg.isEmpty() ? stem : pkg + "." + stem, pkg.isEmpty() ? "" : pkg + ".", name);
    }

    @FunctionalInterface
    private interface JdiAction<T> {
        T run() throws IncompatibleThreadStateException;
    }

    private record SourceMeta(String fqn, String pkgPrefix, String fileName) {
    }

    private record FrameRef(ThreadReference thread, int index) {
    }

    private record ManagedBp(String id, String relativePath, SourceMeta meta, BreakpointSpec spec,
        List<BreakpointRequest> requests, Set<ReferenceType> boundTypes, AtomicBoolean verified,
        AtomicReference<String> message) {
        static ManagedBp create(String id, String rel, SourceMeta meta, BreakpointSpec spec) {
            return new ManagedBp(id, rel, meta, spec, new ArrayList<>(), new HashSet<>(), new AtomicBoolean(false),
                new AtomicReference<>("等待类加载后自动绑定"));
        }

        BreakpointResult toResult() {
            return new BreakpointResult(id, relativePath, spec.line(), verified.get(), message.get());
        }
    }
}
