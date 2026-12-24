package com.pilot.kit.provider.gemini;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Gemini 工具参数 Schema 清洗器：Gemini 的 FunctionDeclaration 只认 OpenAPI 的一个严格子集，
 * 这个类负责把标准 JSON Schema 里的 $ref、allOf/anyOf/oneOf、const、不认的字段和 format 降级成 Gemini 不报 400 的写法
 */
final class GeminiSchemaSanitizer {

    // Gemini 接口直接拒收的标准 JSON Schema 关键字（出现会报 400 Invalid JSON payload）
    private static final Set<String> UNSUPPORTED_SCHEMA_KEYS = Set.of(
            "additionalProperties", "$schema", "$id", "default", "exclusiveMinimum", "exclusiveMaximum",
            "examples", "$defs", "definitions", "title", "propertyNames", "dependencies",
            "dependentRequired", "if", "then", "else", "not", "minProperties", "maxProperties",
            "uniqueItems", "contentEncoding", "contentMediaType", "readOnly", "writeOnly",
            "deprecated", "patternProperties");

    // 这几个组合关键字会提前单独展开，后面逐项拷贝时要跳过
    private static final Set<String> HANDLED_COMBINATOR_KEYS = Set.of(
            "const", "$ref", "anyOf", "oneOf", "allOf");

    private static final Set<String> ALLOWED_STRING_FORMATS = Set.of("enum", "date-time"); // string 类型允许保留的 format
    private static final Set<String> ALLOWED_INTEGER_FORMATS = Set.of("int32", "int64"); // integer 类型允许保留的 format
    private static final Set<String> ALLOWED_NUMBER_FORMATS = Set.of("float", "double"); // number 类型允许保留的 format
    private static final int MAX_SCHEMA_DEPTH = 12; // 递归展开的最大深度，防深层或循环 Schema 栈溢出

    private GeminiSchemaSanitizer() {
    }

    /**
     * 清洗传入的 JSON Schema，输出一份符合 Gemini FunctionDeclaration 要求的干净副本
     */
    static Map<String, Object> sanitize(Map<String, Object> schema) {
        // 先把顶层 $defs / definitions 全收进查表里，后面遇到 $ref 直接内联替换
        Map<String, Map<String, Object>> defs = collectDefs(schema);
        return sanitizeNode(schema, defs, new HashSet<>(), 0);
    }

    /**
     * 从根 Schema 收集 $defs 和 definitions 里的共享子定义，供后续 $ref 展开查表
     */
    private static Map<String, Map<String, Object>> collectDefs(Map<String, Object> schema) {
        Map<String, Map<String, Object>> defs = new LinkedHashMap<>();
        for (String key : List.of("$defs", "definitions")) {
            if (!(schema.get(key) instanceof Map<?, ?> rawDefs)) continue;
            collectDefsFromMap(rawDefs, defs);
        }
        return defs;
    }

    @SuppressWarnings("unchecked")
    private static void collectDefsFromMap(Map<?, ?> rawDefs, Map<String, Map<String, Object>> defs) {
        for (Map.Entry<?, ?> entry : rawDefs.entrySet()) {
            if (!(entry.getValue() instanceof Map<?, ?> defMap)) continue;
            defs.put(String.valueOf(entry.getKey()), (Map<String, Object>) defMap);
        }
    }

    /**
     * 递归清洗单个 Schema 节点：先展开引用和组合子，再逐项拷贝合法字段，最后降级 const 并裁掉非法 format/enum
     */
    private static Map<String, Object> sanitizeNode(Map<String, Object> schema,
                                                    Map<String, Map<String, Object>> defs,
                                                    Set<String> visiting, int depth) {
        // 嵌套超过深度上限时直接退化成普通 object，防止复杂 Schema 递归过深
        if (depth >= MAX_SCHEMA_DEPTH) return fallbackType(schema);

        // 1. 优先展开 $ref、allOf 和 anyOf/oneOf（这些 Gemini 都不认，必须先拍平）
        if (schema.get("$ref") instanceof String ref) {
            return resolveRef(ref, schema, defs, visiting, depth);
        }
        if (schema.get("allOf") instanceof List<?> branches && !branches.isEmpty()) {
            return sanitizeNode(mergeAllOf(schema, branches), defs, visiting, depth + 1);
        }
        Object union = schema.containsKey("anyOf") ? schema.get("anyOf") : schema.get("oneOf");
        if (union instanceof List<?> branches && !branches.isEmpty()) {
            return collapseUnion(schema, branches, defs, visiting, depth);
        }

        // 2. 逐项复制 Gemini 支持的字段，并递归清洗 properties / items
        Map<String, Object> out = new LinkedHashMap<>();
        boolean hadPatternProperties = schema.containsKey("patternProperties");
        for (Map.Entry<String, Object> entry : schema.entrySet()) {
            applySchemaEntry(entry.getKey(), entry.getValue(), out, defs, visiting, depth);
        }

        // 3. 补齐 const 降级、patternProperties 退化为 object，以及剔除不兼容的 format 和 enum
        if (schema.containsKey("const")) applyConst(schema.get("const"), out);
        if (hadPatternProperties && !out.containsKey("type")) out.put("type", "object");
        pruneIncompatibleFormatAndEnum(out);
        return out;
    }

