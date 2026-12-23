package com.pilot.core.coordination;

import java.util.List;

/**
 * 工作区历史事件回放接口：按游标拉取协调范围内可见事件，供断线重连续传
 */
public interface WorkspaceEventReplay {

    /**
     * 按序号升序返回大于 afterSequence 且对 scope 可见的事件，最多返回 limit 条
     */
    List<WorkspaceCoordinationEvent> replay(long afterSequence, ProjectCoordinationScope scope, int limit);

    /**
     * 返回已发布的最大事件序号；尚无事件时返回 0
     */
    long latestSequence();

    /**
     * 返回缓存中保留的最早事件序号；客户端游标小于该值时需先重拉快照再续传
     */
    long earliestRetainedSequence();
}
