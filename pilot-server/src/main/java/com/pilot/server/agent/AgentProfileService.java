package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.plugin.PluginBundleService;
import com.pilot.server.store.PilotDataDir;

/**
 * 自定义子代理目录装配服务：合并项目级、用户级、已启用插件包与随包内置角色（项目级 > 用户级 > 插件包 > 内置级）。
 */
@Component
public class AgentProfileService {

    private static final String AGENTS_DIR_ENV = "PILOT_AGENTS_DIR"; // 用户级代理目录覆盖环境变量
    private static final String PROJECT_CONFIG_DIR = ".pilot"; // 项目级配置目录名
    private static final String AGENTS_DIR = "agents"; // 标准代理目录名
    private static final String DEFAULT_USER_AGENTS_DIR = "user-agents"; // 未显式配置数据目录时的防冲突目录名

    private final AgentProperties agentProperties; // 默认工作区配置
    private final PilotDataDir dataDir; // 服务端数据目录
    private PluginBundleService pluginBundles; // 可选已启用插件包目录服务

    public AgentProfileService(AgentProperties agentProperties, PilotDataDir dataDir) {
        this.agentProperties = Checks.isNotNull(agentProperties, "agentProperties 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
    }

    @Autowired(required = false)
    public void setPluginBundles(PluginBundleService pluginBundles) {
        this.pluginBundles = pluginBundles;
    }

    public AgentProfileCatalog catalogFor(String workspace) {
        List<Path> roots = new ArrayList<>();
        roots.add(projectRootFor(workspace));
        roots.add(userRoot());
        if (pluginBundles != null) {
            roots.addAll(pluginBundles.activeAgentDirs(workspace));
        }
        return AgentProfileCatalog.scanWithBuiltins(roots);
    }

    public Path projectRootFor(String workspace) {
        return resolve(workspace).resolve(PROJECT_CONFIG_DIR).resolve(AGENTS_DIR);
    }

    public Path userRoot() {
        String fromEnv = System.getenv(AGENTS_DIR_ENV);
        if (fromEnv != null && !fromEnv.isBlank()) {
            return Path.of(fromEnv.strip()).toAbsolutePath().normalize();
        }
        return dataDir.file(dataDir.explicitlyConfigured() ? AGENTS_DIR : DEFAULT_USER_AGENTS_DIR);
    }

    private Path resolve(String workspace) {
        String target = workspace == null || workspace.isBlank() ? agentProperties.workspace() : workspace;
        return Path.of(target).toAbsolutePath().normalize();
    }
}
