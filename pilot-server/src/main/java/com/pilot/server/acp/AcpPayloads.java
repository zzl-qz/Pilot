package com.pilot.server.acp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pilot.kit.util.Checks;
import com.pilot.server.acp.AcpSessionBridge.PermissionDecision;
import com.pilot.server.acp.AcpSessionBridge.PermissionOption;
import com.pilot.server.acp.AcpSessionBridge.PermissionRequest;
import com.pilot.server.acp.AcpSessionBridge.TerminalExitStatus;
import com.pilot.server.acp.AcpSessionBridge.TerminalOutput;

import tools.jackson.databind.JsonNode;

/**
 * ACP 领域方法的请求参数解析与响应载荷构造工具（纯数据映射，无 I/O 与会话状态）。
 */
final class AcpPayloads {

    private AcpPayloads() {
    }

    /** 握手时告诉编辑器能开哪些功能，避免它发来处理不了的内容。 */
    static Map<String, Object> initializeResult(int negotiatedVersion, String serverName, String version) {
        Map<String, Object> serverInfo = Map.of("name", serverName, "version", version);
        Map<String, Object> agentInfo = Map.of("name", serverName, "title", "Pilot", "version", version);
        Map<String, Object> fsCaps = Map.of("readTextFile", true, "writeTextFile", true, "listDirectory", true);
        // 可以把文件里的文字随问题传过来，图片和音频还不支持。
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

    /** 第一次报告工具调用时附上标题和输入，后续按同一个 ID 更新。 */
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

    /** 工具可以只有结束状态，没有文本输出时就省略内容。 */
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

    /** 让用户看得出是哪次工具调用在等确认，以及这次有哪些选择。 */
    static Map<String, Object> permissionRequestParams(String sessionId, PermissionRequest request) {
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("toolCallId", request.toolCallId());
        toolCall.put("title", request.title());
        toolCall.put("kind", request.kind() == null ? "execute" : request.kind());
        toolCall.put("status", "pending");

        // 调用方没给选项时只询问这一次，不额外提供长期授权。
        List<PermissionOption> rawOptions = (request.options() == null || request.options().isEmpty())
            ? List.of(new PermissionOption("allow_once", "Allow once", "allow_once"),
                new PermissionOption("reject_once", "Reject", "reject_once"))
            : request.options();
        List<Map<String, Object>> options = new ArrayList<>(rawOptions.size());
        for (PermissionOption opt : rawOptions) {
            options.add(Map.of("optionId", opt.optionId(), "name", opt.name(), "kind", opt.kind()));
        }

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("sessionId", sessionId);
        params.put("toolCall", toolCall);
        params.put("options", options);
        return params;
    }

    /** 不同客户端回传的确认格式不一样，没明确同意就不放行。 */
    static PermissionDecision parsePermissionResponse(JsonNode response) {
        if (response == null || response.has("error")) {
            return new PermissionDecision(false, "rejected", false);
        }
        JsonNode result = response.get("result");
        if (result == null || !result.isObject()) {
            return new PermissionDecision(false, "rejected", false);
        }
        // 只回一个布尔值的客户端，最多当作允许一次。
        if (result.has("approved") && result.get("approved").isBoolean()) {
            boolean ok = result.get("approved").asBoolean();
            return new PermissionDecision(ok, ok ? "allow_once" : "reject_once", false);
        }
        // 有的客户端把选项包在 outcome 里，也有的直接返回选项 ID。
        JsonNode outcome = result.get("outcome");
        String optionId = "";
        if (outcome != null && outcome.isObject()) {
            if ("cancelled".equalsIgnoreCase(outcome.path("outcome").asText(""))) {
                return new PermissionDecision(false, "cancelled", true);
            }
            optionId = outcome.path("optionId").asText("");
        } else if (outcome != null && outcome.isTextual()) {
            optionId = outcome.asText();
        } else if (result.has("optionId") && result.get("optionId").isTextual()) {
            optionId = result.get("optionId").asText();
        }
        String lower = optionId.strip().toLowerCase(Locale.ROOT);
        // 取消会结束整轮，拒绝某个工具只影响本次调用。
        if ("cancelled".equals(lower)) {
            return new PermissionDecision(false, "cancelled", true);
        }
        boolean approved = lower.startsWith("allow") || "approve".equals(lower) || "approved".equals(lower);
        return new PermissionDecision(approved, optionId.isBlank() ? "rejected" : optionId, false);
    }

    /** 终端还在跑时就可以取输出，此时没有退出码。 */
    static Map<String, Object> terminalOutputResult(TerminalOutput output) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("output", output.output());
        result.put("truncated", output.truncated());
        result.put("exitStatus", output.exitStatus() != null ? terminalExitResult(output.exitStatus()) : null);
        return result;
    }

    static Map<String, Object> terminalExitResult(TerminalExitStatus status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("exitCode", status == null ? null : status.exitCode());
        result.put("signal", status == null ? null : status.signal());
        return result;
    }

    /** 提问可以是整段字符串，也可以把问题和选中的文件内容分成几块传来。 */
    static String extractPromptText(JsonNode promptNode) {
        Checks.isNotNull(promptNode,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Missing required parameter: prompt"));
        if (promptNode.isTextual()) {
            return promptNode.asText();
        }
        Checks.isTrue(promptNode.isArray(), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
            "Parameter prompt must be a content block array or string"));
        // 按原顺序取文字，同一块已有正文就不再读里面的资源。
        List<String> parts = new ArrayList<>();
        for (JsonNode block : promptNode) {
            if (!block.isObject()) continue;
            if (block.has("text") && block.get("text").isTextual()) {
                parts.add(block.get("text").asText());
                continue;
            }
            JsonNode resource = block.get("resource");
            if (resource == null || !resource.isObject()) continue;
            JsonNode text = resource.get("text");
            if (text != null && text.isTextual()) parts.add(text.asText());
        }
        return String.join("\n", parts);
    }

    /** 参数要逐个保留，不能拼成一条命令再按空格拆开。 */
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

    /** 兼容键值对象和一组 name、value 条目两种写法。 */
    static Map<String, String> parseEnvMap(JsonNode node) {
        if (node == null || node.isNull()) return Map.of();
        if (node.isArray()) return parseEnvArray(node);
        if (!node.isObject()) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "env must be an array or object");
        }
        Map<String, String> env = new LinkedHashMap<>();
        for (String key : node.propertyNames()) {
            JsonNode val = node.get(key);
            if (val != null && !val.isNull()) env.put(key, val.asText());
        }
        return env;
    }

    private static Map<String, String> parseEnvArray(JsonNode node) {
        Map<String, String> env = new LinkedHashMap<>();
        for (JsonNode entry : node) {
            if (entry.isObject() && entry.has("name") && entry.has("value")) {
                env.put(entry.get("name").asText(), entry.get("value").asText());
            }
        }
        return env;
    }
}
