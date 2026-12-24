package com.pilot.server.mcp;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.pilot.server.config.EndpointSecurity;

import tools.jackson.databind.JsonNode;

/**
 * MCP 配置编辑时的凭据占位符安全还原工具。
 * 仅在同源远程 URL 或未改非密钥参数的同命令 stdio 条目中，将前端回传的 {@code ***} 占位符还原为既有凭据。
 */
final class McpSecretRestorer {

    private static final Pattern ENV_VAR_REF = Pattern.compile("\\$\\{[^}]+}"); // 环境变量占位引用匹配

    private McpSecretRestorer() {
    }

    /**
     * 判定远程 URL 是否同源：兼容路径/查询含 {@code ${ENV_VAR}} 的配置，仅取 {@code scheme://authority} 校验；
     * 若协议或主机段本身含 {@code ${...}} 则 fail-closed 返回 {@code false}。
     */
    static boolean sameRemoteOrigin(String existingUrl, String incomingUrl) {
        String existingOrigin = extractOriginPrefix(existingUrl);
        String incomingOrigin = extractOriginPrefix(incomingUrl);
        if (existingOrigin == null || incomingOrigin == null) {
            return false;
        }
        if (existingOrigin.contains("${") || incomingOrigin.contains("${")) {
            return false;
        }
        return EndpointSecurity.sameOrigin(existingOrigin, incomingOrigin);
    }

