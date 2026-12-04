package com.pilot.core.event;

/**
 * v1 事件类型。线上名称使用点分隔风格（与 Codex App Server 的事件命名习惯一致）。
 */
public enum EventType {
    RUN_STARTED("run.started"), RUN_USAGE_UPDATED("run.usage"), MODEL_REQUEST_COMPLETED("model.request"),
    EXECUTION_UPDATED("execution.updated"), ASSISTANT_DELTA("assistant.delta"),
    /** 只推给当前界面，不落库。刷新之后以落库的 assistant.delta 为准。 */
    ASSISTANT_PREVIEW("assistant.preview"),
    /** 模型推理增量。和预览一样只推给当前界面，不写入会话历史。 */
    ASSISTANT_REASONING("assistant.reasoning"),
    /** 协议 v2 持久化助手消息块（定稿全文、工具块或作废审计）。 */
    ASSISTANT_BLOCK("assistant.block"),
    /** 协议 v2 临时助手消息块增量，不落库，用于实时打字与断线恢复快照。 */
    ASSISTANT_BLOCK_PREVIEW("assistant.block.preview"), CONTEXT_COMPACTED("context.compacted"),
    PLAN_UPDATED("plan.updated"), RUN_STEERED("run.steered"), RUN_CONTINUED("run.continued"),
    RUN_RETRYING("run.retrying"), SUBAGENT_STARTED("subagent.started"), SUBAGENT_FINISHED("subagent.finished"),
    TASK_UPDATED("task.updated"), MULTI_AGENT_BUDGET_UPDATED("multi.budget"), SANDBOX_DIFF("sandbox.diff"),
    ARBITRATION_REQUIRED("arbitration.required"), ARBITRATION_RESOLVED("arbitration.resolved"),
    TOOL_STARTED("tool.started"), APPROVAL_REQUIRED("approval.required"), APPROVAL_RESOLVED("approval.resolved"),
    TOOL_COMPLETED("tool.completed"), RUN_FAILED("run.failed"), RUN_CANCELLED("run.cancelled"),
    RUN_COMPLETED("run.completed"),
    /** 非失败终态：部分交付、阻塞、等待用户、预算用尽等。 */
    RUN_ENDED("run.ended");

    private final String wireName;

    EventType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    /** 是否为不落库的临时实时预览事件。 */
    public boolean ephemeral() {
        return this == ASSISTANT_PREVIEW || this == ASSISTANT_REASONING || this == ASSISTANT_BLOCK_PREVIEW;
    }
}
