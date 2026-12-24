package com.pilot.core.mcp;

import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * MCP 服务器配置加载与解析协作者：负责读取工作区/用户级/插件附加配置、展开环境变量占位符与解析静态权限策略
 */
class McpServerConfigLoader {

    private final ObjectMapper mapper; // JSON 节点工厂
    private final Path userConfig; // 用户级配置文件路径（可为 null）
    private final Function<String, String> envLookup; // 环境变量查找器

    McpServerConfigLoader(ObjectMapper mapper, Path userConfig, Function<String, String> envLookup) {
        this.mapper = mapper;
        this.userConfig = userConfig;
        this.envLookup = envLookup;
    }

    Map<String, McpServerConfig> mergedServers(Path workspace, McpManager.ExtraConfigProvider extraConfigProvider) {
        Map<String, McpServerConfig> merged = new TreeMap<>(loadExtraConfigs(workspace, extraConfigProvider));
        if (userConfig != null) {
            merged.putAll(load(userConfig));
        }
        merged.putAll(loadWorkspace(workspace));
        return merged;
    }

    Map<String, McpServerConfig> loadWorkspace(Path workspace) {
        return load(workspace.resolve(".mcp.json"));
    }

    Map<String, McpServerConfig> loadUser() {
        return userConfig == null ? Map.of() : load(userConfig);
    }

    /**
     * 按「工作区优先 -> 用户级 -> 插件附加」解析生效配置，配置文件语法损坏时按 fail-closed 拦截
     */
    McpServerConfig resolveEffectiveConfig(Path workspace, String server,
            McpManager.ExtraConfigProvider extraConfigProvider) {
        Map<String, McpServerConfig> userConfigs = loadUser();
        Map<String, McpServerConfig> workspaceConfigs = loadWorkspace(workspace);
        if (hasParseFailure(workspaceConfigs)) {
            // 工作区配置可覆盖或禁用用户级同名条目，损坏时必须对全部条目 fail-closed
            return new McpServerConfig(server, null, List.of(), Map.of(), "配置文件无法解析，请先修复后再发现工具");
        }
        if (workspaceConfigs.containsKey(server)) {
            return workspaceConfigs.get(server);
        }
        if (hasParseFailure(userConfigs)) {
            return new McpServerConfig(server, null, List.of(), Map.of(), "用户级配置文件无法解析，请先修复后再发现工具");
        }
        if (userConfigs.containsKey(server)) {
            return userConfigs.get(server);
        }
        return loadExtraConfigs(workspace, extraConfigProvider).get(server);
    }

    JsonNode readUserConfig() {
        if (userConfig == null || !Files.isRegularFile(userConfig)) {
            return mapper.createObjectNode();
        }
        try {
            JsonNode root = McpJson.readConfig(userConfig);
            return root.isObject() ? root : mapper.createObjectNode();
        } catch (IOException | RuntimeException e) {
            return mapper.createObjectNode();
        }
    }