    /**
     * 处理单个 Schema 键值对：丢掉黑名单键，特殊折叠 type 数组，并递归清洗 properties 与 items
     */
    @SuppressWarnings("unchecked")
    private static void applySchemaEntry(String key, Object value, Map<String, Object> out,
                                         Map<String, Map<String, Object>> defs,
                                         Set<String> visiting, int depth) {
        if (value == null || UNSUPPORTED_SCHEMA_KEYS.contains(key) || HANDLED_COMBINATOR_KEYS.contains(key)) {
            return;
        }
        // JSON Schema 允许 type: ["string", "null"]，Gemini 只认单个字符串 type + nullable: true
        if ("type".equals(key) && value instanceof List<?> list) {
            collapseTypeArray(list, out);
            return;
        }
        if ("properties".equals(key) && value instanceof Map<?, ?> props) {
            out.put("properties", sanitizeProperties(props, defs, visiting, depth));
            return;
        }
        if ("items".equals(key) && value instanceof Map<?, ?> nested) {
            out.put("items", sanitizeNode((Map<String, Object>) nested, defs, visiting, depth + 1));
            return;
        }
        out.put(key, value);
    }

    /**
     * 逐个字段递归清洗 properties 映射，跳过非对象形态的脏节点
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> sanitizeProperties(Map<?, ?> props, Map<String, Map<String, Object>> defs,
                                                          Set<String> visiting, int depth) {
        Map<String, Object> cleanProps = new LinkedHashMap<>();
        for (Map.Entry<?, ?> prop : props.entrySet()) {
            if (!(prop.getValue() instanceof Map<?, ?> nested)) continue;
            cleanProps.put(String.valueOf(prop.getKey()),
                    sanitizeNode((Map<String, Object>) nested, defs, visiting, depth + 1));
        }
        return cleanProps;
    }

    /**
     * 把本地 $ref 内联展开成目标定义；找不到目标或遇到循环引用时直接退化成普通 object
     */
    private static Map<String, Object> resolveRef(String ref, Map<String, Object> outer,
                                                  Map<String, Map<String, Object>> defs,
                                                  Set<String> visiting, int depth) {
        // 用 visiting 集合防自引用或互相引用死循环
        String name = extractRefName(ref);
        Map<String, Object> target = name.isEmpty() ? null : defs.get(name);
        if (target == null || !visiting.add(name)) return fallbackType(outer);

        try {
            return sanitizeNode(mergeRefTarget(target, outer), defs, visiting, depth + 1);
        } finally {
            visiting.remove(name);
        }
    }

    /**
     * 把 $ref 目标定义和外层附带的 description 等字段合在一起，目标已有字段优先
     */
    private static Map<String, Object> mergeRefTarget(Map<String, Object> target, Map<String, Object> outer) {
        Map<String, Object> merged = new LinkedHashMap<>(target);
        for (Map.Entry<String, Object> entry : outer.entrySet()) {
            if ("$ref".equals(entry.getKey()) || entry.getValue() == null) continue;
            merged.putIfAbsent(entry.getKey(), entry.getValue());
        }
        return merged;
    }

    /**
     * 从 #/$defs/Foo 或 #/definitions/Foo 里抠出定义名，外部 URL 引用直接返回空串走降级
     */
    private static String extractRefName(String ref) {
        if (ref.startsWith("#/$defs/")) return ref.substring("#/$defs/".length());
        if (ref.startsWith("#/definitions/")) return ref.substring("#/definitions/".length());
        return "";
    }

