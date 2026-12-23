package com.pilot.server.store;

import org.springframework.stereotype.Component;

import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.ContextCompacted;
import com.pilot.core.event.ExecutionUpdated;
import com.pilot.core.event.HypothesisUpdated;
import com.pilot.core.event.ModelPhaseChanged;
import com.pilot.core.event.ModelRequestCompleted;
import com.pilot.core.event.PipelineUpdated;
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
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

/**
 * 会话事件与数据库载荷的 JSON 编解码器：库中分别存 type 与 payload，读取时按事件名显式派发，
 * 避免耦合 Jackson 多态注解并兼容历史缺字段事件的反序列化
 */
@Component
public class EventCodec {

    private final ObjectMapper mapper; // Jackson JSON 映射器

    public EventCodec(ObjectMapper mapper) {
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    public String encode(SessionEvent event) {
        return mapper.writeValueAsString(event);
    }

    public String encodeValue(Object value) {
        return value == null ? null : mapper.writeValueAsString(value);
    }

    /** 按事件类型名解码载荷；未知历史事件类型返回 null 以便回放跳过 */
    public SessionEvent decode(String type, String payload) {
        if (type == null) {
            return null;
        }
        Class<? extends SessionEvent> target = switch (type) {
            case "run.started" -> RunStarted.class;
            case "run.usage" -> RunUsageUpdated.class;
            case "model.request" -> ModelRequestCompleted.class;
            case "execution.updated" -> ExecutionUpdated.class;
            case "assistant.block" -> AssistantBlockEvent.class;
            case "assistant.block.preview" -> AssistantBlockPreview.class;
            case "context.compacted" -> ContextCompacted.class;
            case "plan.updated" -> PlanUpdated.class;
            case "run.steered" -> RunSteered.class;
            case "run.continued" -> RunContinued.class;
            case "run.retrying" -> RunRetrying.class;
            case "subagent.started" -> SubagentStarted.class;
            case "subagent.finished" -> SubagentFinished.class;
            case "run.cancelled" -> RunCancelled.class;
            case "tool.started" -> ToolStarted.class;
            case "tool.completed" -> ToolCompleted.class;
            case "approval.required" -> ApprovalRequired.class;
            case "approval.resolved" -> ApprovalResolved.class;
            case "pipeline.updated" -> PipelineUpdated.class;
            case "model.phase" -> ModelPhaseChanged.class;
            case "hypothesis.updated" -> HypothesisUpdated.class;
            case "run.completed" -> RunCompleted.class;
            case "run.failed" -> RunFailed.class;
            case "run.ended" -> RunEnded.class;
            default -> null;
        };
        if (target == null) {
            return null;
        }
        // 历史事件不含后来新增的原生字段，按 reader 放宽空原生类型检查，避免整条会话 SSE 回放失败
        return mapper.readerFor(target).without(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).readValue(payload);
    }
}
