package com.pilot.core.session.repository;

import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.kit.util.Checks;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 运行检查点存储端口
 * <p>
 * 持久化实现必须保证租约抢占的原子性，确保同一会话任意时刻仅由单个实例推进；
 * 内存实现用于测试与无存储场景，进程重启后不保留状态。
 */
public interface RunCheckpointRepository {

    /**
     * 覆盖保存检查点，由当前租约持有者调用
     */
    void save(RunCheckpoint checkpoint);

    /**
     * 原子创建并抢占起点租约：若 runId 尚不存在则写入起点并由 owner 持有租约；
     * 若已存在且由其他实例持有未过期租约，则不覆盖原有记录并返回 false
     */
    default boolean claimStart(RunCheckpoint checkpoint, Instant now, Duration lease) {
        Checks.isNotNull(checkpoint, "checkpoint 不能为空");
        Instant at = now == null ? Instant.now() : now;
        Optional<RunCheckpoint> existing = find(checkpoint.runId());
        if (existing.isPresent() && existing.get().leasedByOther(checkpoint.owner(), at)) {
            return false;
        }
        if (existing.isEmpty()) {
            save(checkpoint);
        }
        return claimLease(checkpoint.runId(), checkpoint.owner(), at, lease);
    }

    Optional<RunCheckpoint> find(String runId);

    Optional<RunCheckpoint> activeForSession(String sessionId);

    /**
     * 该会话最近一次检查点（不限终态，供 /continue 恢复模式、账本组与延迟工具）
     */
    default Optional<RunCheckpoint> latestForSession(String sessionId) {
        return activeForSession(sessionId);
    }

    /**
     * 所有仍可恢复的检查点（RUNNING / INTERRUPTED / PAUSED），按更新时间升序
     */
    List<RunCheckpoint> resumable();

    /**
     * 原子抢占租约（未指定时长时使用 {@link RunCheckpoint#DEFAULT_LEASE}）；
     * 返回 true 表示当前调用方已持有租约，false 表示其他实例仍持有未过期租约
     */
    boolean claimLease(String runId, String owner, Instant now, Duration lease);

    /**
     * 续租（时长默认值与抢占一致）；返回 false 表示租约已丢失，调用方应停止推进
     */
    boolean renewLease(String runId, String owner, Instant now, Duration lease);

    /**
     * 主动释放当前实例持有的租约，同时保留检查点记录用于诊断
     */
    void releaseLease(String runId, String owner, String status, Instant now);

    /**
     * 新运行启动后将同会话先前遗留的 INTERRUPTED / PAUSED 检查点收敛为 SUPERSEDED，
     * 避免长期阻塞保留策略与恢复视图
     */
    default int retirePriorForSession(String sessionId, String activeRunId) {
        return 0;
    }

    int deleteBySession(String sessionId);
}
