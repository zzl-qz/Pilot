package com.pilot.server.acp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;

/**
 * ACP 领域方法的请求参数解析与响应载荷构造（纯数据映射，无 I/O 与会话状态）。
 */
final class AcpPayloads {
    private AcpPayloads() {
    }

    static Map<String, Object> initializeResult(int negotiatedVersion, String serverName, String version) {
        Map<String, Object> serverInfo = Map.of("name", serverName, "version", version);
        Map<String, Object> agentInfo = Map.of("name", serverName, "title", "Pilot", "version", version);
        Map<String, Object> fsCaps = Map.of("readTextFile", true, "writeTextFile", true, "listDirectory", true);
        Map<String, Object> promptCaps = Map.of("image", false, "audio", false, "embeddedContext", true);
        Map<String, Object> agentCaps = new LinkedHashMap<>();
        agentCaps.put("loadSession", true);
        agentCaps.put("promptCapabilities", promptCaps);
        agentCaps.put("fs", fsCaps);
        agentCaps.put("terminal", true);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", negotiatedVersion);
        result.put("serverInfo", serverInfo);
        result.put("agentInfo", agentInfo);
        result.put("agentCapabilities", agentCaps);
        return result;
    }

    static Map<String, Object> messageChunkUpdate(String text) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "agent_message_chunk");
        update.put("content", Map.of("type", "text", "text", text == null ? "" : text));
        return update;
    }

    static Map<String, Object> toolCallUpdate(String toolCallId, String title, String kind, String status,
        Map<String, Object> rawInput) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "tool_call");
        update.put("toolCallId", toolCallId);
        update.put("title", title);
        update.put("kind", kind == null ? "other" : kind);
        update.put("status", status == null ? "in_progress" : status);
        if (rawInput != null && !rawInput.isEmpty()) {
            update.put("rawInput", rawInput);
        }
        return update;
    }

    static Map<String, Object> toolCallResultUpdate(String toolCallId, String status, String textOutput) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "tool_call_update");
        update.put("toolCallId", toolCallId);
        update.put("status", status == null ? "completed" : status);
        if (textOutput != null) {
            update.put("content",
                List.of(Map.of("type", "content", "content", Map.of("type", "text", "text", textOutput))));
        }
        return update;
    }

    static Map<String, Object> permissionRequestParams(String sessionId, AcpSessionBridge.PermissionRequest request) {
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("toolCallId", request.toolCallId());
        toolCall.put("title", request.title());
        toolCall.put("kind", request.kind() == null ? "execute" : request.kind());
        toolCall.put("status", "pending");
        List<
            AcpSessionBridge.PermissionOption> rawOptions =
                (request.options() == null || request.options().isEmpty())
                    ? List.of(new AcpSessionBridge.PermissionOption("allow_once", "Allow once", "allow_once"),
                        new AcpSessionBridge.PermissionOption("reject_once", "Reject", "reject_once"))
                    : request.options();
        List<Map<String, Object>> options = new ArrayList<>(rawOptions.size());
        for (AcpSessionBridge.PermissionOption opt : rawOptions) {
            options.add(Map.of("optionId", opt.optionId(), "name", opt.name(), "kind", opt.kind()));
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("sessionId", sessionId);
        params.put("toolCall", toolCall);
        params.put("options", options);
        return params;
    }

    static AcpSessionBridge.PermissionDecision parsePermissionResponse(JsonNode response) {
        if (response == null || response.has("error")) {
            return new AcpSessionBridge.PermissionDecision(false, "rejected", false);
        }
        JsonNode result = response.get("result");
        if (result == null || !result.isObject()) {
            return new AcpSessionBridge.PermissionDecision(false, "rejected", false);
        }
        if (result.has("approved") && result.get("approved").isBoolean()) {
            boolean ok = result.get("approved").asBoolean();
            return new AcpSessionBridge.PermissionDecision(ok, ok ? "allow_once" : "reject_once", false);
        }
        JsonNode outcome = result.get("outcome");
        String optionId = "";
        if (outcome != null && outcome.isObject()) {
            if ("cancelled".equalsIgnoreCase(outcome.path("outcome").asText(""))) {
                return new AcpSessionBridge.PermissionDecision(false, "cancelled", true);
            }
            optionId = outcome.path("optionId").asText("");
        } else if (outcome != null && outcome.isTextual()) {
            optionId = outcome.asText();
        } else if (result.has("optionId") && result.get("optionId").isTextual()) {
            optionId = result.get("optionId").asText();
        }
        String lower = optionId.strip().toLowerCase(Locale.ROOT);
        if ("cancelled".equals(lower)) {
            return new AcpSessionBridge.PermissionDecision(false, "cancelled", true);
        }
        boolean approved = lower.startsWith("allow") || "approve".equals(lower) || "approved".equals(lower);
        return new AcpSessionBridge.PermissionDecision(approved, optionId.isBlank() ? "rejected" : optionId, false);
    }

    static Map<String, Object> terminalOutputResult(AcpSessionBridge.TerminalOutput output) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("output", output.output());
        result.put("truncated", output.truncated());
        if (output.exitStatus() != null) {
            result.put("exitStatus", terminalExitResult(output.exitStatus()));
        } else {
            result.put("exitStatus", null);
        }
        return result;
    }

    static Map<String, Object> terminalExitResult(AcpSessionBridge.TerminalExitStatus status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("exitCode", status == null ? null : status.exitCode());
        result.put("signal", status == null ? null : status.signal());
        return result;
    }

    static String extractPromptText(JsonNode promptNode) {
        Checks.isNotNull(promptNode,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Missing required parameter: prompt"));
        if (promptNode.isTextual()) {
            return promptNode.asText();
        }
        Checks.isTrue(promptNode.isArray(), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
            "Parameter prompt must be a content block array or string"));
        List<String> parts = new ArrayList<>();
        for (JsonNode block : promptNode) {
            if (!block.isObject()) {
                continue;
            }
            if (block.has("text") && block.get("text").isTextual()) {
                parts.add(block.get("text").asText());
            } else if (block.has("resource") && block.get("resource").isObject()) {
                JsonNode text = block.get("resource").get("text");
                if (text != null && text.isTextual()) {
                    parts.add(text.asText());
                }
            }
        }
        return String.join("\n", parts);
    }

    static List<String> parseStringList(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        Checks.isTrue(node.isArray(),
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "args must be an array of strings"));
        List<String> result = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            Checks.isTrue(item.isTextual(),
                () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Each arg must be a string"));
            result.add(item.asText());
        }
        return List.copyOf(result);
    }

    static Map<String, String> parseEnvMap(JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        Map<String, String> env = new LinkedHashMap<>();
        if (node.isArray()) {
            for (JsonNode entry : node) {
                if (entry.isObject() && entry.has("name") && entry.has("value")) {
                    env.put(entry.get("name").asText(), entry.get("value").asText());
                }
            }
            return env;
        }
        if (node.isObject()) {
            for (String key : node.propertyNames()) {
                JsonNode val = node.get(key);
                if (val != null && !val.isNull()) {
                    env.put(key, val.asText());
                }
            }
            return env;
        }
        throw new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "env must be an array or object");
    }
}
