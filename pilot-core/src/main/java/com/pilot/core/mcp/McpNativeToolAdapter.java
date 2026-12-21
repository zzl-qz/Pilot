package com.pilot.core.mcp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 原生类型化 MCP 工具适配器：把已连接 MCP 服务器的单个工具物化为带精简 JSON Schema 的一等 {@link Tool}，
 * 通过 {@code ToolRegistry.registerDeferred} 按需暴露，权限与结果定界完全复用 {@link McpCallTool}。
 */
public final class McpNativeToolAdapter implements Tool {
    static final int MAX_SCHEMA_DESCRIPTION_CHARS = 160;
    static final int MAX_SCHEMA_BYTES = 4_096;
    private static final int MAX_ENUM_ITEMS = 24;
    private static final int MAX_REF_DEPTH = 3;
    private static final int MAX_SCHEMA_DEPTH = 10;
    private static final Set<String> STRIPPED_KEYS =
        Set.of("$schema", "$id", "$comment", "examples", "example", "$defs", "definitions", "additionalItems");
    private static final ObjectMapper MAPPER = Jsons.mapper();

    private final McpManager manager;
    private final Path workspace;
    private final String server;
    private final McpToolInfo info;
    private final McpCallTool delegate;
    private final String toolName;
    private volatile Map<String, Object> cachedParameters;

    public McpNativeToolAdapter(McpManager manager, Path workspace, String server, McpToolInfo info) {
        this(manager, workspace, server, info,
            nativeName(server, Objects.requireNonNull(info, "info must not be null").name()));
    }

    private McpNativeToolAdapter(McpManager manager, Path workspace, String server, McpToolInfo info, String toolName) {
        this.manager = Objects.requireNonNull(manager, "manager must not be null");
        this.workspace = Objects.requireNonNull(workspace, "workspace must not be null").toAbsolutePath().normalize();
        this.server = Objects.requireNonNull(server, "server must not be null");
        this.info = Objects.requireNonNull(info, "info must not be null");
        this.delegate = new McpCallTool(manager, this.workspace);
        this.toolName = Objects.requireNonNull(toolName, "toolName must not be null");
    }

    public static String nativeName(String server, String tool) {
        String safeServer = server.replaceAll("[^A-Za-z0-9_-]", "_");
        String safeTool = tool.replaceAll("[^A-Za-z0-9_-]", "_");
        String combined = "mcp__" + safeServer + "__" + safeTool;
        if (combined.length() <= 64) {
            return combined;
        }
        String suffix = "_" + shortHash(server, tool);
        return combined.substring(0, 64 - suffix.length()) + suffix;
    }

    /** 对重名（如非法字符归一化冲突或双下划线边界冲突）的原生适配器按确定性短哈希后缀消歧。 */
    public static List<McpNativeToolAdapter> disambiguate(List<McpNativeToolAdapter> adapters) {
        if (adapters == null || adapters.size() <= 1) {
            return adapters == null ? List.of() : List.copyOf(adapters);
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (McpNativeToolAdapter adapter : adapters) {
            counts.merge(adapter.name(), 1, Integer::sum);
        }
        Set<String> used = new HashSet<>();
        for (McpNativeToolAdapter adapter : adapters) {
            if (counts.getOrDefault(adapter.name(), 0) == 1) {
                used.add(adapter.name());
            }
        }
        List<McpNativeToolAdapter> resolved = new ArrayList<>(adapters.size());
        for (McpNativeToolAdapter adapter : adapters) {
            if (counts.getOrDefault(adapter.name(), 0) == 1) {
                resolved.add(adapter);
                continue;
            }
            String unique = uniqueSuffixedName(adapter.server, adapter.info.name(), adapter.name(), used);
            used.add(unique);
            resolved.add(
                new McpNativeToolAdapter(adapter.manager, adapter.workspace, adapter.server, adapter.info, unique));
        }
        return List.copyOf(resolved);
    }

    /**
     * 统一 MCP Schema 瘦身清洗：
     * <ul>
     *   <li>清理 {@code $schema}/{@code examples}/{@code $comment}/{@code $defs} 等冗余元字段；</li>
     *   <li>内联浅层本地 {@code $ref}（{@code #/$defs/...} 与 {@code #/definitions/...}）并防环；</li>
     *   <li>裁剪各层 {@code description} ≤ 160 字、枚举上限 24 项；</li>
     *   <li>保证最终 JSON Schema 总字节 ≤ 4KB，避免重型 MCP 工具撑爆每轮上下文。</li>
     * </ul>
     */
    private record CleanSpec(Map<String, JsonNode> defs, Set<String> activeRefs, int descLimit, boolean dropExtras) {
    }

    static Map<String, Object> normalizeSchema(JsonNode schema) {
        if (schema == null || !schema.isObject()) {
            return Map.of("type", "object", "properties", Map.of());
        }
        Map<String, JsonNode> defs = extractDefinitions(schema);
        Object cleaned =
            cleanNode(schema, new CleanSpec(defs, new HashSet<>(), MAX_SCHEMA_DESCRIPTION_CHARS, false), 0, 0);
        if (!(cleaned instanceof Map<?, ?> rawMap) || rawMap.isEmpty()) {
            return Map.of("type", "object", "properties", Map.of());
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>)rawMap;
        map.putIfAbsent("type", "object");
        if (utf8Size(map) <= MAX_SCHEMA_BYTES) {
            return map;
        }
        // Pass 1：压缩子字段描述至 60 字并去掉 title/default
        @SuppressWarnings("unchecked")
        Map<String, Object> slim1 =
            (Map<String, Object>)cleanNode(schema, new CleanSpec(defs, new HashSet<>(), 60, true), 0, 0);
        slim1.putIfAbsent("type", "object");
        if (utf8Size(slim1) <= MAX_SCHEMA_BYTES) {
            return slim1;
        }
        // Pass 2：移除所有描述，仅保留字段名、类型与 required 结构
        @SuppressWarnings("unchecked")
        Map<String, Object> slim2 =
            (Map<String, Object>)cleanNode(schema, new CleanSpec(defs, new HashSet<>(), 0, true), 0, 0);
        slim2.putIfAbsent("type", "object");
        if (utf8Size(slim2) <= MAX_SCHEMA_BYTES) {
            return slim2;
        }
        // Pass 3：仍超过 4KB 时按必填优先裁剪 properties，严格守住总大小上限
        return trimPropertiesToBudget(slim2);
    }

    private static Map<String, JsonNode> extractDefinitions(JsonNode root) {
        Map<String, JsonNode> defs = new LinkedHashMap<>();
        for (String key : List.of("$defs", "definitions")) {
            JsonNode container = root.get(key);
            if (container != null && container.isObject()) {
                for (String name : container.propertyNames()) {
                    defs.put(name, container.get(name));
                }
            }
        }
        return defs;
    }

    private static Object cleanNode(JsonNode node, CleanSpec spec, int depth, int refDepth) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (depth > MAX_SCHEMA_DEPTH) {
            return Map.of("type", "object");
        }
        if (node.isObject()) {
            return cleanObjectNode(node, spec, depth, refDepth);
        }
        if (node.isArray()) {
            return cleanArrayNode(node, spec, depth, refDepth);
        }
        return primitiveValue(node);
    }

