package com.pilot.core.event;

/**
 * 会话事件负载封闭接口（各实现类声明载荷字段与对应 EventType，由信封统一映射为线上事件名）
 */
public sealed interface SessionEvent permits
        ExecutionUpdated,
        RunStarted,
        RunUsageUpdated,
        ModelRequestCompleted,
        AssistantBlockEvent,
        AssistantBlockPreview,
        ContextCompacted,
        PlanUpdated,
        RunSteered,
        RunContinued,
        RunRetrying,
        SubagentStarted,
        SubagentFinished,
        ToolStarted,
        ApprovalRequired,
        ApprovalResolved,
        ToolCompleted,
        PipelineUpdated,
        ModelPhaseChanged,
        HypothesisUpdated,
        RunFailed,
        RunCompleted,
        RunCancelled,
        RunEnded {

    EventType type();
}
