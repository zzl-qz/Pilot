package com.pilot.kit.schema;

import com.fasterxml.jackson.annotation.JsonValue;

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Java 反射类型翻译工具：把 Java 类型统一映射到 JSON Schema、TypeScript 和 Kotlin，
 * 同时收口 Optional 解包、常见标量判定和枚举线上值读取规则
 */
public final class TypeMapper {

    private TypeMapper() {
    }

    /**
     * 剥掉 Optional<T> 外壳返回里面的真实类型 T，不是 Optional 时原样返回
     */
    public static Type unwrapOptional(Type type) {
        if (type instanceof ParameterizedType pt
                && pt.getRawType() == Optional.class
                && pt.getActualTypeArguments().length == 1) {
            return pt.getActualTypeArguments()[0];
        }
        return type;
    }

    /**
     * 判断反射类型是不是 Optional
     */
    public static boolean isOptional(Type type) {
        return type instanceof ParameterizedType pt && pt.getRawType() == Optional.class;
    }

    /**
     * 从 Class、泛型参数化类型或通配符上界里抽出原始 Class，认不出来时兜底返回 Object.class
     */
    public static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> clazz) return clazz;
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> clazz) return clazz;
        if (type instanceof WildcardType wt && wt.getUpperBounds().length > 0) return rawClass(wt.getUpperBounds()[0]);
        return Object.class;
    }

    /**
     * 判断该类型在 JSON 协议里是不是按字符串传输（包括日期时间、URI、Path、UUID）
     */
    public static boolean isStringLike(Class<?> raw) {
        return raw == String.class
                || raw == CharSequence.class
                || raw == Instant.class
                || raw == LocalDate.class
                || raw == LocalDateTime.class
                || raw == OffsetDateTime.class
                || raw == URI.class
                || raw == Path.class
                || raw == UUID.class;
    }

    /**
     * 判断是不是整型（int/long/short/byte 及其包装类）
     */
    public static boolean isIntegerLike(Class<?> raw) {
        return raw == int.class
                || raw == Integer.class
                || raw == long.class
                || raw == Long.class
                || raw == short.class
                || raw == Short.class
                || raw == byte.class
                || raw == Byte.class;
    }

    /**
     * 判断是不是数值型（含整型、浮点以及 BigDecimal 等 Number 子类）
     */
    public static boolean isNumberLike(Class<?> raw) {
        return isIntegerLike(raw)
                || raw == double.class
                || raw == Double.class
                || raw == float.class
                || raw == Float.class
                || Number.class.isAssignableFrom(raw);
    }

    /**
     * 判断是不是布尔型（boolean / Boolean）
     */
    public static boolean isBooleanLike(Class<?> raw) {
        return raw == boolean.class || raw == Boolean.class;
    }

    /**
     * 按声明顺序读取枚举的所有线上序列化值：优先 @JsonValue 方法，其次 wireName()，都没有再退回 Enum.name()
     */
    public static List<String> enumWireValues(Class<?> enumClass) {
        if (!enumClass.isEnum()) return List.of();

        // 先找一次序列化方法，再遍历所有枚举项逐个取值
        Method wireMethod = findEnumWireMethod(enumClass);
        Object[] constants = enumClass.getEnumConstants();
        List<String> values = new ArrayList<>(constants.length);

        for (Object constant : constants) {
            String wireValue = invokeEnumWireMethod(wireMethod, constant);
            values.add(wireValue != null ? wireValue : ((Enum<?>) constant).name());
        }
        return List.copyOf(values);
    }

    /**
     * 反射调用枚举上的 @JsonValue 或 wireName() 方法；调用失败时返回 null 让上层回退到 Enum.name()
     */
    private static String invokeEnumWireMethod(Method wireMethod, Object constant) {
        if (wireMethod == null) return null;
        try {
            Object rendered = wireMethod.invoke(constant);
            return rendered == null ? null : rendered.toString();
        } catch (ReflectiveOperationException ignored) {
            // 反射取值失败时统一回退枚举名称
            return null;
        }
    }

    /**
     * 查找枚举上用来输出协议字符串的无参方法：先扫带 @JsonValue 的，再看有没有返回 String 的 wireName()
     */
    private static Method findEnumWireMethod(Class<?> enumClass) {
        // 优先找带 @JsonValue 的无参方法，确保与 Jackson 实际序列化输出一致
        for (Method method : enumClass.getMethods()) {
            if (method.getParameterCount() != 0 || !method.isAnnotationPresent(JsonValue.class)) continue;
            method.setAccessible(true);
            return method;
        }

        // 没有 @JsonValue 时，再尝试项目里约定的 wireName() 方法
        try {
            Method wire = enumClass.getMethod("wireName");
            if (wire.getParameterCount() == 0 && wire.getReturnType() == String.class) return wire;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
        return null;
    }

    /**
     * 把 Java 反射类型翻译成 TypeScript 类型表达式（knownNames 用于引用同一批次导出的自定义类型名）
     */
    public static String toTypeScript(Type type, Map<Class<?>, String> knownNames) {
        Type unwrapped = unwrapOptional(type);

        // 1. 泛型数组、Collection 和 Map 容器优先展开
        if (unwrapped instanceof GenericArrayType gat) {
            return "(" + toTypeScript(gat.getGenericComponentType(), knownNames) + ")[]";
        }
        if (unwrapped instanceof ParameterizedType pt) {
            String containerType = resolveTypeScriptContainer(pt, knownNames);
            if (containerType != null) return containerType;
        }

        // 2. 再按普通数组、基础标量、已知导出名、枚举和 record 依次匹配，兜底 unknown
        Class<?> raw = rawClass(unwrapped);
        if (raw.isArray()) return "(" + toTypeScript(raw.getComponentType(), knownNames) + ")[]";
        if (isStringLike(raw)) return "string";
        if (isNumberLike(raw)) return "number";
        if (isBooleanLike(raw)) return "boolean";
        if (knownNames != null && knownNames.containsKey(raw)) return knownNames.get(raw);
        if (raw.isEnum()) return formatTsStringUnion(enumWireValues(raw));
        if (raw.isRecord()) return raw.getSimpleName();
        return "unknown";
    }

    /**
     * 把 Collection<T> 映成 (T)[]，把 Map<K, V> 映成 Record<string, V>；不是这两类容器返回 null
     */
    private static String resolveTypeScriptContainer(ParameterizedType pt, Map<Class<?>, String> knownNames) {
        Class<?> raw = rawClass(pt);
        Type[] args = pt.getActualTypeArguments();
        if (Collection.class.isAssignableFrom(raw) && args.length == 1) {
            return "(" + toTypeScript(args[0], knownNames) + ")[]";
        }
        if (Map.class.isAssignableFrom(raw) && args.length == 2) {
            return "Record<string, " + toTypeScript(args[1], knownNames) + ">";
        }
        return null;
    }

    /**
     * 把字符串候选值拼成 TypeScript 字面量联合（如 'a' | 'b'），并转义单引号；空列表退回 string
     */
    static String formatTsStringUnion(List<String> values) {
        if (values == null || values.isEmpty()) return "string";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(" | ");
            sb.append('\'').append(values.get(i).replace("'", "\\'")).append('\'');
        }
        return sb.toString();
    }

    /**
     * 把 Java 类型翻译成 Kotlin（kotlinx.serialization）类型表达式；Optional<T> 自动在末尾补 ?
     */
    public static String toKotlin(Type type, Map<Class<?>, String> knownNames) {
        boolean optional = isOptional(type);
        Type unwrapped = unwrapOptional(type);
        String resolved = resolveKotlinNonNull(unwrapped, knownNames);
        return optional ? resolved + "?" : resolved;
    }

    /**
     * 映射非空 Kotlin 类型：枚举在移动端统一用 String 承接避免版本升级反序列化崩溃，未知类型退回 JsonElement
     */
    private static String resolveKotlinNonNull(Type type, Map<Class<?>, String> knownNames) {
        // 1. 优先展开 List / Map 泛型容器
        if (type instanceof ParameterizedType pt) {
            String containerType = resolveKotlinContainer(pt, knownNames);
            if (containerType != null) return containerType;
        }

        // 2. 依次映射基础标量、已知导出类型与 record，认不出的兜底为 JsonElement
        Class<?> raw = rawClass(type);
        if (isStringLike(raw) || raw.isEnum()) return "String";
        if (raw == int.class || raw == Integer.class) return "Int";
        if (raw == long.class || raw == Long.class) return "Long";
        if (isNumberLike(raw)) return "Double";
        if (isBooleanLike(raw)) return "Boolean";
        if (knownNames != null && knownNames.containsKey(raw)) return knownNames.get(raw);
        return raw.isRecord() ? raw.getSimpleName() : "JsonElement";
    }

    /**
     * 把 Collection<T> 映成 List<T>，把 Map<K, V> 映成 Map<String, V>；不是这两类容器返回 null
     */
    private static String resolveKotlinContainer(ParameterizedType pt, Map<Class<?>, String> knownNames) {
        Class<?> raw = rawClass(pt);
        Type[] args = pt.getActualTypeArguments();
        if (Collection.class.isAssignableFrom(raw) && args.length == 1) {
            return "List<" + resolveKotlinNonNull(args[0], knownNames) + ">";
        }
        if (Map.class.isAssignableFrom(raw) && args.length == 2) {
            return "Map<String, " + resolveKotlinNonNull(args[1], knownNames) + ">";
        }
        return null;
    }
}
