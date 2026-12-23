package com.pilot.core.event;

import com.pilot.core.util.WireEnum;

/**
 * 运行非正常结束原因码（枚举名直接作为线上事件与接口协议字符串，新增原因码统一登记于此）
 */
public enum RunFailureCode implements WireEnum {

    // 循环自身判定的停止原因
    CANCELLED,
    BUDGET_EXHAUSTED,
    CONTEXT_TOO_LARGE,
    MODEL_ERROR,
    MODEL_NETWORK,
    MODEL_INCOMPLETE,
    MODEL_REPEATED,
    OUTPUT_LIMIT,
    MAX_STEPS,
    TASK_INCOMPLETE,
    NO_PROGRESS,
    WAITING,
    HOOK_BLOCKED,

    // 任务策略要求停止的原因（名称与任务状态对齐）
    NEED_INPUT,
    BLOCKED,
    BUDGET_LIMITED,
    REVIEW_UNAVAILABLE,
    VERIFICATION_FAILED,

    // 服务端运行管理产生的停止原因
    PAUSED,
    INTERRUPTED,
    INTERNAL_ERROR,
    START_FAILED,
    QUEUE_START_FAILED
}
