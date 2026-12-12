package com.pilot.server.maintenance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.server.attachment.AttachmentLimits;
import com.pilot.server.attachment.AttachmentReferences;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.maintenance.backup.BackupService;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.EventCodec;
import com.pilot.server.store.JdbcConversationRepository;
import com.pilot.server.store.JdbcRunCheckpointRepository;
import com.pilot.server.store.JdbcSessionRepository;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.store.StorageHealthService;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.json.JsonMapper;

class RetentionServiceTest {
    @TempDir
    Path temp;

    @Test
    void attachmentsStayWhenRetentionDisabled() throws IOException {
        AttachmentService attachments = attachments();
        Path file = attachment(attachments.sessionDir("ses_1"), "old.png");

        RetentionService.PurgeReport report = retention(attachments, 0).purgeNow();

        assertEquals(0, report.attachments());
        assertTrue(Files.exists(file), "关闭时不清理附件");
    }

    @Test
    void purgesOrphanDirectoriesAndKeepsLiveSessionAttachments() throws IOException {
        AttachmentService attachments = attachments();
        SessionService sessions = new SessionService(Clock.systemUTC(), new InMemorySessionRepository());
        String liveId = sessions.createSession("标题", null).id();
        Path liveOld = attachment(attachments.sessionDir(liveId), "old.png");
        Path liveNew = attachment(attachments.sessionDir(liveId), "new.txt");
        Path orphan = attachment(attachments.sessionDir("ses_gone"), "gone.pdf");
        Path recentOrphan = attachment(attachments.sessionDir("ses_recent"), "recent.pdf");
        Files.setLastModifiedTime(liveOld, FileTime.from(Instant.now().minus(3, ChronoUnit.DAYS)));
        Files.setLastModifiedTime(orphan.getParent(), FileTime.from(Instant.now().minus(3, ChronoUnit.DAYS)));

        RetentionService.PurgeReport report = retention(attachments, sessions, 1).purgeNow();

        assertEquals(1, report.attachments(), "只清除孤儿文件");
        assertEquals(1, report.attachmentDirs(), "孤儿目录");
        assertFalse(Files.exists(orphan), "孤儿整目录回收");
        assertTrue(Files.exists(liveOld), "在册会话的历史消息可能仍引用旧附件");
        assertTrue(Files.exists(liveNew), "未过期文件保留");
        assertTrue(Files.exists(recentOrphan), "未超过保留期的孤儿目录保留");
    }

    @Test
    void keepsReferencesFromRetainedEventsAndInvalidatesExpiredEvidence() throws IOException {
        PilotDataDir data = new PilotDataDir(temp.resolve("data").toString());
        var mapper = JsonMapper.builder().build();
        SqliteStore sqlite = new SqliteStore(data.file("pilot.db"));
        var repo = new JdbcSessionRepository(sqlite, new EventCodec(mapper));
        SessionService current = new SessionService(Clock.systemUTC(), repo);
        Instant old = Instant.now().minus(3, ChronoUnit.DAYS);
        SessionService past = new SessionService(Clock.fixed(old, ZoneOffset.UTC), repo);
        String referenced = current.createSession("仍有记录").id();
        String expired = past.createSession("过期").id();
        current.publish(referenced, "run_kept", new RunStarted("当前"));
        past.publish(expired, "run_old", new RunStarted("过期"));
        RunSnapshotService snapshots = new RunSnapshotService(mapper, data);
        for (String run : List.of("run_kept", "run_old")) {
            snapshots.saveConversation(run, List.of(Message.user("记录")), List.of());
            Files.setLastModifiedTime(data.file("snapshots", run), FileTime.from(old));
        }
        for (String session : List.of(referenced, expired)) {
            Path trace = data.file("traces", session + ".jsonl");
            Files.createDirectories(trace.getParent());
            Files.writeString(trace, "{}");
            Files.setLastModifiedTime(trace, FileTime.from(old));
        }
        ValidationLedger ledger = new ValidationLedger(data, mapper);
        ledger.record(
            new ValidationEvidence("val", referenced, "run_kept", "hash", List.of(), List.of(), "passed", "", "", old));
        Files.setLastModifiedTime(data.file("validation", referenced + ".json"), FileTime.from(old));
        assertTrue(ledger.report(referenced, "hash").current());

        @SuppressWarnings("unchecked")
        ObjectProvider<SqliteStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sqlite);
        AttachmentService files = attachments();
        Path shared = attachment(files.sessionDir("deleted_owner"), "shared.png");
        Files.setLastModifiedTime(shared.getParent(), FileTime.from(old));
        var conversations = new JdbcConversationRepository(sqlite, mapper);
        conversations.save(referenced,
            List.of(Message.user("共享", List.of(new Attachment("shared.png", "image/png", shared.toString())))));
        var service = new RetentionService(1, 0, 1, 1, provider, snapshots, mock(BackupService.class), data, current,
            files, ledger, new RunRegistry(),
            new AttachmentReferences(provider, mapper, current, conversations, snapshots, files),
            new StorageHealthService());
        var report = service.purgeNow();