    private static Object cleanObjectNode(JsonNode node, CleanSpec spec, int depth, int refDepth) {
        JsonNode refNode = node.get("$ref");
        if (refNode != null && refNode.isString() && refDepth < MAX_REF_DEPTH) {
            return resolveLocalRef(node, refNode.asString(""), spec, depth, refDepth);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : node.propertyNames()) {
            if (isSkippedSchemaKey(key, spec.dropExtras())) {
                continue;
            }
            putCleanedProperty(out, key, node.get(key), spec, depth, refDepth);
        }
        return out;
    }

    private static boolean isSkippedSchemaKey(String key, boolean dropExtras) {
        return STRIPPED_KEYS.contains(key) || "$ref".equals(key)
            || (dropExtras && ("title".equals(key) || "default".equals(key)));
    }

    private static void putCleanedProperty(Map<String, Object> out, String key, JsonNode val, CleanSpec spec, int depth,
        int refDepth) {
        if ("description".equals(key)) {
            String trimmed = spec.descLimit() > 0 && val != null && val.isString()
                ? trimDescription(val.asString(""), spec.descLimit()) : "";
            if (!trimmed.isEmpty()) {
                out.put(key, trimmed);
            }
            return;
        }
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

    private static Object resolveLocalRef(JsonNode node, String ref, CleanSpec spec, int depth, int refDepth) {
        String defName = localDefinitionName(ref);
        JsonNode target = defName == null ? null : spec.defs().get(defName);
        if (target == null || !spec.activeRefs().add(defName)) {
            return Map.of("type", "object");
        }
        try {
            Object resolved = cleanNode(target, spec, depth + 1, refDepth + 1);
            if (!(resolved instanceof Map<?, ?> resolvedMap)) {
                return Map.of("type", "object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> merged = new LinkedHashMap<>((Map<String, Object>)resolvedMap);
            copyLocalDescriptionIfAbsent(merged, node.get("description"), spec.descLimit());
            return merged;
        } finally {
            spec.activeRefs().remove(defName);
        }
    }

    private static void copyLocalDescriptionIfAbsent(Map<String, Object> merged, JsonNode localDesc, int descLimit) {
        if (merged.containsKey("description") || descLimit <= 0 || localDesc == null || !localDesc.isString()) {
            return;
        }
        String trimmed = trimDescription(localDesc.asString(""), descLimit);
        if (!trimmed.isEmpty()) {
            merged.put("description", trimmed);
        }
    }

    private static List<Object> cleanEnumArray(JsonNode val, CleanSpec spec, int depth, int refDepth) {
        int limit = Math.min(val.size(), MAX_ENUM_ITEMS);
        List<Object> items = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            items.add(primitiveOrClean(val.get(i), spec, depth + 1, refDepth));
        }
        return items;
    }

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

    private static List<Object> cleanArrayNode(JsonNode node, CleanSpec spec, int depth, int refDepth) {
        List<Object> list = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            list.add(primitiveOrClean(item, spec, depth + 1, refDepth));
        }
        return list;
    }

    private static Object primitiveOrClean(JsonNode node, CleanSpec spec, int depth, int refDepth) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject() || node.isArray()) {
            return cleanNode(node, spec, depth, refDepth);
        }
        return primitiveValue(node);
    }

    private static Object primitiveValue(JsonNode node) {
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

    private static String localDefinitionName(String ref) {
        if (ref.startsWith("#/$defs/")) {
            return ref.substring("#/$defs/".length());
        }
        if (ref.startsWith("#/definitions/")) {
            return ref.substring("#/definitions/".length());
        }
        return null;
    }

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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> trimPropertiesToBudget(Map<String, Object> schema) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", schema.getOrDefault("type", "object"));
        Set<String> requiredSet = new LinkedHashSet<>();
        if (schema.get("required") instanceof List<?> reqList) {
            for (Object item : reqList) {
                if (item != null) {
                    requiredSet.add(item.toString());
                }
            }
        }
        Map<String, Object> keptProps = new LinkedHashMap<>();
        if (schema.get("properties") instanceof Map<?, ?> rawProps) {
            Map<String, Object> sourceProps = (Map<String, Object>)rawProps;
            List<String> orderedKeys = new ArrayList<>();
            for (String req : requiredSet) {
                if (sourceProps.containsKey(req)) {
                    orderedKeys.add(req);
                }
            }
            for (String key : sourceProps.keySet()) {
                if (!requiredSet.contains(key)) {
                    orderedKeys.add(key);
                }
            }
            for (String key : orderedKeys) {
                keptProps.put(key, sourceProps.get(key));
                result.put("properties", keptProps);
                List<String> keptRequired = requiredSet.stream().filter(keptProps::containsKey).toList();
                if (!keptRequired.isEmpty()) {
                    result.put("required", keptRequired);
                } else {
                    result.remove("required");
                }
                if (utf8Size(result) > MAX_SCHEMA_BYTES) {
                    keptProps.remove(key);
                    break;
                }
            }
        }
        result.put("properties", keptProps);
        List<String> finalRequired = requiredSet.stream().filter(keptProps::containsKey).toList();
        if (!finalRequired.isEmpty()) {
            result.put("required", finalRequired);
        } else {
            result.remove("required");
        }
        return utf8Size(result) <= MAX_SCHEMA_BYTES ? result : Map.of("type", "object", "properties", Map.of());
    }

    private static int utf8Size(Map<String, Object> map) {
        try {
            return MAPPER.writeValueAsString(map).getBytes(StandardCharsets.UTF_8).length;
        } catch (RuntimeException ignored) {
            return Integer.MAX_VALUE;
        }
    }

    private static String uniqueSuffixedName(String server, String tool, String baseName, Set<String> used) {
        String digest = Sha256.hex(server + "\u0000" + tool);
        for (int len = 8; len <= digest.length(); len += 4) {
            String candidate = appendHashSuffix(baseName, digest.substring(0, len));
            if (!used.contains(candidate)) {
                return candidate;
            }
        }
        for (int i = 2;; i++) {
            String candidate = appendHashSuffix(baseName, digest.substring(0, 8) + "_" + i);
            if (!used.contains(candidate)) {
                return candidate;
            }
        }
    }

    private static String appendHashSuffix(String baseName, String suffixToken) {
        String suffix = "_" + suffixToken;
        int maxBase = Math.max(0, 64 - suffix.length());
        String prefix = baseName.length() > maxBase ? baseName.substring(0, maxBase) : baseName;
        return prefix + suffix;
    }

    private static String shortHash(String server, String tool) {
        return Sha256.hex(server + "\u0000" + tool).substring(0, 8);
    }

    @Override
    public String name() {
        return toolName;
    }

    @Override
    public String description() {
        String desc = info.description() == null || info.description().isBlank()
            ? "调用 MCP 服务器 " + server + " 的 " + info.name() + " 工具"
            : Texts.oneLine(info.description(), MAX_SCHEMA_DESCRIPTION_CHARS);
        return "[MCP " + server + "." + info.name() + "] " + desc;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> cached = cachedParameters;
        if (cached != null) {
            return cached;
        }
        Map<String, Object> normalized = normalizeSchema(info.inputSchema());
        cachedParameters = normalized;
        return normalized;
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        return delegate.readOnly(wrapArgs(args));
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return delegate.confirm(wrapArgs(args));
    }

    @Override
    public boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
        return delegate.approvalRequiredEvenInAuto(wrapArgs(args));
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        return delegate.approvalDescription(wrapArgs(args));
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return delegate.approvalBinding(wrapArgs(args));
    }

    @Override
    public Availability availability() {
        return manager.availableForInvocation(workspace, server) ? Availability.ready()
            : Availability.unavailable("MCP 服务器 " + server + " 未运行");
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        return delegate.executeResult(wrapArgs(args));
    }

    private Map<String, Object> wrapArgs(Map<String, Object> args) {
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("server", server);
        wrapped.put("tool", info.name());
        wrapped.put("arguments", args == null ? Map.of() : args);
        return wrapped;
    }
}
