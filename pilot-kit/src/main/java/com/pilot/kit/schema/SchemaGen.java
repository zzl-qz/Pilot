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
 * JSON Schema 生成器：通过反射读取 Java record 字段和 {@link Param} 注解，自动生成发给大模型的工具参数 Schema，
 * 支持嵌套 record、集合、Map、枚举，并自带循环引用保护
 */
public final class SchemaGen {

    private SchemaGen() {
    }

    /**
     * 为指定 Java record 生成完整 JSON Schema（顶层始终是 type=object）
     */
    public static Map<String, Object> of(Class<?> recordType) {
        Checks.isTrue(recordType != null && recordType.isRecord(),
                "SchemaGen 仅支持 Java record 类型：" + recordType);
        return buildObjectSchema(recordType, new HashSet<>());
    }

    /**
     * 决定 record 字段在 JSON 协议里用什么键名：优先 @Param.name，其次 @JsonProperty，都没有就用 Java 字段名
     */
    public static String wireName(RecordComponent component) {
        Param param = component.getAnnotation(Param.class);
        if (param != null && !param.name().isBlank()) return param.name();

        JsonProperty prop = findJsonProperty(component);
        if (prop != null && !prop.value().isBlank()) return prop.value();
        return component.getName();
    }

    /**
     * 判断字段在 Schema 里算不算必填：Optional 永远选填；写了 @Param 就听注解的；否则基本类型默认必填、引用类型默认选填
     */
    public static boolean isRequired(RecordComponent component) {
        if (TypeMapper.isOptional(component.getGenericType())) return false;
        Param param = component.getAnnotation(Param.class);
        if (param != null) return param.required();
        return component.getType().isPrimitive();
    }