        assertEquals(1, report.events());
        assertEquals(1, report.snapshotRuns());
        assertEquals(1, report.traces());
        assertEquals(1, report.validationFiles());
        assertTrue(snapshots.conversation("run_kept") != null);
        assertTrue(Files.exists(data.file("traces", referenced + ".jsonl")));
        assertFalse(ledger.report(referenced, "hash").current());
        assertTrue(Files.exists(shared));
    }

    @Test
    void snapshotQuotaPurgesOldestCompletedRunsWhileProtectingActiveAndNewest() throws IOException {
        PilotDataDir data = new PilotDataDir(temp.resolve("quota-data").toString());
        var mapper = JsonMapper.builder().build();
        RunSnapshotService snapshots = new RunSnapshotService(mapper, data);
        Instant base = Instant.now().minus(5, ChronoUnit.HOURS);

        // 创建 4 个快照目录：run_old1(最旧, 600KB), run_active(次旧但运行中, 600KB), run_old2(第三旧, 600KB), run_newest(最新, 600KB)
        String[] runs = {"run_old1", "run_active", "run_old2", "run_newest"};
        byte[] payload = new byte[600 * 1024];
        for (int i = 0; i < runs.length; i++) {
            String runId = runs[i];
            snapshots.saveConversation(runId, List.of(Message.user("msg-" + runId)), List.of());
            Path dir = data.file("snapshots", runId);
            Files.write(dir.resolve("blob.bin"), payload);
            Files.setLastModifiedTime(dir, FileTime.from(base.plus(i, ChronoUnit.HOURS)));
        }

        // 配额设为 1MB：总计 ~2.4MB，应删掉 run_old1 与 run_old2，保留运行中的 run_active 与最新的 run_newest
        RunRegistry registry = new RunRegistry();
        registry.claim("run_active", "ses_active");
        @SuppressWarnings("unchecked")
        ObjectProvider<SqliteStore> provider = mock(ObjectProvider.class);
        var service = new RetentionService(0, 0, 0, 0, provider, snapshots, mock(BackupService.class), data,
            new SessionService(Clock.systemUTC(), new InMemorySessionRepository()), attachments(),
            new ValidationLedger(data, mapper), registry, mock(AttachmentReferences.class), new StorageHealthService());
        service.setSnapshotsMaxMb(1L);

        assertTrue(service.enabled());
        assertEquals(1L, service.snapshotsMaxMb());
        RunSnapshotService.SnapshotUsage beforeUsage = service.snapshotUsage();
        assertEquals(4, beforeUsage.runCount());
        assertTrue(beforeUsage.bytes() >= 2_400_000L);
        RunSnapshotService.QuotaPurgeResult result = service.purgeSnapshotsToQuota();

        assertEquals(2, result.removedRuns());
        assertTrue(result.reclaimedBytes() >= 1_200_000L);
        RunSnapshotService.SnapshotUsage afterUsage = service.snapshotUsage();
        assertEquals(2, afterUsage.runCount());
        assertTrue(afterUsage.bytes() < beforeUsage.bytes());
        assertFalse(Files.exists(data.file("snapshots", "run_old1")));
        assertFalse(Files.exists(data.file("snapshots", "run_old2")));
        assertTrue(Files.exists(data.file("snapshots", "run_active")), "运行中的快照绝不能被配额回收");
        assertTrue(Files.exists(data.file("snapshots", "run_newest")), "最新完成的快照应保留用于撤销");
    }

    @Test
    void snapshotQuotaPurgeDoesNotBlockActiveRunsAndYieldsToExclusiveMaintenance() throws Exception {
        PilotDataDir data = new PilotDataDir(temp.resolve("quota-concurrency").toString());
        var mapper = JsonMapper.builder().build();
        RunSnapshotService snapshots = new RunSnapshotService(mapper, data);
        Instant base = Instant.now().minus(4, ChronoUnit.HOURS);
        byte[] payload = new byte[700 * 1024];
        String[] runs = {"run_old", "run_active", "run_newest"};
        for (int i = 0; i < runs.length; i++) {
            snapshots.saveConversation(runs[i], List.of(Message.user("msg-" + runs[i])), List.of());
            Path dir = data.file("snapshots", runs[i]);
            Files.write(dir.resolve("blob.bin"), payload);
            Files.setLastModifiedTime(dir, FileTime.from(base.plus(i, ChronoUnit.HOURS)));
        }

        RunRegistry registry = new RunRegistry();
        registry.claim("run_active", "ses_active");
        @SuppressWarnings("unchecked")
        ObjectProvider<SqliteStore> provider = mock(ObjectProvider.class);
        var service = new RetentionService(0, 0, 0, 0, provider, snapshots, mock(BackupService.class), data,
            new SessionService(Clock.systemUTC(), new InMemorySessionRepository()), attachments(),
            new ValidationLedger(data, mapper), registry, mock(AttachmentReferences.class), new StorageHealthService());
        service.setSnapshotsMaxMb(1L);

        // 活跃运行持有共享 activity 锁期间，快照配额回收不应被阻塞，也不得反向阻塞其他运行。
        try (var ignored = data.maintenance().activity()) {
            RunSnapshotService.QuotaPurgeResult result = service.purgeSnapshotsToQuota();
            assertEquals(1, result.removedRuns());
            assertFalse(Files.exists(data.file("snapshots", "run_old")));
            assertTrue(Files.exists(data.file("snapshots", "run_active")));
            assertTrue(Files.exists(data.file("snapshots", "run_newest")));
        }

        // 备份/恢复在另一线程持有独占维护锁时，配额回收应立即礼让并报告 Busy。
        try (var ignored = data.maintenance().exclusive(Duration.ofSeconds(2))) {
            CompletionException wrapped = assertThrows(CompletionException.class,
                () -> CompletableFuture.supplyAsync(service::purgeSnapshotsToQuota).join());
            assertTrue(wrapped.getCause() instanceof DataMaintenance.Busy,
                "独占维护锁占用期间应报告 Busy，实际异常：" + wrapped.getCause());
        }
    }

    @Test
    void staleAbandonedInterruptedCheckpointsDoNotLockOutEventAndSnapshotRetention() throws Exception {
        PilotDataDir data = new PilotDataDir(temp.resolve("stale-data").toString());
        var mapper = JsonMapper.builder().build();
        SqliteStore sqlite = new SqliteStore(data.file("pilot.db"));
        var checkpoints = new JdbcRunCheckpointRepository(sqlite);
        var sessionsRepo = new JdbcSessionRepository(sqlite, new EventCodec(mapper));
        Instant staleTime = Instant.now().minus(5, ChronoUnit.DAYS);
        SessionService pastSessions = new SessionService(Clock.fixed(staleTime, ZoneOffset.UTC), sessionsRepo);
        SessionService currentSessions = new SessionService(Clock.systemUTC(), sessionsRepo);
        String abandonedSession = pastSessions.createSession("已遗弃中断").id();
        pastSessions.publish(abandonedSession, "run_stale", new RunStarted("旧中断"));

        checkpoints.save(new RunCheckpoint("run_stale", abandonedSession, RunCheckpoint.PHASE_MODEL, 2, "c1", "step",
            "resume", "/ws", RunCheckpoint.STATUS_INTERRUPTED, null, null, staleTime, staleTime));

        RunSnapshotService snapshots = new RunSnapshotService(mapper, data);
        snapshots.saveConversation("run_stale", List.of(Message.user("旧消息")), List.of());
        Files.setLastModifiedTime(data.file("snapshots", "run_stale"), FileTime.from(staleTime));

        @SuppressWarnings("unchecked")
        ObjectProvider<SqliteStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sqlite);
        AttachmentService files = attachments();
        var conversations = new JdbcConversationRepository(sqlite, mapper);
        var service = new RetentionService(1, 0, 1, 1, provider, snapshots, mock(BackupService.class), data,
            currentSessions, files, new ValidationLedger(data, mapper), new RunRegistry(),
            new AttachmentReferences(provider, mapper, currentSessions, conversations, snapshots, files),
            new StorageHealthService());

        RetentionService.PurgeReport report = service.purgeNow();

        assertEquals(1, report.events(), "超过保留期的孤立 INTERRUPTED 检查点不应阻止事件清理");
        assertEquals(1, report.snapshotRuns(), "超过保留期的孤立 INTERRUPTED 检查点不应锁死快照目录清理");
        assertFalse(Files.exists(data.file("snapshots", "run_stale")));
    }

    private AttachmentService attachments() {
        return new AttachmentService("", new PilotDataDir(temp.resolve("data").toString()),
            AttachmentLimits.defaults());
    }

    private RetentionService retention(AttachmentService attachments, int attachmentsDays) {
        return retention(attachments, new SessionService(Clock.systemUTC(), new InMemorySessionRepository()),
            attachmentsDays);
    }

    private RetentionService retention(AttachmentService attachments, SessionService sessions, int attachmentsDays) {
        @SuppressWarnings("unchecked")
        ObjectProvider<SqliteStore> store = mock(ObjectProvider.class);
        PilotDataDir dataDir = new PilotDataDir(temp.resolve("data").toString());
        return new RetentionService(0, 0, 0, attachmentsDays, store, mock(RunSnapshotService.class),
            mock(BackupService.class), dataDir, sessions, attachments,
            new ValidationLedger(dataDir, JsonMapper.builder().build()), new RunRegistry(),
            mock(AttachmentReferences.class), new StorageHealthService());
    }

    private static Path attachment(Path dir, String name) throws IOException {
        Files.createDirectories(dir);
        return Files.writeString(dir.resolve("12345678-1234-1234-1234-123456789abc-" + name), "content",
            StandardCharsets.UTF_8);
    }
}
