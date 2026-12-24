package com.pilot.server.ide.debug;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.debug.DebugAdapter.StepKind;
import com.pilot.server.ide.debug.DebugModels.DebugThread;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.DebugModels.SetVariableResult;
import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.ClassNotLoadedException;
import com.sun.jdi.ClassType;
import com.sun.jdi.Field;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.InvalidTypeException;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.AttachingConnector;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.StepRequest;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Java JDI 辅助组件：启动命令拼装、Socket 附着、线程/单步控制、源码根目录探测、包名匹配与运行态变量修改。
 */
@Slf4j
final class JavaJdiSupport {

    private static final String SOCKET_ATTACH_TRANSPORT = "dt_socket"; // JDWP Socket 传输层名
    private static final String SOCKET_ATTACH_SUFFIX = ".SocketAttach"; // JDI SocketAttach 连接器名称后缀
    private static final int MAX_SUBMODULE_SCAN = 32; // 最多探测的子模块目录数量
    private static final List<String> STEP_EXCLUDES =
        List.of("java.*", "javax.*", "jdk.*", "sun.*", "com.sun.*"); // StepInto 跳过的 JDK 包前缀
    private static final Map<Integer, String> THREAD_STATES = Map.of(ThreadReference.THREAD_STATUS_RUNNING, "running",
        ThreadReference.THREAD_STATUS_SLEEPING, "sleeping", ThreadReference.THREAD_STATUS_WAIT, "waiting",
        ThreadReference.THREAD_STATUS_MONITOR, "monitor", ThreadReference.THREAD_STATUS_NOT_STARTED, "not_started",
        ThreadReference.THREAD_STATUS_ZOMBIE, "zombie"); // JDI 线程状态映射表
    private static final Pattern PACKAGE_DECL =
        Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;"); // Java 源文件包声明匹配
    private static final Set<String> PRIMITIVES =
        Set.of("boolean", "byte", "short", "int", "long", "float", "double", "char"); // Java 原始类型名
    private static final Set<String> STRING_LIKE_TYPES =
        Set.of(String.class.getName(), CharSequence.class.getName(), Object.class.getName()); // 支持字符串字面量直接赋值的引用类型

    private JavaJdiSupport() {
    }

    @Getter
    static class SourceMeta {

        private final String fqn; // 主类全限定名
        private final String pkgPrefix; // 包名前缀（含尾点或空串）
        private final String fileName; // 源文件名

        SourceMeta(String fqn, String pkgPrefix, String fileName) {
            this.fqn = fqn;
            this.pkgPrefix = pkgPrefix;
            this.fileName = fileName;
        }
    }

    @Getter
    static class FrameRef {

        private final ThreadReference thread; // 目标线程引用
        private final int index; // 栈帧深度下标

        FrameRef(ThreadReference thread, int index) {
            this.thread = thread;
            this.index = index;
        }
    }

    /** 用当前 JDK 开一个只在本机监听的调试端口，连接前让程序停在入口。 */
    static List<String> buildLaunchCommand(int port, String classpath, LaunchRequest req) {
        String javaBin =
            Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java").toString();
        List<String> cmd = new ArrayList<>(
            List.of(javaBin, "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:" + port));
        // 虚拟机参数和类路径放在主类名前面，主类名后面的才会交给 main。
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
        return cmd;
    }

    /** 向当前 JDK 查找能通过网络端口连接目标 JVM 的调试器。 */
    static VirtualMachine attachVm(String host, int port, int timeoutMs, Process proc, StringBuilder stderr) {
        AttachingConnector conn = Bootstrap.virtualMachineManager().attachingConnectors().stream()
            .filter(c -> (c.name() != null && c.name().endsWith(SOCKET_ATTACH_SUFFIX))
                || (c.transport() != null && SOCKET_ATTACH_TRANSPORT.equals(c.transport().name())))
            .findFirst().orElseThrow(() -> new IllegalStateException("当前 JDK 未提供 JDI SocketAttachingConnector"));
        // 新进程打开端口需要时间，给每次连接单独设限，整体按请求的超时重试。
        return DebugProcessSupport.waitWithRetry("JDWP " + host + ":" + port, timeoutMs, proc, stderr, () -> {
            Map<String, Connector.Argument> args = conn.defaultArguments();
            args.get("hostname").setValue(host);
            args.get("port").setValue(String.valueOf(port));
            if (args.containsKey("timeout")) {
                args.get("timeout").setValue("1500");
            }
            return conn.attach(args);
        });
    }

