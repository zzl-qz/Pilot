package com.pilot.server.plugin;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.plugin.PluginBundle;
import com.pilot.core.plugin.PluginManifest;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 插件五件套目录包生命周期 REST 接口：列表/详情、本地目录安装、启用/禁用与卸载。
 */
@RestController
@RequestMapping("/api/plugins")
public class PluginBundleController {

    private final PluginBundleService plugins; // 插件目录包管理服务
    private final SessionService sessions; // 会话工作区查询服务

    public PluginBundleController(PluginBundleService plugins, SessionService sessions) {
        this.plugins = Checks.isNotNull(plugins, "PluginBundleService 不能为空");
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
    }

    /** 列出当前会话工作区与用户级已安装的全部插件包 */
    @GetMapping
    public PluginsResponse list(@RequestParam(name = "sessionId", required = false) String sessionId) {
        String workspace = SessionLookup.workspaceOrNull(sessions, sessionId);
        List<PluginPayload> items = plugins.list(workspace).stream().map(PluginPayload::of).toList();
        return new PluginsResponse(items, plugins.workspaceRootFor(workspace).toString(),
            plugins.userRoot().toString());
    }

    /** 查询单个插件包详情与五件套组件统计 */
    @GetMapping("/{id}")
    public PluginPayload inspect(@PathVariable("id") String id,
        @RequestParam(name = "sessionId", required = false) String sessionId) {
        String validId = requireValidId(id);
        String workspace = SessionLookup.workspaceOrNull(sessions, sessionId);
        PluginBundle bundle = plugins.inspect(workspace, validId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到插件：" + validId));
        return PluginPayload.of(bundle);
    }

    /** 从本地目录安装或覆盖安装插件包 */
    @PostMapping("/install")
    public PluginPayload install(@RequestBody(required = false) InstallRequest request) {
        String rawPath = request == null ? null : request.sourcePath();
        String trimmedPath =
            Checks.isNotBlank(rawPath, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "插件目录路径不能为空"));
        // 先把非法路径作为输入错误返回，别等到安装时才报读目录失败。
        Path sourceDir;
        try {
            sourceDir = Path.of(trimmedPath);
        } catch (InvalidPathException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "插件目录路径格式非法：" + trimmedPath);
        }
        // 按会话确定工作区，只有用户明确要求才覆盖同名插件。
        String workspace = SessionLookup.workspaceOrNull(sessions, request.sessionId());
        try {
            PluginBundle installed =
                plugins.install(workspace, sourceDir, request.scope(), Boolean.TRUE.equals(request.overwrite()));
            return PluginPayload.of(installed);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** 启用指定插件包 */
    @PostMapping("/{id}/enable")
    public PluginPayload enable(@PathVariable("id") String id,
        @RequestParam(name = "sessionId", required = false) String sessionId) {
        return toggle(id, sessionId, true);
    }

    /** 禁用指定插件包 */
    @PostMapping("/{id}/disable")
    public PluginPayload disable(@PathVariable("id") String id,
        @RequestParam(name = "sessionId", required = false) String sessionId) {
        return toggle(id, sessionId, false);
    }

    /** 卸载指定插件包 */
    @DeleteMapping("/{id}")
    public UninstallResponse uninstall(@PathVariable("id") String id,
        @RequestParam(name = "scope", required = false) String scope,
        @RequestParam(name = "sessionId", required = false) String sessionId) {
        String validId = requireValidId(id);
        String workspace = SessionLookup.workspaceOrNull(sessions, sessionId);
        boolean removed;
        try {
            removed = plugins.uninstall(workspace, validId, scope);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        Checks.isTrue(removed, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到可卸载的插件：" + validId));
        return new UninstallResponse(validId, true);
    }

    /** 启用和停用都按当前工作区查找，不存在的插件按未找到处理。 */
    private PluginPayload toggle(String id, String sessionId, boolean enable) {
        String validId = requireValidId(id);
        String workspace = SessionLookup.workspaceOrNull(sessions, sessionId);
        try {
            PluginBundle updated = enable ? plugins.enable(workspace, validId) : plugins.disable(workspace, validId);
            return PluginPayload.of(updated);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        }
    }

    private static String requireValidId(String id) {
        String trimmed = id == null ? "" : id.strip();
        Checks.isTrue(PluginManifest.isValidId(trimmed),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法的插件 id：" + id));
        return trimmed;
    }

    public record InstallRequest(String sourcePath, String scope, Boolean overwrite, String sessionId) {
    }

    public record ManifestSummary(String name, String version, String description, String author, String sourcePath) {
    }

    public record ComponentSummary(int skills, int agents, int rules, int mcp, int hooks, int tools) {
        static ComponentSummary of(PluginBundle.ComponentInventory inv) {
            return new ComponentSummary(inv.skillCount(), inv.agentCount(), inv.ruleCount(), inv.mcpCount(),
                inv.hookCount(), inv.toolCount());
        }
    }

    public record PluginPayload(String id, String scope, boolean enabled, String rootDir, String installedAt,
        ManifestSummary manifest, ComponentSummary components) {
        static PluginPayload of(PluginBundle bundle) {
            PluginManifest m = bundle.manifest();
            String ts = bundle.installedAt() == null ? "" : bundle.installedAt().toString();
            return new PluginPayload(bundle.id(), bundle.scope(), bundle.enabled(), bundle.rootDir().toString(), ts,
                new ManifestSummary(m.name(), m.version(), m.description(), m.author(), bundle.sourcePath()),
                ComponentSummary.of(bundle.components()));
        }
    }

    public record PluginsResponse(List<PluginPayload> plugins, String workspaceRoot, String userRoot) {
    }

    public record UninstallResponse(String id, boolean removed) {
    }
}
