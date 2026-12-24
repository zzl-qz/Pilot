package com.pilot.server.plugin;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.plugin.PluginBundle;
import com.pilot.core.plugin.PluginBundleRegistry;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.PilotDataDir;

/**
 * 插件五件套目录包管理服务：统一解析用户级与工作区级安装根目录，提供安装、启停、卸载与各子系统活跃组件发现。
 */
@Service
public class PluginBundleService {

    private final Path userPluginsRoot; // 用户级插件包安装根目录
    private final AgentProperties agentProperties; // Agent 默认工作区配置

    @Autowired
    public PluginBundleService(AgentProperties agentProperties, PilotDataDir dataDir) {
        this(resolveUserPluginsRoot(dataDir), agentProperties);
    }

    public PluginBundleService(Path userPluginsRoot, AgentProperties agentProperties) {
        this.userPluginsRoot =
            Checks.isNotNull(userPluginsRoot, "用户插件根目录不能为空").toAbsolutePath().normalize();
        this.agentProperties = Checks.isNotNull(agentProperties, "AgentProperties 不能为空");
    }

    /** 优先用用户指定的插件目录，再看是否单独设置了数据目录，最后用用户主目录。 */
    private static Path resolveUserPluginsRoot(PilotDataDir dataDir) {
        String fromEnv = System.getenv("PILOT_PLUGINS_DIR");
        if (fromEnv != null && !fromEnv.isBlank()) {
            return Path.of(fromEnv.strip()).toAbsolutePath().normalize();
        }
        if (dataDir != null && dataDir.explicitlyConfigured()) {
            return dataDir.file("plugins");
        }
        return Path.of(System.getProperty("user.home", "."), ".pilot", "plugins").toAbsolutePath().normalize();
    }

    public Path userRoot() {
        return userPluginsRoot;
    }

    public Path workspaceRootFor(String workspace) {
        return resolveWorkspace(workspace).resolve(".pilot").resolve("plugins");
    }

    public PluginBundleRegistry registryFor(String workspace) {
        return PluginBundleRegistry.forWorkspace(userPluginsRoot, resolveWorkspace(workspace));
    }

    public PluginBundleRegistry registryFor(Path workspace) {
        Path normalized = workspace == null ? resolveWorkspace(null) : workspace.toAbsolutePath().normalize();
        return PluginBundleRegistry.forWorkspace(userPluginsRoot, normalized);
    }

    public List<PluginBundle> list(String workspace) {
        return registryFor(workspace).list();
    }

    public List<PluginBundle> activeBundles(String workspace) {
        return registryFor(workspace).activeBundles();
    }

    public Optional<PluginBundle> inspect(String workspace, String id) {
        return registryFor(workspace).inspect(id);
    }

    public PluginBundle install(String workspace, Path sourceDir, String scope, boolean overwrite) {
        return registryFor(workspace).install(sourceDir, scope, overwrite);
    }

    public PluginBundle enable(String workspace, String id) {
        return registryFor(workspace).enable(id);
    }

    public PluginBundle disable(String workspace, String id) {
        return registryFor(workspace).disable(id);
    }

    public boolean uninstall(String workspace, String id, String scope) {
        return registryFor(workspace).uninstall(id, scope);
    }

    public List<Path> activeSkillDirs(String workspace) {
        return registryFor(workspace).activeSkillDirs();
    }

    public List<Path> activeAgentDirs(String workspace) {
        return registryFor(workspace).activeAgentDirs();
    }

    public List<Path> activeRuleFiles(String workspace) {
        return registryFor(workspace).activeRuleFiles();
    }

    public List<Path> activeMcpConfigFiles(Path workspace) {
        return registryFor(workspace).activeMcpConfigFiles();
    }

    public List<Path> activeHookFiles(String workspace) {
        return registryFor(workspace).activeHookFiles();
    }

    public List<Path> activeToolDirs(Path workspace) {
        return registryFor(workspace).activeToolDirs();
    }

    private Path resolveWorkspace(String workspace) {
        String target = workspace == null || workspace.isBlank() ? agentProperties.workspace() : workspace;
        return Path.of(target).toAbsolutePath().normalize();
    }
}
