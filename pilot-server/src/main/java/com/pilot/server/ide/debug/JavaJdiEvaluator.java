package com.pilot.server.ide.debug;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.DoubleBinaryOperator;
import java.util.function.IntPredicate;
import java.util.function.LongBinaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
import com.sun.jdi.VirtualMachine;

/** Java JDI 变量树懒展开与安全表达式求值器（字段链、下标、短路比较/逻辑运算与常见方法调用）。 */
final class JavaJdiEvaluator {
    private static final Logger LOG = LoggerFactory.getLogger(JavaJdiEvaluator.class);
    private static final int MAX_CHILDREN = 100;
    private static final int MAX_REFS = 2_000;
    private static final int MAX_STRING_LEN = 512;
    private static final Set<String> BOXED = Set.of("java.lang.Integer", "java.lang.Long", "java.lang.Short",
        "java.lang.Byte", "java.lang.Double", "java.lang.Float", "java.lang.Boolean", "java.lang.Character");
    private static final List<String> OPS =
        List.of("||", "&&", "==", "!=", "<=", ">=", "<", ">", "+", "-", "*", "/", "%");
    private static final Map<String,
        Integer> PREC = Map.ofEntries(Map.entry("||", 1), Map.entry("&&", 2), Map.entry("==", 3), Map.entry("!=", 3),
            Map.entry("<", 4), Map.entry("<=", 4), Map.entry(">", 4), Map.entry(">=", 4), Map.entry("+", 5),
            Map.entry("-", 5), Map.entry("*", 6), Map.entry("/", 6), Map.entry("%", 6));
    private static final Map<Character, Character> ESCAPES = Map.of('n', '\n', 'r', '\r', 't', '\t');
    private static final Map<String, IntPredicate> CMP_OPS =
        Map.of("<", c -> c < 0, "<=", c -> c <= 0, ">", c -> c > 0, ">=", c -> c >= 0);
    private static final Map<String, LongBinaryOperator> LONG_OPS =
        Map.of("+", Long::sum, "-", (a, b) -> a - b, "*", (a, b) -> a * b, "/", (a, b) -> a / b, "%", (a, b) -> a % b);
    private static final Map<String, DoubleBinaryOperator> DOUBLE_OPS = Map.of("+", Double::sum, "-", (a, b) -> a - b,
        "*", (a, b) -> a * b, "/", (a, b) -> a / b, "%", (a, b) -> a % b);
    private static final Map<String,
        BiFunction<String, Object, Object>> STR_OPS = Map.of("length", (s, a) -> s.length(), "isEmpty",
            (s, a) -> s.isEmpty(), "toString", (s, a) -> s, "trim", (s, a) -> s.strip(), "strip", (s, a) -> s.strip(),
            "equals", String::equals, "contains", (s, a) -> s.contains(String.valueOf(a)), "startsWith",
            (s, a) -> s.startsWith(String.valueOf(a)), "endsWith", (s, a) -> s.endsWith(String.valueOf(a)));
    private static final Pattern IDENT_PAT =
        Pattern.compile("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*");
    private static final Pattern NUM_PAT = Pattern.compile("(\\d+(?:\\.\\d+)?)([Ll]?)");

    private final ConcurrentHashMap<String, ObjectReference> refs = new ConcurrentHashMap<>();
    private final AtomicInteger refSeq = new AtomicInteger();

    void clearReferences() {
        refs.clear();
        refSeq.set(0);
    }

    List<VariableInfo> inspectFrameVariables(ThreadReference thread, int frameIndex)
        throws IncompatibleThreadStateException {
        if (thread == null || frameIndex < 0 || frameIndex >= thread.frameCount()) {
            return List.of();
        }
        StackFrame frame = thread.frame(frameIndex);
        List<VariableInfo> out = new ArrayList<>();
        if (frame.thisObject() != null) {
            out.add(toVar("this", frame.thisObject()));
        }
        try {
            List<LocalVariable> vars = frame.visibleVariables();
            Map<LocalVariable, Value> vals = frame.getValues(vars);
            vars.forEach(v -> out.add(toVar(v.name(), vals.get(v))));
        } catch (AbsentInformationException e) {
            LOG.debug("目标类缺少调试符号信息: {}", e.getMessage());
        }
        return List.copyOf(out);
    }

