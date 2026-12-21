// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.mcp;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.mcp.ExternalMcpDiscovery;
import com.pilot.core.mcp.ExternalMcpDiscovery.DiscoveryReport;
import com.pilot.core.mcp.ExternalMcpDiscovery.DiscoveryWarning;
import com.pilot.core.mcp.ExternalMcpDiscovery.ExternalMcpCandidate;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.session.SessionService;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 外部 MCP 只读发现接口：向工作台返回本机外部工具中的脱敏候选服务器清单。
 *
 * <p>严格只读：不修改任何外部配置文件，也不自动写入 Pilot 配置或建立信任，
 * 用户预览确认后须走既有导入与 SHA-256 信任确认流程。
 */
@RestController
@RequestMapping("/api")
public class ExternalMcpDiscoveryController {
    private final SessionService sessions;
    private final AgentProperties agentProperties;
    private final ObjectProvider<McpManager> mcpManager;
    private final ExternalMcpDiscovery discovery;

    @Autowired
    public ExternalMcpDiscoveryController(SessionService sessions, AgentProperties agentProperties,
        ObjectProvider<McpManager> mcpManager) {
        this(sessions, agentProperties, mcpManager, ExternalMcpDiscovery.defaultDiscovery());
    }

    ExternalMcpDiscoveryController(SessionService sessions, AgentProperties agentProperties,
        ObjectProvider<McpManager> mcpManager, ExternalMcpDiscovery discovery) {
        this.sessions = sessions;
        this.agentProperties = agentProperties;
        this.mcpManager = mcpManager;
        this.discovery = Objects.requireNonNull(discovery, "discovery must not be null");
    }

    /**
     * 全局只读发现入口：扫描外部工具 MCP 候选并与默认工作区已有配置比对。
     *
     * <p>示例：{@code DiscoveryResponse response = controller.listGlobalCandidates();}
     */
    @GetMapping("/mcp/external-candidates")
    public DiscoveryResponse listGlobalCandidates() {
        return buildResponse(resolveDefaultWorkspace());
    }

    /**
     * 会话工作区只读发现入口：扫描外部工具 MCP 候选并标注当前会话工作区是否已配置同名服务。
     *
     * <p>示例：{@code DiscoveryResponse response = controller.listSessionCandidates("session-1");}
     */
    @GetMapping("/sessions/{id}/mcp/external-candidates")
    public DiscoveryResponse listSessionCandidates(@PathVariable String id) {
        return buildResponse(SessionLookup.workspace(sessions, agentProperties, id));
    }

    private DiscoveryResponse buildResponse(Path workspace) {
        Set<String> configuredNames = resolveConfiguredNames(workspace);
        DiscoveryReport report = discovery.discover();
        List<CandidatePayload> candidates = report.candidates().stream()
            .map(candidate -> toPayload(candidate, configuredNames.contains(candidate.name()))).toList();
        return new DiscoveryResponse(candidates, report.warnings(), true, false);
    }

    private Set<String> resolveConfiguredNames(Path workspace) {
        McpManager manager = mcpManager == null ? null : mcpManager.getIfAvailable();
        if (manager == null || workspace == null) {
            return Set.of();
        }
        return Set.copyOf(manager.servers(workspace).keySet());
    }

    private Path resolveDefaultWorkspace() {
        String configured = agentProperties == null ? null : agentProperties.workspace();
        if (configured == null || configured.isBlank()) {
            return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        }
        return Path.of(configured).toAbsolutePath().normalize();
    }

    private static CandidatePayload toPayload(ExternalMcpCandidate candidate, boolean isAlreadyConfigured) {
        return new CandidatePayload(candidate.name(), candidate.transport(), candidate.command(), candidate.args(),
            candidate.url(), candidate.env(), candidate.headers(), candidate.source(), candidate.sourcePath(),
            candidate.configHash(), false, candidate.isDisabled(), isAlreadyConfigured);
    }

    public record DiscoveryResponse(List<CandidatePayload> candidates, List<DiscoveryWarning> warnings,
        boolean isReadOnly, boolean isAutoTrusted) {
    }

    public record CandidatePayload(String name, String transport, String command, List<String> args, String url,
        Map<String, String> env, Map<String, String> headers, String source, String sourcePath, String configHash,
        boolean isTrusted, boolean isDisabled, boolean isAlreadyConfigured) {
    }
}
