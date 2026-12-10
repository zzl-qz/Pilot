package com.pilot.server.security;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * 业务接口集成测试辅助配置：为 {@code MockMvc} 附加真实 {@link LocalControlGuard} 运行时令牌头，
 * 模拟已登录工作台的合法请求，同时保持 {@link RemoteAccessFilter} 与 Fail-Closed 防线全程真实生效。
 */
@TestConfiguration(proxyBeanMethods = false)
public class LocalControlTestConfig {
    @Bean
    MockMvcBuilderCustomizer localControlTokenHeader(LocalControlGuard guard) {
        return builder -> builder
            .defaultRequest(MockMvcRequestBuilders.get("/").header(LocalControlGuard.HEADER_NAME, guard.token()));
    }
}
