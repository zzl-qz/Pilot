package com.pilot.server.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.mcp.McpServerConfig;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.config.EndpointSecurity;
import com.pilot.server.mcp.McpConfigController.OAuthPayload;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * MCP 服务器配置校验与批量导入白名单清洗工具。
 * 统一约束名称、传输类型、远程 URL/SSRF、环境变量/请求头键名控制字符及 OAuth 字段，
 * 拒绝导入 {@code pilotPermissions} 等本地授权字段或未知字段。
 */
final class McpConfigValidator {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}"); // 合法服务器名称模式
    private static final Set<String> IMPORT_FIELDS =
        Set.of("command", "args", "env", "type", "url", "headers", "oauth", "disabled"); // 批量导入允许的字段白名单
    private static final Set<String> OAUTH_FIELDS = Set.of("tokenUrl", "clientId", "clientSecret", "scope"); // OAuth 允许的字段白名单
    private static final Set<String> REMOTE_TYPES =
        Set.of("http", "streamable-http", "streamable_http", "streamablehttp"); // 远程 HTTP 传输别名集合

    private McpConfigValidator() {
    }

    static boolean isValidName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    static boolean isRemoteType(String normalizedTransport) {
        return REMOTE_TYPES.contains(normalizedTransport);
    }

    static boolean isSupportedTransport(String normalizedTransport) {
        return normalizedTransport.isEmpty() || "stdio".equals(normalizedTransport)
            || REMOTE_TYPES.contains(normalizedTransport);
    }

    static Map<String, String> sanitizeStringMap(Map<String, String> raw, String fieldName) {
        Checks.isTrue(raw == null || raw.values().stream().noneMatch(value -> value == null),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, fieldName + " 的值不能为 null"));
        Map<String, String> clean = new LinkedHashMap<>();
        if (raw == null) return clean;
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || key.isBlank() || value == null) continue;
            String trimmedKey = key.strip();
            validateMapEntry(fieldName, trimmedKey, value);
            clean.put(trimmedKey, value);
        }
        return clean;
    }

    static void validateRemoteUrl(String url, String prefix) {
        String urlError = McpServerConfig.validateRemoteUrl(url);
        Checks.isTrue(urlError == null, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
            McpSecretRedactor.scrubDiagnosticText(prefix + urlError, url)));
        Checks.isTrue(!EndpointSecurity.isCloudMetadataUrl(url),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, prefix + "远程 MCP 地址不能指向云元数据地址"));
    }

    /** 导入白名单：接受 stdio（command/args/env）与远程 HTTP（url/headers/oauth/type）及 disabled。 */
    static ObjectNode sanitizeImport(ObjectMapper mapper, String name, JsonNode entry) {
        for (String field : entry.propertyNames()) {
            Checks.isTrue(IMPORT_FIELDS.contains(field),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 含不允许导入的字段 " + field
                    + "；只支持 command/args/env/url/headers/oauth/type/disabled，pilotPermissions 等本地授权请手动配置"));
        }
        JsonNode disabledNode = entry.path("disabled");
        Boolean disabled = null;
        if (!disabledNode.isMissingNode()) {
            Checks.isTrue(disabledNode.isBoolean(),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 的 disabled 必须是布尔值"));
            disabled = disabledNode.asBoolean();
        }
        String type = parseImportType(name, entry);

        JsonNode urlNode = entry.path("url");
        JsonNode commandNode = entry.path("command");
        boolean remote = REMOTE_TYPES.contains(type)
            || (!urlNode.isMissingNode() && (commandNode.isMissingNode() || commandNode.asString("").isBlank()));
        if (remote) {
            return sanitizeRemoteImport(mapper, name, entry, commandNode, urlNode, disabled);
        }

        JsonNode oauthNode = entry.path("oauth");
        Checks.isTrue(oauthNode.isMissingNode() || oauthNode.isNull(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 是 stdio 类型，不支持 oauth 配置"));
        Checks.isTrue(commandNode.isTextual() && !commandNode.asString("").strip().isEmpty(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "服务器 " + name + " 缺少 command 或 url；示例：{\"" + name + "\": {\"command\": \"npx\", \"args\": []}}"));

        ObjectNode clean = mapper.createObjectNode();
        clean.put("command", commandNode.asString().strip());
        copyValidatedArgs(name, entry, clean);
        JsonNode env = entry.path("env");
        if (!env.isMissingNode()) {
            validateJsonStringMap(name, "env", env);
            clean.set("env", env.deepCopy());
        }
        if ("stdio".equals(type)) clean.put("type", "stdio");
        if (disabled != null) clean.put("disabled", disabled);
        return clean;
    }

    private static String parseImportType(String name, JsonNode entry) {
        JsonNode typeNode = entry.path("type");
        if (typeNode.isMissingNode()) return "";
        Checks.isTrue(typeNode.isTextual(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 的 type 必须是字符串"));
        String type = typeNode.asString("").strip().toLowerCase(Locale.ROOT);
        Checks.isTrue("stdio".equals(type) || REMOTE_TYPES.contains(type),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "服务器 " + name + " 的传输类型 " + typeNode.asString() + " 不支持（仅支持 stdio / http）"));
        return type;
    }

    private static void copyValidatedArgs(String name, JsonNode entry, ObjectNode clean) {
        JsonNode args = entry.path("args");
        if (args.isMissingNode()) return;
        Checks.isTrue(args.isArray(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 的 args 必须是字符串数组"));
        for (JsonNode arg : args) {
            Checks.isTrue(arg.isTextual(),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 的 args 必须是字符串数组"));
        }
        clean.set("args", args.deepCopy());
    }

    static OAuthPayload validateOAuthRequest(OAuthPayload oauth, boolean remote) {
        if (!hasOAuthInput(oauth)) {
            return null;
        }
        Checks.isTrue(remote, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅远程 HTTP MCP 服务器支持 oauth 配置"));
        String tokenUrl = Copies.trimmed(oauth.tokenUrl());
        String clientId = Copies.trimmed(oauth.clientId());
        String clientSecret = Copies.text(oauth.clientSecret());
        String scope = Copies.trimmed(oauth.scope());
        Checks.isTrue(!tokenUrl.isEmpty() && !clientId.isEmpty(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "OAuth 配置必须同时包含 tokenUrl 与 clientId"));
        validateRemoteUrl(tokenUrl, "OAuth tokenUrl：");
        Checks.isTrue(
            !containsControlChars(clientId) && !containsControlChars(clientSecret) && !containsControlChars(scope),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "OAuth 配置不能包含换行或空字符"));
        return new OAuthPayload(tokenUrl, clientId, clientSecret, scope, !clientSecret.isEmpty());
    }

    static void applyRemoteOAuth(ObjectMapper mapper, ObjectNode entry, JsonNode existing, OAuthPayload rawRequest,
        OAuthPayload validOAuth, boolean mayPreserve) {
        if (rawRequest == null) {
            if (!mayPreserve) {
                entry.remove("oauth");
            }
            return;
        }
        if (validOAuth == null) {
            entry.remove("oauth");
            return;
        }
        JsonNode existingOAuth = existing.path("oauth");
        String existingTokenUrl = existingOAuth.path("tokenUrl").asString("");
        boolean mayPreserveOAuth = mayPreserve && existingOAuth.isObject()
            && McpSecretRestorer.sameRemoteOrigin(existingTokenUrl, validOAuth.tokenUrl());
        String effectiveTokenUrl =
            McpSecretRestorer.restoreUrlSecrets(validOAuth.tokenUrl(), existingTokenUrl, mayPreserveOAuth);
        String effectiveSecret =
            McpSecretRestorer.restoreOAuthSecret(validOAuth.clientSecret(), existingOAuth, mayPreserveOAuth);
        entry.set("oauth",
            buildOAuthNode(mapper, effectiveTokenUrl, validOAuth.clientId(), effectiveSecret, validOAuth.scope()));
    }

    static boolean isExistingRemote(JsonNode existing) {
        if (existing == null || !existing.isObject()) {
            return false;
        }
        String type = existing.path("type").asString("").strip().toLowerCase(Locale.ROOT);
        if (REMOTE_TYPES.contains(type)) {
            return true;
        }
        return type.isEmpty() && !existing.path("url").asString("").isBlank()
            && existing.path("command").asString("").isBlank();
    }

    static boolean sameStringList(JsonNode node, List<String> expected) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return expected.isEmpty();
        }
        if (!node.isArray() || node.size() != expected.size()) {
            return false;
        }
        for (int i = 0; i < expected.size(); i++) {
            if (!node.get(i).isTextual() || !expected.get(i).equals(node.get(i).asString())) {
                return false;
            }
        }
        return true;
    }

    private static ObjectNode sanitizeRemoteImport(ObjectMapper mapper, String name, JsonNode entry,
        JsonNode commandNode, JsonNode urlNode, Boolean disabled) {
        Checks.isTrue(commandNode.isMissingNode(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 不能同时配置 command 与远程 url"));
        Checks.isTrue(urlNode.isTextual() && !urlNode.asString("").isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 缺少远程 url"));
        String url = urlNode.asString().strip();
        validateRemoteUrl(url, "服务器 " + name + "：");

        ObjectNode clean = mapper.createObjectNode();
        clean.put("type", McpServerConfig.TRANSPORT_HTTP);
        clean.put("url", url);
        JsonNode headers = entry.path("headers");
        if (!headers.isMissingNode()) {
            validateJsonStringMap(name, "headers", headers);
            clean.set("headers", headers.deepCopy());
        }
        JsonNode oauth = entry.path("oauth");
        if (!oauth.isMissingNode() && !oauth.isNull()) {
            clean.set("oauth", sanitizeImportOAuth(mapper, name, oauth));
        }
        if (disabled != null) {
            clean.put("disabled", disabled);
        }
        return clean;
    }

    private static ObjectNode sanitizeImportOAuth(ObjectMapper mapper, String name, JsonNode oauthNode) {
        Checks.isTrue(oauthNode.isObject(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 的 oauth 必须是对象"));
        for (String field : oauthNode.propertyNames()) {
            Checks.isTrue(OAUTH_FIELDS.contains(field),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 的 oauth 含不支持字段 " + field));
            JsonNode valueNode = oauthNode.path(field);
            Checks.isTrue(valueNode.isTextual() && !containsControlChars(valueNode.asString()),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "服务器 " + name + " 的 oauth." + field + " 必须是无控制字符的字符串"));
        }
        String tokenUrl = oauthNode.path("tokenUrl").asString("").strip();
        String clientId = oauthNode.path("clientId").asString("").strip();
        String clientSecret = oauthNode.path("clientSecret").asString("");
        String scope = oauthNode.path("scope").asString("").strip();
        Checks.isTrue(!tokenUrl.isEmpty() && !clientId.isEmpty(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "服务器 " + name + " 的 oauth 必须同时包含 tokenUrl 与 clientId"));
        validateRemoteUrl(tokenUrl, "服务器 " + name + " OAuth tokenUrl：");
        return buildOAuthNode(mapper, tokenUrl, clientId, clientSecret, scope);
    }

    private static ObjectNode buildOAuthNode(ObjectMapper mapper, String tokenUrl, String clientId, String clientSecret,
        String scope) {
        ObjectNode node = mapper.createObjectNode();
        node.put("tokenUrl", tokenUrl);
        node.put("clientId", clientId);
        if (clientSecret != null && !clientSecret.isEmpty()) {
            node.put("clientSecret", clientSecret);
        }
        if (scope != null && !scope.isEmpty()) {
            node.put("scope", scope);
        }
        return node;
    }

    private static boolean hasOAuthInput(OAuthPayload oauth) {
        if (oauth == null) {
            return false;
        }
        return !Copies.trimmed(oauth.tokenUrl()).isEmpty() || !Copies.trimmed(oauth.clientId()).isEmpty()
            || !Copies.text(oauth.clientSecret()).isEmpty() || !Copies.trimmed(oauth.scope()).isEmpty();
    }

    private static void validateJsonStringMap(String serverName, String fieldName, JsonNode node) {
        Checks.isTrue(node.isObject(), () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "服务器 " + serverName + " 的 " + fieldName + " 必须是字符串映射"));
        for (String key : node.propertyNames()) {
            JsonNode valueNode = node.path(key);
            Checks.isTrue(valueNode.isTextual(), () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "服务器 " + serverName + " 的 " + fieldName + " 值必须是字符串"));
            validateMapEntry(fieldName, key, valueNode.asString());
        }
    }

    private static void validateMapEntry(String fieldName, String key, String value) {
        if ("headers".equals(fieldName)) {
            Checks.isTrue(!containsControlChars(key) && !containsControlChars(value),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "headers 的键和值不能包含换行或空字符"));
            return;
        }
        if ("env".equals(fieldName)) {
            Checks.isTrue(!containsControlChars(key) && key.indexOf('=') < 0,
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "env 的变量名不能包含 '='、换行或空字符"));
        }
    }

    private static boolean containsControlChars(String value) {
        return value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\0') >= 0;
    }
}
