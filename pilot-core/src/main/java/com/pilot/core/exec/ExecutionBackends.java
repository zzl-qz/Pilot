package com.pilot.core.exec;

/**
 * 按配置选择执行后端：请求容器隔离但容器不可用时绝不静默降级，显式返回 degraded=true 与原因供调用方展示。
 */
public final class ExecutionBackends {

    private ExecutionBackends() {
    }

    /**
     * 执行后端选择结果（backend 为实际后端，requested 为期望隔离级别，degraded 标示是否发生降级）
     */
    public record Selection(ExecutionBackend backend, ExecutionIsolation requested, boolean degraded, String reason,
            ExecutionSettings settings) {
        public Selection {
            settings = settings == null ? ExecutionSettings.local() : settings;
        }

        public boolean isolated() {
            return backend.isolation() == ExecutionIsolation.CONTAINER;
        }

        /** 返回面向用户与日志的隔离状态一句话说明 */
        public String describe() {
            return isolated()
                    ? "已启用容器隔离（" + backend.id() + "）"
                    : "未启用系统级隔离：" + (degraded ? reason : "当前配置为本地执行");
        }
    }

    /** 按隔离配置挑选执行后端；要求容器但容器不可用时回退本地并显式标出 degraded */
    public static Selection select(ExecutionSettings settings) {
        ExecutionSettings effective = settings == null ? ExecutionSettings.local() : settings;
        if (effective.isolation() != ExecutionIsolation.CONTAINER) {
            return new Selection(new LocalExecutionBackend(EnvironmentSanitizer.defaults()), ExecutionIsolation.LOCAL,
                    false, "", effective);
        }
        ContainerExecutionBackend container = new ContainerExecutionBackend(effective.containerRuntime(),
                effective.image(), "/workspace", "");
        if (container.available()) {
            return new Selection(container, ExecutionIsolation.CONTAINER, false, "", effective);
        }
        return new Selection(new LocalExecutionBackend(EnvironmentSanitizer.defaults()), ExecutionIsolation.CONTAINER,
                true, container.unavailableReason(), effective);
    }
}
