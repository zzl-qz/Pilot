package com.pilot.server.permission;

import java.time.Duration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.model.ModelClient;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.store.PilotDataDir;

/** 审批注册表、可选 Guardian 只读审批服务与工作区钩子指纹信任存储。等待超时按拒绝处理。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GuardianApprovalProperties.class)
public class ApprovalConfiguration {
    @Bean
    ApprovalBroker approvalBroker(AgentProperties properties) {
        return new InMemoryApprovalBroker(Duration.ofSeconds(properties.approvalTimeoutSeconds()));
    }

    @Bean
    GuardianApprovalService guardianApprovalService(GuardianApprovalProperties guardianProperties,
        ObjectProvider<ModelClient> modelClient, ObjectProvider<ModelSettings> modelSettings) {
        return new GuardianApprovalService(guardianProperties, modelClient.getIfAvailable(),
            modelSettings.getIfAvailable());
    }

    @Bean
    HookTrustStore hookTrustStore(PilotDataDir dataDir) {
        return new HookTrustStore(dataDir.file("hook-trust.json"));
    }
}
