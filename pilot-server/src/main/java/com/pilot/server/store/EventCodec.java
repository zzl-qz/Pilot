package com.pilot.server.store;

import org.springframework.stereotype.Component;

import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.ArbitrationRequired;
import com.pilot.core.event.ArbitrationResolved;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.AssistantDelta;
import com.pilot.core.event.AssistantPreview;
import com.pilot.core.event.AssistantReasoning;
import com.pilot.core.event.ContextCompacted;
import com.pilot.core.event.ExecutionUpdated;
import com.pilot.core.event.ModelRequestCompleted;
import com.pilot.core.event.MultiAgentBudgetUpdated;
import com.pilot.core.event.PlanUpdated;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunRetrying;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunSteered;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SandboxDiffReady;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.event.TaskUpdated;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

/**
 * 事件 <-> 数据库行的编解码。
 *
 * <p>库里存 {@code type} + {@code payload}，读回时按 type 派发到具体事件类，
 * 避免依赖 Jackson 多态注解，也让表结构对 SSE 协议本身无感知。
 */
@Component
@RequiredArgsConstructor
public class EventCodec {
    private final ObjectMapper mapper;

    public String encode(SessionEvent event) {
        return mapper.writeValueAsString(event);
    }

    public String encodeValue(Object value) {
        return value == null ? null : mapper.writeValueAsString(value);
    }

    public SessionEvent decode(String type, String payload) {
        Class<? extends SessionEvent> target = switch (type) {
            case "run.started" -> RunStarted.class;
            case "run.usage" -> RunUsageUpdated.class;
            case "model.request" -> ModelRequestCompleted.class;
            case "execution.updated" -> ExecutionUpdated.class;
            case "assistant.delta" -> AssistantDelta.class;
            case "assistant.block" -> AssistantBlockEvent.class;
            case "assistant.block.preview" -> AssistantBlockPreview.class;
            // 预览正常不落库；旧版本曾把「作废预览」写进事件表，这里保证历史回放不至于整条会话读不出来
            case "assistant.preview" -> AssistantPreview.class;
            case "assistant.reasoning" -> AssistantReasoning.class;
            case "context.compacted" -> ContextCompacted.class;
            case "plan.updated" -> PlanUpdated.class;
            case "run.steered" -> RunSteered.class;
            case "run.continued" -> RunContinued.class;
            case "run.retrying" -> RunRetrying.class;
            case "subagent.started" -> SubagentStarted.class;
            case "subagent.finished" -> SubagentFinished.class;
            case "task.updated" -> TaskUpdated.class;
            case "multi.budget" -> MultiAgentBudgetUpdated.class;
            case "sandbox.diff" -> SandboxDiffReady.class;
            case "arbitration.required" -> ArbitrationRequired.class;
            case "arbitration.resolved" -> ArbitrationResolved.class;
            case "run.cancelled" -> RunCancelled.class;
            case "tool.started" -> ToolStarted.class;
            case "tool.completed" -> ToolCompleted.class;
            case "approval.required" -> ApprovalRequired.class;
            case "approval.resolved" -> ApprovalResolved.class;
            case "run.completed" -> RunCompleted.class;
            case "run.failed" -> RunFailed.class;
            case "run.ended" -> RunEnded.class;
            default -> null;
        };
        if (target == null) {
            return null;
        }
        // 历史事件不会带上后来新增的字段：Jackson 3 默认对原生类型字段缺省即报错，
        // 这里按 reader 放宽，让老事件继续能读，而不是整条会话的 SSE 回放直接 500
        return mapper.readerFor(target).without(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).readValue(payload);
    }
}
