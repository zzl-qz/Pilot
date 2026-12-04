package com.pilot.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.session.EventTooLargeException;
import com.pilot.core.session.NoSuchSessionException;
import com.pilot.core.session.RunCheckpoint;
import com.pilot.core.session.Session;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.SessionStatus;

import tools.jackson.databind.json.JsonMapper;

class JdbcSessionRepositoryTest {
    @TempDir
    Path tempDir;

    private Path database;
    private JdbcSessionRepository repository;

    @BeforeEach
    void setUp() {
        database = tempDir.resolve("pilot.db");
        repository = new JdbcSessionRepository(new SqliteStore(database), new EventCodec(JsonMapper.builder().build()));
    }

    @Test
    void persistsSessionAndEventsAcrossReopen() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        repository.create("ses_1", "第一个会话", "E:\\work", now);

        repository.append("ses_1", "run_1", now, new RunStarted("你好"), SessionStatus.RUNNING);
        repository.append("ses_1", "run_1", now.plusSeconds(1), new ToolCompleted("call_1", "读取 12 行", 42L),
            SessionStatus.RUNNING);
        repository.append("ses_1", "run_1", now.plusSeconds(2),
            new RunCompleted("完成", List.of("a.txt"), List.of("mvn -q test → exit 0")), SessionStatus.COMPLETED);

        // 重新打开同一个库，验证真的落盘而不是内存
        JdbcSessionRepository reopened =
            new JdbcSessionRepository(new SqliteStore(database), new EventCodec(JsonMapper.builder().build()));
        List<EventEnvelope> events = reopened.events("ses_1");

        assertEquals(3, events.size());
        assertEquals(1, events.get(0).sequence());
        assertTrue(events.get(0).payload() instanceof RunStarted started && "你好".equals(started.input()));
        assertTrue(events.get(1).payload() instanceof ToolCompleted completed && completed.latencyMs() == 42L);
        assertTrue(
            events.get(2).payload() instanceof RunCompleted done && done.changedFiles().equals(List.of("a.txt")));

