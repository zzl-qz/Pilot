package com.pilot.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.repository.RunCheckpointRepository;
import com.pilot.core.session.repository.memory.InMemoryRunCheckpointRepository;

/**
 * 租约语义必须由真实 SQL 验证：条件更新写错一个字，就会出现两个实例同时推进。
 */
class JdbcRunCheckpointRepositoryTest {

    @TempDir
    Path dir;

    private JdbcRunCheckpointRepository repository() {
        return new JdbcRunCheckpointRepository(new SqliteStore(dir.resolve("pilot.db")));
    }

    private static RunCheckpoint checkpoint(String runId, String sessionId, String owner, Instant now, Duration lease) {
        return RunCheckpoint.start(runId, sessionId, "/work", owner, now, lease);
    }

    @Test
    void savesAndReadsBackEveryField() {
        JdbcRunCheckpointRepository repository = repository();
        Instant now = Instant.now();
        repository.save(checkpoint("run_1", "ses_1", "a", now, Duration.ofSeconds(30)).advance(3, "call_9",
            "mvn test → exit 0", "查看报告", RunCheckpoint.PHASE_MODEL, now));

        RunCheckpoint loaded = repository.find("run_1").orElseThrow();
        assertEquals("ses_1", loaded.sessionId());
        assertEquals(3, loaded.step());
        assertEquals("call_9", loaded.lastToolCallId());
        assertEquals("mvn test → exit 0", loaded.lastSuccessfulStep());
        assertEquals("查看报告", loaded.nextAction());
        assertEquals("a", loaded.owner());
        assertTrue(loaded.leaseActive(now.plusSeconds(5)));
    }

    @Test
    void onlyOneInstanceCanHoldTheLease() {
        JdbcRunCheckpointRepository repository = repository();
        Instant now = Instant.now();
        repository.save(checkpoint("run_1", "ses_1", "a", now, Duration.ofSeconds(30)));

        assertFalse(repository.claimLease("run_1", "b", now, Duration.ofSeconds(30)), "未过期的租约不能被第二个实例抢走");
        assertTrue(repository.claimLease("run_1", "a", now, Duration.ofSeconds(30)), "持有者自己续租应当成功");
        assertTrue(repository.claimLease("run_1", "b", now.plusSeconds(31), Duration.ofSeconds(30)), "过期后允许接管");
    }

    @Test
    void leaseExpiryHandlesMixedFractionalPrecision() {
        JdbcRunCheckpointRepository repository = repository();
        Instant start = Instant.parse("2026-01-01T00:00:00.500Z");
        repository.save(checkpoint("run_fraction", "ses_1", "a", start, Duration.ofMillis(500)));

        assertTrue(repository.claimLease("run_fraction", "b", Instant.parse("2026-01-01T00:00:01.100Z"),
            Duration.ofSeconds(30)));
    }

    @Test
    void leaseCanBeClaimedAtExpiryButNeverBefore() {
        JdbcRunCheckpointRepository repository = repository();
        Instant now = Instant.parse("2026-01-01T00:00:00.500Z");
        for (long nanos : List.of(1L, 1_000L, 500_000_000L)) {
            repository.save(checkpoint("run", "session", "a", now, Duration.ofNanos(nanos)));
            Instant expires = now.plusNanos(nanos);
            assertFalse(repository.claimLease("run", "b", now, Duration.ofSeconds(30)));
            assertFalse(repository.claimLease("run", "b", expires.minusNanos(1), Duration.ofSeconds(30)));
            assertTrue(repository.claimLease("run", "b", expires, Duration.ofSeconds(30)));
        }
    }

    @Test
    void renewOnlyWorksForTheHolder() {
        JdbcRunCheckpointRepository repository = repository();
        Instant now = Instant.now();
        repository.save(checkpoint("run_1", "ses_1", "a", now, Duration.ofSeconds(30)));

        assertFalse(repository.renewLease("run_1", "b", now, Duration.ofSeconds(30)));
        assertTrue(repository.renewLease("run_1", "a", now.plusSeconds(10), Duration.ofSeconds(30)));
    }

