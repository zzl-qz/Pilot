package com.pilot.core.permission;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.Tool;

/** 工具执行前的权限检查。接入层在 Sprint 3 用它实现 ASK 模式的挂起与恢复。 */
public interface PermissionGate {
    PermissionResult check(ToolCall call, Tool tool);

    /** {@code AUTO} 等价策略：调用方可以把不可逆/confirm 兜底一起跳过。 */
    default boolean fullyPermissive() {
        return false;
    }

    /** 是否支持在并发批前无副作用预检；标准策略门与工作区规则包装门返回 true，自定义有状态门保持 false。 */
    default boolean supportsParallelPrecheck() {
        return false;
    }
}
