package com.pilot.server.mcp;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.mcp.McpArgsParser;
import com.pilot.core.mcp.McpConfigImports;
import com.pilot.core.mcp.McpException;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.mcp.McpToolInfo;
import com.pilot.core.mcp.McpTrustStore;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.mcp.McpConfigController.AddRequest;
import com.pilot.server.mcp.McpConfigController.ImportRequest;
import com.pilot.server.mcp.McpConfigController.ImportResponse;
import com.pilot.server.mcp.McpConfigController.OAuthPayload;
import com.pilot.server.mcp.McpConfigController.ProbeResponse;
import com.pilot.server.mcp.McpConfigController.ProbeTool;
import com.pilot.server.mcp.McpConfigController.ServerPayload;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * MCP 用户级配置管理协作者：负责合并列表、新增/编辑、删除、批量导入、探活与载荷脱敏映射。
 * 写入口仅修改用户级 {@code mcp.json}，不自动写入信任记录，且拒绝覆写工作区 {@code .mcp.json} 同名条目。
 */
@Slf4j
class McpConfigOperations {

    private static final int MAX_LISTED_TOOLS = 80; // 与 McpToolsTool.MAX_LISTED 保持一致的展示工具上限

    private final ObjectMapper mapper; // JSON 读写与节点构造器
    private final ObjectProvider<McpManager> mcpManager; // MCP 管理器提供者

    McpConfigOperations(ObjectMapper mapper, ObjectProvider<McpManager> mcpManager) {
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.mcpManager = Checks.isNotNull(mcpManager, "mcpManager 不能为空");
    }

    /** 解析无会话全局入口使用的默认工作区目录；未配置时安全回落至当前进程目录。 */
    static Path defaultWorkspace(AgentProperties agentProperties) {
        String configured = agentProperties == null ? null : agentProperties.workspace();
        if (configured == null || configured.isBlank()) {
            return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        }
        return Path.of(configured).toAbsolutePath().normalize();
    }

    /** 读取指定工作区与用户级配置合并后的脱敏服务器视图。 */
    List<ServerPayload> listServers(Path workspace) {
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

    /** 新增或覆盖用户级 MCP 服务器条目（支持 stdio 与远程 HTTP/OAuth）。 */
    ServerPayload addServer(Path workspace, AddRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        McpManager manager = requiredManager();
        String name = Copies.trimmed(request.name());
        Checks.isTrue(McpConfigValidator.isValidName(name),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "名称只能包含字母、数字、点、下划线和连字符，长度 1–64"));

        String rawTransport = Copies.trimmed(request.transport()).toLowerCase(Locale.ROOT);
        Checks.isTrue(McpConfigValidator.isSupportedTransport(rawTransport),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "传输类型 " + request.transport().strip() + " 不支持（仅支持 stdio / http）"));

        String url = Copies.trimmed(request.url());
        String command = Copies.trimmed(request.command());
        boolean remote = McpConfigValidator.isRemoteType(rawTransport) || (!url.isEmpty() && command.isEmpty());
        Checks.isTrue(!manager.definedInWorkspaceConfig(workspace, name),
            () -> new ResponseStatusException(HttpStatus.CONFLICT,
                "工作区 .mcp.json 里已有同名服务器 " + name + "（会覆盖用户级配置）；请改名或先从工作区配置中移除"));

        boolean preserve = Boolean.TRUE.equals(request.preserveExistingSecrets());
        OAuthPayload validOAuth = McpConfigValidator.validateOAuthRequest(request.oauth(), remote);
        if (remote) {
            saveRemoteServer(manager, name, url, request, validOAuth, preserve);
        } else {
            saveStdioServer(manager, name, command, request, preserve);
        }

