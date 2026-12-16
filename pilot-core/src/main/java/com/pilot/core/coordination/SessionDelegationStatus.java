package com.pilot.core.coordination;

/**
 * 多会话主从任务委派的生命周期状态。
 *
 * <p>{@link #active()} 与 {@link #terminal()} 构成完备划分：只有终态才算彻底收口并可被历史淘汰，
 * 停滞（{@link #STALLED}）与中断（{@link #INTERRUPTED}）仍视为活跃委派，参与防环、深度与扇出护栏。
 */
public enum SessionDelegationStatus {
    PENDING, DISPATCHED, RUNNING, WAITING_APPROVAL, STALLED, COMPLETED, FAILED, INTERRUPTED, CANCELLED;

    /** 委派是否尚未进入终态（仍占用扇出配额、参与防环与看门狗巡检）。 */
    public boolean active() {
        return this == PENDING || this == DISPATCHED || this == RUNNING || this == WAITING_APPROVAL || this == STALLED
            || this == INTERRUPTED;
    }

    /** 委派是否已进入终态（完成后不再被状态同步或取消覆写）。 */
    public boolean terminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED;
    }
}
