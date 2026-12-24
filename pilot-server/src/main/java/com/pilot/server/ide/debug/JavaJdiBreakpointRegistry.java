package com.pilot.server.ide.debug;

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

import com.pilot.server.ide.debug.DebugAdapterSupport.EventDispatcher;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.JavaJdiSupport.SourceMeta;
import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.Location;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.ExceptionRequest;

import lombok.Getter;

/**
 * Java JDI 断点注册表与源码路径映射器：负责行断点绑定、延迟类加载自动绑定、异常断点更新与栈帧路径解析。
 */
class JavaJdiBreakpointRegistry {

    private static final String BP_PROP = "pilot.bp"; // 挂载在 BreakpointRequest 上的断点元数据属性键

    private final Path workspaceRoot; // 规范化工作区根目录
    private final List<Path> sourceRoots; // 自动探测的源码根目录列表
    private final AtomicInteger bpSeq = new AtomicInteger(); // 断点 ID 递增计数器
    private final Map<String, List<ManagedBp>> breakpointsByPath = new ConcurrentHashMap<>(); // 按相对路径索引的断点表
    private final Map<String, ClassPrepareRequest> prepareByPath = new ConcurrentHashMap<>(); // 按相对路径索引的类加载监听

    JavaJdiBreakpointRegistry(Path workspaceRoot) {
        this.workspaceRoot = workspaceRoot;
        this.sourceRoots = JavaJdiSupport.discoverSourceRoots(workspaceRoot);
    }

    /** 按文件替换行断点并注册 ClassPrepare 监听，由调用方持有 JDI 锁 */
    List<BreakpointResult> replaceBreakpoints(VirtualMachine vm, Path resolvedFile, String relativePath,
        List<BreakpointSpec> specs) {
        String normRel = relativePath.replace('\\', '/');
        SourceMeta meta = JavaJdiSupport.parseJavaSourceMeta(DebugPathSupport.canonicalPath(resolvedFile));
        EventRequestManager erm = vm.eventRequestManager();

        // 同一文件的断点按整组替换，旧的断点和等类加载的请求都得移除。
        List<ManagedBp> old = breakpointsByPath.remove(normRel);
        if (old != null) {
            old.forEach(b -> erm.deleteEventRequests(List.copyOf(b.getRequests())));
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
                results.add(new BreakpointResult(bpId, normRel, spec.line(), false, spec.line() < 1 ? "无效行号" : "已禁用"));
                continue;
            }
            ManagedBp bp = ManagedBp.create(bpId, normRel, meta, spec);
            created.add(bp);
            // 已经加载的类不会再触发首次加载事件，现在就试着绑定。
            loaded.stream().filter(ref -> JavaJdiSupport.matchesType(bp.getMeta(), ref))
                .forEach(ref -> bindBreakpoint(vm, bp, ref));
            results.add(bp.toResult());
        }