    List<VariableInfo> expandReference(ThreadReference thread, String refId, boolean eventSuspended) {
        ObjectReference obj = refId == null ? null : refs.get(refId);
        if (obj == null) {
            return List.of();
        }
        try {
            if (obj instanceof ArrayReference array) {
                return expandArray(array);
            }
            List<VariableInfo> structured =
                eventSuspended && thread != null ? tryExpandStructured(thread, obj, obj.referenceType()) : null;
            return structured != null ? structured : expandFields(obj, obj.referenceType());
        } catch (ObjectCollectedException e) {
            LOG.debug("对象已被 GC 回收 ref={}: {}", refId, e.getMessage());
            return List.of();
        }
    }

    EvaluateResult evaluate(ThreadReference thread, int frameIndex, String expr, boolean eventSuspended) {
        if (expr == null || expr.isBlank()) {
            return EvaluateResult.failure("表达式不能为空");
        }
        try {
            EvalVal ev = new ExprParser(thread, frameIndex, expr.strip(), eventSuspended).eval();
            if (ev.jdi() != null) {
                VariableInfo i = toVar("result", ev.jdi());
                return EvaluateResult.success(i.value(), i.type(), i.variablesReference(), i.expandable());
            }
            String type = ev.host() == null ? "null" : ev.host().getClass().getSimpleName().toLowerCase();
            return EvaluateResult.success(formatAny(ev.host()), type, null, false);
        } catch (Exception e) {
            return EvaluateResult.failure(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    boolean evaluateCondition(ThreadReference thread, int frameIndex, String condition, boolean eventSuspended) {
        return isTruthy(new ExprParser(thread, frameIndex, condition.strip(), eventSuspended).eval().host());
    }

    private List<VariableInfo> tryExpandStructured(ThreadReference t, ObjectReference obj, ReferenceType type) {
        if (!(type instanceof ClassType ct)) {
            return null;
        }
        try {
            if (ct.allInterfaces().stream().anyMatch(i -> "java.util.Map".equals(i.name()))
                && invoke(t, obj, "entrySet", List.of()) instanceof ObjectReference sr
                && invoke(t, sr, "toArray", List.of()) instanceof ArrayReference entries) {
                List<VariableInfo> out = new ArrayList<>();
                for (int i = 0; i < Math.min(entries.length(), MAX_CHILDREN); i++) {
                    if (entries.getValue(i) instanceof ObjectReference e) {
                        out.add(toVar("[" + formatAny(invoke(t, e, "getKey", List.of())) + "]",
                            invoke(t, e, "getValue", List.of())));
                    }
                }
                return finishSlice(out, entries.length(), "entries");
            }
            if (ct.allInterfaces().stream().anyMatch(i -> "java.util.Collection".equals(i.name()))
                && invoke(t, obj, "toArray", List.of()) instanceof ArrayReference arr) {
                return expandArray(arr);
            }
        } catch (Exception e) {
            LOG.debug("集合/Map 展开失败，回退字段视图: {}", e.getMessage());
        }
        return null;
    }

    private List<VariableInfo> expandArray(ArrayReference array) {
        int n = Math.min(array.length(), MAX_CHILDREN);
        List<Value> vals = n == 0 ? List.of() : array.getValues(0, n);
        List<VariableInfo> out = new ArrayList<>(n + 1);
        for (int i = 0; i < n; i++) {
            out.add(toVar("[" + i + "]", vals.get(i)));
        }
        return finishSlice(out, array.length(), "items");
    }

    private List<VariableInfo> expandFields(ObjectReference obj, ReferenceType type) {
        List<Field> nonStatic = type.allFields().stream().filter(f -> !f.isStatic()).toList();
        List<Field> active = nonStatic.isEmpty() ? type.allFields() : nonStatic;
        List<Field> slice = active.subList(0, Math.min(active.size(), MAX_CHILDREN));
        Map<Field, Value> vals = obj.getValues(slice);
        List<VariableInfo> out = new ArrayList<>(slice.stream().map(f -> toVar(f.name(), vals.get(f))).toList());
        return finishSlice(out, active.size(), "fields");
    }

    private static List<VariableInfo> finishSlice(List<VariableInfo> out, int total, String unit) {
        if (total > MAX_CHILDREN) {
            out.add(new VariableInfo("...", "(" + (total - MAX_CHILDREN) + " more " + unit + ")", "meta", null, false));
        }
        return List.copyOf(out);
    }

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
                if (unbox(obj) instanceof Value u) {
                    yield formatAny(u);
                }
                String fqn = obj.referenceType().name();
                String simple = fqn.substring(fqn.lastIndexOf('.') + 1);
                Field sf = obj.referenceType().fieldByName("size");
                yield sf != null && !sf.isStatic() && obj.getValue(sf) instanceof PrimitiveValue pv
                    && "int".equals(pv.type().name()) ? simple + "(size=" + pv.intValue() + ")@" + obj.uniqueID()
                        : simple + "@" + obj.uniqueID();
            }
            default -> String.valueOf(value);
        };
    }

