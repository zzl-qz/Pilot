package com.pilot.server.run;

import com.pilot.core.util.WireEnum;

/** 任务契约状态；枚举名即任务文件与接口协议中的持久化字符串。 */
public enum TaskControlStatus implements WireEnum {
    ACTIVE,
    PAUSED,
    INTERRUPTED,
    AWAITING_REVIEW,
    COMPLETED,
    FAILED,
    BLOCKED,
    BUDGET_LIMITED,
    WAITING,
    NEED_INPUT,
    UNVERIFIED,
    NO_PROGRESS,
    REVIEW_UNAVAILABLE,
    VERIFICATION_FAILED
}
