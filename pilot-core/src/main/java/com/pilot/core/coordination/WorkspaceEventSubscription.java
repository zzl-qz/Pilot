package com.pilot.core.coordination;

/**
 * 单个工作区事件订阅句柄：关闭后停止投递并保留关闭原因与消费游标
 */
public interface WorkspaceEventSubscription {

    boolean isClosed();

    /**
     * 订阅关闭原因（如 closed、queue_overflow、delivery_error）
     */
    String closeReason();

    /**
     * 已投递给订阅者的最后一个事件序号
     */
    long cursor();

    /**
     * 累计已投递事件条数
     */
    long deliveredCount();

    void close();
}
