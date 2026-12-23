package com.pilot.core.coordination;

/**
 * 工作区协调事件发布入口：负责分配单调序号、写入有界缓存并分发给活跃订阅
 */
public interface WorkspaceEventPublisher {

    /**
     * 发布一条事件并返回带有序号与时间戳的不可变事件
     */
    WorkspaceCoordinationEvent publish(WorkspaceEventDraft draft);
}
