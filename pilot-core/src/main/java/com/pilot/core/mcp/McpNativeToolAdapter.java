package com.pilot.core.mcp;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.util.Sha256;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 原生类型化 MCP 工具适配器：把已连接 MCP 服务器的单个工具物化为带完整 JSON Schema 的一等 {@link Tool}，
 * 通过 {@code ToolRegistry.registerDeferred} 按需暴露，权限与结果定界完全复用 {@link McpCallTool}。
 */
public final class McpNativeToolAdapter implements Tool {
    private static final ObjectMapper MAPPER = Jsons.mapper();

    private final McpManager manager;
    private final Path workspace;
    private final String server;
    private final McpToolInfo info;
    private final McpCallTool delegate;
    private final String toolName;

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
            ? "调用 MCP 服务器 " + server + " 的 " + info.name() + " 工具" : info.description().strip();
        if (desc.length() > 500) {
            desc = desc.substring(0, 500) + "…";
        }
        return "[MCP " + server + "." + info.name() + "] " + desc;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> parameters() {
        JsonNode schema = info.inputSchema();
        if (schema != null && schema.isObject()) {
            try {
                Map<String, Object> map = MAPPER.convertValue(schema, Map.class);
                if (map != null && !map.isEmpty()) {
                    return map;
                }
            } catch (RuntimeException ignored) {
                // 回落到通用对象 schema
            }
        }
        return Map.of("type", "object", "properties", Map.of());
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