    /**
     * 兼容 @JsonProperty 写在 record 组件、访问器方法或底层字段上三种位置，依次找一遍
     */
    private static JsonProperty findJsonProperty(RecordComponent component) {
        JsonProperty direct = component.getAnnotation(JsonProperty.class);
        if (direct != null) return direct;

        JsonProperty accessor = component.getAccessor().getAnnotation(JsonProperty.class);
        if (accessor != null) return accessor;

        // 兜底查声明字段本身，防止注解只保留在 FIELD 目标上
        try {
            return component.getDeclaringRecord()
                    .getDeclaredField(component.getName())
                    .getAnnotation(JsonProperty.class);
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }

    /**
     * 为单个 record 生成对象 Schema；用 visiting 集合拦截自引用或互相引用，避免无限递归
     */
    private static Map<String, Object> buildObjectSchema(Class<?> recordType, Set<Class<?>> visiting) {
        Map<String, Object> schema = typedNode("object");

        // 已经在当前展开路径里出现过就直接返回空 object 节点，打断循环引用
        if (!visiting.add(recordType)) return schema;

        try {
            populateObjectFields(recordType, schema, visiting);
            return schema;
        } finally {
            visiting.remove(recordType);
        }
    }

    /**
     * 遍历 record 所有字段，填好 properties、required，并关闭 additionalProperties 防止模型乱传未定义字段
     */
    private static void populateObjectFields(Class<?> recordType, Map<String, Object> schema, Set<Class<?>> visiting) {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();

        // 按声明顺序逐个字段算线上键名、子 Schema，并把必填项记进 required
        for (RecordComponent component : recordType.getRecordComponents()) {
            String fieldName = wireName(component);
            Param param = component.getAnnotation(Param.class);
            properties.put(fieldName, buildTypeSchema(component.getGenericType(), param, visiting));
            if (isRequired(component)) required.add(fieldName);
        }

        // 显式关闭 additionalProperties，避免大模型凭空多塞未定义参数
        schema.put("properties", properties);
        schema.put("required", List.copyOf(required));
        schema.put("additionalProperties", false);
    }

    /**
     * 为单个字段生成 Schema：先剥掉 Optional 外壳映射基础类型，再把 @Param 上的说明、范围、枚举叠加上去
     */
    private static Map<String, Object> buildTypeSchema(Type type, Param param, Set<Class<?>> visiting) {
        Type unwrapped = TypeMapper.unwrapOptional(type);
        Map<String, Object> node = buildBaseTypeSchema(unwrapped, visiting);
        applyParamMetadata(node, param);
        return node;
    }

    /**
     * 按 Java 反射类型分发构造对应的 JSON Schema 节点（集合/数组 -> array，Map/record -> object，其余按标量映射）
     */
    private static Map<String, Object> buildBaseTypeSchema(Type type, Set<Class<?>> visiting) {
        // 1. 优先处理泛型数组、Collection 和 Map 容器
        if (type instanceof GenericArrayType gat) {
            return arrayNode(buildBaseTypeSchema(gat.getGenericComponentType(), visiting));
        }
        if (type instanceof ParameterizedType pt) {
            Map<String, Object> containerNode = buildContainerSchema(pt, visiting);
            if (containerNode != null) return containerNode;
        }

        // 2. 处理普通数组、标量、枚举和嵌套 record，兜底当通用 object
        Class<?> raw = TypeMapper.rawClass(type);
        if (raw.isArray()) return arrayNode(buildBaseTypeSchema(raw.getComponentType(), visiting));
        if (TypeMapper.isStringLike(raw)) return typedNode("string");
        if (TypeMapper.isIntegerLike(raw)) return typedNode("integer");
        if (TypeMapper.isNumberLike(raw)) return typedNode("number");
        if (TypeMapper.isBooleanLike(raw)) return typedNode("boolean");
        if (raw.isEnum()) return buildEnumSchema(raw);
        if (raw.isRecord()) return buildObjectSchema(raw, visiting);
        return typedNode("object");
    }

    /**
     * 识别泛型 Collection（映成 array）和 Map（映成 object），不是这两种容器就返回 null 交给外层继续判
     */
    private static Map<String, Object> buildContainerSchema(ParameterizedType pt, Set<Class<?>> visiting) {
        Class<?> raw = TypeMapper.rawClass(pt);
        Type[] args = pt.getActualTypeArguments();

        if (Collection.class.isAssignableFrom(raw) && args.length == 1) {
            return arrayNode(buildBaseTypeSchema(args[0], visiting));
        }
        if (Map.class.isAssignableFrom(raw) && args.length == 2) {
            return buildMapSchema(args[1], visiting);
        }
        return null;
    }

    /**
     * 把 Java 枚举映成 string + enum 候选列表
     */
    private static Map<String, Object> buildEnumSchema(Class<?> enumType) {
        Map<String, Object> node = typedNode("string");
        List<String> values = TypeMapper.enumWireValues(enumType);
        if (!values.isEmpty()) node.put("enum", values);
        return node;
    }

    /**
     * 把 Map<K, V> 映成 object；如果值类型不是宽泛的 Object，就用 additionalProperties 标出值 Schema
     */
    private static Map<String, Object> buildMapSchema(Type valueType, Set<Class<?>> visiting) {
        Map<String, Object> node = typedNode("object");
        if (valueType != Object.class) {
            node.put("additionalProperties", buildBaseTypeSchema(valueType, visiting));
        }
        return node;
    }

    private static Map<String, Object> typedNode(String type) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("type", type);
        return node;
    }

    private static Map<String, Object> arrayNode(Map<String, Object> items) {
        Map<String, Object> node = typedNode("array");
        node.put("items", items);
        return node;
    }

    /**
     * 把 @Param 注解上的说明、最小/最大值和显式枚举列表写进 Schema 节点
     */
    private static void applyParamMetadata(Map<String, Object> node, Param param) {
        if (param == null) return;
        if (!param.desc().isBlank()) node.put("description", param.desc());
        if (param.min() != Long.MIN_VALUE) node.put("minimum", param.min());
        if (param.max() != Long.MAX_VALUE) node.put("maximum", param.max());
        if (param.enumValues().length > 0) node.put("enum", List.of(param.enumValues()));
    }
}
