package com.pilot.server.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.tool.code.LspPool;

/**
 * 工作区语言服务器实例池装配：IDE 导航、实时诊断与 Agent 工具共享同一实例池。
 */
@Configuration(proxyBeanMethods = false)
public class LspPoolConfiguration {

    /** 注册带优雅关闭钩子的共享语言服务器实例池 */
    @Bean(destroyMethod = "close")
    public LspPool lspPool() {
        return new LspPool();
    }
}
