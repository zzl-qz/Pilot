package com.pilot.kit.tool;

import com.pilot.kit.schema.Param;
import com.pilot.kit.schema.SchemaGen;
import com.pilot.kit.schema.TypeMapper;
import com.pilot.kit.util.Checks;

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

/**
 * 将模型传入的参数 Map 按 {@link Param} 注解绑定到强类型 Java record
 * <p>
 * 统一处理必填校验、标量转换、枚举白名单、数值范围校验/裁剪，以及嵌套集合与 record。
 */
public final class ArgsBinder {

    private ArgsBinder() {
    }

    /**
     * 将原始参数 Map 绑定为指定 record 类型实例，校验或转换失败时抛出 {@link ArgsBindingException}
     */
    public static <T> T bind(Class<T> recordType, Map<String, Object> rawArgs) {
        Checks.isTrue(recordType != null && recordType.isRecord(),
                "ArgsBinder 仅支持 Java record 类型：" + recordType);

        Map<String, Object> safeArgs = rawArgs == null ? Map.of() : rawArgs;
        RecordComponent[] components = recordType.getRecordComponents();
        Object[] values = new Object[components.length];
        Class<?>[] paramTypes = new Class<?>[components.length];

        // 逐个绑定 record 字段
        for (int i = 0; i < components.length; i++) {
            RecordComponent component = components[i];
            paramTypes[i] = component.getType();
            values[i] = bindComponent(component, safeArgs);
        }

        // 调用规范构造器生成实例
        try {
            Constructor<T> ctor = recordType.getDeclaredConstructor(paramTypes);
            ctor.setAccessible(true);
            return ctor.newInstance(values);
        } catch (ReflectiveOperationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof ArgsBindingException bindingException) {
                throw bindingException;
            }
            throw new ArgsBindingException(
                    "构造参数对象 " + recordType.getSimpleName() + " 失败：" + cause.getMessage(), cause);
        }
    }

    private static Object bindComponent(RecordComponent component, Map<String, Object> args) {
        String key = SchemaGen.wireName(component);
        Param param = component.getAnnotation(Param.class);
        boolean required = SchemaGen.isRequired(component);
        Type genericType = component.getGenericType();
        boolean isOptional = TypeMapper.isOptional(genericType);
        Type unwrappedType = TypeMapper.unwrapOptional(genericType);
        Object raw = args.get(key);

        // 缺失值处理：必填直接报错，非必填返回默认值或 Optional.empty()
        if (isMissing(raw, TypeMapper.rawClass(unwrappedType), param)) {
            Checks.isTrue(!required, () -> new ArgsBindingException("缺少参数 " + key));
            if (isOptional) {
                return Optional.empty();
            }
            return defaultValueFor(component.getType());
        }

        Object converted = convertValue(key, raw, unwrappedType, param);
        ArgsValueParser.validateEnumValues(key, converted, param);
        return isOptional ? Optional.ofNullable(converted) : converted;
    }

    private static boolean isMissing(Object raw, Class<?> targetRaw, Param param) {
        if (raw == null) {
            return true;
        }
        boolean strip = param == null || param.strip();
        return targetRaw == String.class && strip && raw instanceof String text && text.isBlank();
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
            return (int) ArgsValueParser.parseInteger(key, raw, param);
        }
        if (rawClass == long.class || rawClass == Long.class) {
            return ArgsValueParser.parseInteger(key, raw, param);
        }
        if (rawClass == double.class || rawClass == Double.class) {
            return ArgsValueParser.parseDouble(key, raw, param);
        }
        if (rawClass == boolean.class || rawClass == Boolean.class) {
            return ArgsValueParser.parseBoolean(key, raw, param);
        }
        if (rawClass.isEnum()) {
            return ArgsValueParser.parseEnum(key, rawClass, raw);
        }
        if (rawClass.isRecord()) {
            return convertNestedRecord(key, raw, rawClass);
        }
        if (rawClass == Object.class || rawClass.isInstance(raw)) {
            return raw;
        }
        throw new ArgsBindingException("参数 " + key + " 类型不匹配，期望 " + rawClass.getSimpleName());
    }

    private static Object convertNestedRecord(String key, Object raw, Class<?> recordClass) {
        Checks.isTrue(raw instanceof Map<?, ?>, () -> new ArgsBindingException("参数 " + key + " 必须为对象"));
        Map<?, ?> rawMap = (Map<?, ?>) raw;
        Map<String, Object> nested = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            nested.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return bind(recordClass, nested);
    }

    private static List<Object> convertList(String key, Object raw, Type elemType) {
        // 兼容模型偶尔将单元素字符串列表误传为单个字符串
        if (elemType == String.class && raw instanceof String text) {
            String stripped = text.strip();
            return stripped.isEmpty() ? List.of() : List.of(stripped);
        }
        Checks.isTrue(raw instanceof Collection<?>, () -> new ArgsBindingException("参数 " + key + " 必须为数组"));

        Collection<?> items = (Collection<?>) raw;
        List<Object> result = new ArrayList<>(items.size());
        int idx = 0;
        for (Object item : items) {
            if (item != null) {
                result.add(convertValue(key + "[" + idx + "]", item, elemType, null));
            }
            idx++;
        }
        return List.copyOf(result);
    }

    private static Map<String, Object> convertMap(String key, Object raw, Type valueType) {
        Checks.isTrue(raw instanceof Map<?, ?>, () -> new ArgsBindingException("参数 " + key + " 必须为对象"));

        Map<?, ?> rawMap = (Map<?, ?>) raw;
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            String mapKey = String.valueOf(entry.getKey());
            Object mapVal = entry.getValue();
            result.put(mapKey, mapVal == null ? null : convertValue(key + "." + mapKey, mapVal, valueType, null));
        }
        return Map.copyOf(result);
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
