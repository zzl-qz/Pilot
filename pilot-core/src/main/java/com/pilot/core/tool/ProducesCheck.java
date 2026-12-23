package com.pilot.core.tool;

import com.pilot.core.message.ToolCall;

/**
 * 会产生验证结果的工具实现该接口（如执行构建或测试的命令工具），摘要会汇总进 run.completed.checks
 */
public interface ProducesCheck {

    /**
     * 提取一行验证摘要（如 {@code mvn -q test → exit 0}）；无可汇总信息时返回 null
     */
    String checkSummary(ToolCall call, String result);
}
