package com.pilot.server.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.session.SessionService;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.json.JsonMapper;

class RecurringScheduleServiceTest {
    @TempDir
    Path root;
    final FixedClock clock = new FixedClock(Instant.parse("2026-06-01T08:10:00Z"));
    final JsonMapper mapper = JsonMapper.builder().build();
    SessionService sessions;
    ScheduleService schedules;
    RecurringScheduleService recurring;

    @BeforeEach
    void setup() {
        sessions = new SessionService(clock);
        var db = new SqliteStore(root.resolve("recurring.db"));
        var store = new AutomationStore(db);
        schedules = new ScheduleService(new ScheduleRepository(db, mapper), sessions, mock(RunStarter.class),
            new TaskControlService(mapper, new PilotDataDir(root.resolve("data").toString())), null, clock);
        recurring = new RecurringScheduleService(store, mapper, schedules, sessions, clock);
    }

    @Test
    void starterTemplatesIncludeMultiSessionPatrolWithExpectedDefaults() {
        var templates = recurring.starterTemplates();
        assertEquals(4, templates.size());
        assertEquals(4, templates.stream().map(RecurringScheduleService.StarterTemplate::id).distinct().count());

        var patrol = templates.stream().filter(t -> "multi-session-patrol".equals(t.id())).findFirst().orElseThrow();
        assertEquals("多会话看门狗与项目健康定时巡检", patrol.name());
        assertEquals("*/30 * * * *", patrol.cron());
        assertEquals(MisfirePolicy.SKIP.name(), patrol.misfire());
        assertFalse(patrol.isolated());
        assertFalse(patrol.requireResearch());
        assertTrue(patrol.prompt().contains("delegate_session(action=\"patrol\")"));
        assertTrue(patrol.prompt().contains("delegate_session(action=\"status\")"));
        assertTrue(patrol.prompt().contains("严禁重复无进展重试"));
    }

    @Test
    void multiSessionPatrolTemplateParsesCronAndInstantiatesSeries() {
        var patrol = recurring.starterTemplates().stream().filter(t -> "multi-session-patrol".equals(t.id()))
            .findFirst().orElseThrow();

        String normalized =
            RecurringScheduleService.validateCron(patrol.cron(), clock.instant(), ZoneId.of("Asia/Shanghai"));
        assertEquals("0 */30 * * * *", normalized);

        var preview = recurring.times("2026-06-01T16:30", "Asia/Shanghai", patrol.cron());
        assertEquals(Instant.parse("2026-06-01T08:30:00Z"), preview.runAt());
        assertTrue(preview.next().size() >= 3);
        assertEquals(Duration.ofMinutes(30), Duration.between(preview.next().get(0), preview.next().get(1)));
        assertEquals(Duration.ofMinutes(30), Duration.between(preview.next().get(1), preview.next().get(2)));

        var task = new ScheduleService.Create(patrol.name(), "", patrol.prompt(), null, "Asia/Shanghai", null, null,
            false, patrol.isolated(), patrol.requireResearch());
        var series = recurring
            .create(new RecurringScheduleService.Create(task, patrol.cron(), patrol.misfire(), root.toString()));

        assertEquals(patrol.name(), series.name());
        assertEquals("0 */30 * * * *", series.cron());
        assertEquals(MisfirePolicy.SKIP.name(), series.misfire());
        assertEquals(SeriesState.ACTIVE.name(), series.state());
        assertEquals(root.toString(), series.sourceWorkspace());
        assertEquals(Instant.parse("2026-06-01T08:30:00Z"), series.nextAt());
        assertNotNull(series.task().sourceSessionId());
        assertFalse(series.task().sourceSessionId().isBlank());
        assertEquals(Boolean.FALSE, series.task().isolated());
        assertEquals(series.id(), recurring.get(series.id()).id());
    }

    @Test
    void allStarterTemplatesCanBeInstantiatedWithoutError() {
        String sourceSessionId = sessions.createSession("模板测试会话", root.toString()).id();
        for (var template : recurring.starterTemplates()) {
            var task = new ScheduleService.Create(template.name(), sourceSessionId, template.prompt(), null,
                "Asia/Shanghai", null, null, false, template.isolated(), template.requireResearch());
            var created =
                recurring.create(new RecurringScheduleService.Create(task, template.cron(), template.misfire()));
            assertEquals(SeriesState.ACTIVE.name(), created.state());
            assertTrue(created.nextAt().isAfter(clock.instant()));
            assertEquals(template.misfire(), created.misfire());
        }
        assertEquals(recurring.starterTemplates().size(), recurring.list().size());
    }

    static class FixedClock extends Clock {
        private final Instant at;

        FixedClock(Instant at) {
            this.at = at;
        }

        @Override
        public Instant instant() {
            return at;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