    private static Value unbox(ObjectReference obj) {
        return BOXED.contains(obj.referenceType().name()) && obj.referenceType().fieldByName("value") instanceof Field f
            ? obj.getValue(f) : null;
    }

    private static String quote(String raw) {
        String s = raw.length() > MAX_STRING_LEN ? raw.substring(0, MAX_STRING_LEN) + "..." : raw;
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    private static Value invoke(ThreadReference thread, ObjectReference target, String name, List<Value> args) {
        for (Method m : target.referenceType().methodsByName(name)) {
            if (m.argumentTypeNames().size() == args.size()) {
                try {
                    return target.invokeMethod(thread, m, args, ObjectReference.INVOKE_SINGLE_THREADED);
                } catch (InvalidTypeException e) {
                    LOG.debug("跳过重载方法 {}({}): {}", name, m.argumentTypeNames(), e.getMessage());
                } catch (Exception e) {
                    throw new IllegalStateException("调用方法 ." + name + "() 失败: " + e.getMessage(), e);
                }
            }
        }
        throw new IllegalArgumentException("未找到匹配方法: ." + name + "(" + args.size() + " args)");
    }

    private record EvalVal(Object host, Value jdi) {
        static final EvalVal NULL = new EvalVal(null, null);

        static EvalVal ofJdi(Value v) {
            return new EvalVal(toHost(v), v);
        }
    }

    private static Object toHost(Value value) {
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

    private static boolean isTruthy(Object val) {
        return val != null && !(val instanceof Boolean b && !b) && !(val instanceof Number n && n.doubleValue() == 0.0)
            && !(val instanceof String s && s.isEmpty());
    }

    /** 优先级爬坡表达式求值器：支持短路逻辑、字段链、下标与常见方法调用。 */
    private static final class ExprParser {
        private final ThreadReference thread;
        private final int frameIndex;
        private final String src;
        private final boolean eventSuspended;
        private int pos;
        private int skipDepth;

        ExprParser(ThreadReference t, int idx, String s, boolean ev) {
            thread = t;
            frameIndex = idx;
            src = s;
            eventSuspended = ev;
        }

        EvalVal eval() {
            EvalVal result = parseExpr(1);
            skipWs();
            if (pos < src.length()) {
                throw new IllegalArgumentException("无法解析表达式尾部: " + src.substring(pos));
            }
            return result;
        }

        private EvalVal parseExpr(int minPrec) {
            EvalVal left = parseUnary();
            while (true) {
                skipWs();
                String op = OPS.stream().filter(t -> src.startsWith(t, pos)).findFirst().orElse(null);
                int prec = op == null ? 0 : PREC.getOrDefault(op, 0);
                if (prec < minPrec) {
                    return left;
                }
                pos += op.length();
                if (skipDepth > 0 || ("||".equals(op) && isTruthy(left.host()))
                    || ("&&".equals(op) && !isTruthy(left.host()))) {
                    skipDepth++;
                    parseExpr(prec + 1);
                    skipDepth--;
                    left = new EvalVal("||".equals(op), null);
                } else {
                    left = applyBinary(op, left.host(), parseExpr(prec + 1).host());
                }
            }
        }

        private EvalVal parseUnary() {
            if (match("!")) {
                EvalVal v = parseUnary();
                return skipDepth > 0 ? EvalVal.NULL : new EvalVal(!isTruthy(v.host()), null);
            }
            boolean neg = match("-");
            if (neg || match("+")) {
                EvalVal v = parseUnary();
                if (skipDepth > 0) {
                    return EvalVal.NULL;
                }
                Number n = requireNumber(v.host());
                if (!neg) {
                    return new EvalVal(n, null);
                }
                return new EvalVal(isFloat(n) ? (Number)(-n.doubleValue()) : -n.longValue(), null);
            }
            return parsePostfix();
        }

        private EvalVal parsePostfix() {
            EvalVal cur = parsePrimary();
            while (true) {
                if (match(".")) {
                    String member = readIdent();
                    if (match("(")) {
                        cur = invokeArgs(cur, member);
                    } else {
                        cur = skipDepth > 0 ? EvalVal.NULL : accessField(cur, member);
                    }
                } else if (match("[")) {
                    EvalVal idx = parseExpr(1);
                    expect("]");
                    cur = skipDepth > 0 ? EvalVal.NULL : accessIndex(cur, idx);
                } else {
                    return cur;
                }
            }
        }

        private EvalVal invokeArgs(EvalVal cur, String member) {
            List<EvalVal> args = new ArrayList<>();
            if (!match(")")) {
                do {
                    args.add(parseExpr(1));
                } while (match(","));
                expect(")");
            }
            return skipDepth > 0 ? EvalVal.NULL : invokeMember(cur, member, args);
        }

        private EvalVal parsePrimary() {
            skipWs();
            if (match("(")) {
                EvalVal inner = parseExpr(1);
                expect(")");
                return inner;
            }
            if (pos >= src.length()) {
                throw new IllegalArgumentException("表达式不完整");
            }
            char ch = src.charAt(pos);
            if (ch == '"' || ch == '\'') {
                return new EvalVal(readString(ch), null);
            }
            Matcher num = NUM_PAT.matcher(src).region(pos, src.length());
            if (num.lookingAt()) {
                pos = num.end();
                String d = num.group(1);
                return new EvalVal(num.group(2).isEmpty() && d.contains(".") ? (Number)Double.valueOf(d)
                    : Long.valueOf(d.split("\\.")[0]), null);
            }
            String ident = readIdent();
            if (skipDepth > 0) {
                return EvalVal.NULL;
            }
            return switch (ident) {
                case "true" -> new EvalVal(Boolean.TRUE, null);
                case "false" -> new EvalVal(Boolean.FALSE, null);
                case "null" -> EvalVal.NULL;
                case "this" -> EvalVal.ofJdi(currentFrame().thisObject());
                default -> resolveIdent(ident);
            };
        }

        private EvalVal resolveIdent(String name) {
            StackFrame frame = currentFrame();
            try {
                if (frame.visibleVariableByName(name) instanceof LocalVariable local) {
                    return EvalVal.ofJdi(frame.getValue(local));
                }
            } catch (AbsentInformationException e) {
                LOG.debug("缺少局部变量调试符号 {}: {}", name, e.getMessage());
            }
            ObjectReference self = frame.thisObject();
            if (self != null && self.referenceType().fieldByName(name) instanceof Field f) {
                return EvalVal.ofJdi(self.getValue(f));
            }
            if (frame.location().declaringType().fieldByName(name) instanceof Field sf && sf.isStatic()) {
                return EvalVal.ofJdi(frame.location().declaringType().getValue(sf));
            }
            throw new IllegalArgumentException("未找到变量或字段: " + name);
        }

        private EvalVal accessField(EvalVal receiver, String fieldName) {
            if (receiver.jdi() instanceof ArrayReference arr && "length".equals(fieldName)) {
                return new EvalVal(arr.length(), null);
            }
            if (!(receiver.jdi() instanceof ObjectReference obj)) {
                throw new IllegalArgumentException("无法在空值或原始值上访问字段 ." + fieldName);
            }
            Field f = obj.referenceType().fieldByName(fieldName);
            if (f == null) {
                throw new IllegalArgumentException("类型 " + obj.referenceType().name() + " 不存在字段 ." + fieldName);
            }
            return EvalVal.ofJdi(obj.getValue(f));
        }

        private EvalVal accessIndex(EvalVal receiver, EvalVal index) {
            if (receiver.jdi() instanceof ArrayReference arr) {
                int idx = requireNumber(index.host()).intValue();
                if (idx < 0 || idx >= arr.length()) {
                    throw new IllegalArgumentException("数组下标越界: " + idx + " / " + arr.length());
                }
                return EvalVal.ofJdi(arr.getValue(idx));
            }
            if (receiver.jdi() instanceof ObjectReference) {
                return invokeMember(receiver, "get", List.of(index));
            }
            throw new IllegalArgumentException("目标不支持下标访问");
        }

        private EvalVal invokeMember(EvalVal receiver, String method, List<EvalVal> args) {
            if (receiver.host() instanceof String str) {
                BiFunction<String, Object, Object> fn = STR_OPS.get(method);
                if (fn == null) {
                    throw new IllegalArgumentException("字符串不支持方法 ." + method + "()");
                }
                return new EvalVal(fn.apply(str, args.size() == 1 ? args.get(0).host() : null), null);
            }
            if (receiver.jdi() instanceof ArrayReference arr && "length".equals(method) && args.isEmpty()) {
                return new EvalVal(arr.length(), null);
            }
            if (receiver.jdi() instanceof ObjectReference obj) {
                if (!eventSuspended && "toString".equals(method) && args.isEmpty()) {
                    return new EvalVal(formatAny(obj), null);
                }
                if (!eventSuspended) {
                    throw new IllegalStateException("仅支持在断点/单步事件暂停态调用对象方法 ." + method + "()");
                }
                return EvalVal.ofJdi(
                    invoke(thread, obj, method, args.stream().map(a -> mirror(obj.virtualMachine(), a)).toList()));
            }
            if ("toString".equals(method) && args.isEmpty()) {
                return new EvalVal(String.valueOf(receiver.host()), null);
            }
            throw new IllegalArgumentException("无法在目标上调用方法 ." + method + "()");
        }

        private static Value mirror(VirtualMachine vm, EvalVal arg) {
            if (arg.jdi() != null) {
                return arg.jdi();
            }
            return switch (arg.host()) {
                case null -> null;
                case Integer i -> vm.mirrorOf(i);
                case Long l ->
                    l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE ? vm.mirrorOf(l.intValue()) : vm.mirrorOf(l);
                case Double d -> vm.mirrorOf(d);
                case Boolean b -> vm.mirrorOf(b);
                default -> vm.mirrorOf(String.valueOf(arg.host()));
            };
        }

        private StackFrame currentFrame() {
            try {
                if (thread == null || frameIndex < 0 || frameIndex >= thread.frameCount()) {
                    throw new IllegalStateException("无效栈帧索引: " + frameIndex);
                }
                return thread.frame(frameIndex);
            } catch (IncompatibleThreadStateException e) {
                throw new IllegalStateException("目标线程未处于暂停状态", e);
            }
        }

        private static EvalVal applyBinary(String op, Object left, Object right) {
            if ("||".equals(op) || "&&".equals(op)) {
                return new EvalVal(isTruthy(right), null);
            }
            if ("==".equals(op) || "!=".equals(op)) {
                boolean eq = left instanceof Number ln && right instanceof Number rn
                    ? Double.compare(ln.doubleValue(), rn.doubleValue()) == 0 : Objects.equals(left, right);
                return new EvalVal("==".equals(op) ? eq : !eq, null);
            }
            if ("+".equals(op) && (left instanceof String || right instanceof String)) {
                return new EvalVal(String.valueOf(left) + right, null);
            }
            return applyNumber(op, requireNumber(left), requireNumber(right));
        }

        private static EvalVal applyNumber(String op, Number ln, Number rn) {
            if (CMP_OPS.get(op) instanceof IntPredicate cmp) {
                return new EvalVal(cmp.test(Double.compare(ln.doubleValue(), rn.doubleValue())), null);
            }
            if (isFloat(ln) || isFloat(rn)) {
                return new EvalVal(DOUBLE_OPS.get(op).applyAsDouble(ln.doubleValue(), rn.doubleValue()), null);
            }
            if (("/".equals(op) || "%".equals(op)) && rn.longValue() == 0L) {
                throw new IllegalArgumentException("除数不能为 0");
            }
            return new EvalVal(LONG_OPS.get(op).applyAsLong(ln.longValue(), rn.longValue()), null);
        }

        private static boolean isFloat(Number n) {
            return n instanceof Double || n instanceof Float;
        }

        private String readIdent() {
            skipWs();
            Matcher m = IDENT_PAT.matcher(src).region(pos, src.length());
            if (!m.lookingAt()) {
                throw new IllegalArgumentException("期望标识符，位置 " + pos);
            }
            pos = m.end();
            return m.group();
        }

        private String readString(char quote) {
            StringBuilder sb = new StringBuilder();
            for (pos++; pos < src.length();) {
                char ch = src.charAt(pos++);
                if (ch == quote) {
                    return sb.toString();
                }
                if (ch == '\\' && pos < src.length()) {
                    char esc = src.charAt(pos++);
                    sb.append(ESCAPES.getOrDefault(esc, esc));
                } else {
                    sb.append(ch);
                }
            }
            throw new IllegalArgumentException("未闭合的字符串字面量");
        }

        private void skipWs() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }

        private boolean match(String token) {
            skipWs();
            if (!src.startsWith(token, pos)
                || ("!".equals(token) && pos + 1 < src.length() && src.charAt(pos + 1) == '=')) {
                return false;
            }
            pos += token.length();
            return true;
        }

        private void expect(String token) {
            if (!match(token)) {
                throw new IllegalArgumentException("期望符号 '" + token + "'，位置 " + pos);
            }
        }

        private static Number requireNumber(Object value) {
            if (value instanceof Number n) {
                return n;
            }
            throw new IllegalArgumentException("期望数值类型，实际为: " + value);
        }
    }
}
