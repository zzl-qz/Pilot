package com.pilot.core.tool.code;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

/**
 * 服务端主动请求的协议应答体构造工具（LSP 3.17）
 */
final class LspServerReplies {

    private LspServerReplies() {
    }

    /** 按服务端主动请求的方法构造协议应答，避免语言服务器干等客户端响应而卡死 */
    static Map<String, Object> reply(JsonNode message, String method, Path workspace) {
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("jsonrpc", "2.0");
        reply.put("id", message.get("id"));
        switch (method) {
            case "workspace/configuration" -> reply.put("result", configurationValues(message.get("params")));
            case "workspace/workspaceFolders" -> reply.put("result", workspaceFolders(workspace));
            // 服务端发起的编辑请求必须返回结构化结果；直接返回 null 会被视为协议错误
            case "workspace/applyEdit" -> reply.put("result",
                Map.of("applied", false, "failureReason", "Pilot 不接受服务端直接改文件，请把修改作为工具调用交给用户确认"));
            default -> reply.put("result", null);
        }
        return reply;
    }

    /**
     * 按 params.items 等长填充 null，通知服务端沿用默认配置
     */
    private static List<Object> configurationValues(JsonNode params) {
        JsonNode items = params == null ? null : params.get("items");
        int count = items != null && items.isArray() ? items.size() : 0;
        List<Object> values = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            values.add(null);
        }
        return values;
    }

    private static List<Map<String, Object>> workspaceFolders(Path workspace) {
        String name = workspace.getFileName() == null ? "workspace" : workspace.getFileName().toString();
        return List.of(Map.of("uri", workspace.toUri().toString(), "name", name));
    }
}
