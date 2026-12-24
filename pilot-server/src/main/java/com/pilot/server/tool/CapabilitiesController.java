package com.pilot.server.tool;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.mcp.McpToolInfo;
import com.pilot.core.message.ToolNames;
import com.pilot.core.session.SessionService;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.kit.util.Checks;
import com.pilot.server.capability.LocalCapabilityService;
import com.pilot.server.compat.PluginCompatService;
import com.pilot.server.compat.PluginCompatService.Counts;
import com.pilot.server.compat.PluginCompatService.Item;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.mcp.McpSecretRedactor;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 会话能力清单接口：汇总当前生效工具、MCP 服务器状态、本机环境能力与插件兼容性体检结论。
 */
@RestController
@RequestMapping("/api/sessions/{id}")
public class CapabilitiesController {

    private static final int MAX_DESCRIPTION_CHARS = 180; // 工具简介展示字符上限

    private final SessionService sessions; // 会话查询服务
    private final AgentProperties agentProperties; // 运行配置
    private final PermissionSettings permissionSettings; // 权限档位设置
    private final ModelSettings modelSettings; // 模型配置
    private final ObjectProvider<ToolRegistry> toolRegistry; // 默认工具注册表提供者
    private final ObjectProvider<WorkspaceToolFactory> toolFactory; // 工作区工具工厂提供者
    private final ObjectProvider<McpManager> mcpManager; // MCP 管理器提供者
    private final LocalCapabilityService localCapabilities; // 本机运行时探测服务
    private final PluginCompatService pluginCompat; // 插件兼容性体检服务
    private ObjectProvider<BrowserBackend> browserBackend; // 可选浏览器子代理后端提供者

    public CapabilitiesController(SessionService sessions, AgentProperties agentProperties,
        PermissionSettings permissionSettings, ModelSettings modelSettings, ObjectProvider<ToolRegistry> toolRegistry,
        ObjectProvider<WorkspaceToolFactory> toolFactory, ObjectProvider<McpManager> mcpManager,
        LocalCapabilityService localCapabilities, PluginCompatService pluginCompat) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.agentProperties = Checks.isNotNull(agentProperties, "agentProperties 不能为空");
        this.permissionSettings = Checks.isNotNull(permissionSettings, "permissionSettings 不能为空");
        this.modelSettings = Checks.isNotNull(modelSettings, "modelSettings 不能为空");
        this.toolRegistry = Checks.isNotNull(toolRegistry, "toolRegistry 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.mcpManager = Checks.isNotNull(mcpManager, "mcpManager 不能为空");
        this.localCapabilities = Checks.isNotNull(localCapabilities, "localCapabilities 不能为空");
        this.pluginCompat = Checks.isNotNull(pluginCompat, "pluginCompat 不能为空");
    }

    @Autowired(required = false)
    public void setBrowserBackend(ObjectProvider<BrowserBackend> browserBackend) {
        this.browserBackend = browserBackend;
    }

    /** 按会话打开的目录查能力，同一台机器上的不同项目可以有不同的插件。 */
    @GetMapping("/capabilities")
    public CapabilitiesResponse capabilities(@PathVariable String id) {
        Path root = SessionLookup.workspace(sessions, agentProperties, id);
        String workspace = root.toString();
        // 插件体检与升级前预览共用同一份判断，页面不另写一套健康度口径
        var plugins = pluginCompat.inspect(id);

        return new CapabilitiesResponse(workspace, modelSettings.snapshot().model(), permissionSettings.mode().name(),
            tools(id, workspace), servers(root), localCapabilities.discover(), plugins.items(), plugins.counts(),
            plugins.markdown());
    }