    /** 先复制当前的单步请求再批量删除，避免边删边遍历同一份列表。 */
    static void deleteStepRequests(VirtualMachine vm) {
        List<StepRequest> existing = List.copyOf(vm.eventRequestManager().stepRequests());
        if (!existing.isEmpty()) {
            vm.eventRequestManager().deleteEventRequests(existing);
        }
    }

    /** 一次单步只停一次，进入方法时还要跳过不关心的库代码。 */
    static void createStepRequest(VirtualMachine vm, ThreadReference thread, StepKind kind) {
        int depth = switch (kind) {
            case OVER -> StepRequest.STEP_OVER;
            case INTO -> StepRequest.STEP_INTO;
            case OUT -> StepRequest.STEP_OUT;
        };
        StepRequest req = vm.eventRequestManager().createStepRequest(thread, StepRequest.STEP_LINE, depth);
        req.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        req.addCountFilter(1);
        if (kind == StepKind.INTO) {
            STEP_EXCLUDES.forEach(req::addClassExclusionFilter);
        }
        req.enable();
    }

    /** 线程是否暂停和它是不是本次命中断点的线程是两件事。 */
    static List<DebugThread> mapThreads(VirtualMachine vm, ThreadReference pausedThread) {
        return vm.allThreads().stream()
            .map(t -> new DebugThread(String.valueOf(t.uniqueID()), t.name(),
                THREAD_STATES.getOrDefault(t.status(), "unknown"), t.isSuspended(), t.equals(pausedThread)))
            .toList();
    }

    /** 没指定线程时先看当前暂停线程，手动暂停找不到它时再试主线程。 */
    static ThreadReference resolveThread(VirtualMachine vm, ThreadReference pausedThread, String threadId) {
        if (threadId != null && !threadId.isBlank()) {
            return vm.allThreads().stream().filter(t -> String.valueOf(t.uniqueID()).equals(threadId)).findFirst()
                .orElse(pausedThread);
        }
        return pausedThread != null ? pausedThread : vm.allThreads().stream().filter(t -> "main".equals(t.name()))
            .findFirst().orElseGet(() -> vm.allThreads().isEmpty() ? null : vm.allThreads().get(0));
    }

    /** 帧 ID 可以是线程号加帧序号，也兼容只给当前线程的帧序号。 */
    static FrameRef parseFrameRef(VirtualMachine vm, ThreadReference pausedThread, String frameId) {
        if (frameId == null || frameId.isBlank()) {
            return new FrameRef(pausedThread, 0);
        }
        int sep = frameId.lastIndexOf(':');
        ThreadReference thread = sep > 0 ? resolveThread(vm, pausedThread, frameId.substring(0, sep)) : pausedThread;
        int idx = Integer.parseInt(sep > 0 ? frameId.substring(sep + 1) : frameId);
        return new FrameRef(thread != null ? thread : pausedThread, Math.max(0, idx));
    }

