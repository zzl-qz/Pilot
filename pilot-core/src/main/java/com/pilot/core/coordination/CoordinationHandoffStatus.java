package com.pilot.core.coordination;

/**
 * 任务交接状态：目标会话可接受或拒绝，超过待办期限后自动转为 EXPIRED
 */
public enum CoordinationHandoffStatus {
    PENDING,
    ACCEPTED,
    DECLINED,
    EXPIRED;

    public boolean open() {
        return this == PENDING;
    }
}
