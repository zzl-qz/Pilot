package com.pilot.core.event;

/**
 * 会话事件类型（线上名称采用点分隔风格）
 */
public enum EventType {

    RUN_STARTED("run.started"),
    RUN_USAGE_UPDATED("run.usage"),
    MODEL_REQUEST_COMPLETED("model.request"),
    EXECUTION_UPDATED("execution.updated"),
    ASSISTANT_BLOCK("assistant.block"), // 持久化助手消息块（定稿全文、工具块或作废审计）
    ASSISTANT_BLOCK_PREVIEW("assistant.block.preview"), // 临时助手消息块增量，不落库，用于实时打字与断线恢复快照
    CONTEXT_COMPACTED("context.compacted"),
    PLAN_UPDATED("plan.updated"),
    RUN_STEERED("run.steered"),
    RUN_CONTINUED("run.continued"),
    RUN_RETRYING("run.retrying"),
    SUBAGENT_STARTED("subagent.started"),
    SUBAGENT_FINISHED("subagent.finished"),
    TOOL_STARTED("tool.started"),
    APPROVAL_REQUIRED("approval.required"),
    APPROVAL_RESOLVED("approval.resolved"),
    TOOL_COMPLETED("tool.completed"),
    PIPELINE_UPDATED("pipeline.updated"),
    MODEL_PHASE_CHANGED("model.phase"),
    HYPOTHESIS_UPDATED("hypothesis.updated"),
    RUN_FAILED("run.failed"),
    RUN_CANCELLED("run.cancelled"),
    RUN_COMPLETED("run.completed"),
    RUN_ENDED("run.ended"); // 非失败终态：部分交付、阻塞、等待用户、预算用尽等

    private final String wireName; // 线上协议事件名

    EventType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    /**
     * 是否为不落库的临时实时预览事件（gen-schema.mjs 按 this == 常量名解析，勿改写语法形态）
     */
    public boolean ephemeral() {
        return this == ASSISTANT_BLOCK_PREVIEW;
    }
}
