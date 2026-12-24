package com.pilot.server.permission;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.kit.util.Checks;

/**
 * 权限网关装配；健康检查与设置接口共享同一生效权限档位。
 */
@Configuration(proxyBeanMethods = false)
public class PermissionConfiguration {

    /** 检查权限时再读取当前设置，用户切换权限后不用重建整个服务。 */
    @Bean
    PermissionGate permissionGate(PermissionSettings settings) {
        Checks.isNotNull(settings, "settings 不能为空");
        return new PolicyPermissionGate(settings::mode, settings::sandboxEnabled);
    }
}
