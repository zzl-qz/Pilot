package com.pilot.core.session.repository;

import com.pilot.core.session.model.InterruptedRun;

import java.time.Instant;
import java.util.List;

/**
 * 运行记录存储端口：记录每次运行的起止状态，用于断线后的状态校准与断点续跑
 */
public interface RunRepository {

    void started(String runId, String sessionId, Instant at);

    void finished(String runId, String status, Instant at);

    /**
     * 进程重启后将仍处于 RUNNING 的记录收敛为中断态，并返回受影响的运行列表，
     * 供调用方结合 runId 与 sessionId 在会话事件流中补齐终态
     */
    List<InterruptedRun> markInterrupted(Instant at);

    /**
     * 列出会话名下已有运行 ID，供级联删除时同步清理磁盘快照目录
     */
    default List<String> runIdsBySession(String sessionId) {
        return List.of();
    }

    /**
     * 删除会话时一并清理运行记录，避免 runs 表持续膨胀
     */
    default int deleteBySession(String sessionId) {
        return 0;
    }

    /**
     * 不落盘的空实现，用于无需追踪运行生命周期的场景
     */
    static RunRepository noop() {
        // 起止记录静默丢弃、重启巡检返回空列表，供不追踪运行记录的场景占位
        return new RunRepository() {
            @Override
            public void started(String runId, String sessionId, Instant at) {
            }

            @Override
            public void finished(String runId, String status, Instant at) {
            }

            @Override
            public List<InterruptedRun> markInterrupted(Instant at) {
                return List.of();
            }
        };
    }
}
