package com.pilot.kit.tool;

import java.lang.reflect.Constructor;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.pilot.kit.schema.Param;
import com.pilot.kit.schema.SchemaGen;
import com.pilot.kit.schema.TypeMapper;
import com.pilot.kit.util.Checks;

/**
 * 将模型传入的 {@code Map<String, Object>} 按 {@link Param} 注解安全绑定到强类型 Java record（P4）。
 * 统一处理必填校验、字符串/数字/布尔宽容转换、枚举白名单、数值范围校验或裁剪，以及嵌套集合与 record。
 */
public final class ArgsBinder {
    private ArgsBinder() {
    }

    /** 将原始参数 Map 绑定为指定 record 类型实例；失败时抛出 {@link ArgsBindingException}。 */
    public static <T> T bind(Class<T> recordType, Map<String, Object> rawArgs) {
        Checks.isTrue(recordType != null && recordType.isRecord(),
            () -> new IllegalArgumentException("ArgsBinder 仅支持 Java record 类型：" + recordType));
        Map<String, Object> safeArgs = rawArgs == null ? Map.of() : rawArgs;
        RecordComponent[] components = recordType.getRecordComponents();
        Object[] values = new Object[components.length];
        Class<?>[] paramTypes = new Class<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            RecordComponent component = components[i];
            paramTypes[i] = component.getType();
            values[i] = bindComponent(component, safeArgs);
        }
        try {
            Constructor<T> ctor = recordType.getDeclaredConstructor(paramTypes);
            ctor.setAccessible(true);
            return ctor.newInstance(values);
        } catch (ReflectiveOperationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof ArgsBindingException abe) {
                throw abe;
            }
            throw new ArgsBindingException("构造参数对象 " + recordType.getSimpleName() + " 失败：" + cause.getMessage(), cause);
        }
    }

    private static Object bindComponent(RecordComponent component, Map<String, Object> args) {
        String key = SchemaGen.wireName(component);
        Param param = component.getAnnotation(Param.class);
        boolean required = SchemaGen.isRequired(component);
        Type genericType = component.getGenericType();
        boolean isOptional = TypeMapper.isOptional(genericType);
        Object raw = args.get(key);

        if (isMissing(raw, TypeMapper.rawClass(TypeMapper.unwrapOptional(genericType)), param)) {
            Checks.isTrue(!(required), () -> new ArgsBindingException("缺少参数 " + key));
            if (isOptional) {
                return Optional.empty();
            }
            return defaultValueFor(component.getType());
        }

        Object converted = convertValue(key, raw, TypeMapper.unwrapOptional(genericType), param);
        validateEnum(key, converted, param);
        return isOptional ? Optional.ofNullable(converted) : converted;
    }

    private static boolean isMissing(Object raw, Class<?> targetRaw, Param param) {
        if (raw == null) {
            return true;
        }
        boolean strip = param == null || param.strip();
        return targetRaw == String.class && strip && raw instanceof String s && s.isBlank();
    }

    private static Object convertValue(String key, Object raw, Type targetType, Param param) {
        if (targetType instanceof ParameterizedType pt) {
            Object container = convertContainer(key, raw, pt);
            if (container != null) {
                return container;
            }
        }
        return convertScalar(key, raw, TypeMapper.rawClass(targetType), param);
    }

    private static Object convertContainer(String key, Object raw, ParameterizedType pt) {
        Class<?> rawClass = TypeMapper.rawClass(pt);
        Type[] typeArgs = pt.getActualTypeArguments();
        if (List.class.isAssignableFrom(rawClass) && typeArgs.length == 1) {
            return convertList(key, raw, typeArgs[0]);
        }
        if (Set.class.isAssignableFrom(rawClass) && typeArgs.length == 1) {
            return Set.copyOf(convertList(key, raw, typeArgs[0]));
        }
        if (Map.class.isAssignableFrom(rawClass) && typeArgs.length == 2) {
            return convertMap(key, raw, typeArgs[1]);
        }
        return null;
    }

    private static Object convertScalar(String key, Object raw, Class<?> rawClass, Param param) {
        if (rawClass == String.class) {
            boolean strip = param == null || param.strip();
            return strip ? raw.toString().strip() : raw.toString();
        }
        if (rawClass == int.class || rawClass == Integer.class) {
            return (int)parseInteger(key, raw, param);
        }
        if (rawClass == long.class || rawClass == Long.class) {
            return parseInteger(key, raw, param);
        }
        if (rawClass == double.class || rawClass == Double.class) {
            return parseDouble(key, raw, param);
        }
        if (rawClass == boolean.class || rawClass == Boolean.class) {
            return parseBoolean(key, raw, param);
        }
        if (rawClass.isEnum()) {
            return parseEnum(key, rawClass, raw);
        }
        if (rawClass.isRecord()) {
            return convertRecord(key, raw, rawClass);
        }
        if (rawClass == Object.class || rawClass.isInstance(raw)) {
            return raw;
        }
        throw new ArgsBindingException("参数 " + key + " 类型不匹配，期望 " + rawClass.getSimpleName());
    }

    private static Object convertRecord(String key, Object raw, Class<?> recordClass) {
        Checks.isTrue(raw instanceof Map<?, ?>, () -> new ArgsBindingException("参数 " + key + " 必须为对象"));
        Map<?, ?> map = (Map<?, ?>)raw;
        Map<String, Object> nested = new LinkedHashMap<>();
        map.forEach((k, v) -> nested.put(String.valueOf(k), v));
        return bind(recordClass, nested);
    }

    private static List<Object> convertList(String key, Object raw, Type elemType) {
        if (elemType == String.class && raw instanceof String s) {
            String stripped = s.strip();
            return stripped.isEmpty() ? List.of() : List.of(stripped);
        }
        Checks.isTrue(raw instanceof Collection<?>, () -> new ArgsBindingException("参数 " + key + " 必须为数组"));
        Collection<?> items = (Collection<?>)raw;
        List<Object> out = new ArrayList<>(items.size());
        int idx = 0;
        for (Object item : items) {
            if (item != null) {
                out.add(convertValue(key + "[" + idx + "]", item, elemType, null));
            }
            idx++;
        }
        return List.copyOf(out);
    }

    private static Map<String, Object> convertMap(String key, Object raw, Type valueType) {
        Checks.isTrue(raw instanceof Map<?, ?>, () -> new ArgsBindingException("参数 " + key + " 必须为对象"));
        Map<?, ?> map = (Map<?, ?>)raw;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String k = String.valueOf(entry.getKey());
            Object v = entry.getValue();
            out.put(k, v == null ? null : convertValue(key + "." + k, v, valueType, null));
        }
        return Map.copyOf(out);
    }

    private static long parseInteger(String key, Object raw, Param param) {
        long parsed;
        if (raw instanceof Number n) {
            if (raw instanceof Double || raw instanceof Float) {
                double d = n.doubleValue();
                Checks.isTrue(Double.isFinite(d) && d == n.longValue(),
                    () -> new ArgsBindingException("参数 " + key + " 必须为整数"));
            }
            parsed = n.longValue();
        } else {
            try {
                parsed = Long.parseLong(raw.toString().strip());
            } catch (NumberFormatException e) {
                throw new ArgsBindingException("参数 " + key + " 必须为整数", e);
            }
        }
        return applyNumericBounds(key, parsed, param);
    }

    private static double parseDouble(String key, Object raw, Param param) {
        double parsed;
        if (raw instanceof Number n) {
            parsed = n.doubleValue();
        } else {
            try {
                parsed = Double.parseDouble(raw.toString().strip());
            } catch (NumberFormatException e) {
                throw new ArgsBindingException("参数 " + key + " 必须为数值", e);
            }
        }
        if (param != null) {
            if (param.min() != Long.MIN_VALUE && parsed < param.min()) {
                if (param.clamp()) {
                    parsed = param.min();
                } else {
                    throw new ArgsBindingException("参数 " + key + " 不能小于 " + param.min());
                }
            }
            if (param.max() != Long.MAX_VALUE && parsed > param.max()) {
                if (param.clamp()) {
                    parsed = param.max();
                } else {
                    throw new ArgsBindingException("参数 " + key + " 不能大于 " + param.max());
                }
            }
        }
        return parsed;
    }

    private static long applyNumericBounds(String key, long value, Param param) {
        if (param == null) {
            return value;
        }
        if (param.min() != Long.MIN_VALUE && value < param.min()) {
            if (param.clamp()) {
                return param.min();
            }
            throw new ArgsBindingException("参数 " + key + " 不能小于 " + param.min());
        }
        if (param.max() != Long.MAX_VALUE && value > param.max()) {
            if (param.clamp()) {
                return param.max();
            }
            throw new ArgsBindingException("参数 " + key + " 不能大于 " + param.max());
        }
        return value;
    }

    private static boolean parseBoolean(String key, Object raw, Param param) {
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s && (param == null || !param.strict())) {
            String stripped = s.strip();
            if ("true".equalsIgnoreCase(stripped) || "1".equals(stripped)) {
                return true;
            }
            if ("false".equalsIgnoreCase(stripped) || "0".equals(stripped)) {
                return false;
            }
        }
        throw new ArgsBindingException("参数 " + key + " 必须为布尔值");
    }

    private static Object parseEnum(String key, Class<?> enumClass, Object raw) {
        String text = raw.toString().strip();
        List<String> wireValues = TypeMapper.enumWireValues(enumClass);
        Object[] constants = enumClass.getEnumConstants();
        for (int i = 0; i < constants.length; i++) {
            Enum<?> constant = (Enum<?>)constants[i];
            if (wireValues.get(i).equalsIgnoreCase(text) || constant.name().equalsIgnoreCase(text)) {
                return constant;
            }
        }
        throw new ArgsBindingException("参数 " + key + " 取值无效，允许值：" + String.join(", ", wireValues));
    }

    private static void validateEnum(String key, Object converted, Param param) {
        if (param == null || param.enumValues().length == 0 || converted == null) {
            return;
        }
        String text = converted.toString();
        for (String allowed : param.enumValues()) {
            if (allowed.equals(text)) {
                return;
            }
        }
        throw new ArgsBindingException("参数 " + key + " 取值无效，允许值：" + String.join(", ", param.enumValues()));
    }

    private static Object defaultValueFor(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0;
        }
        if (type == float.class) {
            return 0.0f;
        }
        if (type == List.class) {
            return List.of();
        }
        if (type == Set.class) {
            return Set.of();
        }
        if (type == Map.class) {
            return Map.of();
        }
        return null;
    }
}
