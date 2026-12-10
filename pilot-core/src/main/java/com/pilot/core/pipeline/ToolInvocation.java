// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.pipeline;

import java.util.Map;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 单次工具调用的不可变入参快照，沿中间件管道传递。
 */
public record ToolInvocation(String callId, String toolName, Map<String, Object> arguments, boolean isReadOnly) {
    public ToolInvocation {
        String rawCallId = callId;
        String rawToolName = toolName;
        callId = Checks.isNotBlank(rawCallId, () -> new IllegalArgumentException(
            "Invalid callId \"%s\": expected non-blank call identifier".formatted(rawCallId)));
        toolName = Checks.isNotBlank(rawToolName, () -> new IllegalArgumentException(
            "Invalid toolName \"%s\": expected non-blank tool name".formatted(rawToolName)));
        arguments = Copies.map(arguments);
    }
}
