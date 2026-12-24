package com.pilot.core.mcp;

import com.pilot.core.util.Texts;
import com.pilot.kit.wire.Jsons;
import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MCP 工具 JSON Schema 瘦身清洗器
 * <p>
 * 清理冗余元字段、防环内联浅层本地 {@code $ref}、裁剪各层描述与枚举长度，并通过多轮压缩保证最终 Schema ≤ 4 KiB。
 */
final class McpSchemaNormalizer {

    static final int MAX_SCHEMA_DESCRIPTION_CHARS = 160; // 默认字段描述字符上限
    static final int MAX_SCHEMA_BYTES = 4_096; // 归一化后 JSON Schema 的 UTF-8 字节上限

    private static final int MAX_ENUM_ITEMS = 24; // 枚举项展示上限
    private static final int MAX_REF_DEPTH = 3; // 本地 $ref 最大内联深度
    private static final int MAX_SCHEMA_DEPTH = 10; // Schema 节点递归最大深度
    private static final Set<String> STRIPPED_KEYS = Set.of(
            "$schema", "$id", "$comment", "examples", "example", "$defs", "definitions", "additionalItems"); // 剥离的冗余元字段
    private static final ObjectMapper MAPPER = Jsons.mapper(); // 估算 UTF-8 大小用的序列化器

    private McpSchemaNormalizer() {
    }

    // 把 MCP 原始 inputSchema 逐级瘦身到 <= 4 KiB，按描述长度缩减 -> 去描述 -> 砍可选属性三轮兜底
    static Map<String, Object> normalize(JsonNode schema) {
        if (schema == null || !schema.isObject()) {
            return Map.of("type", "object", "properties", Map.of());
        }
        Map<String, JsonNode> defs = extractDefinitions(schema);
        Object cleaned = cleanNode(schema,
                new CleanSpec(defs, new HashSet<>(), MAX_SCHEMA_DESCRIPTION_CHARS, false), 0, 0);
        if (!(cleaned instanceof Map<?, ?> rawMap) || rawMap.isEmpty()) {
            return Map.of("type", "object", "properties", Map.of());
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) rawMap;
        map.putIfAbsent("type", "object");
        if (utf8Size(map) <= MAX_SCHEMA_BYTES) {
            return map;
        }
        // 第一轮压缩：子字段描述缩至 60 字并去掉 title/default
        @SuppressWarnings("unchecked")
        Map<String, Object> slim1 = (Map<String, Object>) cleanNode(schema,
                new CleanSpec(defs, new HashSet<>(), 60, true), 0, 0);
        slim1.putIfAbsent("type", "object");
        if (utf8Size(slim1) <= MAX_SCHEMA_BYTES) {
            return slim1;
        }
        // 第二轮压缩：移除全部描述，仅保留字段名、类型与 required 结构
        @SuppressWarnings("unchecked")
        Map<String, Object> slim2 = (Map<String, Object>) cleanNode(schema,
                new CleanSpec(defs, new HashSet<>(), 0, true), 0, 0);
        slim2.putIfAbsent("type", "object");
        if (utf8Size(slim2) <= MAX_SCHEMA_BYTES) {
            return slim2;
        }
        // 第三轮压缩：按必填优先裁剪 properties，严格守住 4 KiB 上限
        return trimPropertiesToBudget(slim2);
    }

    // 提前收集根节点下的 $defs 和 definitions，后面遇到本地 $ref 时用来查表内联
    private static Map<String, JsonNode> extractDefinitions(JsonNode root) {
        Map<String, JsonNode> defs = new LinkedHashMap<>();
        for (String key : List.of("$defs", "definitions")) {
            JsonNode container = root.get(key);
            if (container == null || !container.isObject()) continue;
            container.propertyNames().forEach(name -> defs.put(name, container.get(name)));
        }
        return defs;
    }

    // 递归清洗任意 Schema 节点；超过 10 层直接折叠成裸 object，防止深层嵌套拖垮模型或栈溢出
    private static Object cleanNode(JsonNode node, CleanSpec spec, int depth, int refDepth) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (depth > MAX_SCHEMA_DEPTH) {
            return Map.of("type", "object");
        }