    /** 栈帧只带包内路径，解析源码位置时还要试项目和一级子模块的源码根目录。 */
    static List<Path> discoverSourceRoots(Path root) {
        List<Path> roots = new ArrayList<>(List.of(root));
        Stream.of("src/main/java", "src/test/java", "src").map(root::resolve).filter(Files::isDirectory)
            .forEach(roots::add);
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory).limit(MAX_SUBMODULE_SCAN)
                .flatMap(sub -> Stream.of(sub.resolve("src/main/java"), sub.resolve("src/test/java")))
                .filter(Files::isDirectory).forEach(roots::add);
        } catch (IOException e) {
            log.debug("扫描 Java 源码根目录失败: {}", e.getMessage());
        }
        return List.copyOf(roots);
    }

    /** 从声明的包名还原完整类名，不能直接拿工作区相对目录当包名。 */
    static SourceMeta parseJavaSourceMeta(Path file) {
        String name = file.getFileName().toString();
        String stem = name.endsWith(".java") ? name.substring(0, name.length() - 5) : name;
        String pkg = readPackageName(file);
        return new SourceMeta(pkg.isEmpty() ? stem : pkg + "." + stem, pkg.isEmpty() ? "" : pkg + ".", name);
    }

    private static String readPackageName(Path file) {
        if (!Files.isRegularFile(file)) return "";
        try {
            Matcher m = PACKAGE_DECL.matcher(Files.readString(file, StandardCharsets.UTF_8));
            return m.find() ? m.group(1).strip() : "";
        } catch (IOException e) {
            log.debug("读取 Java 包名失败 {}: {}", file, e.getMessage());
            return "";
        }
    }

    /** 主类和内部类可以直接匹配，同一文件里的其他类还要核对包名和源文件名。 */
    static boolean matchesType(SourceMeta meta, ReferenceType ref) {
        String name = ref.name();
        if (name.equals(meta.getFqn()) || name.startsWith(meta.getFqn() + "$")) return true;
        int dot = name.lastIndexOf('.');
        String refPkg = dot < 0 ? "" : name.substring(0, dot + 1);
        if (!meta.getPkgPrefix().equals(refPkg)) return false;
        try {
            return meta.getFileName().equals(ref.sourceName());
        } catch (AbsentInformationException e) {
            log.debug("类型缺少 sourceName {}: {}", name, e.getMessage());
            return false;
        }
    }

    /** 暂停在异常处时，尽量给出异常类型和它自带的错误说明。 */
    static String describeException(ExceptionEvent event) {
        ObjectReference exc = event.exception();
        if (exc == null) {
            return "Exception";
        }
        String typeName = exc.referenceType().name();
        try {
            // 直接读 detailMessage，拿不到时保留类型名，不执行目标程序里的方法。
            Field detail = exc.referenceType().fieldByName("detailMessage");
            if (detail != null && exc.getValue(detail) instanceof StringReference msg && msg.value() != null
                && !msg.value().isBlank()) {
                return typeName + ": " + msg.value();
            }
        } catch (RuntimeException e) {
            log.debug("读取异常 detailMessage 失败 {}: {}", typeName, e.getMessage());
        }
        return typeName;
    }

    /** 把编辑器输入的新值写回选中帧，区分局部变量和对象字段。 */
    static SetVariableResult setFrameVariable(VirtualMachine vm, ThreadReference thread, int frameIndex, String scope,
        String name, String rawValue) throws IncompatibleThreadStateException {
        if (name == null || name.isBlank()) {
            return SetVariableResult.failure(name, "变量名不能为空");
        }
        if (rawValue == null) {
            return SetVariableResult.failure(name, "变量值不能为空");
        }
        if (thread == null || frameIndex < 0 || frameIndex >= thread.frameCount()) {
            return SetVariableResult.failure(name, "无效栈帧索引: " + frameIndex);
        }
        String cleanName = name.strip();
        // 明确写了 this 或指定字段时，不能误改同名局部变量。
        boolean preferField =
            "this".equalsIgnoreCase(scope) || "field".equalsIgnoreCase(scope) || cleanName.startsWith("this.");
        String fieldName = cleanName.startsWith("this.") ? cleanName.substring(5) : cleanName;
        StackFrame frame = thread.frame(frameIndex);
        try {
            // 没指定范围才按平常的名字查找顺序，先局部变量再字段。
            SetVariableResult localResult = preferField ? null : trySetLocal(vm, frame, cleanName, rawValue);
            if (localResult != null) return localResult;
            SetVariableResult fieldResult = trySetField(vm, frame, cleanName, fieldName, rawValue);
            if (fieldResult != null) return fieldResult;
            return SetVariableResult.failure(cleanName, "未找到可修改的局部变量或字段: " + cleanName);
        } catch (InvalidTypeException | ClassNotLoadedException | IllegalArgumentException
            | UnsupportedOperationException e) {
            return SetVariableResult.failure(cleanName, e.getMessage());
        }
    }

    /** 局部变量先按声明类型转换，再写入这一层栈帧。 */
    private static SetVariableResult trySetLocal(VirtualMachine vm, StackFrame frame, String cleanName,
        String rawValue) throws InvalidTypeException, ClassNotLoadedException {
        LocalVariable local = findLocal(frame, cleanName);
        if (local == null) return null;
        Value mirrored = toJdiValue(vm, local.typeName(), rawValue);
        frame.setValue(local, mirrored);
        String type = mirrored == null ? local.typeName() : mirrored.type().name();
        return SetVariableResult.success(cleanName, JavaJdiEvaluator.formatAny(mirrored), type);
    }

    private static LocalVariable findLocal(StackFrame frame, String name) {
        try {
            return frame.visibleVariableByName(name);
        } catch (AbsentInformationException e) {
            log.debug("读取局部变量符号失败 {}: {}", name, e.getMessage());
            return null;
        }
    }

    /** 优先从当前对象找实例字段，找不到再看所属类的静态字段。 */
    private static SetVariableResult trySetField(VirtualMachine vm, StackFrame frame, String reportName,
        String fieldName, String rawValue) throws InvalidTypeException, ClassNotLoadedException {
        SetVariableResult instanceResult =
            trySetInstanceField(vm, frame.thisObject(), reportName, fieldName, rawValue);
        if (instanceResult != null) return instanceResult;
        return trySetStaticField(vm, frame.location().declaringType(), reportName, fieldName, rawValue);
    }

    private static SetVariableResult trySetInstanceField(VirtualMachine vm, ObjectReference self, String reportName,
        String fieldName, String rawValue) throws InvalidTypeException, ClassNotLoadedException {
        if (self == null) return null;
        Field field = self.referenceType().fieldByName(fieldName);
        if (field == null || field.isStatic()) return null;
        Value mirrored = toJdiValue(vm, field.typeName(), rawValue);
        self.setValue(field, mirrored);
        String type = mirrored == null ? field.typeName() : mirrored.type().name();
        return SetVariableResult.success(reportName, JavaJdiEvaluator.formatAny(mirrored), type);
    }

    private static SetVariableResult trySetStaticField(VirtualMachine vm, ReferenceType declaring, String reportName,
        String fieldName, String rawValue) throws InvalidTypeException, ClassNotLoadedException {
        if (!(declaring instanceof ClassType ct)) return null;
        Field staticField = ct.fieldByName(fieldName);
        if (staticField == null || !staticField.isStatic()) return null;
        Value mirrored = toJdiValue(vm, staticField.typeName(), rawValue);
        ct.setValue(staticField, mirrored);
        String type = mirrored == null ? staticField.typeName() : mirrored.type().name();
        return SetVariableResult.success(reportName, JavaJdiEvaluator.formatAny(mirrored), type);
    }

    /** 按目标变量的声明类型解析输入，不能把所有输入都当字符串写回去。 */
    static Value toJdiValue(VirtualMachine vm, String typeName, String rawValue) {
        String s = rawValue.strip();
        // 不带引号的 null 表示空引用，带引号的才是字符串内容。
        if ("null".equals(s)) {
            Checks.isTrue(!PRIMITIVES.contains(typeName), "原始类型 " + typeName + " 不能赋值为 null");
            return null;
        }
        if (STRING_LIKE_TYPES.contains(typeName)) {
            return vm.mirrorOf(unquoteString(s));
        }
        // 不同数字类型分别解析，超出目标类型范围时直接报错。
        return switch (typeName) {
            case "boolean" -> vm.mirrorOf(parseBooleanStrict(s));
            case "byte" -> vm.mirrorOf(Byte.parseByte(s));
            case "short" -> vm.mirrorOf(Short.parseShort(s));
            case "int" -> vm.mirrorOf(Integer.parseInt(s));
            case "long" -> vm.mirrorOf(Long.parseLong(stripSuffix(s, 'L')));
            case "float" -> vm.mirrorOf(Float.parseFloat(stripSuffix(s, 'F')));
            case "double" -> vm.mirrorOf(Double.parseDouble(stripSuffix(s, 'D')));
            case "char" -> vm.mirrorOf(parseChar(s));
            default -> throw new IllegalArgumentException("暂不支持直接赋值为类型: " + typeName);
        };
    }

    /** 布尔值拼错时要告诉用户，不能无声地把变量改成 false。 */
    private static boolean parseBooleanStrict(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        if ("true".equals(lower)) {
            return true;
        }
        if ("false".equals(lower)) {
            return false;
        }
        throw new IllegalArgumentException("非法 boolean 值: " + raw);
    }

    /** 允许照 Java 源码的习惯在数字后面带上类型后缀。 */
    private static String stripSuffix(String s, char upperSuffix) {
        if (s.length() > 1 && Character.toUpperCase(s.charAt(s.length() - 1)) == upperSuffix) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** 先还原转义再检查长度，例如换行符写出来有两个字符，实际只占一个 char。 */
    private static char parseChar(String s) {
        String inner = unquoteString(s);
        Checks.isTrue(inner.length() == 1, "非法 char 值: " + s);
        return inner.charAt(0);
    }

    /** 成对引号包住的输入才按字符串字面量解析，普通文本按原样保留。 */
    private static String unquoteString(String s) {
        boolean doubleQuoted = s.startsWith("\"") && s.endsWith("\"");
        boolean singleQuoted = s.startsWith("'") && s.endsWith("'");
        if (s.length() < 2 || (!doubleQuoted && !singleQuoted)) return s;
        String body = s.substring(1, s.length() - 1);
        StringBuilder out = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            // 紧跟反斜杠的字符和它一起处理，下一轮从转义序列后面继续。
            if (ch == '\\' && i + 1 < body.length()) {
                out.append(unescapeChar(body.charAt(++i)));
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private static char unescapeChar(char esc) {
        return switch (esc) {
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            default -> esc;
        };
    }
}
