package com.pilot.core.block;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 助手消息中工具调用块的结构化载体
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AssistantBlockToolCall(
        String callId,
        String name,
        String args,
        String status,
        String body,
        String meta,
        String agentId) {

    // 工具刚开始还没有结果时先显示运行中，没有子任务就不填 agentId
    public AssistantBlockToolCall {
        Checks.isNotBlank(callId, "callId 不能为空");
        Checks.isNotBlank(name, "name 不能为空");
        args = Copies.text(args);
        status = Copies.trimmedOr(status, "run");
        if (agentId != null && agentId.isBlank()) {
            agentId = null;
        }
    }

    public AssistantBlockToolCall withStatus(String nextStatus) {
        return new AssistantBlockToolCall(callId, name, args, nextStatus, body, meta, agentId);
    }

    public AssistantBlockToolCall completed(String nextStatus, String nextBody, String nextMeta) {
        return new AssistantBlockToolCall(callId, name, args, nextStatus, Copies.text(nextBody), nextMeta, agentId);
    }

    public AssistantBlockToolCall compactBody(String compact) {
        return new AssistantBlockToolCall(callId, name, args, status, compact, meta, agentId);
    }
}
