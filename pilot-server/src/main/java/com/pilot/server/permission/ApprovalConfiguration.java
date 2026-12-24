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
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.store.PilotDataDir;

/**
 * 审批注册表、可选 Guardian 只读审批服务与工作区钩子指纹信任存储装配；等待超时按拒绝处理。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GuardianApprovalProperties.class)
public class ApprovalConfiguration {

    /** 审批不能一直占着任务，等待时长以服务配置为准。 */
    @Bean
    ApprovalBroker approvalBroker(AgentProperties properties) {
        Checks.isNotNull(properties, "properties 不能为空");
        return new InMemoryApprovalBroker(Duration.ofSeconds(properties.approvalTimeoutSeconds()));
    }

    /** 没有接入模型的环境也能启动，是否使用自动审查由审批服务判断。 */
    @Bean
    GuardianApprovalService guardianApprovalService(GuardianApprovalProperties guardianProperties,
        ObjectProvider<ModelClient> modelClient, ObjectProvider<ModelSettings> modelSettings) {
        ModelClient client = modelClient == null ? null : modelClient.getIfAvailable();
        ModelSettings settings = modelSettings == null ? null : modelSettings.getIfAvailable();
        return new GuardianApprovalService(guardianProperties, client, settings);
    }

    @Bean
    HookTrustStore hookTrustStore(PilotDataDir dataDir) {
        Checks.isNotNull(dataDir, "dataDir 不能为空");
        return new HookTrustStore(dataDir.file("hook-trust.json"));
    }
}