    /** 同源远程条目编辑时，将脱敏回传的查询参数占位符还原为原值。 */
    static String restoreUrlSecrets(String incomingUrl, String existingUrl, boolean mayPreserve) {
        if (!mayPreserve || incomingUrl == null || existingUrl == null || existingUrl.isBlank()) {
            return incomingUrl;
        }
        // 用户连遮盖后的地址都没改，直接用原值，避免拆开再拼丢掉信息。
        if (incomingUrl.equals(McpSecretRedactor.scrubUrl(existingUrl))) {
            return existingUrl;
        }
        int incomingQueryIndex = incomingUrl.indexOf('?');
        int existingQueryIndex = existingUrl.indexOf('?');
        if (incomingQueryIndex < 0 || existingQueryIndex < 0 || !incomingUrl.contains(McpSecretRedactor.MASK)) {
            return incomingUrl;
        }

        // 用户改了部分参数，保留这次提交的路径和片段，只尝试补回查询串里的密钥。
        int incomingHashIndex = incomingUrl.indexOf('#', incomingQueryIndex);
        String incomingBase = incomingUrl.substring(0, incomingQueryIndex);
        String incomingQuery = incomingHashIndex >= 0 ? incomingUrl.substring(incomingQueryIndex + 1, incomingHashIndex)
            : incomingUrl.substring(incomingQueryIndex + 1);
        String incomingFragment = incomingHashIndex >= 0 ? incomingUrl.substring(incomingHashIndex) : "";

        int existingHashIndex = existingUrl.indexOf('#', existingQueryIndex);
        String existingQuery = existingHashIndex >= 0 ? existingUrl.substring(existingQueryIndex + 1, existingHashIndex)
            : existingUrl.substring(existingQueryIndex + 1);
        Map<String, Deque<String>> existingParams = parseQueryParams(existingQuery);
        if (existingParams.isEmpty()) {
            return incomingUrl;
        }

        // 按新地址里的顺序逐项找原值，不能把用户已经删掉的参数补回来。
        String[] parts = incomingQuery.split("&", -1);
        StringBuilder restored = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) restored.append('&');
            restored.append(restoreQueryPart(parts[i], existingParams));
        }
        return incomingBase + "?" + restored + incomingFragment;
    }

    /** 同名参数按出现次序一一对应，只有仍是占位符的敏感值才能换回原值。 */
    private static String restoreQueryPart(String part, Map<String, Deque<String>> existingParams) {
        int eq = part.indexOf('=');
        if (eq <= 0) return part;
        String key = part.substring(0, eq);
        String value = part.substring(eq + 1);
        Deque<String> values = existingParams.get(key);
        String existingValue = values == null ? null : values.pollFirst();
        if (McpSecretRedactor.MASK.equals(value) && existingValue != null && !existingValue.isEmpty()
            && isRestorableQueryParam(key, existingValue)) {
            return key + "=" + existingValue;
        }
        return part;
    }

    /**
     * 同命令 stdio 条目编辑时，仅当参数个数与全部非密钥参数位保持一致，才将回传占位符槽位还原为原值，
     * 防止借修改目标脚本或包名窃取旧凭据。
     */
    static List<String> restoreArgsSecrets(List<String> incomingArgs, JsonNode existingArgsNode, boolean mayPreserve) {
        if (!mayPreserve || incomingArgs == null || existingArgsNode == null || !existingArgsNode.isArray()) {
            return incomingArgs;
        }
        if (incomingArgs.size() != existingArgsNode.size()) {
            return incomingArgs;
        }
        List<String> existingArgs = new ArrayList<>(existingArgsNode.size());
        for (JsonNode item : existingArgsNode) {
            if (!item.isTextual()) {
                return incomingArgs;
            }
            existingArgs.add(item.asString());
        }

        List<String> scrubbedExisting = McpSecretRedactor.scrubArgs(existingArgs);
        List<String> restored = new ArrayList<>(incomingArgs.size());
        for (int i = 0; i < incomingArgs.size(); i++) {
            String incoming = incomingArgs.get(i);
            String existing = existingArgs.get(i);
            String scrubbed = scrubbedExisting.get(i);
            // 仅真正被脱敏规则判定为密钥的槽位允许还原或替换；非密钥位一经改动即整体拒绝继承
            boolean secretSlot = !scrubbed.equals(existing);
            if (incoming.equals(existing)) {
                restored.add(existing);
            } else if (secretSlot && (incoming.equals(scrubbed) || McpSecretRedactor.MASK.equals(incoming))) {
                restored.add(existing);
            } else if (secretSlot) {
                restored.add(incoming);
            } else {
                return incomingArgs;
            }
        }
        return List.copyOf(restored);
    }

    /** 还原 OAuth clientSecret 占位符；仅允许同源保留时继承既有值。 */
    static String restoreOAuthSecret(String incomingSecret, JsonNode existingOAuth, boolean mayPreserve) {
        String value = incomingSecret == null ? "" : incomingSecret;
        if ((value.isEmpty() || McpSecretRedactor.MASK.equals(value)) && mayPreserve && existingOAuth != null
            && existingOAuth.isObject() && existingOAuth.path("clientSecret").isTextual()) {
            return existingOAuth.path("clientSecret").asString();
        }
        return value;
    }

    /** 合并 env 或 headers 映射，在允许保留时将空串或掩码还原为既有密钥值。 */
    static Map<String, String> mergeSecrets(Map<String, String> incoming, JsonNode existingSecrets, boolean preserve) {
        Map<String, String> merged = new LinkedHashMap<>();
        incoming.forEach((key, value) -> {
            if ((value.isEmpty() || McpSecretRedactor.MASK.equals(value)) && preserve && existingSecrets != null
                && existingSecrets.isObject() && existingSecrets.path(key).isTextual()) {
                merged.put(key, existingSecrets.path(key).asString());
            } else {
                merged.put(key, value);
            }
        });
        return merged;
    }

    /** 比较来源时取到主机和端口为止，后面的路径和查询参数不参与。 */
    private static String extractOriginPrefix(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = rawUrl.strip();
        int schemeEnd = trimmed.indexOf("://");
        if (schemeEnd <= 0) {
            return null;
        }
        int authorityStart = schemeEnd + 3;
        int end = trimmed.length();
        // 没写路径的地址也可能直接接问号或井号。
        for (int i = authorityStart; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch == '/' || ch == '?' || ch == '#') {
                end = i;
                break;
            }
        }
        return end > authorityStart ? trimmed.substring(0, end) : null;
    }

    private static boolean isRestorableQueryParam(String key, String existingValue) {
        return McpSecretRedactor.isSensitiveQueryParam(key, existingValue) || ENV_VAR_REF.matcher(existingValue).find();
    }

    /** 同一个参数名可以出现多次，用队列保留每次出现的值。 */
    private static Map<String, Deque<String>> parseQueryParams(String query) {
        Map<String, Deque<String>> params = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) {
            return params;
        }
        for (String part : query.split("&", -1)) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                params.computeIfAbsent(part.substring(0, eq), ignored -> new ArrayDeque<>())
                    .addLast(part.substring(eq + 1));
            }
        }
        return params;
    }
}