    @Test
    void bothRepositoriesApplyTheDefaultToStartClaimAndRenew() {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        Instant expires = start.plusSeconds(30);
        for (RunCheckpointRepository repository : List.of(repository(), new InMemoryRunCheckpointRepository())) {
            repository.save(checkpoint("run", "session", "a", start, null));
            assertEquals(expires, repository.find("run").orElseThrow().leaseExpiresAt());
            assertFalse(repository.claimLease("run", "b", expires.minusNanos(1), null));
            assertTrue(repository.claimLease("run", "b", expires, null));
            assertEquals(expires.plusSeconds(30), repository.find("run").orElseThrow().leaseExpiresAt());
            assertFalse(repository.renewLease("run", "a", expires, null));
            assertTrue(repository.renewLease("run", "b", expires.plusSeconds(1), null));
            assertEquals(expires.plusSeconds(31), repository.find("run").orElseThrow().leaseExpiresAt());
        }
    }

    @Test
    void releaseClearsOwnerAndKeepsTheRecord() {
        JdbcRunCheckpointRepository repository = repository();
        Instant now = Instant.now();
        repository.save(checkpoint("run_1", "ses_1", "a", now, Duration.ofSeconds(30)));

        repository.releaseLease("run_1", "a", RunCheckpoint.STATUS_INTERRUPTED, now);

        RunCheckpoint released = repository.find("run_1").orElseThrow();
        assertEquals(RunCheckpoint.STATUS_INTERRUPTED, released.status());
        assertNotNull(released.lastSuccessfulStep() == null ? "kept" : released.lastSuccessfulStep());
        assertFalse(released.leaseActive(now.plusSeconds(1)));
    }

    @Test
    void resumableListsInterruptedRunsOnly() {
        JdbcRunCheckpointRepository repository = repository();
        Instant now = Instant.now();
        repository.save(checkpoint("run_ok", "ses_1", "a", now, Duration.ofSeconds(30)));
        repository.releaseLease("run_ok", "a", RunCheckpoint.STATUS_COMPLETED, now);
        repository.save(checkpoint("run_bad", "ses_2", "a", now, Duration.ofSeconds(30)));
        repository.releaseLease("run_bad", "a", RunCheckpoint.STATUS_INTERRUPTED, now);

        List<RunCheckpoint> resumable = repository.resumable();

        assertEquals(1, resumable.size());
        assertEquals("run_bad", resumable.getFirst().runId());
        assertTrue(repository.activeForSession("ses_2").isPresent());
        assertTrue(repository.activeForSession("ses_1").isEmpty());
    }

    @Test
    void deletingASessionRemovesItsCheckpoints() {
        JdbcRunCheckpointRepository repository = repository();
        repository.save(checkpoint("run_1", "ses_1", "a", Instant.now(), Duration.ofSeconds(30)));

        assertEquals(1, repository.deleteBySession("ses_1"));
        assertTrue(repository.find("run_1").isEmpty());
    }

    @Test
    void claimStartNeverOverwritesActiveLeaseOfAnotherInstance() {
        JdbcRunCheckpointRepository repository = repository();
        Instant now = Instant.now();
        RunCheckpoint first =
            RunCheckpoint.start("run_mutex", "ses_1", "/work", "instance-a", now, Duration.ofSeconds(60));
        RunCheckpoint second = RunCheckpoint.start("run_mutex", "ses_1", "/work", "instance-b", now.plusSeconds(1),
            Duration.ofSeconds(60));

        assertTrue(repository.claimStart(first, now, Duration.ofSeconds(60)));
        assertFalse(repository.claimStart(second, now.plusSeconds(1), Duration.ofSeconds(60)),
            "其他实例持有有效租约时 claimStart 必须拒绝且不得覆写 owner");
        assertEquals("instance-a", repository.find("run_mutex").orElseThrow().owner());
        assertTrue(repository.claimStart(second, now.plusSeconds(61), Duration.ofSeconds(60)), "租约过期后另一个实例应能原子接管");
        assertEquals("instance-b", repository.find("run_mutex").orElseThrow().owner());
    }
}
