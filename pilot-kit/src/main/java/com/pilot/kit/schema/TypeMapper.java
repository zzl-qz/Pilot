package com.pilot.kit.schema;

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

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Java 反射类型到 JSON Schema / TypeScript / Kotlin 的统一映射表（P2）。
 */
public final class TypeMapper {
    private TypeMapper() {
    }

    /** 去掉 {@code Optional<T>} 外壳，返回内部类型；非 Optional 时原样返回。 */
    public static Type unwrapOptional(Type type) {
        if (type instanceof ParameterizedType pt && pt.getRawType() == Optional.class
            && pt.getActualTypeArguments().length == 1) {
            return pt.getActualTypeArguments()[0];
        }
        return type;
    }

    public static boolean isOptional(Type type) {
        return type instanceof ParameterizedType pt && pt.getRawType() == Optional.class;
    }

    public static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> clazz) {
            return clazz;
        }
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> clazz) {
            return clazz;
        }
        if (type instanceof WildcardType wt && wt.getUpperBounds().length > 0) {
            return rawClass(wt.getUpperBounds()[0]);
        }
        return Object.class;
    }

    public static boolean isStringLike(Class<?> raw) {
        return raw == String.class || raw == CharSequence.class || raw == Instant.class || raw == LocalDate.class
            || raw == LocalDateTime.class || raw == OffsetDateTime.class || raw == URI.class || raw == Path.class
            || raw == UUID.class;
    }

    public static boolean isIntegerLike(Class<?> raw) {
        return raw == int.class || raw == Integer.class || raw == long.class || raw == Long.class || raw == short.class
            || raw == Short.class || raw == byte.class || raw == Byte.class;
    }

    public static boolean isNumberLike(Class<?> raw) {
        return isIntegerLike(raw) || raw == double.class || raw == Double.class || raw == float.class
            || raw == Float.class || Number.class.isAssignableFrom(raw);
    }

    public static boolean isBooleanLike(Class<?> raw) {
        return raw == boolean.class || raw == Boolean.class;
    }

    /** 读取枚举的协议序列化值：优先 {@code @JsonValue} 方法，其次 {@code wireName()}，最后回退 {@code Enum.name()}。 */
    public static List<String> enumWireValues(Class<?> enumClass) {
        if (!enumClass.isEnum()) {
            return List.of();
        }
        Method wireMethod = findEnumWireMethod(enumClass);
        Object[] constants = enumClass.getEnumConstants();
        List<String> values = new ArrayList<>(constants.length);
        for (Object constant : constants) {
            if (wireMethod != null) {
                try {
                    Object rendered = wireMethod.invoke(constant);
                    if (rendered != null) {
                        values.add(rendered.toString());
                        continue;
                    }
                } catch (ReflectiveOperationException ignored) {
                    // 回退枚举名
                }
            }
            values.add(((Enum<?>)constant).name());
        }
        return List.copyOf(values);
    }

    private static Method findEnumWireMethod(Class<?> enumClass) {
        for (Method method : enumClass.getMethods()) {
            if (method.getParameterCount() == 0 && method.isAnnotationPresent(JsonValue.class)) {
                method.setAccessible(true);
                return method;
            }
        }
        try {
            Method wire = enumClass.getMethod("wireName");
            if (wire.getParameterCount() == 0 && wire.getReturnType() == String.class) {
                return wire;
            }
        } catch (NoSuchMethodException ignored) {
            return null;
        }
        return null;
    }

    /** 将 Java 类型映射为 TypeScript 类型表达式。 */
    public static String toTypeScript(Type type, Map<Class<?>, String> knownNames) {
        Type unwrapped = unwrapOptional(type);
        if (unwrapped instanceof GenericArrayType gat) {
            return "(" + toTypeScript(gat.getGenericComponentType(), knownNames) + ")[]";
        }
        if (unwrapped instanceof ParameterizedType pt) {
            Class<?> raw = rawClass(pt);
            Type[] args = pt.getActualTypeArguments();
            if (Collection.class.isAssignableFrom(raw) && args.length == 1) {
                return "(" + toTypeScript(args[0], knownNames) + ")[]";
            }
            if (Map.class.isAssignableFrom(raw) && args.length == 2) {
                String valueType = toTypeScript(args[1], knownNames);
                return "Record<string, " + valueType + ">";
            }
        }
        Class<?> raw = rawClass(unwrapped);
        if (raw.isArray()) {
            return "(" + toTypeScript(raw.getComponentType(), knownNames) + ")[]";
        }
        if (isStringLike(raw)) {
            return "string";
        }
        if (isNumberLike(raw)) {
            return "number";
        }
        if (isBooleanLike(raw)) {
            return "boolean";
        }
        if (raw.isEnum()) {
            if (knownNames != null && knownNames.containsKey(raw)) {
                return knownNames.get(raw);
            }
            List<String> values = enumWireValues(raw);
            return values.isEmpty() ? "string"
                : String.join(" | ", values.stream().map(v -> "'" + v.replace("'", "\\'") + "'").toList());
        }
        if (knownNames != null && knownNames.containsKey(raw)) {
            return knownNames.get(raw);
        }
        if (raw.isRecord()) {
            return raw.getSimpleName();
        }
        return "unknown";
    }

    /** 将 Java 类型映射为 Kotlin（kotlinx.serialization）类型表达式。 */
    public static String toKotlin(Type type, Map<Class<?>, String> knownNames) {
        boolean optional = isOptional(type);
        Type unwrapped = unwrapOptional(type);
        String resolved = resolveKotlinNonNull(unwrapped, knownNames);
        return optional ? resolved + "?" : resolved;
    }

    private static String resolveKotlinNonNull(Type type, Map<Class<?>, String> knownNames) {
        if (type instanceof ParameterizedType pt) {
            Class<?> raw = rawClass(pt);
            Type[] args = pt.getActualTypeArguments();
            if (Collection.class.isAssignableFrom(raw) && args.length == 1) {
                return "List<" + resolveKotlinNonNull(args[0], knownNames) + ">";
            }
            if (Map.class.isAssignableFrom(raw) && args.length == 2) {
                return "Map<String, " + resolveKotlinNonNull(args[1], knownNames) + ">";
            }
        }
        Class<?> raw = rawClass(type);
        if (isStringLike(raw) || raw.isEnum()) {
            return "String";
        }
        if (raw == int.class || raw == Integer.class) {
            return "Int";
        }
        if (raw == long.class || raw == Long.class) {
            return "Long";
        }
        if (isNumberLike(raw)) {
            return "Double";
        }
        if (isBooleanLike(raw)) {
            return "Boolean";
        }
        if (knownNames != null && knownNames.containsKey(raw)) {
            return knownNames.get(raw);
        }
        return raw.isRecord() ? raw.getSimpleName() : "JsonElement";
    }
}
