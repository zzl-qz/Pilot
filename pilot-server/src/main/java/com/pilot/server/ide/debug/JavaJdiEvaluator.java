package com.pilot.server.ide.debug;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;
import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.ArrayReference;
import com.sun.jdi.ClassType;
import com.sun.jdi.Field;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.InvalidTypeException;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectCollectedException;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.PrimitiveValue;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Java JDI 变量树懒展开、值格式化与表达式求值入口；
 * 优先级爬坡表达式解析与求值下沉至 {@link JavaJdiExprParser}。
 */
@Slf4j
class JavaJdiEvaluator {

    private static final int MAX_CHILDREN = 100; // 单次展开最大子项数
    private static final int MAX_REFS = 2_000; // 单次暂停态保留对象引用上限
    private static final int MAX_STRING_LEN = 512; // 字符串值展示截断上限
    private static final String MAP_TYPE_NAME = Map.class.getName(); // Map 接口全限定名
    private static final String COLLECTION_TYPE_NAME = Collection.class.getName(); // Collection 接口全限定名
    private static final Set<String> BOXED = Set.of(Integer.class.getName(), Long.class.getName(),
        Short.class.getName(), Byte.class.getName(), Double.class.getName(), Float.class.getName(),
        Boolean.class.getName(), Character.class.getName()); // 需拆箱展示的装箱类型集合

    private final ConcurrentHashMap<String, ObjectReference> refs = new ConcurrentHashMap<>(); // 暂停态对象引用表
    private final AtomicInteger refSeq = new AtomicInteger(); // 引用编号生成器

    /** 变量引用只对当前这次暂停有效，继续运行后旧引用要全部作废。 */
    void clearReferences() {
        refs.clear();
        refSeq.set(0);
    }

    /** 一次取出选中栈帧能看到的局部变量。 */
    List<VariableInfo> inspectFrameVariables(ThreadReference thread, int frameIndex)
        throws IncompatibleThreadStateException {
        if (thread == null || frameIndex < 0 || frameIndex >= thread.frameCount()) {
            return List.of();
        }
        StackFrame frame = thread.frame(frameIndex);
        List<VariableInfo> out = new ArrayList<>();
        // 实例方法里先列出 this。即使类没带局部变量信息，仍可能看得到它。
        if (frame.thisObject() != null) {
            out.add(toVar("this", frame.thisObject()));
        }
        try {
            List<LocalVariable> vars = frame.visibleVariables();
            // 把这批变量一起读回来，避免每个名字都向目标 JVM 请求一次。
            Map<LocalVariable, Value> vals = frame.getValues(vars);
            vars.forEach(v -> out.add(toVar(v.name(), vals.get(v))));
        } catch (AbsentInformationException e) {
            log.debug("目标类缺少调试符号信息: {}", e.getMessage());
        }
        return List.copyOf(out);
    }

    /** 点开变量时才读它的子项，旧引用或已回收的对象直接返回空列表。 */
    List<VariableInfo> expandReference(ThreadReference thread, String refId, boolean eventSuspended) {
        ObjectReference obj = refId == null ? null : refs.get(refId);
        if (obj == null) {
            return List.of();
        }
        try {
            if (obj instanceof ArrayReference array) {
                return expandArray(array);
            }
            // 只有因调试事件暂停的线程才尝试调用集合方法，否则按字段展示。
            List<VariableInfo> structured =
                eventSuspended && thread != null ? tryExpandStructured(thread, obj, obj.referenceType()) : null;
            return structured != null ? structured : expandFields(obj, obj.referenceType());
        } catch (ObjectCollectedException e) {
            log.debug("对象已被 GC 回收 ref={}: {}", refId, e.getMessage());
            return List.of();
        }
    }