    /**
     * 把 allOf 的多个分支拍平成一个对象 Schema：汇总所有 properties 和 required 并补齐 type=object
     */
    private static Map<String, Object> mergeAllOf(Map<String, Object> outer, List<?> branches) {
        Map<String, Object> merged = new LinkedHashMap<>(outer);
        merged.remove("allOf");

        // 先把外层已有的 properties 和 required 拷进来，再去吸收每个分支里的内容
        Map<String, Object> properties = new LinkedHashMap<>();
        copyProperties(merged.get("properties"), properties);

        Set<String> required = new LinkedHashSet<>();
        copyRequired(merged.get("required"), required);

        for (Object branch : branches) {
            if (!(branch instanceof Map<?, ?> branchMap)) continue;
            mergeAllOfBranch(branchMap, merged, properties, required);
        }

        // 有属性就写回并兜底 type=object，required 顺便去重保留顺序
        if (!properties.isEmpty()) {
            merged.put("properties", properties);
            merged.putIfAbsent("type", "object");
        }
        if (!required.isEmpty()) merged.put("required", List.copyOf(required));
        return merged;
    }

    /**
     * 合并单个 allOf 分支：properties/required 做并集，其他字段只在外层没写时补上
     */
    private static void mergeAllOfBranch(Map<?, ?> branchMap, Map<String, Object> merged,
                                         Map<String, Object> properties, Set<String> required) {
        for (Map.Entry<?, ?> entry : branchMap.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object value = entry.getValue();

            // properties 和 required 必须按并集累加，不能让后一个分支覆盖前一个
            if ("properties".equals(key) && value instanceof Map<?, ?>) {
                copyProperties(value, properties);
                continue;
            }
            if ("required".equals(key) && value instanceof List<?>) {
                copyRequired(value, required);
                continue;
            }

            // 其余字段（如 description/type）只在外层还没写时顺手补上
            if (value == null || merged.containsKey(key)) continue;
            merged.put(key, value);
        }
    }

    private static void copyProperties(Object rawProps, Map<String, Object> target) {
        if (!(rawProps instanceof Map<?, ?> props)) return;
        for (Map.Entry<?, ?> prop : props.entrySet()) {
            target.put(String.valueOf(prop.getKey()), prop.getValue());
        }
    }

    private static void copyRequired(Object rawReq, Set<String> target) {
        if (!(rawReq instanceof List<?> reqList)) return;
        for (Object item : reqList) {
            target.add(String.valueOf(item));
        }
    }

    /**
     * 折叠 anyOf/oneOf 联合类型：抽出 null 分支记为 nullable；纯字符串字面量联合合成 enum，其余取第一个非空分支
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> collapseUnion(Map<String, Object> outer, List<?> branches,
                                                     Map<String, Map<String, Object>> defs,
                                                     Set<String> visiting, int depth) {
        // 1. 先把 {type: "null"} 分支挑出来，记成 nullable 标记
        boolean nullable = false;
        List<Map<String, Object>> nonNull = new ArrayList<>();

        for (Object item : branches) {
            if (!(item instanceof Map<?, ?> raw)) continue;
            Map<String, Object> branch = (Map<String, Object>) raw;
            if ("null".equals(branch.get("type"))) {
                nullable = true;
            } else {
                nonNull.add(branch);
            }
        }

        // 2. 如果所有分支都是字符串字面量，直接合成标准 string enum；否则拿第一个非空分支继续清洗
        List<String> stringLiterals = extractStringUnionLiterals(nonNull);
        Map<String, Object> resolved;
        if (!stringLiterals.isEmpty()) {
            resolved = new LinkedHashMap<>();
            resolved.put("type", "string");
            resolved.put("enum", stringLiterals);
        } else if (!nonNull.isEmpty()) {
            resolved = new LinkedHashMap<>(sanitizeNode(nonNull.getFirst(), defs, visiting, depth + 1));
        } else {
            resolved = fallbackType(outer);
        }

        // 3. 保留外层的 description 和前面识别出来的 nullable 标记
        if (outer.get("description") instanceof String desc && !desc.isBlank()) {
            resolved.putIfAbsent("description", desc);
        }
        if (nullable) resolved.put("nullable", true);
        return resolved;
    }

    /**
     * 判断多个联合分支是不是清一色的字符串常量/枚举，是就把所有候选字符串收集出来，否则返回空列表
     */
    private static List<String> extractStringUnionLiterals(List<Map<String, Object>> branches) {
        if (branches.size() < 2) return List.of();
        List<String> values = new ArrayList<>();
        for (Map<String, Object> branch : branches) {
            if (!appendStringBranchLiterals(branch, values)) return List.of();
        }
        return values;
    }

