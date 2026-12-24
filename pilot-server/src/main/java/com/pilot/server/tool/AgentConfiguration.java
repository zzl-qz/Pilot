package com.pilot.server.tool;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

/**
 * 工具与命令运行时装配配置：工具集按会话工作区由 {@link WorkspaceToolFactory} 动态构建。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(WebSearchProperties.class)
public class AgentConfiguration {

    /** 后台命令的记录放在应用数据目录，切换项目时仍由同一个管理器查找。 */
    @Bean(destroyMethod = "close")
    CommandTaskManager commandTaskManager(PilotDataDir data, ObjectMapper mapper) {
        Checks.isNotNull(data, "data 不能为空");
        Checks.isNotNull(mapper, "mapper 不能为空");
        return new CommandTaskManager(data.file("commands"), mapper);
    }

    @Bean(destroyMethod = "close")
    ServiceHarness serviceHarness(CommandTaskManager commandTasks) {
        Checks.isNotNull(commandTasks, "commandTasks 不能为空");
        return new ServiceHarness(commandTasks);
    }

    /** 默认工作区的工具集，供 /api/health 展示可用工具。 */
    @Bean
    ToolRegistry toolRegistry(WorkspaceToolFactory factory) {
        Checks.isNotNull(factory, "factory 不能为空");
        return factory.defaultRegistry();
    }
}
