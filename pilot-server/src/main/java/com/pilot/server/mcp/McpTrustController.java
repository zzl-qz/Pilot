package com.pilot.server.mcp;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.mcp.McpToolInfo;
import com.pilot.core.mcp.McpTrustStore;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * MCP 信任管理接口：处理服务器信任落库、单工具始终允许与撤销；工作区严格从会话解析，
 * 哈希由后端基于当前配置与观测计算并核对，防止审批展示后发生配置漂移。
 */
@RestController
@RequestMapping("/api/sessions/{id}/mcp/trust")
public class McpTrustController {

    private final SessionService sessions; // 会话查询服务
    private final AgentProperties agentProperties; // 运行配置
    private final ObjectProvider<McpManager> mcpManager; // MCP 管理器提供者

    public McpTrustController(SessionService sessions, AgentProperties agentProperties,
        ObjectProvider<McpManager> mcpManager) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.agentProperties = Checks.isNotNull(agentProperties, "agentProperties 不能为空");
        this.mcpManager = Checks.isNotNull(mcpManager, "mcpManager 不能为空");
    }

    /** 信任视图：审批卡与设置页签共享的状态判定。 */
    @GetMapping
    public List<TrustedServer> trust(@PathVariable String id) {
        Path workspace = SessionLookup.workspace(sessions, agentProperties, id);
        McpManager manager = mcpManager.getIfAvailable();
        if (manager == null || manager.trustStore() == null) {
            return List.of();
        }
        Map<String, McpServerConfig> servers = manager.servers(workspace);
        return servers.values().stream().map(config -> trustedServer(manager, workspace, config)).toList();
    }

    /** 按会话所在的工作区处理信任请求，区分批准服务器和单独允许某个工具。 */
    @PostMapping
    public TrustResponse resolve(@PathVariable String id, @RequestBody TrustRequest request) {
        McpManager manager = required();
        Checks.isNotNull(manager.trustStore(),
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MCP 信任记录未启用"));
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        Checks.isTrue(
            request.action() != null && !request.action().isBlank() && request.server() != null
                && !request.server().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "action 与 server 必填"));

        // 工作区由会话决定，不能只凭一个服务器名修改其他项目的记录。
        Path workspace = SessionLookup.workspace(sessions, agentProperties, id);
        String server = request.server().strip();
        return switch (request.action()) {
            case "trust" -> trustServer(manager, workspace, server, request.configHash());
            case "allow-tool" -> allowTool(manager, workspace, server, request);
            case "revoke" -> revokeServer(manager, workspace, server);
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知 action："
                + McpSecretRedactor.scrubDiagnosticText(request.action()) + "（支持 trust / allow-tool / revoke）");
        };
    }

    /** 确认启动配置仍是用户看到的那一版，已运行时顺便记下当前工具定义。 */
    private static TrustResponse trustServer(McpManager manager, Path workspace, String server, String configHash) {
        McpServerConfig config = requireConfig(manager, workspace, server);
        String currentHash = McpTrustStore.hash(config);
        requireHash(configHash, currentHash, "服务器启动命令");
        manager.trustStore().trust(workspace, server, currentHash);
        boolean pinned = manager.pinIfRunning(workspace, server);
        return new TrustResponse("trust", server, pinned ? "TRUSTED" : "TRUSTED_UNPINNED");
    }

    /** 允许某个工具前，启动配置和工具定义都要跟用户确认时一致。 */
    private static TrustResponse allowTool(McpManager manager, Path workspace, String server, TrustRequest request) {
        String tool = Checks.isNotBlank(request.tool(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "allow-tool 需要 tool"));
        McpServerConfig config = requireConfig(manager, workspace, server);
        String configHash = McpTrustStore.hash(config);
        requireHash(request.configHash(), configHash, "服务器启动命令");

        var record = manager.trustStore().record(workspace, server)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "该服务器还没有信任记录；先「批准并信任服务器」"));
        Checks.isTrue(record.configHash().equals(configHash),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "服务器命令与已信任的版本不一致；先重新「批准并信任服务器」"));
        // 未运行没有观测哈希可钉；引导先经 mcp_tools 启动并批准
        Checks.isTrue(manager.running(workspace, server), () -> new ResponseStatusException(HttpStatus.CONFLICT,
            "服务器未在运行，无法钉住工具定义；先通过 mcp_tools 启动并批准后再「始终允许」"));

        McpToolInfo observed = Checks.isNotNull(
            manager.knownTools(workspace, server).stream().filter(info -> info.name().equals(tool)).findFirst()
                .orElse(null),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "服务器 " + server + " 没有工具 " + tool));
        String observedHash = McpTrustStore.hash(observed);
        requireHash(request.toolHash(), observedHash, "工具定义");
        manager.trustStore().allowTool(workspace, server, tool, observedHash);
        return new TrustResponse("allow-tool", server, "TRUSTED");
    }

    private static TrustResponse revokeServer(McpManager manager, Path workspace, String server) {
        manager.trustStore().revoke(workspace, server);
        return new TrustResponse("revoke", server, "UNTRUSTED");
    }

    /** 审批卡带回的哈希必须与当前配置或观测一致，否则说明展示后发生了变化。 */
    private static void requireHash(String provided, String current, String what) {
        Checks.isTrue(provided != null && !provided.isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少" + what + "哈希；请从审批卡重新发起信任"));
        Checks.isTrue(provided.equals(current),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, what + "在你批准后已变化，请重新查看审批内容后再信任"));
    }

    private McpManager required() {
        return Checks.isNotNull(mcpManager.getIfAvailable(),
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MCP 未启用"));
    }

    /** 授权前区分服务已经删除和配置还不能用，后者要说明需要修正的原因。 */
    private static McpServerConfig requireConfig(McpManager manager, Path workspace, String server) {
        McpServerConfig config = Checks.isNotNull(manager.servers(workspace).get(server),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有名为 " + server + " 的 MCP 服务器"));
        Checks.isTrue(config.usable(), () -> new ResponseStatusException(HttpStatus.CONFLICT,
            "MCP 服务器 " + server + " 不可用：" + McpSecretRedactor.scrubDiagnosticText(config.unsupported(), config.url())));
        return config;
    }

    private static TrustedServer trustedServer(McpManager manager, Path workspace, McpServerConfig config) {
        String note = manager.trustNote(workspace, config.name());
        return new TrustedServer(config.name(), manager.trustState(workspace, config.name()),
            note == null ? null : McpSecretRedactor.scrubDiagnosticText(note));
    }

    public record TrustRequest(String action, String server, String tool, String configHash, String toolHash) {
    }

    public record TrustResponse(String action, String server, String state) {
    }

    public record TrustedServer(String server, String state, String note) {
    }
}
