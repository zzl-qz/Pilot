package com.pilot.server.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.repository.RunCheckpointRepository;
import com.pilot.core.session.repository.memory.InMemoryRunCheckpointRepository;
import com.pilot.core.util.FileTrees;
import com.pilot.server.store.JdbcRunCheckpointRepository;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.store.StorageHealthService;

class RunStateTrackerTest {

    @Test
    void leaseConflictFailsBeginWithoutReplacingOrRegisteringRun() {
        RunCheckpointRepository repository = new InMemoryRunCheckpointRepository();
        RunStateTracker holder = new RunStateTracker(repository, "instance-a");
        holder.begin("session", "run", "/work");

        RunStateTracker contender = new RunStateTracker(repository, "instance-b");
        assertThrows(IllegalStateException.class, () -> contender.begin("session", "run", "/work"));

        assertTrue(contender.leaseLost("run"));
        assertEquals("instance-a", repository.find("run").orElseThrow().owner(), "冲突抢占失败不得覆盖原持有者的租约与检查点");
    }

    @Test
    void failedCheckpointWriteMarksTheRunUnreliableAndReportsDegradation() {
        RunCheckpointRepository repository = mock(RunCheckpointRepository.class);
        doThrow(new IllegalStateException("模拟数据库写入失败")).when(repository).claimStart(any(), any(), any());
        StorageHealthService storageHealth = new StorageHealthService();
        RunStateTracker tracker = new RunStateTracker(repository, "instance", storageHealth);
        assertThrows(IllegalStateException.class, () -> tracker.begin("session", "run", "/work"));
        assertTrue(tracker.leaseLost("run"));
        assertTrue(storageHealth.snapshot().issues().stream()
            .anyMatch(issue -> issue.area().equals("run-checkpoint") && issue.reason().contains("run")));
    }

    private static ToolCompleted completed(String callId) {
        return new ToolCompleted(callId, "工具 write_file 成功：已写入 src/A.java", 12);
    }

    @Test
    void toolEventsAdvanceTheCheckpoint() {
        RunCheckpointRepository repository = new InMemoryRunCheckpointRepository();
        RunStateTracker tracker = new RunStateTracker(repository, "instance-a");

        tracker.begin("ses_1", "run_1", "/work");
        tracker.onEvent("ses_1", "run_1", new ToolStarted("call_1", "write_file", "{path=src/A.java}"));
        tracker.onEvent("ses_1", "run_1", completed("call_1"));

        RunCheckpoint checkpoint = tracker.current("ses_1").orElseThrow();
        assertEquals(1, checkpoint.step());
        assertEquals("call_1", checkpoint.lastToolCallId());
        assertTrue(checkpoint.lastSuccessfulStep().contains("工具调用成功"), checkpoint.lastSuccessfulStep());
        assertTrue(checkpoint.nextAction().contains("下一步"), checkpoint.nextAction());
        assertEquals("instance-a", checkpoint.owner());
    }

    @Test
    void completionKeepsTheRecordButReleasesTheLease() {
        RunCheckpointRepository repository = new InMemoryRunCheckpointRepository();
        RunStateTracker tracker = new RunStateTracker(repository, "instance-a");
        tracker.begin("ses_1", "run_1", "/work");

        tracker.onEvent("ses_1", "run_1",
            new RunCompleted("done", List.of("src/A.java"), List.of("mvn test → exit 0"), 1, 1, List.of()));
        tracker.finish("ses_1", "run_1", "COMPLETED");

        RunCheckpoint checkpoint = tracker.checkpoint("run_1").orElseThrow();
        assertEquals(RunCheckpoint.STATUS_COMPLETED, checkpoint.status());
        assertFalse(checkpoint.leaseActive(Instant.now().plusSeconds(1)));
        assertTrue(tracker.current("ses_1").isEmpty(), "完成的运行不应再算作活跃");
        assertFalse(tracker.resumable().stream().anyMatch(item -> item.runId().equals("run_1")));
    }

    @Test
    void failedRunStaysResumableWhenTheFailureIsRetryable() {
        RunCheckpointRepository repository = new InMemoryRunCheckpointRepository();
        RunStateTracker tracker = new RunStateTracker(repository, "instance-a");
        tracker.begin("ses_1", "run_1", "/work");
        tracker.onEvent("ses_1", "run_1", new RunFailed("MODEL_ERROR", "模型接口 503", true));

        RunCheckpoint checkpoint = tracker.current("ses_1").orElseThrow();
        assertEquals(RunCheckpoint.STATUS_INTERRUPTED, checkpoint.status());
        assertTrue(checkpoint.resumable());
        assertTrue(checkpoint.nextAction().contains("继续执行"), checkpoint.nextAction());
    }

