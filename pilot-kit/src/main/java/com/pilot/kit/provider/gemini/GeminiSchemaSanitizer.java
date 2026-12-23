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
 * Gemini FunctionDeclaration 专用 JSON Schema 降级清洗器
 * <p>
 * 解析 $ref、展开 allOf/anyOf/oneOf、转换 const，并剔除 patternProperties 与非标准 format。
 */
final class GeminiSchemaSanitizer {

    private static final Set<String> UNSUPPORTED_SCHEMA_KEYS = Set.of(
            "additionalProperties", "$schema", "$id", "default", "exclusiveMinimum", "exclusiveMaximum",
            "examples", "$defs", "definitions", "title", "propertyNames", "dependencies",
            "dependentRequired", "if", "then", "else", "not", "minProperties", "maxProperties",
            "uniqueItems", "contentEncoding", "contentMediaType", "readOnly", "writeOnly",
            "deprecated", "patternProperties");

    private static final Set<String> HANDLED_COMBINATOR_KEYS = Set.of(
            "const", "$ref", "anyOf", "oneOf", "allOf");

    private static final Set<String> ALLOWED_STRING_FORMATS = Set.of("enum", "date-time");
    private static final Set<String> ALLOWED_INTEGER_FORMATS = Set.of("int32", "int64");
    private static final Set<String> ALLOWED_NUMBER_FORMATS = Set.of("float", "double");
    private static final int MAX_SCHEMA_DEPTH = 12;

    private GeminiSchemaSanitizer() {
    }

