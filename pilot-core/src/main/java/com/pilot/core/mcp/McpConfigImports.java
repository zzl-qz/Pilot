package com.pilot.core.mcp;

import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 解析用户粘贴的 MCP 服务器 JSON 配置，统一支持 {@code {"mcpServers": {...}}} 与顶层映射两种格式
 */
public final class McpConfigImports {

    private McpConfigImports() {
    }

    /**
     * 解析并归一化粘贴的 MCP 配置，保留输入顺序与原始条目字段
     */
    public static Map<String, JsonNode> parse(String json) {
        String text = Checks.isNotBlank(json, () -> new McpException(
                "配置内容不能为空。支持直接粘贴 {\"服务器名\": {…}} 或 {\"mcpServers\": {\"服务器名\": {…}}}。"));
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        Checks.isTrue(bytes.length <= McpJson.MAX_CONFIG_BYTES,
                () -> new McpException("配置超过 1 MiB 上限，请精简后重试；本次未导入"));
        JsonNode root;
        try {
            root = McpJson.parse(bytes);
        } catch (RuntimeException e) {
            throw new McpException("JSON 解析失败（" + e.getMessage()
                    + "）。支持直接粘贴 {\"服务器名\": {…}} 或 {\"mcpServers\": {\"服务器名\": {…}}}。");
        }
        Checks.isTrue(root.isObject(), () -> new McpException(
                "配置必须是 JSON 对象。支持直接粘贴 {\"服务器名\": {…}} 或 {\"mcpServers\": {\"服务器名\": {…}}}。"));
        // 含 mcpServers 对象则按标准包裹格式读取，否则按顶层映射读取
        JsonNode wrapped = root.path("mcpServers");
        JsonNode entries = wrapped.isObject() ? wrapped : root;
        Map<String, JsonNode> servers = new LinkedHashMap<>();
        for (String name : entries.propertyNames()) {
            JsonNode entry = entries.path(name);
            Checks.isTrue(entry.isObject(), () -> new McpException(
                    "服务器 " + name + " 的配置必须是对象：\"" + name + "\": {\"command\": \"…\", \"args\": […]}。"));
            servers.put(name, entry);
        }
        Checks.isTrue(!servers.isEmpty(), () -> new McpException(
                "没有可导入的服务器。支持直接粘贴 {\"服务器名\": {…}} 或 {\"mcpServers\": {\"服务器名\": {…}}}。"));
        return servers;
    }
}
