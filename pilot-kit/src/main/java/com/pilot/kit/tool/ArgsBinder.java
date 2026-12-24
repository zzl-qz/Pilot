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
 * 工具参数绑定器：把大模型传进来的松散 Map 按 {@link Param} 注解校验并转换成强类型 Java record，
 * 统一兜底必填检查、标量宽松解析、枚举白名单、数值范围裁剪以及嵌套集合和子 record
 */
public final class ArgsBinder {

    private ArgsBinder() {
    }

    /**
     * 把原始参数 Map 绑定成目标 record 实例；缺少必填项、类型不对或越界时抛 {@link ArgsBindingException}
     */
    public static <T> T bind(Class<T> recordType, Map<String, Object> rawArgs) {
        Checks.isTrue(recordType != null && recordType.isRecord(),
                "ArgsBinder 仅支持 Java record 类型：" + recordType);

        // 1. 按 record 字段声明顺序逐个取值、校验并做类型转换
        Map<String, Object> safeArgs = rawArgs == null ? Map.of() : rawArgs;
        RecordComponent[] components = recordType.getRecordComponents();
        Object[] values = new Object[components.length];
        Class<?>[] paramTypes = new Class<?>[components.length];

        for (int i = 0; i < components.length; i++) {
            RecordComponent component = components[i];
            paramTypes[i] = component.getType();
            values[i] = bindComponent(component, safeArgs);
        }

        // 2. 反射调用全参规范构造器生成实例；若紧凑构造器里自己抛了 ArgsBindingException 则原样透出
        try {
            Constructor<T> ctor = recordType.getDeclaredConstructor(paramTypes);
            ctor.setAccessible(true);
            return ctor.newInstance(values);
        } catch (ReflectiveOperationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof ArgsBindingException bindingException) throw bindingException;
            throw new ArgsBindingException(
                    "构造参数对象 " + recordType.getSimpleName() + " 失败：" + cause.getMessage(), cause);
        }
    }

    /**
     * 绑定单个 record 字段：处理缺省/空白值，完成类型转换后校验 @Param(enumValues) 白名单
     */
    private static Object bindComponent(RecordComponent component, Map<String, Object> args) {
        // 先读取线上键名、必填标记以及 Optional 内层类型
        String key = SchemaGen.wireName(component);
        Param param = component.getAnnotation(Param.class);
        boolean required = SchemaGen.isRequired(component);
        Type genericType = component.getGenericType();
        boolean isOptional = TypeMapper.isOptional(genericType);
        Type unwrappedType = TypeMapper.unwrapOptional(genericType);
        Object raw = args.get(key);

        // 参数缺失时：必填直接报错，选填返回 Optional.empty() 或对应类型的安全默认值
        if (isMissing(raw, TypeMapper.rawClass(unwrappedType), param)) {
            Checks.isTrue(!required, () -> new ArgsBindingException("缺少参数 " + key));
            return isOptional ? Optional.empty() : defaultValueFor(component.getType());
        }

        // 转换成目标类型并核对注解枚举白名单，Optional 字段再包回 Optional
        Object converted = convertValue(key, raw, unwrappedType, param);
        ArgsValueParser.validateEnumValues(key, converted, param);
        return isOptional ? Optional.ofNullable(converted) : converted;
    }

    /**
     * 判断入参是否视为缺失：除 null 外，对默认 strip=true 的字符串字段，纯空白串也当成没传
     */
    private static boolean isMissing(Object raw, Class<?> targetRaw, Param param) {
        if (raw == null) return true;
        boolean strip = param == null || param.strip();
        return targetRaw == String.class && strip && raw instanceof String text && text.isBlank();
    }

    /**
     * 将单个原始值转成目标类型：先看是不是泛型 List/Set/Map 容器，不是再走标量和嵌套 record 转换
     */
    private static Object convertValue(String key, Object raw, Type targetType, Param param) {
        if (targetType instanceof ParameterizedType pt) {
            Object container = convertContainer(key, raw, pt);
            if (container != null) return container;
        }
        return convertScalar(key, raw, TypeMapper.rawClass(targetType), param);
    }

    /**
     * 转换泛型 List / Set / Map，不是这三种容器则返回 null 交给外层继续按标量处理
     */
    private static Object convertContainer(String key, Object raw, ParameterizedType pt) {
        Class<?> rawClass = TypeMapper.rawClass(pt);
        Type[] typeArgs = pt.getActualTypeArguments();

        if (List.class.isAssignableFrom(rawClass) && typeArgs.length == 1) return convertList(key, raw, typeArgs[0]);
        if (Set.class.isAssignableFrom(rawClass) && typeArgs.length == 1) {
            return Set.copyOf(convertList(key, raw, typeArgs[0]));
        }
        if (Map.class.isAssignableFrom(rawClass) && typeArgs.length == 2) return convertMap(key, raw, typeArgs[1]);
        return null;
    }

    /**
     * 转换单个非容器值：依次支持 String、整数、浮点、布尔、枚举、嵌套 record 以及直接兼容的对象
     */
    private static Object convertScalar(String key, Object raw, Class<?> rawClass, Param param) {
        // 1. 常见标量：字符串（默认去首尾空白）、整数、浮点与布尔
        if (rawClass == String.class) {
            boolean strip = param == null || param.strip();
            return strip ? raw.toString().strip() : raw.toString();
        }
        if (rawClass == int.class || rawClass == Integer.class) {
            return (int) ArgsValueParser.parseInteger(key, raw, param);
        }
        if (rawClass == long.class || rawClass == Long.class) return ArgsValueParser.parseInteger(key, raw, param);
        if (rawClass == double.class || rawClass == Double.class) return ArgsValueParser.parseDouble(key, raw, param);
        if (rawClass == boolean.class || rawClass == Boolean.class) {
            return ArgsValueParser.parseBoolean(key, raw, param);
        }

        // 2. 枚举、嵌套 record 与直接匹配的类型；实在对不上就给模型报清晰的类型错误
        if (rawClass.isEnum()) return ArgsValueParser.parseEnum(key, rawClass, raw);
        if (rawClass.isRecord()) return convertNestedRecord(key, raw, rawClass);
        if (rawClass == Object.class || rawClass.isInstance(raw)) return raw;
        throw new ArgsBindingException("参数 " + key + " 类型不匹配，期望 " + rawClass.getSimpleName());
    }

    /**
     * 把嵌套的 Map<?, ?> 规整成 Map<String, Object> 后递归走 bind，构造子 record
     */
    private static Object convertNestedRecord(String key, Object raw, Class<?> recordClass) {
        Checks.isTrue(raw instanceof Map<?, ?>, () -> new ArgsBindingException("参数 " + key + " 必须为对象"));
        Map<?, ?> rawMap = (Map<?, ?>) raw;
        Map<String, Object> nested = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            nested.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return bind(recordClass, nested);
    }

    /**
     * 把数组入参转成不可变 List；跳过 null 元素，报错时拼出 key[i] 路径方便模型精准修正
     */
    private static List<Object> convertList(String key, Object raw, Type elemType) {
        // 兼容模型偶尔把单元素 List<String> 直接传成一个普通字符串
        if (elemType == String.class && raw instanceof String text) {
            String stripped = text.strip();
            return stripped.isEmpty() ? List.of() : List.of(stripped);
        }
        Checks.isTrue(raw instanceof Collection<?>, () -> new ArgsBindingException("参数 " + key + " 必须为数组"));

        // 逐项转换元素，过滤掉 null 占位，最后打成不可变列表返回
        Collection<?> items = (Collection<?>) raw;
        List<Object> result = new ArrayList<>(items.size());
        int idx = 0;
        for (Object item : items) {
            int currentIdx = idx++;
            if (item == null) continue;
            result.add(convertValue(key + "[" + currentIdx + "]", item, elemType, null));
        }
        return List.copyOf(result);
    }

    /**
     * 把对象入参转成不可变 Map<String, V>；报错时拼出 key.subKey 路径定位出错字段
     */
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

    /**
     * 给缺失的非必填字段提供安全默认值：基本类型补零/false 防止反射拆箱 NPE，常见集合补空不可变集合
     */
    private static Object defaultValueFor(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0.0;
        if (type == float.class) return 0.0f;
        if (type == List.class) return List.of();
        if (type == Set.class) return Set.of();
        if (type == Map.class) return Map.of();
        return null;
    }
}
