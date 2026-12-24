package com.pilot.server.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.exec.ExecutionIsolation;
import com.pilot.core.exec.ExecutionLimits;
import com.pilot.core.exec.ExecutionSettings;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

/**
 * 命令执行隔离装配；配置为 container 但容器不可用时不静默退回本地，保持 degraded 状态以暴露诊断原因。
 */
@Configuration(proxyBeanMethods = false)
public class ExecutionConfiguration {

    private static final String COMMAND_NETWORK_PROPERTY = "pilot.execution.command-network"; // 命令网络访问系统属性键

    /** 显式指定的联网开关优先，内存、CPU 和进程数再按允许的下限补齐。 */
    @Bean
    ExecutionSettings executionSettings(PilotDataDir dataDir,
        @Value("${pilot.execution.isolation:local}") String isolation,
        @Value("${pilot.execution.image:" + ExecutionSettings.DEFAULT_CONTAINER_IMAGE + "}") String image,
        @Value("${pilot.execution.runtime:}") String runtime,
        @Value("${pilot.execution.network:false}") boolean network,
        @Value("${pilot.execution.command-network:true}") boolean commandNetwork,
        @Value("${pilot.execution.memory-mb:" + ExecutionLimits.DEFAULT_MEMORY_MB + "}") int memoryMb,
        @Value("${pilot.execution.cpus:" + ExecutionLimits.DEFAULT_CPUS + "}") double cpus,
        @Value("${pilot.execution.pids-limit:" + ExecutionLimits.DEFAULT_PIDS + "}") int pidsLimit,
        @Value("${pilot.execution.timeout-seconds:" + ExecutionLimits.DEFAULT_TIMEOUT_SECONDS
            + "}") int timeoutSeconds) {
        Checks.isNotNull(dataDir, "dataDir 不能为空");
        if (System.getProperty(COMMAND_NETWORK_PROPERTY) == null) {
            System.setProperty(COMMAND_NETWORK_PROPERTY, Boolean.toString(commandNetwork));
        }
        ExecutionLimits limits = new ExecutionLimits(timeoutSeconds, ExecutionLimits.defaults().maxOutputBytes(),
            Math.max(ExecutionLimits.MIN_MEMORY_MB, memoryMb), Math.max(0.1, cpus),
            Math.max(ExecutionLimits.MIN_PIDS, pidsLimit));
        return new ExecutionSettings(ExecutionIsolation.parse(isolation), image, runtime, network, limits,
            dataDir.file("build-cache"));
    }

    @Bean
    ExecutionBackends.Selection executionSelection(ExecutionSettings settings) {
        return ExecutionBackends.select(Checks.isNotNull(settings, "settings 不能为空"));
    }
}
