package com.pilot.server.ide.debug;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.DoubleBinaryOperator;
import java.util.function.IntPredicate;
import java.util.function.LongBinaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;
import com.pilot.server.ide.debug.JavaJdiEvaluator.EvalVal;
import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.ArrayReference;
import com.sun.jdi.Field;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;

import lombok.extern.slf4j.Slf4j;

/**
 * Java JDI 优先级爬坡表达式求值器：支持短路逻辑、数值/比较运算、字段链、数组/容器下标与常见方法调用。
 */
@Slf4j
class JavaJdiExprParser {

    private static final List<String> OPS =
        List.of("||", "&&", "==", "!=", "<=", ">=", "<", ">", "+", "-", "*", "/", "%"); // 按前缀长度降序排列的二元运算符
    private static final Map<String, Integer> PREC = Map.ofEntries(Map.entry("||", 1), Map.entry("&&", 2),
        Map.entry("==", 3), Map.entry("!=", 3), Map.entry("<", 4), Map.entry("<=", 4), Map.entry(">", 4),
        Map.entry(">=", 4), Map.entry("+", 5), Map.entry("-", 5), Map.entry("*", 6), Map.entry("/", 6),
        Map.entry("%", 6)); // 运算符优先级表
    private static final Map<Character, Character> ESCAPES = Map.of('n', '\n', 'r', '\r', 't', '\t'); // 字符串转义映射
    private static final Map<String, IntPredicate> CMP_OPS =
        Map.of("<", c -> c < 0, "<=", c -> c <= 0, ">", c -> c > 0, ">=", c -> c >= 0); // 数值比较断言
    private static final Map<String, LongBinaryOperator> LONG_OPS =
        Map.of("+", Long::sum, "-", (a, b) -> a - b, "*", (a, b) -> a * b, "/", (a, b) -> a / b, "%", (a, b) -> a % b); // 整数运算表
    private static final Map<String, DoubleBinaryOperator> DOUBLE_OPS = Map.of("+", Double::sum, "-", (a, b) -> a - b,
        "*", (a, b) -> a * b, "/", (a, b) -> a / b, "%", (a, b) -> a % b); // 浮点运算表
    private static final Map<String, BiFunction<String, Object, Object>> STR_OPS = Map.of("length", (s, a) -> s.length(),
        "isEmpty", (s, a) -> s.isEmpty(), "toString", (s, a) -> s, "trim", (s, a) -> s.strip(), "strip",
        (s, a) -> s.strip(), "equals", String::equals, "contains", (s, a) -> s.contains(String.valueOf(a)),
        "startsWith", (s, a) -> s.startsWith(String.valueOf(a)), "endsWith", (s, a) -> s.endsWith(String.valueOf(a))); // 安全字符串宿主方法
    private static final Pattern IDENT_PAT =
        Pattern.compile("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*"); // Java 标识符词法
    private static final Pattern NUM_PAT = Pattern.compile("(\\d+(?:\\.\\d+)?)([Ll]?)"); // 数值字面量词法

    private final ThreadReference thread; // 目标暂停线程
    private final int frameIndex; // 栈帧序号
    private final String src; // 待求值表达式文本
    private final boolean eventSuspended; // 是否由事件触发暂停（决定能否远程调用方法）
    private int pos; // 当前扫描游标
    private int skipDepth; // 短路求值跳过深度

    JavaJdiExprParser(ThreadReference thread, int frameIndex, String src, boolean eventSuspended) {
        this.thread = thread;
        this.frameIndex = frameIndex;
        this.src = src;
        this.eventSuspended = eventSuspended;
    }

