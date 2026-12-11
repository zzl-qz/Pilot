package com.pilot.server.mcp;

import java.nio.file.Path;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.mcp.McpAppResource;
import com.pilot.core.mcp.McpException;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.mcp.McpToolInfo;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.lookup.SessionLookup;

import lombok.RequiredArgsConstructor;

/**
 * MCP Apps 只读代理接口：
 * <ul>
 *   <li>{@code GET /api/mcp/servers/{server}/tools-ui}：返回受信任且启用服务器的工具 {@code _meta.ui} 描述；</li>
 *   <li>{@code GET /api/mcp/servers/{server}/resources/read?uri=...}：仅在服务器启用并通过
 *       {@code McpTrustStore} / {@code McpTrustPolicy} SHA-256 钉住校验后，只读代理 {@code resources/read}
 *       并返回已清洗且附带严格 CSP 的载荷。</li>
 * </ul>
 *
 * <p>仅提供 GET 只读端点，绝不触发 {@code tools/call} 或任何写/副作用操作，也绝不绕过信任与哈希钉住检查。
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class McpAppsController {
    private final SessionService sessions;
    private final AgentProperties agentProperties;
    private final ObjectProvider<McpManager> mcpManager;

    @GetMapping("/mcp/servers/{server}/tools-ui")
    public ToolsUiResponse toolsUi(@PathVariable String server, @RequestParam(required = false) String sessionId) {
        return loadToolsUi(resolveWorkspace(sessionId), server);
    }

    @GetMapping("/sessions/{id}/mcp/servers/{server}/tools-ui")
    public ToolsUiResponse sessionToolsUi(@PathVariable String id, @PathVariable String server) {
        return loadToolsUi(SessionLookup.workspace(sessions, agentProperties, id), server);
    }

    @GetMapping("/mcp/servers/{server}/resources/read")
    public ResourceReadResponse readResource(@PathVariable String server, @RequestParam(required = false) String uri,
        @RequestParam(required = false) String sessionId) {
        return loadResource(resolveWorkspace(sessionId), server, uri);
    }

    @GetMapping("/sessions/{id}/mcp/servers/{server}/resources/read")
    public ResourceReadResponse sessionReadResource(@PathVariable String id, @PathVariable String server,
        @RequestParam(required = false) String uri) {
        return loadResource(SessionLookup.workspace(sessions, agentProperties, id), server, uri);
    }

    private ToolsUiResponse loadToolsUi(Path workspace, String rawServer) {
        String server = normalizeServer(rawServer);
        McpManager manager = requiredManager();
        McpServerConfig config = requireTrustedServer(manager, workspace, server);
        try {
            List<ToolUiDescriptor> tools =
                manager.trustedUiTools(workspace, server).stream().map(McpAppsController::toDescriptor).toList();
            return new ToolsUiResponse(server, manager.trustState(workspace, server), true, tools);
        } catch (McpException e) {
            throw translateMcpError(e, config);
        }
    }

    private ResourceReadResponse loadResource(Path workspace, String rawServer, String rawUri) {
        String server = normalizeServer(rawServer);
        String uri =
            Checks.isNotBlank(rawUri, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少必填查询参数 uri"));
        McpManager manager = requiredManager();
        McpServerConfig config = requireTrustedServer(manager, workspace, server);
        try {
            McpAppResource resource = manager.readAppResource(workspace, server, uri);
            return new ResourceReadResponse(server, resource.uri(), resource.mimeType(), resource.text(),
                resource.csp(), resource.readOnly());
        } catch (McpException e) {
            throw translateMcpError(e, config);
        }
    }

    private Path resolveWorkspace(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            return SessionLookup.workspace(sessions, agentProperties, sessionId);
        }
        String configured = agentProperties == null ? null : agentProperties.workspace();
        if (configured == null || configured.isBlank()) {
            return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        }
        return Path.of(configured).toAbsolutePath().normalize();
    }

    private McpManager requiredManager() {
        return Checks.isNotNull(mcpManager.getIfAvailable(),
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MCP 未启用"));
    }

    private static String normalizeServer(String rawServer) {
        return Checks.isNotBlank(rawServer, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "server 不能为空"));
    }

    private static McpServerConfig requireTrustedServer(McpManager manager, Path workspace, String server) {
        McpServerConfig config = Checks.isNotNull(manager.servers(workspace).get(server),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有名为 " + server + " 的 MCP 服务器"));
        Checks.isTrue(config.usable(), () -> new ResponseStatusException(HttpStatus.CONFLICT,
            "MCP 服务器 " + server + " 不可用：" + McpSecretRedactor.scrubDiagnosticText(config.unsupported(), config.url())));
        Checks.isTrue(manager.isTrusted(workspace, server), () -> new ResponseStatusException(HttpStatus.FORBIDDEN,
            "MCP 服务器 " + server + " 尚未受信任或配置哈希已变化（当前状态：" + manager.trustState(workspace, server) + "），已拒绝只读 UI 访问"));
        return config;
    }

    private static ResponseStatusException translateMcpError(McpException error, McpServerConfig config) {
        String raw = error.getMessage() == null ? "MCP App 资源读取失败" : error.getMessage();
        String scrubbed = McpSecretRedactor.scrubDiagnosticText(raw, config.url());
        if (raw.contains("SHA-256") || raw.contains("尚未受信任") || raw.contains("配置哈希")) {
            return new ResponseStatusException(HttpStatus.FORBIDDEN, scrubbed);
        }
        if (raw.contains("内容类型") || raw.contains("二进制 blob")) {
            return new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, scrubbed);
        }
        if (raw.contains("超过 512 KiB") || raw.contains("大小上限")) {
            return new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, scrubbed);
        }
        if (raw.contains("URI") || raw.contains("协议")) {
            return new ResponseStatusException(HttpStatus.BAD_REQUEST, scrubbed);
        }
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, scrubbed);
    }

    private static ToolUiDescriptor toDescriptor(McpToolInfo info) {
        McpToolInfo.UiMeta ui = info.ui();
        return new ToolUiDescriptor(info.name(), info.description(), ui.resourceUri(), ui.title(), ui.height(),
            ui.permissions(), true);
    }

    public record ToolUiDescriptor(String name, String description, String resourceUri, String title, Integer height,
        List<String> permissions, boolean readOnly) {
    }

    public record ToolsUiResponse(String server, String trustState, boolean readOnly, List<ToolUiDescriptor> tools) {
    }

    public record ResourceReadResponse(String server, String uri, String mimeType, String text, String csp,
        boolean readOnly) {
    }
}
