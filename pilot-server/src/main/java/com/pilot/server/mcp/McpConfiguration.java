package com.pilot.server.mcp;

import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.mcp.McpManager;
import com.pilot.core.mcp.McpTrustStore;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.kit.util.Checks;
import com.pilot.server.plugin.PluginBundleService;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

/**
 * MCP 服务器装配配置：合并工作区 {@code .mcp.json}、用户级 {@code mcp.json} 与已启用插件包配置，
 * 并将内置 Node 目录前置到子进程 PATH，同时挂载 {@code mcp-trust.json} 信任存储。
 */
@Configuration
public class McpConfiguration {

    @Bean(destroyMethod = "close")
    public McpManager mcpManager(ObjectMapper mapper, PilotDataDir dataDir,
        ObjectProvider<PluginBundleService> pluginBundles) {
        Checks.isNotNull(mapper, "mapper 不能为空");
        Checks.isNotNull(dataDir, "dataDir 不能为空");
        Checks.isNotNull(pluginBundles, "pluginBundles 不能为空");

        McpTrustStore trustStore = new McpTrustStore(mapper, dataDir.file("mcp-trust.json"));
        McpManager manager = new McpManager(mapper, dataDir.file("mcp.json"), dataDir.file("mcp-logs"),
            RuntimeEnvironment::bundledBinPath, trustStore);
        PluginBundleService bundles = pluginBundles.getIfAvailable();
        if (bundles != null) {
            manager
                .withExtraConfigs(workspace -> workspace == null ? List.of() : bundles.activeMcpConfigFiles(workspace));
        }
        return manager;
    }
}
