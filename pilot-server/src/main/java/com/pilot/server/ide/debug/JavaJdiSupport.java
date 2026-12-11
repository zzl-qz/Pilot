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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.HostOs;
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

/** Java JDI 辅助组件：源码根目录探测、包名匹配、异常详情提取与运行态变量修改。 */
final class JavaJdiSupport {
    private static final Logger LOG = LoggerFactory.getLogger(JavaJdiSupport.class);
    private static final Pattern PACKAGE_DECL = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");
    private static final Set<String> PRIMITIVES =
        Set.of("boolean", "byte", "short", "int", "long", "float", "double", "char");

    private JavaJdiSupport() {
    }

    record SourceMeta(String fqn, String pkgPrefix, String fileName) {
    }

    static List<String> buildLaunchCommand(int port, String classpath, LaunchRequest req) {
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
        return cmd;
    }

    static VirtualMachine attachVm(String host, int port, int timeoutMs, Process proc, StringBuilder stderr) {
        AttachingConnector conn = Bootstrap.virtualMachineManager().attachingConnectors().stream()
            .filter(c -> "com.sun.jdi.SocketAttach".equals(c.name())
                || (c.transport() != null && "dt_socket".equals(c.transport().name())))
            .findFirst().orElseThrow(() -> new IllegalStateException("当前 JDK 未提供 JDI SocketAttachingConnector"));
        return DebugAdapter.waitWithRetry("JDWP " + host + ":" + port, timeoutMs, proc, stderr, () -> {
            Map<String, Connector.Argument> args = conn.defaultArguments();
            args.get("hostname").setValue(host);
            args.get("port").setValue(String.valueOf(port));
            if (args.containsKey("timeout")) {
                args.get("timeout").setValue("1500");
            }
            return conn.attach(args);
        });
    }

