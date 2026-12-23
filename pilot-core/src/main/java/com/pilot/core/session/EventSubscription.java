package com.pilot.core.session;

/**
 * 事件订阅句柄：关闭后停止接收新事件并释放队列预算
 */
@FunctionalInterface
public interface EventSubscription extends AutoCloseable {

    @Override
    void close();

    default String closeReason() {
        return "closed";
    }

    default boolean isClosed() {
        return false;
    }
}
