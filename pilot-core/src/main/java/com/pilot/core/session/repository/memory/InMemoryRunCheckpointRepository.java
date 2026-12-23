package com.pilot.core.session.repository.memory;

import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.repository.RunCheckpointRepository;
import com.pilot.kit.util.Checks;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 运行检查点内存实现，供单元测试与无落盘模式使用
 * <p>
 * 语义与持久化实现保持一致，通过对象监视器锁保证租约抢占与更新的原子性。
 */
public class InMemoryRunCheckpointRepository implements RunCheckpointRepository {

    private static final Comparator<RunCheckpoint> BY_UPDATED_AT = Comparator.comparing(RunCheckpoint::updatedAt); // 按更新时间升序排列

    private final Map<String, RunCheckpoint> checkpoints = new LinkedHashMap<>(); // runId -> 检查点快照

    @Override
    public synchronized void save(RunCheckpoint checkpoint) {
        Checks.isNotNull(checkpoint, "checkpoint 不能为空");
        checkpoints.put(checkpoint.runId(), checkpoint);
    }

    @Override
    public synchronized boolean claimStart(RunCheckpoint checkpoint, Instant now, Duration lease) {
        Checks.isNotNull(checkpoint, "checkpoint 不能为空");
        Instant at = resolveNow(now);

        // 1. 首次写入时不预设租约，避免覆盖其他实例已持有的有效记录
        checkpoints.putIfAbsent(checkpoint.runId(),
                withLeaseState(checkpoint, checkpoint.status(), null, null, at));

        // 2. 统一交由 claimLease 原子校验并授予租约
        return claimLease(checkpoint.runId(), checkpoint.owner(), at, lease);
    }

    @Override
    public synchronized Optional<RunCheckpoint> find(String runId) {
        return runId == null ? Optional.empty() : Optional.ofNullable(checkpoints.get(runId));
    }

    @Override
    public synchronized Optional<RunCheckpoint> activeForSession(String sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        return checkpoints.values().stream()
                .filter(checkpoint -> checkpoint.sessionId().equals(sessionId))
                .filter(RunCheckpoint::resumable)
                .max(BY_UPDATED_AT);
    }

    @Override
    public synchronized Optional<RunCheckpoint> latestForSession(String sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        return checkpoints.values().stream()
                .filter(checkpoint -> checkpoint.sessionId().equals(sessionId))
                .max(BY_UPDATED_AT);
    }

    @Override
    public synchronized List<RunCheckpoint> resumable() {
        return checkpoints.values().stream()
                .filter(RunCheckpoint::resumable)
                .sorted(BY_UPDATED_AT)
                .toList();
    }

    @Override
    public synchronized boolean claimLease(String runId, String owner, Instant now, Duration lease) {
        RunCheckpoint checkpoint = runId == null ? null : checkpoints.get(runId);
        Instant at = resolveNow(now);
        if (checkpoint == null || checkpoint.leasedByOther(owner, at)) {
            return false;
        }
        checkpoints.put(runId, withLeaseState(checkpoint, checkpoint.status(), owner,
                RunCheckpoint.leaseExpiry(at, lease), at));
        return true;
    }

    @Override
    public synchronized boolean renewLease(String runId, String owner, Instant now, Duration lease) {
        RunCheckpoint checkpoint = runId == null ? null : checkpoints.get(runId);
        if (checkpoint == null || checkpoint.owner() == null || !checkpoint.owner().equals(owner)) {
            return false;
        }
        checkpoints.put(runId, checkpoint.heartbeat(owner, now, lease));
        return true;
    }

    @Override
    public synchronized void releaseLease(String runId, String owner, String status, Instant now) {
        RunCheckpoint checkpoint = runId == null ? null : checkpoints.get(runId);
        if (checkpoint == null || checkpoint.owner() == null || !checkpoint.owner().equals(owner)) {
            return;
        }
        String targetStatus = status == null ? RunCheckpoint.STATUS_COMPLETED : status;
        checkpoints.put(runId, withLeaseState(checkpoint, targetStatus, null, null, resolveNow(now)));
    }

    @Override
    public synchronized int retirePriorForSession(String sessionId, String activeRunId) {
        if (sessionId == null) {
            return 0;
        }
        int retired = 0;
        for (Map.Entry<String, RunCheckpoint> entry : checkpoints.entrySet()) {
            RunCheckpoint cp = entry.getValue();
            if (isRetirablePrior(cp, sessionId, activeRunId)) {
                entry.setValue(withLeaseState(cp, RunCheckpoint.STATUS_SUPERSEDED, null, null, cp.updatedAt()));
                retired++;
            }
        }
        return retired;
    }

    @Override
    public synchronized int deleteBySession(String sessionId) {
        if (sessionId == null) {
            return 0;
        }
        int before = checkpoints.size();
        checkpoints.values().removeIf(checkpoint -> checkpoint.sessionId().equals(sessionId));
        return before - checkpoints.size();
    }

    private static Instant resolveNow(Instant now) {
        return now == null ? Instant.now() : now;
    }

    private static boolean isRetirablePrior(RunCheckpoint cp, String sessionId, String activeRunId) {
        return cp.sessionId().equals(sessionId)
                && !cp.runId().equals(activeRunId)
                && (RunCheckpoint.STATUS_INTERRUPTED.equals(cp.status())
                        || RunCheckpoint.STATUS_PAUSED.equals(cp.status()));
    }

    private static RunCheckpoint withLeaseState(RunCheckpoint cp, String status, String owner,
                                                Instant leaseExpiresAt, Instant updatedAt) {
        return new RunCheckpoint(cp.runId(), cp.sessionId(), cp.phase(), cp.step(),
                cp.lastToolCallId(), cp.lastSuccessfulStep(), cp.nextAction(), cp.workspace(),
                status, owner, leaseExpiresAt, cp.heartbeatAt(), updatedAt,
                cp.executionMode(), cp.skill(), cp.journalGroupId(), cp.deferredTools());
    }
}
