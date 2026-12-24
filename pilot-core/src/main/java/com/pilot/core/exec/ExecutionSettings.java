package com.pilot.core.exec;

import java.nio.file.Path;

/**
 * 执行隔离配置：声明期望隔离级别、容器镜像、容器运行时（docker/podman）、网络开关、资源上限与缓存根目录。
 */
public record ExecutionSettings(ExecutionIsolation isolation, String image, String containerRuntime, boolean network,
        ExecutionLimits limits, Path cacheRoot) {

    public static final String DEFAULT_CONTAINER_IMAGE = "eclipse-temurin:25-jdk"; // 容器模式未指定镜像时的默认 JDK 镜像

    /** 兜底规整空配置项，默认落回本地隔离与标准资源上限 */
    public ExecutionSettings {
        isolation = isolation == null ? ExecutionIsolation.LOCAL : isolation;
        image = image == null ? "" : image.strip();
        containerRuntime = containerRuntime == null ? "" : containerRuntime.strip();
        limits = limits == null ? ExecutionLimits.defaults() : limits;
    }

    /** 不启用独立依赖缓存根目录的便捷构造 */
    public ExecutionSettings(ExecutionIsolation isolation, String image, String containerRuntime, boolean network,
            ExecutionLimits limits) {
        this(isolation, image, containerRuntime, network, limits, null);
    }

    /** 返回默认的本机无隔离配置 */
    public static ExecutionSettings local() {
        return new ExecutionSettings(ExecutionIsolation.LOCAL, "", "", false, ExecutionLimits.defaults());
    }

    /**
     * 读取系统属性（pilot.execution.*）覆盖，便于本机与 CI 切换
     */
    public static ExecutionSettings fromSystemProperties() {
        String isolation = System.getProperty("pilot.execution.isolation", "local");
        return new ExecutionSettings(ExecutionIsolation.parse(isolation),
                System.getProperty("pilot.execution.image", ""),
                System.getProperty("pilot.execution.runtime", ""),
                Boolean.parseBoolean(System.getProperty("pilot.execution.network", "false")),
                ExecutionLimits.defaults());
    }

    public ExecutionSettings withNetwork(boolean allowed) {
        return new ExecutionSettings(isolation, image, containerRuntime, allowed, limits, cacheRoot);
    }

    public ExecutionSettings withLimits(ExecutionLimits newLimits) {
        return new ExecutionSettings(isolation, image, containerRuntime, network, newLimits, cacheRoot);
    }
}
