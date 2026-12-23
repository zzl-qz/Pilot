package com.pilot.core.event;

import com.pilot.kit.util.Copies;

/**
 * YAML 流水线阶段与节点实时进度事件，驱动前端流水线视图与卡点定位
 */
public record PipelineUpdated(
        String pipelineId,
        String pipelineName,
        String status,
        int stepIndex,
        int totalSteps,
        String stepName,
        String stepType,
        String stepStatus,
        int attempt,
        long durationMs,
        String summary,
        String waitingApprovalCallId) implements SessionEvent {

    public PipelineUpdated {
        pipelineId = Copies.text(pipelineId);
        pipelineName = Copies.text(pipelineName);
        status = Copies.text(status);
        stepName = Copies.text(stepName);
        stepType = Copies.text(stepType);
        stepStatus = Copies.text(stepStatus);
        summary = Copies.text(summary);
        waitingApprovalCallId = Copies.text(waitingApprovalCallId);
    }

    @Override
    public EventType type() {
        return EventType.PIPELINE_UPDATED;
    }
}
