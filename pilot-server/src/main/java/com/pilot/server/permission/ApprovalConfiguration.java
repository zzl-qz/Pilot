package com.pilot.server.permission;

import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.PilotDataDir;

/** 审批注册表与工作区钩子指纹信任存储。等待超时按拒绝处理。 */
@Configuration(proxyBeanMethods = false)
public class ApprovalConfiguration {
    @Bean
    ApprovalBroker approvalBroker(AgentProperties properties) {
        return new InMemoryApprovalBroker(Duration.ofSeconds(properties.approvalTimeoutSeconds()));
    }

    @Bean
    HookTrustStore hookTrustStore(PilotDataDir dataDir) {
        return new HookTrustStore(dataDir.file("hook-trust.json"));
    }
}
