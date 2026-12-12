package com.pilot.server.mcp;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.mcp.McpArgsParser;
import com.pilot.core.mcp.McpConfigImports;
import com.pilot.core.mcp.McpException;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.mcp.McpToolInfo;
import com.pilot.core.mcp.McpTrustStore;
import com.pilot.core.session.SessionService;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.EndpointSecurity;
import com.pilot.server.session.lookup.SessionLookup;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * MCP 服务器配置管理（设置 → MCP 页签的后端）。
 *
 * <p>同时提供会话级（{@code /api/sessions/{id}/mcp/servers}）与零会话全局级（{@code /api/mcp/servers}）两套路由，
 * 保证用户在尚未创建会话时也能管理用户级 MCP 服务器；无会话路径以默认工作区计算合并视图与信任键。
 *
 * <p>写入口只操作用户级 {@code mcp.json}；工作区 {@code .mcp.json} 属于仓库内容，
 * 只读展示并标注来源。同名时工作区覆盖用户级（与 McpManager 的合并口径一致），
 * 所以工作区已有同名条目时写用户级不会生效，直接拒绝。
 *
 * <p>POST 只写配置不建立信任：新服务器照旧走首次启动审批——「能配」不等于「能跑」，
 * 信任由审批卡上的「批准并信任」单独落库。粘贴导入只接受 command/args/env/type 白名单，
 * 不允许借导入创建 {@code pilotPermissions} 这类本地授权字段。
 */
@RestController
@RequestMapping("/api")
public class McpConfigController {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Set<String> IMPORT_FIELDS =
        Set.of("command", "args", "env", "type", "url", "headers", "oauth", "disabled");
    private static final Set<String> OAUTH_FIELDS = Set.of("tokenUrl", "clientId", "clientSecret", "scope");
    private static final Set<String> REMOTE_TYPES =
        Set.of("http", "streamable-http", "streamable_http", "streamablehttp");
    /** 与 McpToolsTool.MAX_LISTED 同一展示口径。 */
    private static final int MAX_LISTED_TOOLS = 80;

    private final SessionService sessions;
    private final AgentProperties agentProperties;
    private final ObjectMapper mapper;
    private final ObjectProvider<McpManager> mcpManager;

    public McpConfigController(SessionService sessions, AgentProperties agentProperties, ObjectMapper mapper,
        ObjectProvider<McpManager> mcpManager) {
        this.sessions = sessions;
        this.agentProperties = agentProperties;
        this.mapper = mapper;
        this.mcpManager = mcpManager;
    }

    /** 合并视图：用户级 + 会话工作区，带来源、运行状态、工具数与信任态。 */
    @GetMapping("/sessions/{id}/mcp/servers")
    public List<ServerPayload> servers(@PathVariable String id) {
        return listServers(SessionLookup.workspace(sessions, agentProperties, id));
    }

    /** 全局合并视图（无会话时使用默认工作区）：用户级 + 默认工作区。 */
    @GetMapping("/mcp/servers")
    public List<ServerPayload> globalServers() {
        return listServers(defaultWorkspace());
    }

    /** 添加或覆盖用户级条目。支持本地 stdio（command + args + env）及远程 HTTP / SSE（url + headers）。 */
    @PostMapping("/sessions/{id}/mcp/servers")
    public ServerPayload add(@PathVariable String id, @RequestBody(required = false) AddRequest request) {
        return addServer(SessionLookup.workspace(sessions, agentProperties, id), request);
    }

    /** 无会话全局入口：添加或覆盖用户级条目。 */
    @PostMapping("/mcp/servers")
    public ServerPayload addGlobal(@RequestBody(required = false) AddRequest request) {
        return addServer(defaultWorkspace(), request);
    }

    /** 删除用户级条目；工作区条目提示手工处理，两边都没有则 404。删除后同时撤销信任。 */
    @DeleteMapping("/sessions/{id}/mcp/servers/{name}")
    public void delete(@PathVariable String id, @PathVariable String name) {
        deleteServer(SessionLookup.workspace(sessions, agentProperties, id), name);
    }

