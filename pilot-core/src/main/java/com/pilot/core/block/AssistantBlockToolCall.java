package com.pilot.core.block;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.kit.util.Checks;

/** 助手消息中工具调用块的结构化载体。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AssistantBlockToolCall(String callId, String name, String args, String status, String body, String meta,
    String agentId) {

    public AssistantBlockToolCall {
        Checks.isTrue(!(callId == null || callId.isBlank()),
            () -> new IllegalArgumentException("callId must not be blank"));
        Checks.isTrue(!(name == null || name.isBlank()), () -> new IllegalArgumentException("name must not be blank"));
        args = args == null ? "" : args;
        status = status == null || status.isBlank() ? "run" : status.strip();
        if (agentId != null && agentId.isBlank()) {
            agentId = null;
        }
    }

    public AssistantBlockToolCall withStatus(String nextStatus) {
        return new AssistantBlockToolCall(callId, name, args, nextStatus, body, meta, agentId);
    }

    public AssistantBlockToolCall completed(String nextStatus, String nextBody, String nextMeta) {
        return new AssistantBlockToolCall(callId, name, args, nextStatus, nextBody == null ? "" : nextBody, nextMeta,
            agentId);
    }

    public AssistantBlockToolCall compactBody(String compact) {
        return new AssistantBlockToolCall(callId, name, args, status, compact, meta, agentId);
    }
}