    boolean userConfigReadable() {
        if (userConfig == null || !Files.isRegularFile(userConfig)) {
            return true;
        }
        try {
            return McpJson.readConfig(userConfig).isObject();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * 读取用户级配置里与当前运行配置及工作区精确绑定的 {@code pilotPermissions} 策略
     */
    McpPermissionPolicy resolvePermissionPolicy(String server, McpManager.Selection selected) {
        if (userConfig == null) {
            return McpPermissionPolicy.UNTRUSTED;
        }
        try {
            JsonNode root = McpJson.readConfig(userConfig);
            McpServerConfig trusted = parseServers(root).get(server);
            if (!Objects.equals(trusted, selected.config())) {
                return McpPermissionPolicy.UNTRUSTED;
            }
            JsonNode policy = root.path("mcpServers").path(server).path("pilotPermissions");
            return matchesWorkspaceScope(policy.path("workspaces"), selected.workspace())
                    ? McpPermissionPolicy.from(policy) : McpPermissionPolicy.UNTRUSTED;
        } catch (IOException | RuntimeException e) {
            return McpPermissionPolicy.UNTRUSTED;
        }
    }

    private static boolean matchesWorkspaceScope(JsonNode workspacesNode, Path targetWorkspace) {
        if (!workspacesNode.isArray()) return false;
        boolean scoped = false;
        for (JsonNode item : workspacesNode) {
            if (!item.isString()) continue;
            Path allowed = Path.of(item.asString());
            scoped |= allowed.isAbsolute() && McpClient.canonicalWorkspace(allowed).equals(targetWorkspace);
        }
        return scoped;
    }

    Map<String, McpServerConfig> load(Path file) {
        Map<String, McpServerConfig> result = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) {
            return result;
        }
        JsonNode root;
        try {
            root = McpJson.readConfig(file);
            Checks.isTrue(
                    root != null && root.isObject() && (!root.has("mcpServers") || root.path("mcpServers").isObject()),
                    () -> new McpException("根对象或 mcpServers 结构无效"));
        } catch (IOException | RuntimeException e) {
            result.put("(" + file.getFileName() + ")", new McpServerConfig("(" + file.getFileName() + ")", null,
                    List.of(), Map.of(), "配置文件无法解析：" + e.getMessage()));
            return result;
        }
        return parseServers(root);
    }

    private Map<String, McpServerConfig> loadExtraConfigs(Path workspace,
            McpManager.ExtraConfigProvider extraConfigProvider) {
        List<Path> files = extraConfigProvider.configFiles(workspace);
        if (files == null || files.isEmpty()) {
            return Map.of();
        }
        Map<String, McpServerConfig> extra = new LinkedHashMap<>();
        for (Path file : files) {
            if (file != null) {
                extra.putAll(load(file));
            }
        }
        return extra;
    }

    private Map<String, McpServerConfig> parseServers(JsonNode root) {
        Map<String, McpServerConfig> result = new LinkedHashMap<>();
        JsonNode servers = root.path("mcpServers");
        for (String name : servers.propertyNames()) {
            result.put(name, parseServerEntry(name, servers.path(name)));
        }
        return result;
    }

    private McpServerConfig parseServerEntry(String name, JsonNode node) {
        if (node.path("disabled").asBoolean(false)) {
            return new McpServerConfig(name, null, List.of(), Map.of(), "已禁用");
        }
        String command = McpEnvExpander.expand(node.path("command").asString("").strip(), envLookup).strip();
        String url = McpEnvExpander.expand(node.path("url").asString("").strip(), envLookup).strip();
        String type = node.path("type").asString("").strip();
        if (!url.isEmpty() && command.isEmpty()) {
            return parseRemoteServer(name, node, url, type);
        }
        if (command.isEmpty()) {
            return new McpServerConfig(name, null, List.of(), Map.of(), "缺少 command 或 url");
        }
        return parseStdioServer(name, node, command);
    }

    private McpServerConfig parseRemoteServer(String name, JsonNode node, String url, String type) {
        String lowerType = type.toLowerCase(Locale.ROOT);
        if (!lowerType.isEmpty() && !"http".equals(lowerType) && !"streamable-http".equals(lowerType)
                && !"streamable_http".equals(lowerType) && !"streamablehttp".equals(lowerType)) {
            return McpServerConfig.remote(name, McpServerConfig.TRANSPORT_HTTP, url, Map.of(),
                    "不支持的传输类型：" + type + "（支持 stdio / http）");
        }
        String urlError = McpServerConfig.validateRemoteUrl(url);
        Map<String, String> headers = new LinkedHashMap<>();
        JsonNode headersNode = node.path("headers");
        if (headersNode.isObject()) {
            for (String key : headersNode.propertyNames()) {
                headers.put(key, McpEnvExpander.expand(headersNode.path(key).asString(""), envLookup));
            }
        }
        McpServerConfig.OAuthConfig oauth = parseOAuth(node.path("oauth"));
        String effectiveError = urlError != null ? urlError : validateOAuthTokenUrl(oauth);
        return McpServerConfig.remote(name, McpServerConfig.TRANSPORT_HTTP, url, headers, effectiveError, oauth);
    }

    private static String validateOAuthTokenUrl(McpServerConfig.OAuthConfig oauth) {
        if (oauth == null || !oauth.configured()) return null;
        String oauthErr = McpServerConfig.validateRemoteUrl(oauth.tokenUrl());
        return oauthErr == null ? null : "OAuth tokenUrl 无效：" + oauthErr;
    }

    private McpServerConfig parseStdioServer(String name, JsonNode node, String command) {
        List<String> args = new ArrayList<>();
        for (JsonNode arg : node.path("args")) {
            args.add(McpEnvExpander.expand(arg.asString(""), envLookup));
        }
        Map<String, String> env = new LinkedHashMap<>();
        JsonNode envNode = node.path("env");
        for (String key : envNode.propertyNames()) {
            env.put(key, McpEnvExpander.expand(envNode.path(key).asString(""), envLookup));
        }
        return new McpServerConfig(name, command, args, env, null);
    }

    private McpServerConfig.OAuthConfig parseOAuth(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String tokenUrl = McpEnvExpander.expand(node.path("tokenUrl").asString("").strip(), envLookup).strip();
        String clientId = McpEnvExpander.expand(node.path("clientId").asString("").strip(), envLookup).strip();
        String clientSecret = McpEnvExpander.expand(node.path("clientSecret").asString(""), envLookup);
        String scope = McpEnvExpander.expand(node.path("scope").asString("").strip(), envLookup).strip();
        if (tokenUrl.isEmpty() && clientId.isEmpty()) {
            return null;
        }
        return new McpServerConfig.OAuthConfig(tokenUrl, clientId, clientSecret, scope);
    }

    private static boolean hasParseFailure(Map<String, McpServerConfig> configs) {
        return configs.values().stream()
                .anyMatch(value -> value.unsupported() != null && value.unsupported().startsWith("配置文件无法解析"));
    }
}