    EvalVal eval() {
        EvalVal result = parseExpr(1);
        skipWs();
        Checks.isTrue(pos >= src.length(), "无法解析表达式尾部: " + src.substring(pos));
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
            if (skipDepth > 0 || ("||".equals(op) && JavaJdiEvaluator.isTruthy(left.getHost()))
                || ("&&".equals(op) && !JavaJdiEvaluator.isTruthy(left.getHost()))) {
                skipDepth++;
                parseExpr(prec + 1);
                skipDepth--;
                left = new EvalVal("||".equals(op), null);
            } else {
                left = applyBinary(op, left.getHost(), parseExpr(prec + 1).getHost());
            }
        }
    }

    private EvalVal parseUnary() {
        if (match("!")) {
            EvalVal v = parseUnary();
            return skipDepth > 0 ? EvalVal.NULL : new EvalVal(!JavaJdiEvaluator.isTruthy(v.getHost()), null);
        }
        boolean neg = match("-");
        if (neg || match("+")) {
            EvalVal v = parseUnary();
            if (skipDepth > 0) {
                return EvalVal.NULL;
            }
            Number n = requireNumber(v.getHost());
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
        Checks.isTrue(pos < src.length(), "表达式不完整");

        char ch = src.charAt(pos);
        if (ch == '"' || ch == '\'') {
            return new EvalVal(readString(ch), null);
        }
        Matcher num = NUM_PAT.matcher(src).region(pos, src.length());
        if (num.lookingAt()) {
            pos = num.end();
            String d = num.group(1);
            return new EvalVal(
                num.group(2).isEmpty() && d.contains(".") ? (Number)Double.valueOf(d) : Long.valueOf(d.split("\\.")[0]),
                null);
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
            log.debug("缺少局部变量调试符号 {}: {}", name, e.getMessage());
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
        if (receiver.getJdi() instanceof ArrayReference arr && "length".equals(fieldName)) {
            return new EvalVal(arr.length(), null);
        }
        if (!(receiver.getJdi() instanceof ObjectReference obj)) {
            throw new IllegalArgumentException("无法在空值或原始值上访问字段 ." + fieldName);
        }
        Field f = obj.referenceType().fieldByName(fieldName);
        Checks.isNotNull(f, "类型 " + obj.referenceType().name() + " 不存在字段 ." + fieldName);
        return EvalVal.ofJdi(obj.getValue(f));
    }

    private EvalVal accessIndex(EvalVal receiver, EvalVal index) {
        if (receiver.getJdi() instanceof ArrayReference arr) {
            int idx = requireNumber(index.getHost()).intValue();
            Checks.isTrue(idx >= 0 && idx < arr.length(), "数组下标越界: " + idx + " / " + arr.length());
            return EvalVal.ofJdi(arr.getValue(idx));
        }
        if (receiver.getJdi() instanceof ObjectReference) {
            return invokeMember(receiver, "get", List.of(index));
        }
        throw new IllegalArgumentException("目标不支持下标访问");
    }

    private EvalVal invokeMember(EvalVal receiver, String method, List<EvalVal> args) {
        if (receiver.getHost() instanceof String str) {
            BiFunction<String, Object, Object> fn = STR_OPS.get(method);
            Checks.isNotNull(fn, "字符串不支持方法 ." + method + "()");
            return new EvalVal(fn.apply(str, args.size() == 1 ? args.get(0).getHost() : null), null);
        }
        if (receiver.getJdi() instanceof ArrayReference arr && "length".equals(method) && args.isEmpty()) {
            return new EvalVal(arr.length(), null);
        }
        if (receiver.getJdi() instanceof ObjectReference obj) {
            if (!eventSuspended && "toString".equals(method) && args.isEmpty()) {
                return new EvalVal(JavaJdiEvaluator.formatAny(obj), null);
            }
            Checks.isTrue(eventSuspended, () -> new IllegalStateException("仅支持在断点/单步事件暂停态调用对象方法 ." + method + "()"));
            List<Value> mirroredArgs = args.stream().map(a -> mirror(obj.virtualMachine(), a)).toList();
            return EvalVal.ofJdi(JavaJdiEvaluator.invoke(thread, obj, method, mirroredArgs));
        }
        if ("toString".equals(method) && args.isEmpty()) {
            return new EvalVal(String.valueOf(receiver.getHost()), null);
        }
        throw new IllegalArgumentException("无法在目标上调用方法 ." + method + "()");
    }

    private static Value mirror(VirtualMachine vm, EvalVal arg) {
        if (arg.getJdi() != null) {
            return arg.getJdi();
        }
        return switch (arg.getHost()) {
            case null -> null;
            case Integer i -> vm.mirrorOf(i);
            case Long l ->
                l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE ? vm.mirrorOf(l.intValue()) : vm.mirrorOf(l);
            case Double d -> vm.mirrorOf(d);
            case Boolean b -> vm.mirrorOf(b);
            default -> vm.mirrorOf(String.valueOf(arg.getHost()));
        };
    }

    private StackFrame currentFrame() {
        try {
            Checks.isTrue(thread != null && frameIndex >= 0 && frameIndex < thread.frameCount(),
                () -> new IllegalStateException("无效栈帧索引: " + frameIndex));
            return thread.frame(frameIndex);
        } catch (IncompatibleThreadStateException e) {
            throw new IllegalStateException("目标线程未处于暂停状态", e);
        }
    }

    private static EvalVal applyBinary(String op, Object left, Object right) {
        if ("||".equals(op) || "&&".equals(op)) {
            return new EvalVal(JavaJdiEvaluator.isTruthy(right), null);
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
        Checks.isTrue(m.lookingAt(), "期望标识符，位置 " + pos);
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
        Checks.isTrue(match(token), "期望符号 '" + token + "'，位置 " + pos);
    }

    private static Number requireNumber(Object value) {
        if (value instanceof Number n) {
            return n;
        }
        throw new IllegalArgumentException("期望数值类型，实际为: " + value);
    }
}
