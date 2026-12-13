package com.pilot.core.exec;

import java.util.Locale;

/**
 * 命令沙箱模式，和 DSH 的会话级模式对齐：只读、工作区可写、完全访问。
 *
 * <p>默认是 {@link #WORKSPACE_WRITE}：命令只能在 OS 沙箱内写工作区、构建缓存与本次私有临时目录。
 * {@link #READ_ONLY} 连工作区也不授权写入；{@link #DANGER_FULL_ACCESS} 不套沙箱，只在用户显式
 * 选择或单次审批放行时使用。
 */
public enum SandboxMode {
    READ_ONLY("只读", "命令只能读，工作区与缓存都不可写"), WORKSPACE_WRITE("工作区可写", "工作区、构建缓存与本次私有临时目录可写，其它位置只读"),
    DANGER_FULL_ACCESS("完全访问", "不套 OS 沙箱，命令直接在本机执行");

    private final String label;
    private final String hint;

    SandboxMode(String label, String hint) {
        this.label = label;
        this.hint = hint;
    }

    public String label() {
        return label;
    }

    public String hint() {
        return hint;
    }

    /** 是否需要套上 OS 沙箱：只有完全访问模式不套。 */
    public boolean sandboxed() {
        return this != DANGER_FULL_ACCESS;
    }

    /** 是否允许写工作区：只读模式不允许。 */
    public boolean workspaceWritable() {
        return this == WORKSPACE_WRITE;
    }

    /** 解析持久化值；空值或无法识别时回退，不抛异常。 */
    public static SandboxMode parse(String raw, SandboxMode fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String normalized = raw.strip().toUpperCase(Locale.ROOT).replace('-', '_');
        for (SandboxMode mode : values()) {
            if (mode.name().equals(normalized)) {
                return mode;
            }
        }
        return fallback;
    }
}