    /**
     * 从单个联合分支里提取字符串字面量（支持 const 或 type=string 的 enum）；遇到非字符串分支返回 false
     */
    private static boolean appendStringBranchLiterals(Map<String, Object> branch, List<String> values) {
        if (branch.get("const") instanceof String literal) {
            values.add(literal);
            return true;
        }
        if (!"string".equals(branch.get("type")) || !(branch.get("enum") instanceof List<?> items)) {
            return false;
        }
        for (Object item : items) {
            if (!(item instanceof String literal)) return false;
            values.add(literal);
        }
        return true;
    }

    /**
     * 把数组形式的 type（如 ["string", "null"]）压成第一个非空主类型 + nullable=true
     */
    private static void collapseTypeArray(List<?> list, Map<String, Object> out) {
        String primary = null;
        boolean nullable = false;
        for (Object item : list) {
            String typeName = String.valueOf(item);
            if ("null".equals(typeName)) nullable = true;
            else if (primary == null) primary = typeName;
        }
        if (primary != null) out.put("type", primary);
        if (nullable) out.put("nullable", true);
    }

    /**
     * 降级处理 const：字符串常量改写成单值 enum；数字/布尔常量无法进 enum，只能补齐 type 并把常量提示写进 description
     */
    private static void applyConst(Object constant, Map<String, Object> out) {
        // 字符串常量 Gemini 直接支持用单元素 enum 表达
        if (constant instanceof String literal) {
            out.putIfAbsent("type", "string");
            out.put("enum", List.of(literal));
            return;
        }

        // 非字符串常量按值类型补齐 type，并在 description 里注明常量值让模型知道该填什么
        if (constant instanceof Boolean) out.putIfAbsent("type", "boolean");
        else if (constant instanceof Integer || constant instanceof Long) out.putIfAbsent("type", "integer");
        else if (constant instanceof Number) out.putIfAbsent("type", "number");
        else out.putIfAbsent("type", "string");

        String existing = out.get("description") instanceof String desc ? desc : "";
        String note = "const: " + constant;
        out.put("description", existing.isBlank() ? note : existing + " (" + note + ")");
    }

    /**
     * 按最终确定的 type 裁剪掉 Gemini 不认的 format 和非字符串类型上的 enum
     */
    private static void pruneIncompatibleFormatAndEnum(Map<String, Object> out) {
        String type = out.get("type") instanceof String t ? t.toLowerCase(Locale.ROOT) : "";
        pruneIncompatibleFormat(out, type);
        pruneIncompatibleEnum(out, type);
    }

    /**
     * 只保留 Gemini 明确支持的那几个 format（如 date-time/int32/double），其余如 uri/uuid 一律删掉防止 400
     */
    private static void pruneIncompatibleFormat(Map<String, Object> out, String type) {
        if (!(out.get("format") instanceof String fmt)) return;
        boolean allowed = switch (type) {
            case "string" -> ALLOWED_STRING_FORMATS.contains(fmt);
            case "integer" -> ALLOWED_INTEGER_FORMATS.contains(fmt);
            case "number" -> ALLOWED_NUMBER_FORMATS.contains(fmt);
            default -> false;
        };
        if (!allowed) out.remove("format");
    }

    /**
     * Gemini 只允许 string 类型挂 enum；没写 type 但全是字符串时顺手补上 type=string，其余情况删掉 enum
     */
    private static void pruneIncompatibleEnum(Map<String, Object> out, String type) {
        if ("string".equals(type) || !(out.get("enum") instanceof List<?> values)) return;
        if (type.isEmpty() && values.stream().allMatch(String.class::isInstance)) {
            out.put("type", "string");
            return;
        }
        out.remove("enum");
    }

    /**
     * 无法展开或超出递归深度时的保底结构：退化成普通 object，并尽量保住外层的 description 说明
     */
    private static Map<String, Object> fallbackType(Map<String, Object> outer) {
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("type", "object");
        if (outer.get("description") instanceof String desc && !desc.isBlank()) {
            fallback.put("description", desc);
        }
        return fallback;
    }
}