        Session session = reopened.find("ses_1").orElseThrow();
        assertEquals("第一个会话", session.title());
        assertEquals("E:\\work", session.workspace());
        assertEquals(SessionStatus.COMPLETED, session.status());
    }

    @Test
    void replaysAbortedBlockAcrossReopenAndContinuesLiveDelivery() throws Exception {
        Instant now = Instant.now();
        repository.create("ses_aborted", "作废块回放", null, now);
        repository.append("ses_aborted", "run_1", now, new RunStarted("任务"), SessionStatus.RUNNING);
        var aborted = AssistantBlockEvent.aborted("run_1:0:0", 0, AssistantBlockKind.REASONING, 2);
        repository.append("ses_aborted", "run_1", now, aborted, SessionStatus.RUNNING);
        JdbcSessionRepository reopened =
            new JdbcSessionRepository(new SqliteStore(database), new EventCodec(JsonMapper.builder().build()));
        assertEquals(aborted, reopened.events("ses_aborted").get(1).payload());
        assertEquals(List.of(1L, 2L),
            reopened.eventsPageAfter("ses_aborted", 0, 80).stream().map(EventEnvelope::sequence).toList());
        assertEquals(aborted, reopened.eventsPage("ses_aborted", null, 80).get(1).payload());
        SessionService sessions = new SessionService(Clock.systemUTC(), reopened);
        var delivered = new LinkedBlockingQueue<EventEnvelope>();
        try (var subscription = sessions.subscribe("ses_aborted", 0, delivered::add)) {
            assertEquals(1L, delivered.poll(5, TimeUnit.SECONDS).sequence());
            EventEnvelope reset = delivered.poll(5, TimeUnit.SECONDS);
            assertEquals(2L, reset.sequence());
            assertEquals(aborted, reset.payload());
            sessions.publish("ses_aborted", "run_1", new RunCompleted("完成", List.of(), List.of()));
            assertEquals(3L, delivered.poll(5, TimeUnit.SECONDS).sequence());
            assertFalse(subscription.isClosed(), subscription.closeReason());
        }
        assertEquals(0, sessions.subscriberCount());
        assertEquals(3, reopened.eventCount("ses_aborted"));
    }

    /** 侧边对话的父会话要落盘：重启后前端靠它把标签归回原来的任务。 */
    @Test
    void persistsTheParentOfASideChat() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        repository.create("ses_parent", "主任务", "E:\\work", now);
        repository.create("ses_side", "侧边对话", "E:\\work", now, null, false, "ses_parent");

        Session side = repository.find("ses_side").orElseThrow();
        assertTrue(side.isSide());
        assertEquals("ses_parent", side.parentSessionId());
        assertFalse(repository.find("ses_parent").orElseThrow().isSide());
    }

    @Test
    void assignsMonotonicSequencePerSession() {
        repository.create("ses_1", "a", null, Instant.now());
        repository.create("ses_2", "b", null, Instant.now());

        repository.append("ses_1", "run_1", Instant.now(), new RunStarted("1"), SessionStatus.RUNNING);
        repository.append("ses_2", "run_2", Instant.now(), new RunStarted("2"), SessionStatus.RUNNING);
        repository.append("ses_1", "run_3", Instant.now(), new RunStarted("3"), SessionStatus.RUNNING);

        // 序号按会话独立自增：交叉写入不会串号
        assertEquals(List.of(1L, 2L), repository.events("ses_1").stream().map(EventEnvelope::sequence).toList());
        assertEquals(List.of(2L), repository.eventsAfter("ses_1", 1L).stream().map(EventEnvelope::sequence).toList());
        assertEquals(List.of(1L), repository.events("ses_2").stream().map(EventEnvelope::sequence).toList());
    }

    @Test
    void listsRenameAndDeleteSessions() {
        repository.create("ses_1", "旧标题", null, Instant.parse("2026-01-01T00:00:00Z"));
        repository.create("ses_2", "第二个", null, Instant.parse("2026-01-02T00:00:00Z"));

        assertEquals(List.of("ses_2", "ses_1"), repository.list().stream().map(Session::id).toList());
        assertTrue(repository.rename("ses_1", "新标题"));
        assertEquals("新标题", repository.find("ses_1").orElseThrow().title());

        repository.append("ses_1", "run_1", Instant.now(), new RunStarted("x"), SessionStatus.RUNNING);
        assertTrue(repository.delete("ses_1"));
        assertFalse(repository.delete("ses_1"));
        assertThrows(NoSuchSessionException.class, () -> repository.events("ses_1"));
        assertEquals(1, repository.list().size());
    }

    @Test
    void sessionActivityDoesNotRoundAwayFractionalTime() {
        Instant earlier = Instant.parse("2026-01-01T00:00:00.500Z");
        Instant later = earlier.plusNanos(1_000);
        repository.create("ses_a", "旧", null, earlier);
        repository.create("ses_b", "新", null, later);

        assertEquals(List.of("ses_b", "ses_a"), repository.list().stream().map(Session::id).toList());
        assertEquals(List.of("ses_b", "ses_a"), repository.listByProject(null).stream().map(Session::id).toList());
        assertFalse(repository.touch("ses_b", earlier));
        repository.append("ses_b", "run", earlier, new RunStarted("迟到事件"), SessionStatus.RUNNING);
        assertEquals(later, repository.find("ses_b").orElseThrow().updatedAt());
        assertTrue(repository.touch("ses_b", later.plusNanos(1)));
    }

    @Test
    void pagesEventsFromTheTailWithoutLoadingEverything() {
        repository.create("ses_1", "分页", null, Instant.now());
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        for (int i = 1; i <= 10; i++) {
            repository.append("ses_1", "run_1", now.plusSeconds(i), new RunStarted("第 " + i + " 条"),
                SessionStatus.RUNNING);
        }

        assertEquals(10, repository.eventCount("ses_1"));

        // 最新一页：序号 6..10，升序返回
        List<EventEnvelope> latest = repository.eventsPage("ses_1", null, 5);
        assertEquals(List.of(6L, 7L, 8L, 9L, 10L), latest.stream().map(EventEnvelope::sequence).toList());

        // 向下恢复被窗口回收的新消息时按索引正向取一页
        List<EventEnvelope> later = repository.eventsPageAfter("ses_1", 5L, 3);
        assertEquals(List.of(6L, 7L, 8L), later.stream().map(EventEnvelope::sequence).toList());
        assertTrue(repository.eventsPageAfter("ses_1", 10L, 5).isEmpty());

        // 往前翻：序号 1..5
        List<EventEnvelope> earlier = repository.eventsPage("ses_1", 6L, 5);
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), earlier.stream().map(EventEnvelope::sequence).toList());

        // 已经到最早一条，前面没有更多
        assertTrue(repository.eventsPage("ses_1", 1L, 5).isEmpty());
        assertEquals(0, repository.eventCount("ses_missing"));
    }

    @Test
    void deletingExpiredEventsKeepsSessions() {
        SqliteStore store = new SqliteStore(database);
        JdbcSessionRepository repo = new JdbcSessionRepository(store, new EventCodec(JsonMapper.builder().build()));
        repo.create("ses_1", "保留策略", null, Instant.parse("2020-01-01T00:00:00Z"));
        repo.append("ses_1", "run_1", Instant.parse("2020-01-02T00:00:00Z"), new RunStarted("旧"),
            SessionStatus.RUNNING);

        assertEquals(1, store.deleteEventsBefore(Instant.parse("2021-01-01T00:00:00Z")));
        assertEquals(0, repo.eventCount("ses_1"));
        // 会话本身不能被清理掉，否则界面上的记录会凭空消失
        assertTrue(repo.find("ses_1").isPresent());
    }

    @Test
    void eventRetentionComparesFractionalInstantsAndProtectsResumableRuns() {
        SqliteStore store = new SqliteStore(database);
        JdbcSessionRepository repo = new JdbcSessionRepository(store, new EventCodec(JsonMapper.builder().build()));
        repo.create("ses_time", "时间边界", null, Instant.parse("2020-01-01T00:00:00Z"));
        repo.append("ses_time", "run_time", Instant.parse("2020-01-01T00:00:00.1Z"), new RunStarted("保留"),
            SessionStatus.COMPLETED);
        repo.append("ses_time", "run_time", Instant.parse("2020-01-01T00:00:00Z"), new RunStarted("删除"),
            SessionStatus.COMPLETED);

        assertEquals(1, store.deleteEventsBefore(Instant.parse("2020-01-01T00:00:00.05Z")));
        assertEquals(1, repo.eventCount("ses_time"));

        repo.append("ses_time", "run_active", Instant.parse("2020-01-01T00:00:00Z"), new RunStarted("活动"),
            SessionStatus.RUNNING);
        new JdbcRunCheckpointRepository(store).save(RunCheckpoint.start("run_active", "ses_time", "/work", "owner",
            Instant.parse("2020-01-01T00:00:00Z"), Duration.ofSeconds(30)));
        assertEquals(0, store.deleteEventsBefore(Instant.parse("2021-01-01T00:00:00Z")));
    }

    @Test
    void appendingToUnknownSessionFails() {
        assertThrows(NoSuchSessionException.class,
            () -> repository.append("ses_missing", "run_1", Instant.now(), new RunStarted("x"), SessionStatus.RUNNING));
    }

    @Test
    void rejectsOversizedEventPayloadOnWriteToPreventPoisoningReplay() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        repository.create("ses_big", "防毒丸", null, now);
        repository.append("ses_big", "run_1", now, new RunStarted("正常消息"), SessionStatus.RUNNING);

        String oversized = "x".repeat((int)JdbcSessionRepository.MAX_EVENT_PAYLOAD_BYTES + 1024);
        assertThrows(EventTooLargeException.class, () -> repository.append("ses_big", "run_1", now.plusSeconds(1),
            new ToolCompleted("call_big", oversized, 1L), SessionStatus.RUNNING));

        assertEquals(1, repository.eventCount("ses_big"), "超限事件不得落盘污染历史");
        List<EventEnvelope> replayed = repository.replayPage("ses_big", 0, 10, 50);
        assertEquals(1, replayed.size(), "历史回放应继续正常可用");
    }

    @Test
    void eventsOfTypeUsesCompositeIndexAndMatchesSubsecondTimestamps() throws Exception {
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        repository.create("ses_idx", "索引测试", null, base);
        repository.append("ses_idx", "r1", base, new RunCompleted("0", List.of(), List.of()), SessionStatus.COMPLETED);
        repository.append("ses_idx", "r2", Instant.parse("2026-01-01T00:00:00.1Z"),
            new RunCompleted("1", List.of(), List.of()), SessionStatus.COMPLETED);
        repository.append("ses_idx", "r3", Instant.parse("2026-01-01T00:00:00.5Z"),
            new RunCompleted("2", List.of(), List.of()), SessionStatus.COMPLETED);
        repository.append("ses_idx", "r4", base.plusSeconds(2), new RunCompleted("3", List.of(), List.of()),
            SessionStatus.COMPLETED);

        List<EventEnvelope> filtered =
            repository.eventsOfType("run.completed", Instant.parse("2026-01-01T00:00:00.2Z"));
        assertEquals(List.of("r3", "r4"), filtered.stream().map(EventEnvelope::runId).toList());

        SqliteStore store = new SqliteStore(database);
        String createdAt = SqliteStore.normalizedInstantSql("created_at");
        List<String> plan = new ArrayList<>();
        try (var conn = store.open();
            var stmt = conn.prepareStatement("EXPLAIN QUERY PLAN SELECT session_id, sequence, run_id, type, payload, "
                + "created_at FROM events WHERE type = ? AND created_at >= ? AND " + createdAt + " >= ? ORDER BY "
                + createdAt + ", session_id, sequence")) {
            stmt.setString(1, "run.completed");
            stmt.setString(2, "2026-01-01T00:00:00");
            stmt.setString(3, SqliteStore.canonicalInstant(Instant.parse("2026-01-01T00:00:00.2Z")));
            try (var rows = stmt.executeQuery()) {
                while (rows.next()) {
                    plan.add(rows.getString("detail"));
                }
            }
        }
        assertTrue(
            plan.stream().anyMatch(line -> line.contains("idx_events_result_time") && line.contains("created_at>")),
            "eventsOfType 应利用复合索引 idx_events_result_time 的时间列范围扫描，实际计划：" + plan);
    }

    @Test
    void sqliteStoreRetriesTransientWriteLocksAndDetectsCorruptDatabase() throws Exception {
        SqliteStore store = new SqliteStore(database);
        assertTrue(store.quickCheck());

        // 另一条连接短暂持有写锁，验证 SqliteStore.update 与 transaction 均能平滑重试成功
        CountDownLatch lockHeld = new CountDownLatch(1);
        Thread locker = new Thread(() -> {
            try (var conn = DriverManager.getConnection("jdbc:sqlite:" + database); var stmt = conn.createStatement()) {
                stmt.execute("BEGIN IMMEDIATE");
                lockHeld.countDown();
                Thread.sleep(60);
                stmt.execute("COMMIT");
            } catch (Exception ignored) {
            }
        });
        locker.start();
        assertTrue(lockHeld.await(2, TimeUnit.SECONDS));
        store.update("INSERT INTO settings(key, value) VALUES ('k1', 'v1')", "写入配置失败");
        store.transaction(() -> store.update("INSERT INTO settings(key, value) VALUES ('k2', 'v2')", "事务写入失败"));
        locker.join(2000);
        assertEquals("v1", store.queryOne("SELECT value FROM settings WHERE key='k1'", s -> {
        }, r -> r.getString(1), "read").orElseThrow());
        assertEquals("v2", store.queryOne("SELECT value FROM settings WHERE key='k2'", s -> {
        }, r -> r.getString(1), "read").orElseThrow());

        Path corrupt = tempDir.resolve("corrupt.db");
        Files.writeString(corrupt, "not a valid sqlite database payload");
        assertThrows(IllegalStateException.class, () -> new SqliteStore(corrupt));
    }
}
