package com.pilot.server.mcp;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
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
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 外部 MCP 只读发现接口：向工作台返回本机外部工具中的脱敏候选服务器清单。
 * 严格只读：不修改任何外部配置，也不自动写入 Pilot 配置或建立信任。
 */
@RestController
@RequestMapping("/api")
public class ExternalMcpDiscoveryController {

    private final SessionService sessions; // 会话查询服务
    private final AgentProperties agentProperties; // 可选运行配置（默认工作区回落）
    private final ObjectProvider<McpManager> mcpManager; // 可选 MCP 管理器提供者
    private final ExternalMcpDiscovery discovery; // 外部工具 MCP 扫描器

    @Autowired
    public ExternalMcpDiscoveryController(SessionService sessions, AgentProperties agentProperties,
        ObjectProvider<McpManager> mcpManager) {
        this(sessions, agentProperties, mcpManager, ExternalMcpDiscovery.defaultDiscovery());
    }

    ExternalMcpDiscoveryController(SessionService sessions, AgentProperties agentProperties,
        ObjectProvider<McpManager> mcpManager, ExternalMcpDiscovery discovery) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.agentProperties = agentProperties;
        this.mcpManager = mcpManager;
        this.discovery = Checks.isNotNull(discovery, "discovery 不能为空");
    }

    /** 全局只读发现入口：扫描外部工具 MCP 候选并与默认工作区已有配置比对。 */
    @GetMapping("/mcp/external-candidates")
    public DiscoveryResponse listGlobalCandidates() {
        return buildResponse(McpConfigOperations.defaultWorkspace(agentProperties));
    }

    /** 会话工作区只读发现入口：扫描外部工具 MCP 候选并标注当前会话工作区是否已配置同名服务。 */
    @GetMapping("/sessions/{id}/mcp/external-candidates")
    public DiscoveryResponse listSessionCandidates(@PathVariable String id) {
        return buildResponse(SessionLookup.workspace(sessions, agentProperties, id));
    }

    /** 把发现的服务和工作区现有配置按名称对照，方便用户识别哪些已经配过。 */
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