    /** 汇总默认工具表、按会话挂载的扩展工具以及可选浏览器子代理能力。 */
    private List<ToolPayload> tools(String sessionId, String workspace) {
        List<Tool> all = new ArrayList<>();
        ToolRegistry registry = toolRegistry.getIfAvailable();
        if (registry != null) {
            all.addAll(registry.tools());
        }
        WorkspaceToolFactory factory = toolFactory.getIfAvailable();
        if (factory != null) {
            all.addAll(factory.sessionExtras(sessionId, workspace));
        }

        // 先收常驻工具再收会话工具，同名的只展示先遇到的那一个。
        List<ToolPayload> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Tool tool : all) {
            if (seen.add(tool.name())) {
                result.add(payload(tool));
            }
        }
        // 浏览器由单独的服务提供，普通工具表里没列出也要检查它是否可用。
        BrowserBackend browser = browserBackend == null ? null : browserBackend.getIfAvailable();
        if (browser != null && seen.add(ToolNames.BROWSER_AGENT)) {
            Availability availability = safeAvailability(browser::availability);
            result.add(new ToolPayload(ToolNames.BROWSER_AGENT, "在独立隔离的浏览器子代理中打开页面、交互操作并回传宿主机核验后的精简结论与证据。", true,
                availability.available(), availability.reason()));
        }
        return List.copyOf(result);
    }

    /** 仅展示 MCP 配置与当前运行态，绝不为了罗列清单而提前拉起子进程。 */
    private List<McpServerPayload> servers(Path workspace) {
        McpManager manager = mcpManager.getIfAvailable();
        if (manager == null) {
            return List.of();
        }
        Map<String, McpServerConfig> configured = manager.servers(workspace);
        List<McpServerPayload> result = new ArrayList<>();
        for (McpServerConfig config : configured.values()) {
            boolean running = manager.running(workspace, config.name());
            List<McpToolInfo> known = manager.knownTools(workspace, config.name());
            // 启动失败的诊断里可能带有命令行密钥，返回页面之前也要遮掉。
            String failure = manager.failure(workspace, config.name());
            String safeFailure = failure == null ? null : McpSecretRedactor.scrubDiagnosticText(failure, config);
            String safeUnsupported = config.unsupported() == null ? null
                : McpSecretRedactor.scrubDiagnosticText(config.unsupported(), config);
            result.add(new McpServerPayload(config.name(), McpSecretRedactor.displayCommand(config), config.usable(),
                running, safeFailure, safeUnsupported, known.stream().map(McpToolInfo::name).toList(),
                manager.definedInWorkspaceConfig(workspace, config.name()) ? "workspace" : "user",
                manager.trustState(workspace, config.name())));
        }
        return List.copyOf(result);
    }

    private static ToolPayload payload(Tool tool) {
        Availability availability = safeAvailability(tool::availability);
        return new ToolPayload(tool.name(), summarize(tool.description()), tool.readOnly(), availability.available(),
            availability.reason());
    }

    /** 单个工具探测失败只影响它自己的可用状态，其他工具仍要展示。 */
    private static Availability safeAvailability(Supplier<Availability> probe) {
        try {
            Availability availability = probe.get();
            return availability == null ? Availability.ready() : availability;
        } catch (RuntimeException e) {
            return Availability.unavailable("能力探测失败：" + e.getMessage());
        }
    }

    /** 提取工具多行 Markdown 描述中的首段有效摘要，供能力页签展示。 */
    private static String summarize(String description) {
        if (description == null || description.isBlank()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (String raw : description.lines().toList()) {
            String line = raw.strip();
            // 跳过标题和代码围栏，尽量让列表里先看到有用的说明。
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("```")) {
                continue;
            }
            if (!text.isEmpty()) {
                text.append(' ');
            }
            text.append(line);
            if (text.length() >= MAX_DESCRIPTION_CHARS) {
                break;
            }
        }
        // 最后加进来的一整行可能很长，返回前再按字符数截一次。
        String value = text.toString();
        return value.length() > MAX_DESCRIPTION_CHARS ? value.substring(0, MAX_DESCRIPTION_CHARS) + "…" : value;
    }

    public record ToolPayload(String name, String description, boolean readOnly, boolean available, String reason) {
    }

    public record McpServerPayload(String name, String command, boolean usable, boolean running, String failure,
        String unsupported, List<String> tools, String source, String trustState) {
    }

    public record CapabilitiesResponse(String workspace, String model, String permissionMode, List<ToolPayload> tools,
        List<McpServerPayload> mcpServers, List<LocalCapabilityService.LocalCapability> localCapabilities,
        List<Item> plugins, Counts pluginCounts, String pluginReport) {
    }
}
