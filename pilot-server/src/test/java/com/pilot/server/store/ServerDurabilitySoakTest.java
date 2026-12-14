package com.pilot.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.message.ToolCall;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Run;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;

import tools.jackson.databind.json.JsonMapper;

/**
 * 持久化与重启韧性：事件序列在关闭/重开后必须连续，多个会话并发追加不能串号。
 *
 * <p>这不是完整的崩溃恢复矩阵，而是把最容易回退的底层保证钉住：SQLite 事件序列、会话状态、
 * 以及重开数据库后继续追加时的序号连续性。上层的中断收尾由 InterruptedRunRecoveryTest 覆盖。
 */
class ServerDurabilitySoakTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    Path directory;

    @Test
    void restartKeepsEventSequencesAndSessionStateDurable() throws Exception {
        Path database = directory.resolve("pilot.db");
        String sessionId;
        long lastSequence;
        try (SqliteStore store = new SqliteStore(database)) {
            SessionService sessions = sessionService(store);
            sessionId = sessions.createSession("soak").id();
            for (int i = 0; i < 30; i++) {
                Run run = sessions.sendMessage(sessionId, "turn-" + i);
                sessions.publish(sessionId, run.runId(), new RunCompleted("ok-" + i, List.of(), List.of()));
            }
            List<EventEnvelope> events = sessions.events(sessionId);
            assertEquals(60, events.size());
            assertContiguous(events);
            lastSequence = events.getLast().sequence();
        }

        try (SqliteStore reopened = new SqliteStore(database)) {
            SessionService sessions = sessionService(reopened);
            Session restored = sessions.find(sessionId).orElseThrow();
            assertEquals(SessionStatus.COMPLETED, restored.status());
            assertEquals(60, sessions.events(sessionId).size());

            Run run = sessions.sendMessage(sessionId, "after-restart");
            sessions.publish(sessionId, run.runId(), new RunCompleted("ok-after", List.of(), List.of()));
            List<EventEnvelope> events = sessions.events(sessionId);
            assertEquals(62, events.size());
            assertContiguous(events);
            assertEquals(lastSequence + 1, events.get(events.size() - 2).sequence());
            assertEquals(lastSequence + 2, events.getLast().sequence());
        }
    }

    @Test
    void concurrentTurnsAcrossSessionsKeepPerSessionSequenceContiguous() throws Exception {
        try (SqliteStore store = new SqliteStore(directory.resolve("pilot-concurrent.db"))) {
            SessionService sessions = sessionService(store);
            List<String> ids = new ArrayList<>();
            for (int index = 0; index < 4; index++) {
                ids.add(sessions.createSession("concurrent-" + index).id());
            }

            ExecutorService pool = Executors.newFixedThreadPool(ids.size());
            try {
                List<Future<?>> futures = new ArrayList<>();
                for (String id : ids) {
                    futures.add(pool.submit(() -> {
                        for (int turn = 0; turn < 10; turn++) {
                            Run run = sessions.sendMessage(id, "turn-" + turn);
                            sessions.publish(id, run.runId(), new RunCompleted("ok", List.of(), List.of()));
                        }
                    }));
                }
                for (Future<?> future : futures) {
                    future.get(120, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }

            for (String id : ids) {
                List<EventEnvelope> events = sessions.events(id);
                assertEquals(20, events.size());
                assertContiguous(events);
            }
        }
    }

    @Test
    void toolJournalReplaysAfterRestartAndRefusesWhenTheFileChanged() throws Exception {
        Path database = directory.resolve("journal.db");
        Path target = directory.resolve("created.txt");
        Files.writeString(target, "v1");
        ToolCall call = new ToolCall("call_1", "write_file", Map.of("path", target.toString(), "content", "v1"));

        try (SqliteStore store = new SqliteStore(database)) {
            JdbcToolCallJournal journal = new JdbcToolCallJournal(store, MAPPER, "ses_1", directory, null);
            journal.record("run_1", call, "ok", List.of(target.toString()), List.of(), true);
        }

        try (SqliteStore reopened = new SqliteStore(database)) {
            JdbcToolCallJournal journal = new JdbcToolCallJournal(reopened, MAPPER, "ses_1", directory, null);
            assertEquals(true, journal.replay("run_1", call).isPresent(), "重启后应能复用写文件结果");
            Files.writeString(target, "user-edited");
            assertEquals(true, journal.replay("run_1", call).isEmpty(), "文件被改过就不能复用旧结果");
        }
    }

    private static SessionService sessionService(SqliteStore store) {
        return new SessionService(Clock.systemUTC(), new JdbcSessionRepository(store, new EventCodec(MAPPER)));
    }

    private static void assertContiguous(List<EventEnvelope> events) {
        long expected = 1;
        for (EventEnvelope event : events) {
            assertEquals(expected, event.sequence());
            expected++;
        }
    }
}