    static List<Path> discoverSourceRoots(Path root) {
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

    static SourceMeta parseJavaSourceMeta(Path file) {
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

    static boolean matchesType(SourceMeta meta, ReferenceType ref) {
        String name = ref.name();
        if (name.equals(meta.fqn()) || name.startsWith(meta.fqn() + "$")) {
            return true;
        }
        int dot = name.lastIndexOf('.');
        String refPkg = dot < 0 ? "" : name.substring(0, dot + 1);
        if (meta.pkgPrefix().equals(refPkg)) {
            try {
                return meta.fileName().equals(ref.sourceName());
            } catch (AbsentInformationException e) {
                LOG.debug("类型缺少 sourceName {}: {}", name, e.getMessage());
            }
        }
        return false;
    }

    static String describeException(ExceptionEvent event) {
        ObjectReference exc = event.exception();
        if (exc == null) {
            return "Exception";
        }
        String typeName = exc.referenceType().name();
        try {
            Field detail = exc.referenceType().fieldByName("detailMessage");
            if (detail != null && exc.getValue(detail) instanceof StringReference msg && msg.value() != null
                && !msg.value().isBlank()) {
                return typeName + ": " + msg.value();
            }
        } catch (RuntimeException e) {
            LOG.debug("读取异常 detailMessage 失败 {}: {}", typeName, e.getMessage());
        }
        return typeName;
    }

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
        boolean preferField =
            "this".equalsIgnoreCase(scope) || "field".equalsIgnoreCase(scope) || cleanName.startsWith("this.");
        String fieldName = cleanName.startsWith("this.") ? cleanName.substring(5) : cleanName;
        StackFrame frame = thread.frame(frameIndex);
        try {
            if (!preferField) {
                LocalVariable local = findLocal(frame, cleanName);
                if (local != null) {
                    Value mirrored = toJdiValue(vm, local.typeName(), rawValue);
                    frame.setValue(local, mirrored);
                    String type = mirrored == null ? local.typeName() : mirrored.type().name();
                    return SetVariableResult.success(cleanName, JavaJdiEvaluator.formatAny(mirrored), type);
                }
            }
            SetVariableResult fieldResult = trySetField(vm, frame, cleanName, fieldName, rawValue);
            if (fieldResult != null) {
                return fieldResult;
            }
            return SetVariableResult.failure(cleanName, "未找到可修改的局部变量或字段: " + cleanName);
        } catch (InvalidTypeException | ClassNotLoadedException | IllegalArgumentException
            | UnsupportedOperationException e) {
            return SetVariableResult.failure(cleanName, e.getMessage());
        }
    }

    private static LocalVariable findLocal(StackFrame frame, String name) {
        try {
            return frame.visibleVariableByName(name);
        } catch (AbsentInformationException e) {
            LOG.debug("读取局部变量符号失败 {}: {}", name, e.getMessage());
            return null;
        }
    }

    private static SetVariableResult trySetField(VirtualMachine vm, StackFrame frame, String reportName,
        String fieldName, String rawValue) throws InvalidTypeException, ClassNotLoadedException {
        ObjectReference self = frame.thisObject();
        if (self != null) {
            Field field = self.referenceType().fieldByName(fieldName);
            if (field != null && !field.isStatic()) {
                Value mirrored = toJdiValue(vm, field.typeName(), rawValue);
                self.setValue(field, mirrored);
                String type = mirrored == null ? field.typeName() : mirrored.type().name();
                return SetVariableResult.success(reportName, JavaJdiEvaluator.formatAny(mirrored), type);
            }
        }
        ReferenceType declaring = frame.location().declaringType();
        if (declaring instanceof ClassType ct) {
            Field staticField = ct.fieldByName(fieldName);
            if (staticField != null && staticField.isStatic()) {
                Value mirrored = toJdiValue(vm, staticField.typeName(), rawValue);
                ct.setValue(staticField, mirrored);
                String type = mirrored == null ? staticField.typeName() : mirrored.type().name();
                return SetVariableResult.success(reportName, JavaJdiEvaluator.formatAny(mirrored), type);
            }
        }
        return null;
    }

    static Value toJdiValue(VirtualMachine vm, String typeName, String rawValue) {
        String s = rawValue.strip();
        if ("null".equals(s)) {
            if (PRIMITIVES.contains(typeName)) {
                throw new IllegalArgumentException("原始类型 " + typeName + " 不能赋值为 null");
            }
            return null;
        }
        return switch (typeName) {
            case "boolean" -> vm.mirrorOf(parseBooleanStrict(s));
            case "byte" -> vm.mirrorOf(Byte.parseByte(s));
            case "short" -> vm.mirrorOf(Short.parseShort(s));
            case "int" -> vm.mirrorOf(Integer.parseInt(s));
            case "long" -> vm.mirrorOf(Long.parseLong(stripSuffix(s, 'L')));
            case "float" -> vm.mirrorOf(Float.parseFloat(stripSuffix(s, 'F')));
            case "double" -> vm.mirrorOf(Double.parseDouble(stripSuffix(s, 'D')));
            case "char" -> vm.mirrorOf(parseChar(s));
            case "java.lang.String", "java.lang.CharSequence", "java.lang.Object" -> vm.mirrorOf(unquoteString(s));
            default -> throw new IllegalArgumentException("暂不支持直接赋值为类型: " + typeName);
        };
    }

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

    private static String stripSuffix(String s, char upperSuffix) {
        if (s.length() > 1 && Character.toUpperCase(s.charAt(s.length() - 1)) == upperSuffix) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static char parseChar(String s) {
        String inner = unquoteString(s);
        if (inner.length() != 1) {
            throw new IllegalArgumentException("非法 char 值: " + s);
        }
        return inner.charAt(0);
    }

    private static String unquoteString(String s) {
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            String body = s.substring(1, s.length() - 1);
            StringBuilder out = new StringBuilder(body.length());
            for (int i = 0; i < body.length(); i++) {
                char ch = body.charAt(i);
                if (ch == '\\' && i + 1 < body.length()) {
                    char next = body.charAt(++i);
                    out.append(unescapeChar(next));
                } else {
                    out.append(ch);
                }
            }
            return out.toString();
        }
        return s;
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
