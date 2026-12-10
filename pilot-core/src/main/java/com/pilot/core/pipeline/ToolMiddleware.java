// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.pipeline;

import com.pilot.core.ledger.ToolOutcome;

/**
 * 工具执行链上的单个横切职责节点（如参数校验、权限拦截、审计记账、写后诊断）。
 */
@FunctionalInterface
public interface ToolMiddleware {
    /** 下一步执行句柄。 */
    @FunctionalInterface
    interface NextStep {
        ToolOutcome proceed(ToolInvocation invocation);
    }

    /**
     * 拦截并处理一次工具调用；可放行至 {@code nextStep}，也可直接短路返回结构化结果。
     *
     * <p>示例：
     * <pre>{@code
     * ToolMiddleware guard = (invocation, next) -> next.proceed(invocation);
     * }</pre>
     */
    ToolOutcome intercept(ToolInvocation invocation, NextStep nextStep);
}
