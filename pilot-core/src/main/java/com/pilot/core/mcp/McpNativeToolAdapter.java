package com.pilot.core.mcp;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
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
        this.manager = Objects.requireNonNull(manager, "manager must not be null");
        this.workspace = Objects.requireNonNull(workspace, "workspace must not be null").toAbsolutePath().normalize();
        this.server = Objects.requireNonNull(server, "server must not be null");
        this.info = Objects.requireNonNull(info, "info must not be null");
        this.delegate = new McpCallTool(manager, this.workspace);
        this.toolName = nativeName(server, info.name());
    }

    public static String nativeName(String server, String tool) {
        String safeServer = server.replaceAll("[^A-Za-z0-9_-]", "_");
        String safeTool = tool.replaceAll("[^A-Za-z0-9_-]", "_");
        String combined = "mcp__" + safeServer + "__" + safeTool;
        return combined.length() <= 64 ? combined : combined.substring(0, 64);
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
    public String approvalDescription(Map<String, Object> args) {
        return delegate.approvalDescription(wrapArgs(args));
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return delegate.approvalBinding(wrapArgs(args));
    }

    @Override
    public Availability availability() {
        return manager.running(workspace, server) ? Availability.ready()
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
