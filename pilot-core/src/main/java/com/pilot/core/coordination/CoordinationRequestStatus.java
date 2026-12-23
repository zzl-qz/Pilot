package com.pilot.core.coordination;

/**
 * 协作请求状态：目标会话可接受或拒绝，发起会话可撤销，超时后自动转为 EXPIRED
 */
public enum CoordinationRequestStatus {
    PENDING,
    ACCEPTED,
    DECLINED,
    WITHDRAWN,
    EXPIRED;

    public boolean open() {
        return this == PENDING;
    }
}
