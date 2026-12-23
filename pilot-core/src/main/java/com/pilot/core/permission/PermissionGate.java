package com.pilot.core.permission;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.Tool;

/**
 * 工具执行前的权限检查门禁，供接入层实现 ASK 模式的挂起与恢复
 */
public interface PermissionGate {

    /**
     * 检查本次工具调用是否放行、拒绝或挂起人工审批
     */
    PermissionResult check(ToolCall call, Tool tool);

    /**
     * 是否等价于 {@code AUTO} 完全放行策略；为 true 时调用方可跳过不可逆/confirm 兜底
     */
    default boolean fullyPermissive() {
        return false;
    }

    /**
     * 是否支持在并发批前无副作用预检；标准策略门与工作区规则包装门返回 true，自定义有状态门保持 false
     */
    default boolean supportsParallelPrecheck() {
        return false;
    }
}