    /** 表达式可能直接指向目标 JVM 的对象，也可能只在本机算出了一个值。 */
    EvaluateResult evaluate(ThreadReference thread, int frameIndex, String expr, boolean eventSuspended) {
        if (expr == null || expr.isBlank()) {
            return EvaluateResult.failure("表达式不能为空");
        }
        try {
            EvalVal ev = new JavaJdiExprParser(thread, frameIndex, expr.strip(), eventSuspended).eval();
            if (ev.getJdi() != null) {
                // 保留远端对象的引用，用户还能继续点开查看它的内容。
                VariableInfo info = toVar("result", ev.getJdi());
                return EvaluateResult.success(info.value(), info.type(), info.variablesReference(), info.expandable());
            }
            // 本地计算出的临时值没有对应的远端对象，不能接着展开。
            String type = ev.getHost() == null ? "null" : ev.getHost().getClass().getSimpleName().toLowerCase(Locale.ROOT);
            return EvaluateResult.success(formatAny(ev.getHost()), type, null, false);
        } catch (Exception e) {
            return EvaluateResult.failure(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    boolean evaluateCondition(ThreadReference thread, int frameIndex, String condition, boolean eventSuspended) {
        return isTruthy(new JavaJdiExprParser(thread, frameIndex, condition.strip(), eventSuspended).eval().getHost());
    }

    /** 尽量按平时看集合的方式展示内容，读不到元素时还可以看底层字段。 */
    private List<VariableInfo> tryExpandStructured(ThreadReference thread, ObjectReference obj, ReferenceType type) {
        if (!(type instanceof ClassType ct)) return null;
        try {
            // Map 需要保留键和值的对应关系，其他集合转成数组即可。
            if (ct.allInterfaces().stream().anyMatch(i -> MAP_TYPE_NAME.equals(i.name()))
                && invoke(thread, obj, "entrySet", List.of()) instanceof ObjectReference sr
                && invoke(thread, sr, "toArray", List.of()) instanceof ArrayReference entries) {
                return expandMapEntries(thread, entries);
            }
            if (ct.allInterfaces().stream().anyMatch(i -> COLLECTION_TYPE_NAME.equals(i.name()))
                && invoke(thread, obj, "toArray", List.of()) instanceof ArrayReference arr) {
                return expandArray(arr);
            }
        } catch (Exception e) {
            log.debug("集合/Map 展开失败，回退字段视图: {}", e.getMessage());
        }
        return null;
    }

    /** 用键作显示名，让用户展开 Map 时直接看到各个键对应的值。 */
    private List<VariableInfo> expandMapEntries(ThreadReference thread, ArrayReference entries) {
        List<VariableInfo> out = new ArrayList<>();
        for (int i = 0; i < Math.min(entries.length(), MAX_CHILDREN); i++) {
            if (!(entries.getValue(i) instanceof ObjectReference entry)) continue;
            out.add(toVar("[" + formatAny(invoke(thread, entry, "getKey", List.of())) + "]",
                invoke(thread, entry, "getValue", List.of())));
        }
        return finishSlice(out, entries.length(), "entries");
    }

    /** 只请求能显示的前一批元素，数组再大也不整份读回。 */
    private List<VariableInfo> expandArray(ArrayReference array) {
        int n = Math.min(array.length(), MAX_CHILDREN);
        List<Value> vals = n == 0 ? List.of() : array.getValues(0, n);
        List<VariableInfo> out = new ArrayList<>(n + 1);
        for (int i = 0; i < n; i++) {
            out.add(toVar("[" + i + "]", vals.get(i)));
        }
        return finishSlice(out, array.length(), "items");
    }

    /** 对象优先展示实例字段，找不到实例字段时再考虑静态字段。 */
    private List<VariableInfo> expandFields(ObjectReference obj, ReferenceType type) {
        List<Field> nonStatic = type.allFields().stream().filter(f -> !f.isStatic()).toList();
        List<Field> active = nonStatic.isEmpty() ? type.allFields() : nonStatic;
        List<Field> slice = active.subList(0, Math.min(active.size(), MAX_CHILDREN));
        Map<Field, Value> vals = obj.getValues(slice);
        List<VariableInfo> out = new ArrayList<>(slice.stream().map(f -> toVar(f.name(), vals.get(f))).toList());
        return finishSlice(out, active.size(), "fields");
    }

    /** 列表没展示完就补上剩余数量，避免用户把当前可见项当成全部内容。 */
    private static List<VariableInfo> finishSlice(List<VariableInfo> out, int total, String unit) {
        if (total > MAX_CHILDREN) {
            out.add(new VariableInfo("...", "(" + (total - MAX_CHILDREN) + " more " + unit + ")", "meta", null, false));
        }
        return List.copyOf(out);
    }

    /** 只有还值得展开的对象才分配引用，字符串和包装数字直接显示值。 */
    private VariableInfo toVar(String name, Value value) {
        if (value == null) {
            return new VariableInfo(name, "null", "null", null, false);
        }
        String ref = null;
        if (value instanceof ObjectReference obj && !(value instanceof StringReference) && unbox(obj) == null
            && refs.size() < MAX_REFS) {
            ref = "jdi-ref-" + refSeq.incrementAndGet();
            refs.put(ref, obj);
        }
        return new VariableInfo(name, formatAny(value), value.type().name(), ref, ref != null);
    }

    /** 变量面板先给出简短预览，不为显示任意对象去调用它的 toString。 */
    static String formatAny(Object value) {
        return switch (value) {
            case null -> "null";
            case String s -> quote(s);
            case StringReference str -> quote(str.value());
            case PrimitiveValue pv -> "char".equals(pv.type().name()) ? "'" + pv.charValue() + "'" : pv.toString();
            case ArrayReference arr ->
                arr.type().name().substring(arr.type().name().lastIndexOf('.') + 1).replace("[]", "") + "["
                    + arr.length() + "]";
            case ObjectReference obj -> {
                // 像 Integer 这样的包装对象先拆出原值，不显示成一串对象编号。
                if (unbox(obj) instanceof Value u) {
                    yield formatAny(u);
                }
                String fqn = obj.referenceType().name();
                String simple = fqn.substring(fqn.lastIndexOf('.') + 1);
                // 对象本身有整数 size 字段时顺带展示，不额外调用 size 方法。
                Field sf = obj.referenceType().fieldByName("size");
                yield sf != null && !sf.isStatic() && obj.getValue(sf) instanceof PrimitiveValue pv
                    && "int".equals(pv.type().name()) ? simple + "(size=" + pv.intValue() + ")@" + obj.uniqueID()
                        : simple + "@" + obj.uniqueID();
            }
            default -> String.valueOf(value);
        };
    }

    /** 先按参数个数筛选重载，传入类型不合适再试下一个。 */
    static Value invoke(ThreadReference thread, ObjectReference target, String name, List<Value> args) {
        for (Method m : target.referenceType().methodsByName(name)) {
            if (m.argumentTypeNames().size() != args.size()) continue;
            try {
                return target.invokeMethod(thread, m, args, ObjectReference.INVOKE_SINGLE_THREADED);
            } catch (InvalidTypeException e) {
                log.debug("跳过重载方法 {}({}): {}", name, m.argumentTypeNames(), e.getMessage());
            } catch (Exception e) {
                throw new IllegalStateException("调用方法 ." + name + "() 失败: " + e.getMessage(), e);
            }
        }
        throw new IllegalArgumentException("未找到匹配方法: ." + name + "(" + args.size() + " args)");
    }

    static boolean isTruthy(Object val) {
        return val != null && !(val instanceof Boolean b && !b) && !(val instanceof Number n && n.doubleValue() == 0.0)
            && !(val instanceof String s && s.isEmpty());
    }

    /** 比较和计算前把基本类型转成本机的值，复杂对象保留原引用。 */
    static Object toHost(Value value) {
        return switch (value) {
            case PrimitiveValue pv -> switch (pv.type().name()) {
                case "boolean" -> pv.booleanValue();
                case "char" -> String.valueOf(pv.charValue());
                case "float", "double" -> pv.doubleValue();
                default -> pv.longValue();
            };
            case StringReference sr -> sr.value();
            case ObjectReference obj -> unbox(obj) instanceof Value u ? toHost(u) : obj;
            case null, default -> value;
        };
    }

    /** 只给已知包装类拆箱，自定义类碰巧有 value 字段也不能当成基本类型。 */
    private static Value unbox(ObjectReference obj) {
        return BOXED.contains(obj.referenceType().name()) && obj.referenceType().fieldByName("value") instanceof Field f
            ? obj.getValue(f) : null;
    }

    private static String quote(String raw) {
        String s = raw.length() > MAX_STRING_LEN ? raw.substring(0, MAX_STRING_LEN) + "..." : raw;
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    @Getter
    static class EvalVal {

        static final EvalVal NULL = new EvalVal(null, null); // 空值求值常量

        private final Object host; // 宿主侧求值结果
        private final Value jdi; // 目标 JVM JDI 镜像值

        EvalVal(Object host, Value jdi) {
            this.host = host;
            this.jdi = jdi;
        }

        static EvalVal ofJdi(Value v) {
            return new EvalVal(toHost(v), v);
        }
    }
}
