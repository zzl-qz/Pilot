package com.pilot.core.event;

/**
 * 会话事件负载。实现类只描述负载字段，事件类型由 {@link #type()} 声明，
 * 信封上的 {@code type} 字段由该枚举的线上名称决定。
 */
public sealed interface SessionEvent permits ExecutionUpdated, RunStarted, RunUsageUpdated, ModelRequestCompleted,
    AssistantDelta, AssistantPreview, AssistantReasoning, AssistantBlockEvent, AssistantBlockPreview, ContextCompacted,
    PlanUpdated, RunSteered, RunContinued, RunRetrying, SubagentStarted, SubagentFinished, ToolStarted,
    ApprovalRequired, ApprovalResolved, ToolCompleted, RunFailed, RunCompleted, RunCancelled, RunEnded, TaskUpdated,
    MultiAgentBudgetUpdated, SandboxDiffReady, ArbitrationRequired, ArbitrationResolved {

    EventType type();

    /** 事件信封协议版本，v1 事件默认返回 1，协议 v2 块事件返回 2。 */
    default int protocolVersion() {
        return 1;
    }
}
