package com.pilot.core.tool;

import com.pilot.kit.util.Copies;

/**
 * 工具当前运行时可用状态
 * <p>
 * 仅依赖外部运行时的工具（如浏览器、MCP 服务）需要覆盖 {@link Tool#availability()}：
 * 不可用时不进入模型请求与系统提示词；若模型仍按旧上下文调用，执行层返回明确原因避免反复重试。
 */
public record Availability(boolean available, String reason) {

    private static final Availability READY = new Availability(true, ""); // 可用状态单例

    public Availability {
        reason = Copies.trimmed(reason);
        if (!available && reason.isEmpty()) {
            reason = "运行时未就绪";
        }
    }

    public static Availability ready() {
        return READY;
    }

    public static Availability unavailable(String reason) {
        return new Availability(false, reason);
    }
}
