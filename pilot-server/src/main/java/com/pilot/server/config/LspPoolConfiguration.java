package com.pilot.server.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.tool.code.LspPool;

/**
 * 统一装配工作区语言服务器实例池：IDE 导航、实时诊断与 Agent 工具共享同一 {@link LspPool}。
 */
@Configuration(proxyBeanMethods = false)
public class LspPoolConfiguration {

    @Bean(destroyMethod = "close")
    public LspPool lspPool() {
        return new LspPool();
    }
}
