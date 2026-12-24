package com.pilot.core.session.model;

/**
 * 会话最近一轮的状态（终态表示该轮已结束，仍可通过新一轮继续任务）
 */
public enum SessionStatus {

    CREATED,
    RUNNING,
    WAITING_APPROVAL,
    COMPLETED,
    FAILED,
    CANCELLED,
    PAUSED,
    INTERRUPTED;

    // 是否处于本轮已结束状态（完成后用户仍可发新消息开启下一轮）
    public boolean terminal() {
        return this == COMPLETED
                || this == FAILED
                || this == CANCELLED
                || this == PAUSED
                || this == INTERRUPTED;
    }
}