        if (created.isEmpty()) return List.copyOf(results);
        breakpointsByPath.put(normRel, created);
        // 还有些类要等程序跑到对应代码才加载，先订阅它们的加载事件。
        ClassPrepareRequest req = erm.createClassPrepareRequest();
        if (vm.canUseSourceNameFilters()) {
            req.addSourceNameFilter(meta.getFileName());
        } else {
            req.addClassFilter(meta.getFqn() + "*");
        }
        req.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        req.enable();
        prepareByPath.put(normRel, req);
        return List.copyOf(results);
    }

    /** 重置目标 JVM 的异常断点请求，由调用方持有 JDI 锁 */
    void applyExceptionBreakpoints(VirtualMachine vm, boolean caught, boolean uncaught) {
        EventRequestManager erm = vm.eventRequestManager();
        List<ExceptionRequest> prior = List.copyOf(erm.exceptionRequests());
        if (!prior.isEmpty()) {
            erm.deleteEventRequests(prior);
        }
        if (caught || uncaught) {
            ExceptionRequest req = erm.createExceptionRequest(null, caught, uncaught);
            req.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            req.enable();
        }
    }

    Map<String, List<BreakpointResult>> allBreakpoints() {
        Map<String, List<BreakpointResult>> out = new LinkedHashMap<>();
        breakpointsByPath.forEach((p, list) -> out.put(p, list.stream().map(ManagedBp::toResult).toList()));
        return Map.copyOf(out);
    }

    /** 新类加载时补绑待验证断点，并推送 breakpoint_verified 事件 */
    void onClassPrepared(VirtualMachine vm, ReferenceType refType, EventDispatcher events) {
        breakpointsByPath.values().stream().flatMap(List::stream)
            .filter(bp -> JavaJdiSupport.matchesType(bp.getMeta(), refType) && !bp.getBoundTypes().contains(refType))
            .forEach(bp -> {
                boolean wasVerified = bp.getVerified().get();
                bindBreakpoint(vm, bp, refType);
                if (!wasVerified && bp.getVerified().get()) {
                    events.emit("breakpoint_verified", "class_prepare", null, null, Map.of("id", bp.getId(), "path",
                        bp.getRelativePath(), "line", bp.getSpec().line(), "verified", true));
                }
            });
    }

    ManagedBp resolveEventBreakpoint(BreakpointEvent event) {
        return event.request() != null && event.request().getProperty(BP_PROP) instanceof ManagedBp bp ? bp : null;
    }

    /** 将 JDI Location 映射为工作区相对路径栈帧信息 */
    StackFrameInfo toFrameInfo(String frameId, Location loc) {
        String className = loc.declaringType().name();
        String rawSource;
        try {
            rawSource = loc.sourcePath().replace('\\', '/');
        } catch (AbsentInformationException e) {
            // 没有源码路径时，从包名推回目录，内部类用外层类的文件名。
            String outer = className.contains("$") ? className.substring(0, className.indexOf('$')) : className;
            rawSource = outer.replace('.', '/') + ".java";
        }
        String srcPath = rawSource;
        // 先查已知源码目录，仍找不到再借用同一个类设置断点时提供的路径。
        String mapped = sourceRoots.stream().map(r -> r.resolve(srcPath)).filter(Files::isRegularFile)
            .map(p -> DebugPathSupport.toRelativePath(workspaceRoot, p)).filter(r -> r != null).findFirst()
            .orElseGet(() -> breakpointsByPath.values().stream().flatMap(List::stream)
                .filter(bp -> className.equals(bp.getMeta().getFqn())
                    || className.startsWith(bp.getMeta().getFqn() + "$"))
                .map(ManagedBp::getRelativePath).findFirst().orElse(null));
        return new StackFrameInfo(frameId, loc.method().name(), className, mapped != null ? mapped : srcPath,
            loc.lineNumber(), mapped != null);
    }

    /** 把用户选的源码行关联到虚拟机真正能停下来的位置。 */
    private void bindBreakpoint(VirtualMachine vm, ManagedBp bp, ReferenceType ref) {
        try {
            List<Location> locs = ref.locationsOfLine(bp.getSpec().line());
            if (locs.isEmpty()) {
                return;
            }
            // 同一行可能对应多个位置，这里选第一个，把原断点也挂到请求上。
            BreakpointRequest req = vm.eventRequestManager().createBreakpointRequest(locs.get(0));
            req.setSuspendPolicy(EventRequest.SUSPEND_ALL);
            req.putProperty(BP_PROP, bp);
            req.enable();
            bp.getRequests().add(req);
            bp.getBoundTypes().add(ref);
            // 请求启用后才标成已验证，空行等没有执行位置的情况保持未绑定。
            bp.getVerified().set(true);
            bp.getMessage().set(null);
        } catch (AbsentInformationException e) {
            bp.getMessage().set("类缺少行号调试信息（请使用 javac -g 编译）");
        }
    }

    @Getter
    static class ManagedBp {

        private final String id; // 断点唯一 ID
        private final String relativePath; // 工作区相对路径
        private final SourceMeta meta; // 源码包名与文件名元数据
        private final BreakpointSpec spec; // 原始断点规约
        private final List<BreakpointRequest> requests; // 已创建的 JDI 断点请求列表
        private final Set<ReferenceType> boundTypes; // 已绑定的目标类集合
        private final AtomicBoolean verified; // 是否已成功绑定
        private final AtomicReference<String> message; // 绑定状态提示

        ManagedBp(String id, String relativePath, SourceMeta meta, BreakpointSpec spec,
            List<BreakpointRequest> requests, Set<ReferenceType> boundTypes, AtomicBoolean verified,
            AtomicReference<String> message) {
            this.id = id;
            this.relativePath = relativePath;
            this.meta = meta;
            this.spec = spec;
            this.requests = requests;
            this.boundTypes = boundTypes;
            this.verified = verified;
            this.message = message;
        }

        static ManagedBp create(String id, String rel, SourceMeta meta, BreakpointSpec spec) {
            return new ManagedBp(id, rel, meta, spec, new ArrayList<>(), new HashSet<>(), new AtomicBoolean(false),
                new AtomicReference<>("等待类加载后自动绑定"));
        }

        BreakpointResult toResult() {
            return new BreakpointResult(id, relativePath, spec.line(), verified.get(), message.get());
        }
    }
}