    /**
     * 清洗传入的 JSON Schema，输出符合 Gemini FunctionDeclaration 约束的副本
     */
    static Map<String, Object> sanitize(Map<String, Object> schema) {
        Map<String, Map<String, Object>> defs = collectDefs(schema);
        return sanitizeNode(schema, defs, new HashSet<>(), 0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> collectDefs(Map<String, Object> schema) {
        Map<String, Map<String, Object>> defs = new LinkedHashMap<>();
        for (String key : List.of("$defs", "definitions")) {
            if (!(schema.get(key) instanceof Map<?, ?> rawDefs)) {
                continue;
            }
            for (Map.Entry<?, ?> entry : rawDefs.entrySet()) {
                if (entry.getValue() instanceof Map<?, ?> defMap) {
                    defs.put(String.valueOf(entry.getKey()), (Map<String, Object>) defMap);
                }
            }
        }
        return defs;
    }

    private static Map<String, Object> sanitizeNode(Map<String, Object> schema,
                                                    Map<String, Map<String, Object>> defs,
                                                    Set<String> visiting, int depth) {
        if (depth >= MAX_SCHEMA_DEPTH) {
            return fallbackType(schema);
        }

        // 优先展开 $ref、allOf 与 anyOf/oneOf 组合子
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

        // 逐项复制并清洗兼容属性
        Map<String, Object> out = new LinkedHashMap<>();
        boolean hadPatternProperties = schema.containsKey("patternProperties");
        for (Map.Entry<String, Object> entry : schema.entrySet()) {
            applySchemaEntry(entry.getKey(), entry.getValue(), out, defs, visiting, depth);
        }

        // 补齐 const / patternProperties 降级与 format/enum 裁剪
        if (schema.containsKey("const")) {
            applyConst(schema.get("const"), out);
        }
        if (hadPatternProperties && !out.containsKey("type")) {
            out.put("type", "object");
        }
        pruneIncompatibleFormatAndEnum(out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void applySchemaEntry(String key, Object value, Map<String, Object> out,
                                         Map<String, Map<String, Object>> defs,
                                         Set<String> visiting, int depth) {
        if (value == null || UNSUPPORTED_SCHEMA_KEYS.contains(key) || HANDLED_COMBINATOR_KEYS.contains(key)) {
            return;
        }
        if ("type".equals(key) && value instanceof List<?> list) {
            collapseTypeArray(list, out);
            return;
        }
        if ("properties".equals(key) && value instanceof Map<?, ?> props) {
            Map<String, Object> cleanProps = new LinkedHashMap<>();
            for (Map.Entry<?, ?> prop : props.entrySet()) {
                if (prop.getValue() instanceof Map<?, ?> nested) {
                    cleanProps.put(String.valueOf(prop.getKey()),
                            sanitizeNode((Map<String, Object>) nested, defs, visiting, depth + 1));
                }
            }
            out.put("properties", cleanProps);
            return;
        }
        if ("items".equals(key) && value instanceof Map<?, ?> nested) {
            out.put("items", sanitizeNode((Map<String, Object>) nested, defs, visiting, depth + 1));
            return;
        }
        out.put(key, value);
    }

    private static Map<String, Object> resolveRef(String ref, Map<String, Object> outer,
                                                  Map<String, Map<String, Object>> defs,
                                                  Set<String> visiting, int depth) {
        String name = extractRefName(ref);
        Map<String, Object> target = name.isEmpty() ? null : defs.get(name);
        if (target == null || !visiting.add(name)) {
            return fallbackType(outer);
        }

        try {
            Map<String, Object> merged = new LinkedHashMap<>(target);
            for (Map.Entry<String, Object> entry : outer.entrySet()) {
                if (!"$ref".equals(entry.getKey()) && entry.getValue() != null) {
                    merged.putIfAbsent(entry.getKey(), entry.getValue());
                }
            }
            return sanitizeNode(merged, defs, visiting, depth + 1);
        } finally {
            visiting.remove(name);
        }
    }

    private static String extractRefName(String ref) {
        if (ref.startsWith("#/$defs/")) {
            return ref.substring("#/$defs/".length());
        }
        if (ref.startsWith("#/definitions/")) {
            return ref.substring("#/definitions/".length());
        }
        return "";
    }

    private static Map<String, Object> mergeAllOf(Map<String, Object> outer, List<?> branches) {
        Map<String, Object> merged = new LinkedHashMap<>(outer);
        merged.remove("allOf");

        Map<String, Object> properties = new LinkedHashMap<>();
        if (merged.get("properties") instanceof Map<?, ?> existing) {
            for (Map.Entry<?, ?> entry : existing.entrySet()) {
                properties.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }

        Set<String> required = new LinkedHashSet<>();
        if (merged.get("required") instanceof List<?> existingReq) {
            for (Object item : existingReq) {
                required.add(String.valueOf(item));
            }
        }

        for (Object branch : branches) {
            if (!(branch instanceof Map<?, ?> branchMap)) {
                continue;
            }
            mergeAllOfBranch(branchMap, merged, properties, required);
        }

        if (!properties.isEmpty()) {
            merged.put("properties", properties);
            merged.putIfAbsent("type", "object");
        }
        if (!required.isEmpty()) {
            merged.put("required", List.copyOf(required));
        }
        return merged;
    }

    private static void mergeAllOfBranch(Map<?, ?> branchMap, Map<String, Object> merged,
                                         Map<String, Object> properties, Set<String> required) {
        for (Map.Entry<?, ?> entry : branchMap.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object value = entry.getValue();

            if ("properties".equals(key) && value instanceof Map<?, ?> subProps) {
                for (Map.Entry<?, ?> prop : subProps.entrySet()) {
                    properties.put(String.valueOf(prop.getKey()), prop.getValue());
                }
            } else if ("required".equals(key) && value instanceof List<?> subReq) {
                for (Object item : subReq) {
                    required.add(String.valueOf(item));
                }
            } else if (!merged.containsKey(key) && value != null) {
                merged.put(key, value);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> collapseUnion(Map<String, Object> outer, List<?> branches,
                                                     Map<String, Map<String, Object>> defs,
                                                     Set<String> visiting, int depth) {
        boolean nullable = false;
        List<Map<String, Object>> nonNull = new ArrayList<>();

        for (Object item : branches) {
            if (!(item instanceof Map<?, ?> raw)) {
                continue;
            }
            Map<String, Object> branch = (Map<String, Object>) raw;
            if ("null".equals(branch.get("type"))) {
                nullable = true;
            } else {
                nonNull.add(branch);
            }
        }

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

        if (outer.get("description") instanceof String desc && !desc.isBlank()) {
            resolved.putIfAbsent("description", desc);
        }
        if (nullable) {
            resolved.put("nullable", true);
        }
        return resolved;
    }

    private static List<String> extractStringUnionLiterals(List<Map<String, Object>> branches) {
        if (branches.size() < 2) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (Map<String, Object> branch : branches) {
            if (branch.get("const") instanceof String literal) {
                values.add(literal);
            } else if ("string".equals(branch.get("type")) && branch.get("enum") instanceof List<?> items) {
                for (Object item : items) {
                    if (!(item instanceof String literal)) {
                        return List.of();
                    }
                    values.add(literal);
                }
            } else {
                return List.of();
            }
        }
        return values;
    }

    private static void collapseTypeArray(List<?> list, Map<String, Object> out) {
        String primary = null;
        boolean nullable = false;
        for (Object item : list) {
            String typeName = String.valueOf(item);
            if ("null".equals(typeName)) {
                nullable = true;
            } else if (primary == null) {
                primary = typeName;
            }
        }
        if (primary != null) {
            out.put("type", primary);
        }
        if (nullable) {
            out.put("nullable", true);
        }
    }

    private static void applyConst(Object constant, Map<String, Object> out) {
        if (constant instanceof String literal) {
            out.putIfAbsent("type", "string");
            out.put("enum", List.of(literal));
            return;
        }
        if (constant instanceof Boolean) {
            out.putIfAbsent("type", "boolean");
        } else if (constant instanceof Integer || constant instanceof Long) {
            out.putIfAbsent("type", "integer");
        } else if (constant instanceof Number) {
            out.putIfAbsent("type", "number");
        } else {
            out.putIfAbsent("type", "string");
        }

        String existing = out.get("description") instanceof String desc ? desc : "";
        String note = "const: " + constant;
        out.put("description", existing.isBlank() ? note : existing + " (" + note + ")");
    }

    private static void pruneIncompatibleFormatAndEnum(Map<String, Object> out) {
        String type = out.get("type") instanceof String t ? t.toLowerCase(Locale.ROOT) : "";

        if (out.get("format") instanceof String fmt) {
            boolean allowed = switch (type) {
                case "string" -> ALLOWED_STRING_FORMATS.contains(fmt);
                case "integer" -> ALLOWED_INTEGER_FORMATS.contains(fmt);
                case "number" -> ALLOWED_NUMBER_FORMATS.contains(fmt);
                default -> false;
            };
            if (!allowed) {
                out.remove("format");
            }
        }

        if (out.get("enum") instanceof List<?> values && !"string".equals(type)) {
            if (type.isEmpty() && values.stream().allMatch(String.class::isInstance)) {
                out.put("type", "string");
            } else {
                out.remove("enum");
            }
        }
    }

    private static Map<String, Object> fallbackType(Map<String, Object> outer) {
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("type", "object");
        if (outer.get("description") instanceof String desc && !desc.isBlank()) {
            fallback.put("description", desc);
        }
        return fallback;
    }
}
