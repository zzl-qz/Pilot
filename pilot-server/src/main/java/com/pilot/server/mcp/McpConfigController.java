package com.pilot.server.mcp;

import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.mcp.McpToolInfo;
import com.pilot.core.session.SessionService;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.lookup.SessionLookup;

import tools.jackson.databind.ObjectMapper;

/**
 * MCP 服务器配置管理接口：提供会话级与无会话全局级两套路由，管理用户级 {@code mcp.json} 的查询、新增、
 * 删除、批量导入与连接探测；工作区 {@code .mcp.json} 仅只读展示并标注来源。
 */
@RestController
@RequestMapping("/api")
public class McpConfigController {

    private final SessionService sessions; // 会话查询服务
    private final AgentProperties agentProperties; // 可选运行配置（全局入口用于解析默认工作区）
    private final McpConfigOperations operations; // MCP 配置读写与探活协作者

    public McpConfigController(SessionService sessions, AgentProperties agentProperties, ObjectMapper mapper,
        ObjectProvider<McpManager> mcpManager) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.agentProperties = agentProperties;
        this.operations = new McpConfigOperations(mapper, mcpManager);
    }

    /** 合并视图：用户级 + 会话工作区，带来源、运行状态、工具数与信任态。 */
    @GetMapping("/sessions/{id}/mcp/servers")
    public List<ServerPayload> servers(@PathVariable String id) {
        return operations.listServers(SessionLookup.workspace(sessions, agentProperties, id));
    }

    /** 全局合并视图（无会话时使用默认工作区）：用户级 + 默认工作区。 */
    @GetMapping("/mcp/servers")
    public List<ServerPayload> globalServers() {
        return operations.listServers(McpConfigOperations.defaultWorkspace(agentProperties));
    }

    /** 添加或覆盖用户级条目（支持 stdio 与远程 HTTP/OAuth）。 */
    @PostMapping("/sessions/{id}/mcp/servers")
    public ServerPayload add(@PathVariable String id, @RequestBody(required = false) AddRequest request) {
        return operations.addServer(SessionLookup.workspace(sessions, agentProperties, id), request);
    }

    /** 无会话全局入口：添加或覆盖用户级条目。 */
    @PostMapping("/mcp/servers")
    public ServerPayload addGlobal(@RequestBody(required = false) AddRequest request) {
        return operations.addServer(McpConfigOperations.defaultWorkspace(agentProperties), request);
    }

    /** 删除用户级条目并撤销对应工作区的信任记录。 */
    @DeleteMapping("/sessions/{id}/mcp/servers/{name}")
    public void delete(@PathVariable String id, @PathVariable String name) {
        operations.deleteServer(SessionLookup.workspace(sessions, agentProperties, id), name);
    }

    /** 无会话全局入口：删除用户级条目并撤销默认工作区上的信任记录。 */
    @DeleteMapping("/mcp/servers/{name}")
    public void deleteGlobal(@PathVariable String name) {
        operations.deleteServer(McpConfigOperations.defaultWorkspace(agentProperties), name);
    }

    /** 批量导入用户级条目（支持平铺对象与 mcpServers 包装两种格式）。 */
    @PostMapping("/sessions/{id}/mcp/servers/import")
    public ImportResponse importServers(@PathVariable String id, @RequestBody(required = false) ImportRequest request) {
        return operations.importForWorkspace(SessionLookup.workspace(sessions, agentProperties, id), request);
    }

    /** 无会话全局入口：批量导入用户级条目。 */
    @PostMapping("/mcp/servers/import")
    public ImportResponse importGlobalServers(@RequestBody(required = false) ImportRequest request) {
        return operations.importForWorkspace(McpConfigOperations.defaultWorkspace(agentProperties), request);
    }

    /** 测试连接：先预检命令/地址，再拉起进程或连接远端并读取工具清单。 */
    @PostMapping("/sessions/{id}/mcp/servers/{name}/probe")
    public ProbeResponse probe(@PathVariable String id, @PathVariable String name) {
        return operations.probeServer(SessionLookup.workspace(sessions, agentProperties, id), name);
    }

    /** 无会话全局入口：测试连接并返回工具清单。 */
    @PostMapping("/mcp/servers/{name}/probe")
    public ProbeResponse probeGlobal(@PathVariable String name) {
        return operations.probeServer(McpConfigOperations.defaultWorkspace(agentProperties), name);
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

    /** 导入结果：imported 为本次写入的服务器名，overwritten 为覆盖的既有用户级条目名。 */
    public record ImportResponse(List<String> imported, List<String> overwritten) {
    }

    /** 服务器配置展示视图（脱敏后返回给前端设置页与列表）。 */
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