    @Test
    void startupScanDoesNotReleaseTheLeaseOfANewlyResumedRun() {
        RunCheckpointRepository repository = new InMemoryRunCheckpointRepository();
        RunStateTracker tracker = new RunStateTracker(repository, "instance-new");
        repository.save(RunCheckpoint.start("old", "same-session", "/work", "instance-new",
            Instant.now().minusSeconds(60), Duration.ofSeconds(30)));
        tracker.begin("same-session", "resumed", "/work");

        assertEquals(List.of("old"),
            tracker.recoverAfterRestart().stream().map(RunStateTracker.RecoveryEntry::runId).toList());
        RunCheckpoint current = tracker.checkpoint("resumed").orElseThrow();
        assertEquals(RunCheckpoint.STATUS_RUNNING, current.status());
        assertEquals("instance-new", current.owner());
        assertTrue(current.leaseActive(Instant.now()));
    }

    @Test
    void recoveryReportsWhereEachRunStoppedAndReleasesItsLease() {
        RunCheckpointRepository repository = new InMemoryRunCheckpointRepository();
        // 模拟已过期的其他实例租约，以及仍活跃的其他实例租约
        repository.save(RunCheckpoint.start("run_old", "ses_old", "/work/old", "instance-old",
            Instant.now().minusSeconds(60), Duration.ofSeconds(30)).advance(4, "call_7", "工具调用成功：mvn test → exit 0",
                "修复失败用例", RunCheckpoint.PHASE_MODEL, Instant.now().minusSeconds(50)));
        repository.save(RunCheckpoint.start("run_live", "ses_live", "/work/live", "instance-live",
            Instant.now().minusSeconds(5), Duration.ofSeconds(60)));

        RunStateTracker tracker = new RunStateTracker(repository, "instance-new");
        List<RunStateTracker.RecoveryEntry> entries = tracker.recoverAfterRestart();

        assertEquals(1, entries.size(), "活跃中的其他实例租约不得在重启恢复时被抢占");
        RunStateTracker.RecoveryEntry entry = entries.getFirst();
        assertEquals("run_old", entry.runId());
        assertEquals("第 4 步", entry.step());
        assertTrue(entry.lastSuccessfulStep().contains("mvn test"));
        assertTrue(entry.nextAction().contains("修复失败用例"));
        assertTrue(entry.leaseState().contains("其他实例"), entry.leaseState());

        RunCheckpoint recovered = repository.find("run_old").orElseThrow();
        assertEquals(RunCheckpoint.STATUS_INTERRUPTED, recovered.status());
        assertTrue(recovered.owner() == null);
        assertFalse(recovered.leasedByOther("instance-new", Instant.now()));
        assertEquals("instance-live", repository.find("run_live").orElseThrow().owner());
    }

    /**
     * 上次启动已经收敛过的运行（检查点标成 INTERRUPTED）不该在每次启动时重复上报：
     * 否则同一条旧账会在每一轮启动日志里出现，把真正的新中断淹掉。
     */
    @Test
    void recoveryDoesNotReportAlreadyConvergedRunsAgain() {
        RunCheckpointRepository repository = new InMemoryRunCheckpointRepository();
        repository.save(RunCheckpoint.start("run_old", "ses_old", "/work/old", "instance-old",
            Instant.now().minusSeconds(60), Duration.ofSeconds(30)));
        RunStateTracker tracker = new RunStateTracker(repository, "instance-new");

        assertEquals(1, tracker.recoverAfterRestart().size(), "第一次恢复要接管过期租约并上报遗留运行");
        assertEquals(0, tracker.recoverAfterRestart().size(), "已经收敛过的不再重复上报");

        // 检查点本身保留：用户还要看得到「上次做到哪一步」
        RunCheckpoint checkpoint = repository.find("run_old").orElseThrow();
        assertEquals(RunCheckpoint.STATUS_INTERRUPTED, checkpoint.status());
    }

    @Test
    void leaseLossIsVisibleToDiagnostics() {
        RunCheckpointRepository repository = new InMemoryRunCheckpointRepository();
        RunStateTracker tracker = new RunStateTracker(repository, "instance-a");
        tracker.begin("ses_1", "run_1", "/work");

        // 另一个实例在租约过期后接管
        repository.releaseLease("run_1", "instance-a", RunCheckpoint.STATUS_RUNNING, Instant.now());
        tracker.heartbeat();

        assertNotNull(tracker.leaseState("run_1"));
        assertTrue(tracker.leaseLost("run_1"));
    }

