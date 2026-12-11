package com.pilot.core.event;

/**
 * YAML 流水线阶段/节点实时进度事件，驱动前端流水线直播视图与卡点定位。
 */
public record PipelineUpdated(String pipelineId, String pipelineName, String status, int stepIndex, int totalSteps,
    String stepName, String stepType, String stepStatus, int attempt, long durationMs, String summary,
    String waitingApprovalCallId) implements SessionEvent {

    public PipelineUpdated {
        pipelineId = pipelineId == null ? "" : pipelineId;
        pipelineName = pipelineName == null ? "" : pipelineName;
        status = status == null ? "" : status;
        stepName = stepName == null ? "" : stepName;
        stepType = stepType == null ? "" : stepType;
        stepStatus = stepStatus == null ? "" : stepStatus;
        summary = summary == null ? "" : summary;
        waitingApprovalCallId = waitingApprovalCallId == null ? "" : waitingApprovalCallId;
    }

    @Override
    public EventType type() {
        return EventType.PIPELINE_UPDATED;
    }
}
