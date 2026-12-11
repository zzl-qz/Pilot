package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.plugin.PluginBundleService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.PilotDataDir;

import lombok.RequiredArgsConstructor;

/**
 * 自定义子代理目录的装配点（两级目录，语义与 {@link SkillService} 同构）。
 *
 * <p>项目级 {@code <workspace>/.pilot/agents}（随仓库走、可提交进项目 git）、
 * 用户级 {@code <pilot.data.dir>/agents}（本机个人库）及已启用插件包的 {@code agents/}——同名时项目级遮蔽用户级；
 * 每次 run 重新扫描，改定义随下次运行生效。代理是「角色 + 权限视图」的预设，
 * 激活全部走既有工具与权限模型，不引入新的执行路径。
 */
@Component
@RequiredArgsConstructor
public class AgentProfileService {

    private final AgentProperties agentProperties;
    private final PilotDataDir dataDir;
    private PluginBundleService pluginBundles;

    /** 可选挂载插件包服务：已启用插件包的 {@code agents/} 自动并入子代理目录。 */
    @Autowired(required = false)
    public void setPluginBundles(PluginBundleService pluginBundles) {
        this.pluginBundles = pluginBundles;
    }

    /** 按工作区扫描项目级、用户级与已启用插件包代理目录，并合并随包内置角色（项目级 &gt; 用户级 &gt; 插件包 &gt; 内置级）。 */
    public AgentProfileCatalog catalogFor(String workspace) {
        List<Path> roots = new ArrayList<>();
        roots.add(projectRootFor(workspace));
        roots.add(userRoot());
        if (pluginBundles != null) {
            roots.addAll(pluginBundles.activeAgentDirs(workspace));
        }
        return AgentProfileCatalog.scanWithBuiltins(roots);
    }

    /** 项目级代理目录固定为 {@code <workspace>/.pilot/agents}：目录即协议，不设配置。 */
    public Path projectRootFor(String workspace) {
        return resolve(workspace).resolve(".pilot").resolve("agents");
    }

    /** 用户级代理目录：环境变量 {@code PILOT_AGENTS_DIR} > 数据目录下的用户代理根目录。 */
    public Path userRoot() {
        String fromEnv = System.getenv("PILOT_AGENTS_DIR");
        if (fromEnv != null && !fromEnv.isBlank()) {
            return Path.of(fromEnv.strip()).toAbsolutePath().normalize();
        }
        return dataDir.file(dataDir.explicitlyConfigured() ? "agents" : "user-agents");
    }

    private Path resolve(String workspace) {
        String target = workspace == null || workspace.isBlank() ? agentProperties.workspace() : workspace;
        return Path.of(target).toAbsolutePath().normalize();
    }
}
