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
            // 用已知工具和当前运行状态组装列表，不为了打开设置页逐个连接服务器。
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
        // 兼容只填了 URL、没选连接方式的表单。
        boolean remote = McpConfigValidator.isRemoteType(rawTransport) || (!url.isEmpty() && command.isEmpty());
        // 工作区配置优先，碰到重名时直接写用户配置会让人误以为保存没生效。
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

        // 写完再读一次，页面展示实际生效的配置。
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
        // 配置读坏了不能当空文件处理，否则删一个服务器就可能丢掉全部配置。
        Checks.isTrue(manager.userConfigReadable(),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "用户级 MCP 配置无法解析，请先修复或备份后重试；本次未删除"));

        updateConfig(manager, root -> {
            JsonNode servers = root.path("mcpServers");
            Checks.isTrue(servers.isObject() && servers.has(name),
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有名为 " + name + " 的 MCP 服务器"));
            ((ObjectNode)servers).remove(name);
        });
        // 确认删掉后再撤销信任，下次加回同名服务器需要重新批准。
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

        // 先检查整批数据，避免导进一半才发现某个名称不合法。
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
        // 在真正写入时再查一次重名，按这次会被覆盖的列表要求用户确认。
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
        // 先排除本地就能看出的配置问题，免得白等一次连接超时。
        String preflightError = McpConnectivityDiagnostics.preflight(config, workspace);
        if (preflightError != null) {
            return new ProbeResponse(false, preflightError, false, List.of());
        }
        try {
            // 实际请求一次工具列表，页面只展示其中一部分。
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

    /** 更新远程连接时，别把原服务器用的凭据带到另一个地址。 */
    private void saveRemoteServer(McpManager manager, String name, String url, AddRequest request,
        OAuthPayload validOAuth, boolean preserve) {
        McpConfigValidator.validateRemoteUrl(url, "");
        Map<String, String> headers = McpConfigValidator.sanitizeStringMap(request.headers(), "headers");
        updateConfig(manager, root -> {
            ObjectNode servers = serversNode(root);
            JsonNode existing = servers.path(name);
            ObjectNode entry = existing.isObject() ? ((ObjectNode)existing).deepCopy() : mapper.createObjectNode();
            String existingUrl = existing.path("url").asString("");
            // 即便表单要求保留密码，也要确认旧配置是同一来源的远程连接。
            boolean mayPreserve = preserve && McpConfigValidator.isExistingRemote(existing)
                && McpSecretRestorer.sameRemoteOrigin(existingUrl, url);
            String effectiveUrl = McpSecretRestorer.restoreUrlSecrets(url, existingUrl, mayPreserve);
            Map<String, String> mergedHeaders = McpSecretRestorer.mergeSecrets(headers,
                mayPreserve ? existing.path("headers") : mapper.nullNode(), mayPreserve);

            // 从本地启动改成远程访问后，删掉原来传给子进程的参数。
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

    /** 改本地启动配置时，命令和参数都没变才能沿用原来的环境变量密钥。 */
    private void saveStdioServer(McpManager manager, String name, String command, AddRequest request,
        boolean preserve) {
        Checks.isTrue(!command.isEmpty(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "command 不能为空，例如 npx / node / uvx"));
        Map<String, String> env = McpConfigValidator.sanitizeStringMap(request.env(), "env");
        // 参数没解析成功就不要改配置，返回错误前还要遮住可能夹在参数里的密钥。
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
            // 启动命令没换时才还原被遮住的参数，免得把旧密钥交给另一个程序。
            List<String> effectiveArgs =
                McpSecretRestorer.restoreArgsSecrets(args, existing.path("args"), preserve && sameCommand);
            // 同一个启动程序可以靠参数指定不同服务，参数也一致时才能继续用旧环境变量。
            boolean mayPreserveEnv =
                preserve && sameCommand && McpConfigValidator.sameStringList(existing.path("args"), effectiveArgs);
            Map<String, String> mergedEnv = McpSecretRestorer.mergeSecrets(env,
                mayPreserveEnv ? existing.path("env") : mapper.nullNode(), mayPreserveEnv);

            // 从远程服务切到本地启动时，原来的地址、请求头和授权信息都要删掉。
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

    /** 配置不合法和写入失败要分开提示，错误内容都先去掉敏感信息。 */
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

    /** 页面需要显示连接方式和信任状态，但不能拿到真实密钥。 */
    private static ServerPayload toPayload(McpServerConfig config, String source, boolean running, String failure,
        List<McpToolInfo> known, String trustState, String trustNote) {
        String safeCommandOnly = McpSecretRedactor.scrubCommand(config.command());
        List<String> safeArgs = McpSecretRedactor.scrubArgs(config.args());
        String safeUrl = McpSecretRedactor.scrubUrl(Copies.text(config.url()));
        String safeDisplay = McpSecretRedactor.displayCommand(config, safeCommandOnly, safeArgs, safeUrl);
        // 连接错误里也可能原样带回地址和请求参数，不能只遮表单字段。
        String safeFailure = McpConnectivityDiagnostics.humanizeOptionalFailure(failure, config);
        String safeUnsupported =
            config.unsupported() == null ? null : McpSecretRedactor.scrubDiagnosticText(config.unsupported(), config);
        String safeTrustNote = trustNote == null ? null : McpSecretRedactor.scrubDiagnosticText(trustNote);
        OAuthPayload safeOAuth = redactOAuth(config.oauth());

        // 工具名只显示一部分，工具总数仍按完整列表计算。
        return new ServerPayload(config.name(), source, safeDisplay, safeCommandOnly, config.usable(), running,
            safeFailure, safeUnsupported, known.size(),
            known.stream().map(McpToolInfo::name).limit(MAX_LISTED_TOOLS).toList(), trustState, safeTrustNote,
            McpTrustStore.hash(config), config.transport(), safeArgs, safeUrl, List.copyOf(config.env().keySet()),
            List.copyOf(config.headers().keySet()), safeOAuth);
    }

    /** 让表单知道已经填过密钥，编辑其他字段时不用再次输入。 */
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