    /** 无会话全局入口：删除用户级条目并撤销默认工作区上的信任记录。 */
    @DeleteMapping("/mcp/servers/{name}")
    public void deleteGlobal(@PathVariable String name) {
        deleteServer(defaultWorkspace(), name);
    }

    /**
     * 批量导入（粘贴 JSON）：支持 {"服务器名": {…}} 与 {"mcpServers": {…}} 两种格式。
     *
     * <p>整批原子：任一条目非法、或与工作区同名即全部拒绝；与用户级同名则覆盖。
     * 只接受 stdio/http 字段白名单，导入不会创建 pilotPermissions 等本地授权。
     */
    @PostMapping("/sessions/{id}/mcp/servers/import")
    public ImportResponse importServers(@PathVariable String id, @RequestBody(required = false) ImportRequest request) {
        return importForWorkspace(SessionLookup.workspace(sessions, agentProperties, id), request);
    }

    /** 无会话全局入口：批量导入用户级条目。 */
    @PostMapping("/mcp/servers/import")
    public ImportResponse importGlobalServers(@RequestBody(required = false) ImportRequest request) {
        return importForWorkspace(defaultWorkspace(), request);
    }

    /**
     * 测试连接：先做跨平台命令/地址预检，再真正拉起服务器进程（或连接远端）并读取工具清单。
     * 用户在管理界面点这个按钮即视为主动授权本次启动（与对话内「批准」同语义）；
     * 但不建立信任——信任仍由「信任此服务器」单独落库，模型调用照常按决策矩阵判定。
     *
     * <p>启动失败不是异常而是预期内的结果，用 {@code ok=false} 返回脱敏后的中文诊断原因；npx 首次拉包可能较慢。
     */
    @PostMapping("/sessions/{id}/mcp/servers/{name}/probe")
    public ProbeResponse probe(@PathVariable String id, @PathVariable String name) {
        return probeServer(SessionLookup.workspace(sessions, agentProperties, id), name);
    }

    /** 无会话全局入口：测试连接并返回工具清单。 */
    @PostMapping("/mcp/servers/{name}/probe")
    public ProbeResponse probeGlobal(@PathVariable String name) {
        return probeServer(defaultWorkspace(), name);
    }

    // ————— 核心实现 —————

    private Path defaultWorkspace() {
        String configured = agentProperties == null ? null : agentProperties.workspace();
        if (configured == null || configured.isBlank()) {
            return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        }
        return Path.of(configured).toAbsolutePath().normalize();
    }

    private List<ServerPayload> listServers(Path workspace) {
        McpManager manager = mcpManager.getIfAvailable();
        if (manager == null) {
            return List.of();
        }
        List<ServerPayload> result = new ArrayList<>();
        for (McpServerConfig config : manager.servers(workspace).values()) {
            List<McpToolInfo> known = manager.knownTools(workspace, config.name());
            String source = manager.definedInWorkspaceConfig(workspace, config.name()) ? "workspace" : "user";
            result.add(toPayload(config, source, manager.running(workspace, config.name()),
                manager.failure(workspace, config.name()), known, manager.trustState(workspace, config.name()),
                manager.trustNote(workspace, config.name())));
        }
        return List.copyOf(result);
    }

