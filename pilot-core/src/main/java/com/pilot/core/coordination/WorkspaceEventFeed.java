package com.pilot.core.coordination;

import java.util.function.Consumer;

/**
 * 工作区实时事件订阅接口：先补齐游标之后的历史事件，再持续投递实时事件，保证有序且不重复
 */
public interface WorkspaceEventFeed {

    /**
     * 订阅指定协调范围内游标之后的事件；超过订阅数上限时抛出 IllegalStateException
     */
    WorkspaceEventSubscription subscribe(ProjectCoordinationScope scope, long afterSequence,
        Consumer<WorkspaceCoordinationEvent> listener);

    /**
     * 返回当前活跃订阅数量
     */
    int subscriptionCount();
}