        // 按节点类型分派给对象、数组或基础值转换
        if (node.isObject()) {
            return cleanObjectNode(node, spec, depth, refDepth);
        }
        if (node.isArray()) {
            return cleanArrayNode(node, spec, depth, refDepth);
        }
        return primitiveValue(node);
    }

    // 清洗对象节点：浅层 $ref 直接内联展开，其余键跳过冗余元字段后逐项清洗
    private static Object cleanObjectNode(JsonNode node, CleanSpec spec, int depth, int refDepth) {
        JsonNode refNode = node.get("$ref");
        if (refNode != null && refNode.isString() && refDepth < MAX_REF_DEPTH) {
            return resolveLocalRef(node, refNode.asString(""), spec, depth, refDepth);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : node.propertyNames()) {
            if (isSkippedSchemaKey(key, spec.isDropExtras())) {
                continue;
            }
            putCleanedProperty(out, key, node.get(key), spec, depth, refDepth);
        }
        return out;
    }

    // 判断字段是否需要剥离（$schema/$defs 等始终剥离，压缩模式下顺带剥离 title/default）
    private static boolean isSkippedSchemaKey(String key, boolean dropExtras) {
        return STRIPPED_KEYS.contains(key) || "$ref".equals(key)
                || (dropExtras && ("title".equals(key) || "default".equals(key)));
    }

    // 按字段语义分别处理 description 截断、enum 限条和 properties 递归清洗
    private static void putCleanedProperty(Map<String, Object> out, String key, JsonNode val, CleanSpec spec,
            int depth, int refDepth) {
        // description 按本轮字数预算裁剪成单行，预算为 0 时直接丢弃
        if ("description".equals(key)) {
            String trimmed = spec.getDescLimit() > 0 && val != null && val.isString()
                    ? trimDescription(val.asString(""), spec.getDescLimit()) : "";
            if (!trimmed.isEmpty()) {
                out.put(key, trimmed);
            }
            return;
        }

        // enum 最多保留 24 项，properties 递归清洗每个子字段，其余键通用清洗
        if ("enum".equals(key) && val != null && val.isArray()) {
            out.put(key, cleanEnumArray(val, spec, depth, refDepth));
            return;
        }
        if ("properties".equals(key) && val != null && val.isObject()) {
            out.put(key, cleanPropertiesObject(val, spec, depth, refDepth));
            return;
        }
        Object cleanedVal = primitiveOrClean(val, spec, depth + 1, refDepth);
        if (cleanedVal != null) {
            out.put(key, cleanedVal);
        }
    }

    // 展开本地 #/$defs/xxx 或 #/definitions/xxx 引用，用 activeRefs 栈防循环引用死递归
    private static Object resolveLocalRef(JsonNode node, String ref, CleanSpec spec, int depth, int refDepth) {
        String defName = localDefinitionName(ref);
        JsonNode target = defName == null ? null : spec.getDefs().get(defName);
        if (target == null || !spec.getActiveRefs().add(defName)) {
            return Map.of("type", "object");
        }

        // 递归展开目标定义，若目标本身没写 description 则补上当前引用处的局部说明，finally 里退栈
        try {
            Object resolved = cleanNode(target, spec, depth + 1, refDepth + 1);
            if (!(resolved instanceof Map<?, ?> resolvedMap)) {
                return Map.of("type", "object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> merged = new LinkedHashMap<>((Map<String, Object>) resolvedMap);
            copyLocalDescriptionIfAbsent(merged, node.get("description"), spec.getDescLimit());
            return merged;
        } finally {
            spec.getActiveRefs().remove(defName);
        }
    }

    // 目标定义缺少 description 时，把引用节点旁边的 description 补进来
    private static void copyLocalDescriptionIfAbsent(Map<String, Object> merged, JsonNode localDesc, int descLimit) {
        if (merged.containsKey("description") || descLimit <= 0 || localDesc == null || !localDesc.isString()) {
            return;
        }
        String trimmed = trimDescription(localDesc.asString(""), descLimit);
        if (!trimmed.isEmpty()) {
            merged.put("description", trimmed);
        }
    }

    // 截取枚举数组前 24 项并清洗元素值
    private static List<Object> cleanEnumArray(JsonNode val, CleanSpec spec, int depth, int refDepth) {
        int limit = Math.min(val.size(), MAX_ENUM_ITEMS);
        List<Object> items = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            items.add(primitiveOrClean(val.get(i), spec, depth + 1, refDepth));
        }
        return items;
    }

    // 递归清洗 properties 下的每个属性定义
    private static Map<String, Object> cleanPropertiesObject(JsonNode val, CleanSpec spec, int depth, int refDepth) {
        Map<String, Object> props = new LinkedHashMap<>();
        for (String propName : val.propertyNames()) {
            Object cleanedProp = cleanNode(val.get(propName), spec, depth + 1, refDepth);
            if (cleanedProp != null) {
                props.put(propName, cleanedProp);
            }
        }
        return props;
    }

    // 递归清洗数组里的每一项
    private static List<Object> cleanArrayNode(JsonNode node, CleanSpec spec, int depth, int refDepth) {
        List<Object> list = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            list.add(primitiveOrClean(item, spec, depth + 1, refDepth));
        }
        return list;
    }

    // 复合节点继续递归清洗，标量节点直接转 Java 原生值
    private static Object primitiveOrClean(JsonNode node, CleanSpec spec, int depth, int refDepth) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject() || node.isArray()) {
            return cleanNode(node, spec, depth, refDepth);
        }
        return primitiveValue(node);
    }

    // 把 JSON 标量节点还原成 String/Boolean/Long/Double，供后面序列化成普通 Map
    private static Object primitiveValue(JsonNode node) {
        // 按字符串、布尔、整数、浮点顺序映射，兜底转文本
        if (node.isString()) {
            return node.asString();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isFloatingPointNumber()) {
            return node.asDouble();
        }
        return node.toString();
    }

    // 只认本地 #/$defs/ 和 #/definitions/ 引用，远程 URL 引用一律忽略不拉取
    private static String localDefinitionName(String ref) {
        if (ref.startsWith("#/$defs/")) {
            return ref.substring("#/$defs/".length());
        }
        if (ref.startsWith("#/definitions/")) {
            return ref.substring("#/definitions/".length());
        }
        return null;
    }

    // 压成单行并按字符上限截断，避开把 UTF-16 代理对（emoji 等）从中间劈断
    private static String trimDescription(String raw, int limit) {
        if (raw == null || raw.isBlank() || limit <= 0) {
            return "";
        }
        String single = Texts.oneLine(raw, Math.max(1, limit - 1));
        if (single.length() <= limit) {
            return single;
        }
        int end = limit - 1;
        if (end > 0 && Character.isHighSurrogate(single.charAt(end - 1))) {
            end--;
        }
        return single.substring(0, end) + "…";
    }

    // 最后一轮瘦身：优先塞入 required 字段，逐个试探总字节数直到贴近 4 KiB 上限
    @SuppressWarnings("unchecked")
    private static Map<String, Object> trimPropertiesToBudget(Map<String, Object> schema) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", schema.getOrDefault("type", "object"));
        Set<String> requiredSet = collectRequiredNames(schema.get("required"));
        Map<String, Object> keptProps = new LinkedHashMap<>();
        if (schema.get("properties") instanceof Map<?, ?> rawProps) {
            fitPropertiesToBudget(result, (Map<String, Object>) rawProps, requiredSet, keptProps);
        }
        result.put("properties", keptProps);
        syncRequiredField(result, requiredSet, keptProps);
        return utf8Size(result) <= MAX_SCHEMA_BYTES ? result : Map.of("type", "object", "properties", Map.of());
    }

    // 提取 required 列表里的字段名并保持原顺序
    private static Set<String> collectRequiredNames(Object rawRequired) {
        if (!(rawRequired instanceof List<?> reqList)) return Set.of();
        Set<String> requiredSet = new LinkedHashSet<>();
        for (Object item : reqList) {
            if (item != null) requiredSet.add(item.toString());
        }
        return requiredSet;
    }

    // 按「必填优先、选填在后」逐个往里装属性，一超 4 KiB 就撤回最后一个并停手
    private static void fitPropertiesToBudget(Map<String, Object> result, Map<String, Object> sourceProps,
            Set<String> requiredSet, Map<String, Object> keptProps) {
        for (String key : orderedPropertyKeys(sourceProps, requiredSet)) {
            keptProps.put(key, sourceProps.get(key));
            result.put("properties", keptProps);
            syncRequiredField(result, requiredSet, keptProps);
            if (utf8Size(result) > MAX_SCHEMA_BYTES) {
                keptProps.remove(key);
                break;
            }
        }
    }

    // 排好属性装填顺序：必填字段排前面，选填字段排后面
    private static List<String> orderedPropertyKeys(Map<String, Object> sourceProps, Set<String> requiredSet) {
        List<String> orderedKeys = new ArrayList<>();
        for (String req : requiredSet) {
            if (sourceProps.containsKey(req)) orderedKeys.add(req);
        }
        for (String key : sourceProps.keySet()) {
            if (!requiredSet.contains(key)) orderedKeys.add(key);
        }
        return orderedKeys;
    }

    // 裁剪 properties 后同步清理 required，避免出现 required 引用了已被砍掉的属性
    private static void syncRequiredField(Map<String, Object> result, Set<String> requiredSet,
            Map<String, Object> keptProps) {
        List<String> keptRequired = requiredSet.stream().filter(keptProps::containsKey).toList();
        if (!keptRequired.isEmpty()) {
            result.put("required", keptRequired);
        } else {
            result.remove("required");
        }
    }

    // 估算序列化成 JSON 后的 UTF-8 字节长度，序列化异常时返回最大值迫使上层降级
    private static int utf8Size(Map<String, Object> map) {
        try {
            return MAPPER.writeValueAsString(map).getBytes(StandardCharsets.UTF_8).length;
        } catch (RuntimeException ignored) {
            return Integer.MAX_VALUE;
        }
    }

    @Getter
    private static class CleanSpec {

        private final Map<String, JsonNode> defs; // 根级 $defs/definitions 映射
        private final Set<String> activeRefs; // 当前递归栈中的引用名（用于防环）
        private final int descLimit; // 描述最大保留字符数
        private final boolean dropExtras; // 是否剥离 title/default 等辅助字段

        private CleanSpec(Map<String, JsonNode> defs, Set<String> activeRefs, int descLimit, boolean dropExtras) {
            this.defs = defs;
            this.activeRefs = activeRefs;
            this.descLimit = descLimit;
            this.dropExtras = dropExtras;
        }
    }
}