        McpServerConfig config = Checks.isNotNull(manager.servers(workspace).get(name),
            () -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "写入后读取不到配置，请检查数据目录"));
        log.debug("已写入用户级 MCP 服务器配置：name={}, transport={}", name, config.transport());
        return toPayload(config, "user", manager.running(workspace, config.name()), null, List.of(),
            manager.trustState(workspace, config.name()), null);
    }

    /** 删除用户级 MCP 服务器条目并撤销对应工作区的信任记录。 */
    void deleteServer(Path workspace, String name) {
        McpManager manager = requiredManager();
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
        log.debug("已删除用户级 MCP 服务器并撤销信任：name={}", name);
    }

    /** 原子校验并批量导入用户级 MCP 配置条目。 */
    ImportResponse importForWorkspace(Path workspace, ImportRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        McpManager manager = requiredManager();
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
            Checks.isTrue(McpConfigValidator.isValidName(name),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "服务器名 " + name + " 不合法：只能包含字母、数字、点、下划线和连字符，长度 1–64"));
            Checks.isTrue(!manager.definedInWorkspaceConfig(workspace, name),
                () -> new ResponseStatusException(HttpStatus.CONFLICT,
                    "工作区 .mcp.json 里已有同名服务器 " + name + "（会覆盖用户级配置）；请改名或先从工作区配置中移除；本次导入未写入任何内容"));
            sanitized.put(name, McpConfigValidator.sanitizeImport(mapper, name, item.getValue()));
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
        log.debug("已批量导入用户级 MCP 配置：count={}, overwritten={}", entries.size(), overwritten.size());
        return new ImportResponse(List.copyOf(entries.keySet()), List.copyOf(overwritten));
    }

    /** 预检并探测指定 MCP 服务器连通性，返回脱敏中文诊断与工具清单。 */
    ProbeResponse probeServer(Path workspace, String name) {
        McpManager manager = requiredManager();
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
            log.debug("探测 MCP 服务器失败：name={}, reason={}", name,
                McpSecretRedactor.scrubDiagnosticText(e.getMessage(), config));
            return new ProbeResponse(false, McpConnectivityDiagnostics.humanizeError(e.getMessage(), e, config), false,
                List.of());
        }
    }

    private void saveRemoteServer(McpManager manager, String name, String url, AddRequest request,
        OAuthPayload validOAuth, boolean preserve) {
        McpConfigValidator.validateRemoteUrl(url, "");
        Map<String, String> headers = McpConfigValidator.sanitizeStringMap(request.headers(), "headers");
        updateConfig(manager, root -> {
            ObjectNode servers = serversNode(root);
            JsonNode existing = servers.path(name);
            ObjectNode entry = existing.isObject() ? ((ObjectNode)existing).deepCopy() : mapper.createObjectNode();
            String existingUrl = existing.path("url").asString("");
            boolean mayPreserve = preserve && McpConfigValidator.isExistingRemote(existing)
                && McpSecretRestorer.sameRemoteOrigin(existingUrl, url);
            String effectiveUrl = McpSecretRestorer.restoreUrlSecrets(url, existingUrl, mayPreserve);
            Map<String, String> mergedHeaders = McpSecretRestorer.mergeSecrets(headers,
                mayPreserve ? existing.path("headers") : mapper.nullNode(), mayPreserve);

            entry.remove("command");
            entry.remove("args");
            entry.remove("env");
            McpConfigValidator.applyRemoteOAuth(mapper, entry, existing, request.oauth(), validOAuth, mayPreserve);
            entry.put("type", McpServerConfig.TRANSPORT_HTTP);
            entry.put("url", effectiveUrl);
            if (mergedHeaders.isEmpty()) {
                entry.remove("headers");
            } else {
                entry.set("headers", mapper.valueToTree(mergedHeaders));
            }
            servers.set(name, entry);
        });
    }

    private void saveStdioServer(McpManager manager, String name, String command, AddRequest request,
        boolean preserve) {
        Checks.isTrue(!command.isEmpty(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "command 不能为空，例如 npx / node / uvx"));
        Map<String, String> env = McpConfigValidator.sanitizeStringMap(request.env(), "env");
        List<String> args;
        try {
            args = McpArgsParser.parse(request.args());
        } catch (McpException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                McpSecretRedactor.scrubDiagnosticText(e.getMessage()));
        }

        updateConfig(manager, root -> {
            ObjectNode servers = serversNode(root);
            JsonNode existing = servers.path(name);
            // 覆盖时保留 pilotPermissions 等手写字段，仅替换表单管理的 command/args/env，并清理远程遗留字段
            ObjectNode entry = existing.isObject() ? ((ObjectNode)existing).deepCopy() : mapper.createObjectNode();
            boolean sameCommand = existing.isObject() && !McpConfigValidator.isExistingRemote(existing)
                && existing.path("command").asString("").equals(command);
            List<String> effectiveArgs =
                McpSecretRestorer.restoreArgsSecrets(args, existing.path("args"), preserve && sameCommand);
            boolean mayPreserveEnv =
                preserve && sameCommand && McpConfigValidator.sameStringList(existing.path("args"), effectiveArgs);
            Map<String, String> mergedEnv = McpSecretRestorer.mergeSecrets(env,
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

    private void updateConfig(McpManager manager, Consumer<ObjectNode> mutation) {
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

    private ObjectNode serversNode(ObjectNode root) {
        JsonNode existing = root.path("mcpServers");
        if (existing.isObject()) {
            return (ObjectNode)existing;
        }
        ObjectNode servers = mapper.createObjectNode();
        root.set("mcpServers", servers);
        return servers;
    }

    private McpManager requiredManager() {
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
}
