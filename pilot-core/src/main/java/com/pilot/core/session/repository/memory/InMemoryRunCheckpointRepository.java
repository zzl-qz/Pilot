package com.pilot.core.session.repository.memory;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.repository.RunCheckpointRepository;

/**
 * 内存实现：用于单元测试与不落盘的运行方式。
 *
 * <p>语义与持久化实现保持一致，特别是租约抢占的原子性——这里靠同步块而不是 SQL 的条件更新。
 */
public final class InMemoryRunCheckpointRepository implements RunCheckpointRepository {
    private final Map<String, RunCheckpoint> checkpoints = new LinkedHashMap<>();

    @Override
    public synchronized void save(RunCheckpoint checkpoint) {
        checkpoints.put(checkpoint.runId(), checkpoint);
    }

    @Override
    public synchronized boolean claimStart(RunCheckpoint checkpoint, Instant now, Duration lease) {
        Instant at = now == null ? Instant.now() : now;
        checkpoints.putIfAbsent(checkpoint.runId(),
            new RunCheckpoint(checkpoint.runId(), checkpoint.sessionId(), checkpoint.phase(), checkpoint.step(),
                checkpoint.lastToolCallId(), checkpoint.lastSuccessfulStep(), checkpoint.nextAction(),
                checkpoint.workspace(), checkpoint.status(), null, null, checkpoint.heartbeatAt(), at,
                checkpoint.executionMode(), checkpoint.skill(), checkpoint.journalGroupId(),
                checkpoint.deferredTools()));
        return claimLease(checkpoint.runId(), checkpoint.owner(), at, lease);
    }

    @Override
    public synchronized Optional<RunCheckpoint> find(String runId) {
        return Optional.ofNullable(checkpoints.get(runId));
    }

    @Override
    public synchronized Optional<RunCheckpoint> activeForSession(String sessionId) {
        return checkpoints.values().stream().filter(checkpoint -> checkpoint.sessionId().equals(sessionId))
            .filter(RunCheckpoint::resumable).max(java.util.Comparator.comparing(RunCheckpoint::updatedAt));
    }

    @Override
    public synchronized Optional<RunCheckpoint> latestForSession(String sessionId) {
        return checkpoints.values().stream().filter(checkpoint -> checkpoint.sessionId().equals(sessionId))
            .max(java.util.Comparator.comparing(RunCheckpoint::updatedAt));
    }

    @Override
    public synchronized List<RunCheckpoint> resumable() {
        return checkpoints.values().stream().filter(RunCheckpoint::resumable)
            .sorted(java.util.Comparator.comparing(RunCheckpoint::updatedAt)).toList();
    }

    @Override
    public synchronized boolean claimLease(String runId, String owner, Instant now, Duration lease) {
        RunCheckpoint checkpoint = checkpoints.get(runId);
        Instant at = now == null ? Instant.now() : now;
        if (checkpoint == null) {
            return false;
        }
        if (checkpoint.leasedByOther(owner, at)) {
            return false;
        }
        checkpoints.put(runId,
            new RunCheckpoint(checkpoint.runId(), checkpoint.sessionId(), checkpoint.phase(), checkpoint.step(),
                checkpoint.lastToolCallId(), checkpoint.lastSuccessfulStep(), checkpoint.nextAction(),
                checkpoint.workspace(), checkpoint.status(), owner, RunCheckpoint.leaseExpiry(at, lease),
                checkpoint.heartbeatAt(), at, checkpoint.executionMode(), checkpoint.skill(),
                checkpoint.journalGroupId(), checkpoint.deferredTools()));
        return true;
    }

    @Override
    public synchronized boolean renewLease(String runId, String owner, Instant now, Duration lease) {
        RunCheckpoint checkpoint = checkpoints.get(runId);
        if (checkpoint == null || checkpoint.owner() == null || !checkpoint.owner().equals(owner)) {
            return false;
        }
        checkpoints.put(runId, checkpoint.heartbeat(owner, now, lease));
        return true;
    }

    @Override
    public synchronized void releaseLease(String runId, String owner, String status, Instant now) {
        RunCheckpoint checkpoint = checkpoints.get(runId);
        if (checkpoint == null || !owner.equals(checkpoint.owner())) {
            return;
        }
        checkpoints.put(runId,
            new RunCheckpoint(checkpoint.runId(), checkpoint.sessionId(), checkpoint.phase(), checkpoint.step(),
                checkpoint.lastToolCallId(), checkpoint.lastSuccessfulStep(), checkpoint.nextAction(),
                checkpoint.workspace(), status == null ? RunCheckpoint.STATUS_COMPLETED : status, null, null,
                checkpoint.heartbeatAt(), now == null ? Instant.now() : now, checkpoint.executionMode(),
                checkpoint.skill(), checkpoint.journalGroupId(), checkpoint.deferredTools()));
    }

    @Override
    public synchronized int retirePriorForSession(String sessionId, String activeRunId) {
        int retired = 0;
        for (Map.Entry<String, RunCheckpoint> entry : checkpoints.entrySet()) {
            RunCheckpoint cp = entry.getValue();
            if (cp.sessionId().equals(sessionId) && !cp.runId().equals(activeRunId)
                && (RunCheckpoint.STATUS_INTERRUPTED.equals(cp.status())
                    || RunCheckpoint.STATUS_PAUSED.equals(cp.status()))) {
                entry.setValue(new RunCheckpoint(cp.runId(), cp.sessionId(), cp.phase(), cp.step(), cp.lastToolCallId(),
                    cp.lastSuccessfulStep(), cp.nextAction(), cp.workspace(), RunCheckpoint.STATUS_SUPERSEDED, null,
                    null, cp.heartbeatAt(), cp.updatedAt(), cp.executionMode(), cp.skill(), cp.journalGroupId(),
                    cp.deferredTools()));
                retired++;
            }
        }
        return retired;
    }

    @Override
    public synchronized int deleteBySession(String sessionId) {
        int before = checkpoints.size();
        checkpoints.values().removeIf(checkpoint -> checkpoint.sessionId().equals(sessionId));
        return before - checkpoints.size();
    }
}
