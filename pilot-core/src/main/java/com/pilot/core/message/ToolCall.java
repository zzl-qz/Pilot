package com.pilot.core.message;

import java.util.Map;

/**
 * 模型发起或历史对话记录中的单次工具调用
 */
public record ToolCall(String callId, String name, Map<String, Object> args) {
}
