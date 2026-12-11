package com.pilot.server.tool;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
import com.pilot.server.capability.LocalCapabilityService;
import com.pilot.server.compat.PluginCompatService;
import com.pilot.server.compat.PluginCompatService.Counts;
import com.pilot.server.compat.PluginCompatService.Item;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.mcp.McpSecretRedactor;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.session.lookup.SessionLookup;

import lombok.RequiredArgsConstructor;

/**
 * 能力清单：这个会话现在能用哪些工具、哪些 MCP 服务器、跑在什么模型与权限档位下。
 *
 * <p>「能力」页签之前是一段写死的说明，和实际注册表没关系；这里把注册表与 MCP 配置读出来，
 * 让用户看到真正生效的能力，以及不可用时明确的原因（例如浏览器运行时没装）。
 * 技能清单走 {@code /api/skills}，界面自己合并，避免两处分别解析目录。
 */
@RestController
@RequestMapping("/api/sessions/{id}")
@RequiredArgsConstructor
public class CapabilitiesController {
    private static final int MAX_DESCRIPTION_CHARS = 180;

    private final SessionService sessions;
    private final AgentProperties agentProperties;
    private final PermissionSettings permissionSettings;
    private final ModelSettings modelSettings;
    private final ObjectProvider<ToolRegistry> toolRegistry;
    private final ObjectProvider<WorkspaceToolFactory> toolFactory;
    private final ObjectProvider<McpManager> mcpManager;
    private final LocalCapabilityService localCapabilities;
    private final PluginCompatService pluginCompat;
    private ObjectProvider<BrowserBackend> browserBackend;

    @Autowired(required = false)
    public void setBrowserBackend(ObjectProvider<BrowserBackend> browserBackend) {
        this.browserBackend = browserBackend;
    }

    @GetMapping("/capabilities")
    public CapabilitiesResponse capabilities(@PathVariable String id) {
        Path root = SessionLookup.workspace(sessions, agentProperties, id);
        String workspace = root.toString();
        // 插件体检与升级前预览共用同一份判断，页面不另写一套「健康度」口径。
        var plugins = pluginCompat.inspect(id);

        return new CapabilitiesResponse(workspace, modelSettings.snapshot().model(), permissionSettings.mode().name(),
            tools(id, workspace), servers(root), localCapabilities.discover(), plugins.items(), plugins.counts(),
            plugins.markdown());
    }

    /**
     * 工具清单要和模型真正拿到的一致：默认注册表之外，还有按会话装配的浏览器与 MCP 工具
     * （{@link WorkspaceToolFactory#sessionExtras}），否则能力页签里看不到最显眼的 browser。
     */
    private List<ToolPayload> tools(String sessionId, String workspace) {
        ArrayList<Tool> all = new ArrayList<>();
        ToolRegistry registry = toolRegistry.getIfAvailable();
        if (registry != null) {
            all.addAll(registry.tools());
        }
        WorkspaceToolFactory factory = toolFactory.getIfAvailable();
        if (factory != null) {
            all.addAll(factory.sessionExtras(sessionId, workspace));
        }
        ArrayList<ToolPayload> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Tool tool : all) {
            if (seen.add(tool.name())) {
                result.add(payload(tool));
            }
        }
        BrowserBackend browser = browserBackend == null ? null : browserBackend.getIfAvailable();
        if (browser != null && seen.add(ToolNames.BROWSER_AGENT)) {
            Availability availability;
            try {
                availability = browser.availability();
            } catch (RuntimeException e) {
                availability = Availability.unavailable("能力探测失败：" + e.getMessage());
            }
            if (availability == null) {
                availability = Availability.ready();
            }
            result.add(new ToolPayload(ToolNames.BROWSER_AGENT, "在独立隔离的浏览器子代理中打开页面、交互操作并回传宿主机核验后的精简结论与证据。", true,
                availability.available(), availability.reason()));
        }
        return List.copyOf(result);
    }

    /**
     * MCP 服务器只列配置与「是否已在运行」：罗列工具不会为了看一眼而拉起子进程，
     * 启动 MCP 等于执行配置里的命令，必须由模型真正调用时才发生。
     */
    private List<McpServerPayload> servers(Path workspace) {
        McpManager manager = mcpManager.getIfAvailable();
        if (manager == null) {
            return List.of();
        }
        Map<String, McpServerConfig> configured = manager.servers(workspace);
        ArrayList<McpServerPayload> result = new ArrayList<>();
        for (McpServerConfig config : configured.values()) {
            boolean running = manager.running(workspace, config.name());
            List<McpToolInfo> known = manager.knownTools(workspace, config.name());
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
        Availability availability;
        try {
            availability = tool.availability();
        } catch (RuntimeException e) {
            availability = Availability.unavailable("能力探测失败：" + e.getMessage());
        }
        if (availability == null) {
            availability = Availability.ready();
        }
        return new ToolPayload(tool.name(), summarize(tool.description()), tool.readOnly(), availability.available(),
            availability.reason());
    }

    /** 工具描述是写给模型看的多行 Markdown，界面上只留第一句有用的内容。 */
    private static String summarize(String description) {
        if (description == null || description.isBlank()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (String raw : description.lines().toList()) {
            String line = raw.strip();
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
        String value = text.toString();
        return value.length() > MAX_DESCRIPTION_CHARS ? value.substring(0, MAX_DESCRIPTION_CHARS) + "…" : value;
    }

    /** @param reason 不可用时给用户看的修复提示，可用时为空字符串 */
    public record ToolPayload(String name, String description, boolean readOnly, boolean available, String reason) {
    }

    /**
     * @param tools       已罗列的工具名；服务器没启动时为空（不会为了看清单而拉起进程）
     * @param source      user（用户级 mcp.json）或 workspace（工作区 .mcp.json，同名时覆盖用户级）
     * @param trustState  UNTRUSTED / TRUSTED_UNPINNED / TRUSTED / STALE，见 McpTrustController
     */
    public record McpServerPayload(String name, String command, boolean usable, boolean running, String failure,
        String unsupported, List<String> tools, String source, String trustState) {
    }

    public record CapabilitiesResponse(String workspace, String model, String permissionMode, List<ToolPayload> tools,
        List<McpServerPayload> mcpServers, List<LocalCapabilityService.LocalCapability> localCapabilities,
        List<Item> plugins, Counts pluginCounts, String pluginReport) {
    }
}
