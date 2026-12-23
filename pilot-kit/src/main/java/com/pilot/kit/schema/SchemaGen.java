package com.pilot.kit.schema;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.pilot.kit.util.Checks;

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

/**
 * 基于 Java record 与 {@link Param} 注解的 JSON Schema 生成器
 * <p>
 * 支持嵌套 record、集合、Map、枚举与循环引用保护。
 */
public final class SchemaGen {

    private SchemaGen() {
    }

    /**
     * 为指定 Java record 生成完整 JSON Schema 对象描述
     */
    public static Map<String, Object> of(Class<?> recordType) {
        Checks.isTrue(recordType != null && recordType.isRecord(),
                "SchemaGen 仅支持 Java record 类型：" + recordType);
        return buildObjectSchema(recordType, new HashSet<>());
    }

    /**
     * 计算 record 字段在协议中的键名（优先 @Param.name，其次 @JsonProperty，最后字段名）
     */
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

    /**
     * 判断 record 字段在 JSON Schema 中是否属于必填项
     */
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
            return component.getDeclaringRecord()
                    .getDeclaredField(component.getName())
                    .getAnnotation(JsonProperty.class);
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }

    private static Map<String, Object> buildObjectSchema(Class<?> recordType, Set<Class<?>> visiting) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");

        // 防止自引用或互相引用的 record 造成无限递归
        if (!visiting.add(recordType)) {
            return schema;
        }

        try {
            Map<String, Object> properties = new LinkedHashMap<>();
            List<String> required = new ArrayList<>();

            for (RecordComponent component : recordType.getRecordComponents()) {
                String fieldName = wireName(component);
                Param param = component.getAnnotation(Param.class);
                Map<String, Object> fieldSchema = buildTypeSchema(component.getGenericType(), param, visiting);
                properties.put(fieldName, fieldSchema);
                if (isRequired(component)) {
                    required.add(fieldName);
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

    private static Map<String, Object> buildTypeSchema(Type type, Param param, Set<Class<?>> visiting) {
        Type unwrapped = TypeMapper.unwrapOptional(type);
        Map<String, Object> node = buildBaseTypeSchema(unwrapped, visiting);
        applyParamMetadata(node, param);
        return node;
    }

    private static Map<String, Object> buildBaseTypeSchema(Type type, Set<Class<?>> visiting) {
        Map<String, Object> node = new LinkedHashMap<>();

        // 1. 泛型数组与集合 / Map
        if (type instanceof GenericArrayType gat) {
            node.put("type", "array");
            node.put("items", buildBaseTypeSchema(gat.getGenericComponentType(), visiting));
            return node;
        }
        if (type instanceof ParameterizedType pt) {
            Map<String, Object> containerNode = buildContainerSchema(pt, visiting);
            if (containerNode != null) {
                return containerNode;
            }
        }

        // 2. 基础标量、数组、枚举与嵌套 record
        Class<?> raw = TypeMapper.rawClass(type);
        if (raw.isArray()) {
            node.put("type", "array");
            node.put("items", buildBaseTypeSchema(raw.getComponentType(), visiting));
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
            return buildObjectSchema(raw, visiting);
        }

        node.put("type", "object");
        return node;
    }

    private static Map<String, Object> buildContainerSchema(ParameterizedType pt, Set<Class<?>> visiting) {
        Class<?> raw = TypeMapper.rawClass(pt);
        Type[] args = pt.getActualTypeArguments();

        if (Collection.class.isAssignableFrom(raw) && args.length == 1) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("type", "array");
            node.put("items", buildBaseTypeSchema(args[0], visiting));
            return node;
        }
        if (Map.class.isAssignableFrom(raw) && args.length == 2) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("type", "object");
            if (args[1] != Object.class) {
                node.put("additionalProperties", buildBaseTypeSchema(args[1], visiting));
            }
            return node;
        }
        return null;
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
