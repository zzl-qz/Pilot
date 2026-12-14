package com.pilot.core.tool.code;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

/** 服务端主动请求的应答体构造（LSP 3.17）：形状错了服务器会当成协议错误。 */
final class LspServerReplies {
    private LspServerReplies() {
    }

    static Map<String, Object> reply(JsonNode message, String method, Path workspace) {
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("jsonrpc", "2.0");
        reply.put("id", message.get("id"));
        switch (method) {
            case "workspace/configuration" -> reply.put("result", configurationValues(message.get("params")));
            case "workspace/workspaceFolders" -> reply.put("result", workspaceFolders(workspace));
            // 服务端发起的编辑请求必须有结构化结果；返回 null 会被当成协议错误
            case "workspace/applyEdit" -> reply.put("result", Map.of("applied", false, "failureReason",
                "Pilot 不接受服务端直接改文件，请把修改作为工具调用交给用户确认"));
            default -> reply.put("result", null);
        }
        return reply;
    }

    /** 必须与 {@code params.items} 等长：每项返回 null 表示「用服务器默认配置」。 */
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
