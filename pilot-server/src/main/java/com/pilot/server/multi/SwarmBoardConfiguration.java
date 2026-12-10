package com.pilot.server.multi;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.multi.swarm.SwarmBoardService;

/** 装配蜂群协同共享消息板（按父会话内存隔离，零外部依赖）。 */
@Configuration(proxyBeanMethods = false)
public class SwarmBoardConfiguration {
    @Bean
    SwarmBoardService swarmBoardService() {
        return new SwarmBoardService();
    }
}