    private ServerPayload addServer(Path workspace, AddRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        McpManager manager = required();
        String name = Copies.trimmed(request.name());
        Checks.isTrue(NAME.matcher(name).matches(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "名称只能包含字母、数字、点、下划线和连字符，长度 1–64"));
        String rawTransport = Copies.trimmed(request.transport()).toLowerCase(Locale.ROOT);
        Checks.isTrue(rawTransport.isEmpty() || "stdio".equals(rawTransport) || REMOTE_TYPES.contains(rawTransport),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "传输类型 " + request.transport().strip() + " 不支持（仅支持 stdio / http）"));
        String url = Copies.trimmed(request.url());
        String command = Copies.trimmed(request.command());
        boolean remote = REMOTE_TYPES.contains(rawTransport) || (!url.isEmpty() && command.isEmpty());
        Checks.isTrue(!manager.definedInWorkspaceConfig(workspace, name),
            () -> new ResponseStatusException(HttpStatus.CONFLICT,
                "工作区 .mcp.json 里已有同名服务器 " + name + "（会覆盖用户级配置）；请改名或先从工作区配置中移除"));
        boolean preserve = Boolean.TRUE.equals(request.preserveExistingSecrets());
        OAuthPayload validOAuth = validateOAuthRequest(request.oauth(), remote);
        if (remote) {
            validateRemoteUrl(url, "");
            Map<String, String> headers = sanitizeStringMap(request.headers(), "headers");
            String normalizedType = McpServerConfig.TRANSPORT_HTTP;
            updateConfig(manager, root -> {
                ObjectNode servers = serversNode(root);
                JsonNode existing = servers.path(name);
                ObjectNode entry = existing.isObject() ? ((ObjectNode)existing).deepCopy() : mapper.createObjectNode();
                String existingUrl = existing.path("url").asString("");
                boolean mayPreserve =
                    preserve && isExistingRemote(existing) && McpSecretRedactor.sameRemoteOrigin(existingUrl, url);
                String effectiveUrl = McpSecretRedactor.restoreUrlSecrets(url, existingUrl, mayPreserve);
                Map<String, String> mergedHeaders = McpSecretRedactor.mergeSecrets(headers,
                    mayPreserve ? existing.path("headers") : mapper.nullNode(), mayPreserve);
                entry.remove("command");
                entry.remove("args");
                entry.remove("env");
                applyRemoteOAuth(entry, existing, request.oauth(), validOAuth, mayPreserve);
                entry.put("type", normalizedType);
                entry.put("url", effectiveUrl);
                if (mergedHeaders.isEmpty()) {
                    entry.remove("headers");
                } else {
                    entry.set("headers", mapper.valueToTree(mergedHeaders));
                }
                servers.set(name, entry);
            });
        } else {
            Checks.isTrue(!command.isEmpty(),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "command 不能为空，例如 npx / node / uvx"));
            Map<String, String> env = sanitizeStringMap(request.env(), "env");
            List<String> args;
            try {
                args = McpArgsParser.parse(request.args());
            } catch (McpException e) {
                // 解析错误直接把带示例的文案给用户
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    McpSecretRedactor.scrubDiagnosticText(e.getMessage()));
            }
            updateConfig(manager, root -> {
                ObjectNode servers = serversNode(root);
                JsonNode existing = servers.path(name);
                // 覆盖时保留 pilotPermissions 等手写字段，只替换这次表单管理的 command/args/env；
                // 旧的 url/headers/oauth/非 stdio type 不能和新命令混在一起
                ObjectNode entry = existing.isObject() ? ((ObjectNode)existing).deepCopy() : mapper.createObjectNode();
                boolean sameCommand = existing.isObject() && !isExistingRemote(existing)
                    && existing.path("command").asString("").equals(command);
                List<String> effectiveArgs =
                    McpSecretRedactor.restoreArgsSecrets(args, existing.path("args"), preserve && sameCommand);
                boolean mayPreserveEnv =
                    preserve && sameCommand && sameStringList(existing.path("args"), effectiveArgs);
                Map<String, String> mergedEnv = McpSecretRedactor.mergeSecrets(env,
                    mayPreserveEnv ? existing.path("env") : mapper.nullNode(), mayPreserveEnv);
                entry.remove("url");
                entry.remove("headers");
                entry.remove("oauth");
                if (!entry.path("type").isMissingNode() && !"stdio".equals(entry.path("type").asString())) {
                    entry.remove("type");
                }
                entry.put("command", command);
                if (effectiveArgs.isEmpty()) {
                    entry.remove("args");
                } else {
                    entry.set("args", mapper.valueToTree(effectiveArgs));
                }
                if (mergedEnv.isEmpty()) {
                    entry.remove("env");
                } else {
                    entry.set("env", mapper.valueToTree(mergedEnv));
                }
                servers.set(name, entry);
            });
        }
        McpServerConfig config = Checks.isNotNull(manager.servers(workspace).get(name),
            () -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "写入后读取不到配置，请检查数据目录"));
        return toPayload(config, "user", manager.running(workspace, config.name()), null, List.of(),
            manager.trustState(workspace, config.name()), null);
    }

    private void deleteServer(Path workspace, String name) {
        McpManager manager = required();
        Checks.isTrue(!manager.definedInWorkspaceConfig(workspace, name),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "服务器 " + name + " 定义在工作区 .mcp.json 里，请直接编辑该文件"));
        Checks.isTrue(manager.userConfigReadable(),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "用户级 MCP 配置无法解析，请先修复或备份后重试；本次未删除"));
        updateConfig(manager, root -> {
            JsonNode servers = root.path("mcpServers");
            Checks.isTrue(servers.isObject() && servers.has(name),
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有名为 " + name + " 的 MCP 服务器"));
            ((ObjectNode)servers).remove(name);
        });
        if (manager.trustStore() != null) {
            manager.trustStore().revoke(workspace, name);
        }
    }

    private ImportResponse importForWorkspace(Path workspace, ImportRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        McpManager manager = required();
        Map<String, JsonNode> entries;
        try {
            entries = McpConfigImports.parse(request.config());
        } catch (McpException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                McpSecretRedactor.scrubDiagnosticText(e.getMessage()));
        }
        Map<String, ObjectNode> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> item : entries.entrySet()) {
            String name = item.getKey();
            Checks.isTrue(NAME.matcher(name).matches(), () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "服务器名 " + name + " 不合法：只能包含字母、数字、点、下划线和连字符，长度 1–64"));
            Checks.isTrue(!manager.definedInWorkspaceConfig(workspace, name),
                () -> new ResponseStatusException(HttpStatus.CONFLICT,
                    "工作区 .mcp.json 里已有同名服务器 " + name + "（会覆盖用户级配置）；请改名或先从工作区配置中移除；本次导入未写入任何内容"));
            sanitized.put(name, sanitizeImport(name, item.getValue()));
        }
        List<String> overwritten = new ArrayList<>();
        updateConfig(manager, root -> {
            ObjectNode servers = serversNode(root);
            overwritten.clear();
            for (String name : sanitized.keySet()) {
                if (servers.has(name)) {
                    overwritten.add(name);
                }
            }
            Checks.isTrue(overwritten.isEmpty() || Boolean.TRUE.equals(request.confirmOverwrite()),
                () -> new ResponseStatusException(HttpStatus.CONFLICT,
                    "导入会覆盖同名用户级配置：" + String.join("、", overwritten) + "；确认后再次导入；本次未写入"));
            sanitized.forEach(servers::set);
        });
        return new ImportResponse(List.copyOf(entries.keySet()), List.copyOf(overwritten));
    }

    private ProbeResponse probeServer(Path workspace, String name) {
        McpManager manager = required();
        McpServerConfig config = Checks.isNotNull(manager.servers(workspace).get(name),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有名为 " + name + " 的 MCP 服务器"));
        String preflightError = McpConnectivityDiagnostics.preflight(config, workspace);
        if (preflightError != null) {
            return new ProbeResponse(false, preflightError, false, List.of());
        }
        try {
            List<McpToolInfo> tools = manager.tools(workspace, name);
            return new ProbeResponse(true, "", manager.running(workspace, name),
                tools.stream().limit(MAX_LISTED_TOOLS).map(ProbeTool::of).toList());
        } catch (RuntimeException e) {
            return new ProbeResponse(false, McpConnectivityDiagnostics.humanizeError(e.getMessage(), e, config), false,
                List.of());
        }
    }

    // ————— 内部 —————

    private static void updateConfig(McpManager manager, Consumer<ObjectNode> mutation) {
        try {
            manager.updateUserConfig(root -> {
                mutation.accept(root);
                return null;
            });
        } catch (McpException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                McpSecretRedactor.scrubDiagnosticText(e.getMessage()));
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "写入用户级配置失败：" + McpSecretRedactor.scrubDiagnosticText(e.getMessage()));
        }
    }

    private static Map<String, String> sanitizeStringMap(Map<String, String> raw, String fieldName) {
        Checks.isTrue(raw == null || !raw.values().stream().anyMatch(Objects::isNull),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, fieldName + " 的值不能为 null"));
        Map<String, String> clean = new LinkedHashMap<>();
        if (raw != null) {
            raw.forEach((key, value) -> {
                if (key != null && !key.isBlank() && value != null) {
                    String trimmedKey = key.strip();
                    validateMapEntry(fieldName, trimmedKey, value);
                    clean.put(trimmedKey, value);
                }
            });
        }
        return clean;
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

    private static void validateRemoteUrl(String url, String prefix) {
        String urlError = McpServerConfig.validateRemoteUrl(url);
        Checks.isTrue(urlError == null, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
            McpSecretRedactor.scrubDiagnosticText(prefix + urlError, url)));
        Checks.isTrue(!EndpointSecurity.isCloudMetadataUrl(url),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, prefix + "远程 MCP 地址不能指向云元数据地址"));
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

    /** 导入白名单：接受 stdio（command/args/env）与远程 HTTP（url/headers/oauth/type）及 disabled，拒绝本地授权字段与未知字段。 */
    private ObjectNode sanitizeImport(String name, JsonNode entry) {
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
        JsonNode typeNode = entry.path("type");
        String type = "";
        if (!typeNode.isMissingNode()) {
            Checks.isTrue(typeNode.isTextual(),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 的 type 必须是字符串"));
            type = typeNode.asString("").strip().toLowerCase(Locale.ROOT);
            Checks.isTrue("stdio".equals(type) || REMOTE_TYPES.contains(type),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "服务器 " + name + " 的传输类型 " + typeNode.asString() + " 不支持（仅支持 stdio / http）"));
        }
        JsonNode urlNode = entry.path("url");
        JsonNode commandNode = entry.path("command");
        boolean remote = REMOTE_TYPES.contains(type)
            || (!urlNode.isMissingNode() && (commandNode.isMissingNode() || commandNode.asString("").isBlank()));
        if (remote) {
            return sanitizeRemoteImport(name, entry, commandNode, urlNode, disabled);
        }
        JsonNode oauthNode = entry.path("oauth");
        Checks.isTrue(oauthNode.isMissingNode() || oauthNode.isNull(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 是 stdio 类型，不支持 oauth 配置"));
        Checks.isTrue(commandNode.isTextual() && !commandNode.asString("").strip().isEmpty(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "服务器 " + name + " 缺少 command 或 url；示例：{\"" + name + "\": {\"command\": \"npx\", \"args\": []}}"));
        ObjectNode clean = mapper.createObjectNode();
        clean.put("command", commandNode.asString().strip());
        JsonNode args = entry.path("args");
        if (!args.isMissingNode()) {
            Checks.isTrue(args.isArray(),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 的 args 必须是字符串数组"));
            for (JsonNode arg : args) {
                Checks.isTrue(arg.isTextual(),
                    () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "服务器 " + name + " 的 args 必须是字符串数组"));
            }
            clean.set("args", args.deepCopy());
        }
        JsonNode env = entry.path("env");
        if (!env.isMissingNode()) {
            validateJsonStringMap(name, "env", env);
            clean.set("env", env.deepCopy());
        }
        if ("stdio".equals(type)) {
            clean.put("type", "stdio");
        }
        if (disabled != null) {
            clean.put("disabled", disabled);
        }
        return clean;
    }

    private ObjectNode sanitizeRemoteImport(String name, JsonNode entry, JsonNode commandNode, JsonNode urlNode,
        Boolean disabled) {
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
            clean.set("oauth", sanitizeImportOAuth(name, oauth));
        }
        if (disabled != null) {
            clean.put("disabled", disabled);
        }
        return clean;
    }

    private ObjectNode sanitizeImportOAuth(String name, JsonNode oauthNode) {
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
        return buildOAuthNode(tokenUrl, clientId, clientSecret, scope);
    }

    private OAuthPayload validateOAuthRequest(OAuthPayload oauth, boolean remote) {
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

    private static boolean hasOAuthInput(OAuthPayload oauth) {
        if (oauth == null) {
            return false;
        }
        return !Copies.trimmed(oauth.tokenUrl()).isEmpty() || !Copies.trimmed(oauth.clientId()).isEmpty()
            || !Copies.text(oauth.clientSecret()).isEmpty() || !Copies.trimmed(oauth.scope()).isEmpty();
    }

    private void applyRemoteOAuth(ObjectNode entry, JsonNode existing, OAuthPayload rawRequest, OAuthPayload validOAuth,
        boolean mayPreserve) {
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
            && McpSecretRedactor.sameRemoteOrigin(existingTokenUrl, validOAuth.tokenUrl());
        String effectiveTokenUrl =
            McpSecretRedactor.restoreUrlSecrets(validOAuth.tokenUrl(), existingTokenUrl, mayPreserveOAuth);
        String effectiveSecret =
            McpSecretRedactor.restoreOAuthSecret(validOAuth.clientSecret(), existingOAuth, mayPreserveOAuth);
        entry.set("oauth",
            buildOAuthNode(effectiveTokenUrl, validOAuth.clientId(), effectiveSecret, validOAuth.scope()));
    }

    private ObjectNode buildOAuthNode(String tokenUrl, String clientId, String clientSecret, String scope) {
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

    private static boolean isExistingRemote(JsonNode existing) {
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

    private static boolean sameStringList(JsonNode node, List<String> expected) {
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

    private ObjectNode serversNode(ObjectNode root) {
        JsonNode existing = root.path("mcpServers");
        if (existing.isObject()) {
            return (ObjectNode)existing;
        }
        ObjectNode servers = mapper.createObjectNode();
        root.set("mcpServers", servers);
        return servers;
    }

    private McpManager required() {
        return Checks.isNotNull(mcpManager.getIfAvailable(),
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MCP 未启用"));
    }

    private static ServerPayload toPayload(McpServerConfig config, String source, boolean running, String failure,
        List<McpToolInfo> known, String trustState, String trustNote) {
        String safeCommandOnly = McpSecretRedactor.scrubCommand(config.command());
        List<String> safeArgs = McpSecretRedactor.scrubArgs(config.args());
        String safeUrl = McpSecretRedactor.scrubUrl(Copies.text(config.url()));
        String safeDisplay = McpSecretRedactor.displayCommand(config, safeCommandOnly, safeArgs, safeUrl);
        String safeFailure = McpConnectivityDiagnostics.humanizeOptionalFailure(failure, config);
        String safeUnsupported =
            config.unsupported() == null ? null : McpSecretRedactor.scrubDiagnosticText(config.unsupported(), config);
        String safeTrustNote = trustNote == null ? null : McpSecretRedactor.scrubDiagnosticText(trustNote);
        OAuthPayload safeOAuth = redactOAuth(config.oauth());
        return new ServerPayload(config.name(), source, safeDisplay, safeCommandOnly, config.usable(), running,
            safeFailure, safeUnsupported, known.size(),
            known.stream().map(McpToolInfo::name).limit(MAX_LISTED_TOOLS).toList(), trustState, safeTrustNote,
            McpTrustStore.hash(config), config.transport(), safeArgs, safeUrl, List.copyOf(config.env().keySet()),
            List.copyOf(config.headers().keySet()), safeOAuth);
    }

    private static OAuthPayload redactOAuth(McpServerConfig.OAuthConfig oauth) {
        if (oauth == null) {
            return null;
        }
        String safeTokenUrl = McpSecretRedactor.scrubUrl(oauth.tokenUrl());
        boolean hasSecret = !oauth.clientSecret().isEmpty();
        return new OAuthPayload(safeTokenUrl, oauth.clientId(),
            McpSecretRedactor.scrubOAuthSecret(oauth.clientSecret()), oauth.scope(), hasSecret);
    }

    public record OAuthPayload(String tokenUrl, String clientId, String clientSecret, String scope,
        boolean hasClientSecret) {
        public OAuthPayload(String tokenUrl, String clientId, String clientSecret, String scope) {
            this(tokenUrl, clientId, clientSecret, scope, clientSecret != null && !clientSecret.isEmpty());
        }
    }

    public record AddRequest(String name, String command, String args, Map<String, String> env, String transport,
        String url, Map<String, String> headers, Boolean preserveExistingSecrets, OAuthPayload oauth) {
        public AddRequest(String name, String command, String args, Map<String, String> env) {
            this(name, command, args, env, null, null, null, null, null);
        }

        public AddRequest(String name, String command, String args, Map<String, String> env, String transport,
            String url, Map<String, String> headers) {
            this(name, command, args, env, transport, url, headers, null, null);
        }
    }

    /** 粘贴导入：config 是原始 JSON 文本（两种格式见 McpConfigImports）。 */
    public record ImportRequest(String config, Boolean confirmOverwrite) {
        public ImportRequest(String config) {
            this(config, null);
        }
    }

    /** @param imported    本次写入的服务器名（含覆盖）
     *  @param overwritten 其中覆盖了既有用户级条目的名字 */
    public record ImportResponse(List<String> imported, List<String> overwritten) {
    }

    /**
     * @param source     生效来源：workspace（工作区同名会覆盖用户级）或 user
     * @param trustState UNTRUSTED / TRUSTED_UNPINNED / TRUSTED / STALE
     * @param configHash 当前配置哈希；设置页「信任」按钮原样带回
     * @param envKeys    仅暴露环境变量名（不暴露值），用于界面编辑回填
     * @param headerKeys 仅暴露请求头名（不暴露值），用于界面编辑回填
     */
    public record ServerPayload(String name, String source, String command, String commandOnly, boolean usable,
        boolean running, String failure, String unsupported, int toolCount, List<String> tools, String trustState,
        String trustNote, String configHash, String transport, List<String> args, String url, List<String> envKeys,
        List<String> headerKeys, OAuthPayload oauth) {
        public ServerPayload(String name, String source, String command, String commandOnly, boolean usable,
            boolean running, String failure, String unsupported, int toolCount, List<String> tools, String trustState,
            String trustNote, String configHash) {
            this(name, source, command, commandOnly, usable, running, failure, unsupported, toolCount, tools,
                trustState, trustNote, configHash, McpServerConfig.TRANSPORT_STDIO, List.of(), "", List.of(), List.of(),
                null);
        }

        public ServerPayload(String name, String source, String command, String commandOnly, boolean usable,
            boolean running, String failure, String unsupported, int toolCount, List<String> tools, String trustState,
            String trustNote, String configHash, String transport, List<String> args, String url, List<String> envKeys,
            List<String> headerKeys) {
            this(name, source, command, commandOnly, usable, running, failure, unsupported, toolCount, tools,
                trustState, trustNote, configHash, transport, args, url, envKeys, headerKeys, null);
        }
    }

    /** 测试结果：ok=false 时 error 说明原因；tools 为启动后读到的工具清单（前 80 个）。 */
    public record ProbeResponse(boolean ok, String error, boolean running, List<ProbeTool> tools) {
    }

    /** 工具条目：名称 + 一行描述 + 是否声明只读。 */
    public record ProbeTool(String name, String description, boolean readOnly) {
        static ProbeTool of(McpToolInfo info) {
            return new ProbeTool(info.name(), Texts.oneLine(SecretScrubber.scrub(info.description()), 120),
                info.readOnlyHint());
        }
    }
}
