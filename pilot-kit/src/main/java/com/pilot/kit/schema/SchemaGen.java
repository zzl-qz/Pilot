package com.pilot.kit.schema;

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.pilot.kit.util.Checks;

/**
 * 基于 Java record 与 {@link Param} 的 JSON Schema 生成器（P2/P4）。
 * 生成结果与 {@code ToolSchemas.object} 结构保持完全兼容，支持嵌套 record、集合、Map、枚举与循环引用保护。
 */
public final class SchemaGen {
    private SchemaGen() {
    }

    /** 为指定 Java record 生成完整 JSON Schema 对象描述。 */
    public static Map<String, Object> of(Class<?> recordType) {
        Checks.isTrue(recordType != null && recordType.isRecord(),
            () -> new IllegalArgumentException("SchemaGen 仅支持 Java record 类型：" + recordType));
        return objectSchema(recordType, new HashSet<>());
    }

    /** 计算 record 组件在线上使用的字段名（优先 @Param.name，其次 @JsonProperty，最后字段名）。 */
    public static String wireName(RecordComponent component) {
        Param param = component.getAnnotation(Param.class);
        if (param != null && !param.name().isBlank()) {
            return param.name();
        }
        JsonProperty prop = findJsonProperty(component);
        if (prop != null && !prop.value().isBlank()) {
            return prop.value();
        }
        return component.getName();
    }

    private static JsonProperty findJsonProperty(RecordComponent component) {
        JsonProperty direct = component.getAnnotation(JsonProperty.class);
        if (direct != null) {
            return direct;
        }
        JsonProperty accessor = component.getAccessor().getAnnotation(JsonProperty.class);
        if (accessor != null) {
            return accessor;
        }
        try {
            return component.getDeclaringRecord().getDeclaredField(component.getName())
                .getAnnotation(JsonProperty.class);
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }

    /** 判断 record 组件在 JSON Schema 中是否属于必填项。 */
    public static boolean isRequired(RecordComponent component) {
        if (TypeMapper.isOptional(component.getGenericType())) {
            return false;
        }
        Param param = component.getAnnotation(Param.class);
        if (param != null) {
            return param.required();
        }
        return component.getType().isPrimitive();
    }

    private static Map<String, Object> objectSchema(Class<?> recordType, Set<Class<?>> visiting) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        if (!visiting.add(recordType)) {
            return schema;
        }
        try {
            Map<String, Object> properties = new LinkedHashMap<>();
            List<String> required = new ArrayList<>();
            for (RecordComponent component : recordType.getRecordComponents()) {
                String name = wireName(component);
                Param param = component.getAnnotation(Param.class);
                Map<String, Object> fieldSchema = typeSchema(component.getGenericType(), param, visiting);
                properties.put(name, fieldSchema);
                if (isRequired(component)) {
                    required.add(name);
                }
            }
            schema.put("properties", properties);
            schema.put("required", List.copyOf(required));
            schema.put("additionalProperties", false);
            return schema;
        } finally {
            visiting.remove(recordType);
        }
    }

    private static Map<String, Object> typeSchema(Type type, Param param, Set<Class<?>> visiting) {
        Type unwrapped = TypeMapper.unwrapOptional(type);
        Map<String, Object> node = baseTypeSchema(unwrapped, visiting);
        applyParamMetadata(node, param);
        return node;
    }

    private static Map<String, Object> baseTypeSchema(Type type, Set<Class<?>> visiting) {
        Map<String, Object> node = new LinkedHashMap<>();
        if (type instanceof GenericArrayType gat) {
            node.put("type", "array");
            node.put("items", baseTypeSchema(gat.getGenericComponentType(), visiting));
            return node;
        }
        if (type instanceof ParameterizedType pt) {
            Class<?> raw = TypeMapper.rawClass(pt);
            Type[] args = pt.getActualTypeArguments();
            if (Collection.class.isAssignableFrom(raw) && args.length == 1) {
                node.put("type", "array");
                node.put("items", baseTypeSchema(args[0], visiting));
                return node;
            }
            if (Map.class.isAssignableFrom(raw) && args.length == 2) {
                node.put("type", "object");
                if (args[1] != Object.class) {
                    node.put("additionalProperties", baseTypeSchema(args[1], visiting));
                }
                return node;
            }
        }
        Class<?> raw = TypeMapper.rawClass(type);
        if (raw.isArray()) {
            node.put("type", "array");
            node.put("items", baseTypeSchema(raw.getComponentType(), visiting));
            return node;
        }
        if (TypeMapper.isStringLike(raw)) {
            node.put("type", "string");
            return node;
        }
        if (TypeMapper.isIntegerLike(raw)) {
            node.put("type", "integer");
            return node;
        }
        if (TypeMapper.isNumberLike(raw)) {
            node.put("type", "number");
            return node;
        }
        if (TypeMapper.isBooleanLike(raw)) {
            node.put("type", "boolean");
            return node;
        }
        if (raw.isEnum()) {
            node.put("type", "string");
            List<String> values = TypeMapper.enumWireValues(raw);
            if (!values.isEmpty()) {
                node.put("enum", values);
            }
            return node;
        }
        if (raw.isRecord()) {
            return objectSchema(raw, visiting);
        }
        node.put("type", "object");
        return node;
    }

    private static void applyParamMetadata(Map<String, Object> node, Param param) {
        if (param == null) {
            return;
        }
        if (!param.desc().isBlank()) {
            node.put("description", param.desc());
        }
        if (param.min() != Long.MIN_VALUE) {
            node.put("minimum", param.min());
        }
        if (param.max() != Long.MAX_VALUE) {
            node.put("maximum", param.max());
        }
        if (param.enumValues().length > 0) {
            node.put("enum", List.of(param.enumValues()));
        }
    }
}