    @Test
    void reclaimsExpiredSelfOwnedLeaseAfterSystemSleepWakeupWithoutFalseLeaseLoss() {
        RunCheckpointRepository repository = new InMemoryRunCheckpointRepository();
        RunStateTracker tracker = new RunStateTracker(repository, "instance-a");
        AtomicLong clock = new AtomicLong(1_000_000L);
        tracker.withWallClock(clock::get);
        tracker.begin("ses_1", "run_1", "/work");

        // 模拟休眠超过租约期（300 秒）且没有其他实例接管：原租约已释放/过期时唤醒后应重新接管而非误报丢租约
        repository.releaseLease("run_1", "instance-a", RunCheckpoint.STATUS_RUNNING, Instant.ofEpochMilli(clock.get()));
        clock.addAndGet(300_000L);
        tracker.renewLeases();

        assertFalse(tracker.leaseLost("run_1"), "休眠唤醒且无其他实例接管时应成功续领租约");
        assertEquals("instance-a", repository.find("run_1").orElseThrow().owner());

        // 若休眠期间原租约过期且被另一实例接管，则必须如实判定丢失租约
        clock.addAndGet(100_000L);
        assertTrue(repository.claimLease("run_1", "instance-other", Instant.ofEpochMilli(clock.get()),
            Duration.ofSeconds(120)));
        clock.addAndGet(100_000L);
        tracker.renewLeases();
        assertTrue(tracker.leaseLost("run_1"), "其他实例持有有效租约时不得抢占，必须标记租约丢失");
    }

    @Test
    void beginRetiresPriorCheckpointsToSupersededAndRecoveryKeepsConvergedTimestamp() throws Exception {
        Instant oldUpdatedAt = Instant.now().minusSeconds(7200);
        RunCheckpointRepository inMemory = new InMemoryRunCheckpointRepository();
        verifyPriorRetireAndRecoveryTimestamp(inMemory, oldUpdatedAt);

        Path dbDir = Files.createTempDirectory("pilot-run-state-jdbc-");
        try {
            var sqlite = new SqliteStore(dbDir.resolve("pilot.db"));
            var jdbc = new JdbcRunCheckpointRepository(sqlite);
            verifyPriorRetireAndRecoveryTimestamp(jdbc, oldUpdatedAt);
        } finally {
            FileTrees.delete(dbDir);
        }
    }

    private static void verifyPriorRetireAndRecoveryTimestamp(RunCheckpointRepository repository,
        Instant oldUpdatedAt) {
        RunCheckpoint unownedConverged =
            new RunCheckpoint("run_unowned", "ses_retire", RunCheckpoint.PHASE_MODEL, 3, "step_2", "done", "resume",
                "/work", RunCheckpoint.STATUS_INTERRUPTED, null, null, oldUpdatedAt, oldUpdatedAt);
        RunCheckpoint leasedConverged = new RunCheckpoint("run_leased", "ses_retire", RunCheckpoint.PHASE_MODEL, 4,
            "step_3", "done", "resume", "/work", RunCheckpoint.STATUS_INTERRUPTED, "inst-old",
            oldUpdatedAt.minusSeconds(10), oldUpdatedAt.minusSeconds(60), oldUpdatedAt);
        RunCheckpoint pausedPrior = new RunCheckpoint("run_paused", "ses_retire", RunCheckpoint.PHASE_MODEL, 5,
            "step_4", "done", "resume", "/work", RunCheckpoint.STATUS_PAUSED, null, null, oldUpdatedAt, oldUpdatedAt);
        repository.save(unownedConverged);
        repository.save(leasedConverged);
        repository.save(pausedPrior);

        RunStateTracker tracker = new RunStateTracker(repository, "inst-new");
        List<RunStateTracker.RecoveryEntry> entries = tracker.recoverAfterRestart();
        assertEquals(List.of("run_paused"), entries.stream().map(RunStateTracker.RecoveryEntry::runId).toList(),
            "已经收敛的 INTERRUPTED 检查点即使残留过期 owner 也不应重复进入恢复列表");
        assertEquals(oldUpdatedAt, repository.find("run_unowned").orElseThrow().updatedAt(),
            "无主已收敛检查点应直接跳过写库并保持 updated_at 不变");
        RunCheckpoint released = repository.find("run_leased").orElseThrow();
        assertTrue(released.owner() == null, "已收敛检查点残留的过期租约应被释放");
        assertEquals(oldUpdatedAt, released.updatedAt(), "释放已收敛检查点租约时不得刷新 updated_at，否则会无限续命锁死清理");

        RunCheckpoint pausedNext = new RunCheckpoint("run_paused_next", "ses_retire", RunCheckpoint.PHASE_MODEL, 6,
            "step_5", "done", "resume", "/work", RunCheckpoint.STATUS_PAUSED, null, null, oldUpdatedAt, oldUpdatedAt);
        repository.save(pausedNext);

        tracker.begin("ses_retire", "run_fresh", "/work");
        assertEquals(RunCheckpoint.STATUS_SUPERSEDED, repository.find("run_unowned").orElseThrow().status());
        assertEquals(RunCheckpoint.STATUS_SUPERSEDED, repository.find("run_paused_next").orElseThrow().status());
        assertEquals(RunCheckpoint.STATUS_RUNNING, repository.find("run_fresh").orElseThrow().status());
    }

    @Test
    void rejectsNullDependenciesOnConstruction() {
        RunCheckpointRepository repository = new InMemoryRunCheckpointRepository();
        assertThrows(IllegalArgumentException.class,
            () -> new RunStateTracker(null, "inst", new StorageHealthService()));
        assertThrows(IllegalArgumentException.class, () -> new RunStateTracker(repository, "inst", null));
    }
}
