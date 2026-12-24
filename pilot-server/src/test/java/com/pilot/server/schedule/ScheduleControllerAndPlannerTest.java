package com.pilot.server.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolNames;
import com.pilot.core.session.SessionService;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 覆盖重构后的控制器构造守卫、空请求体拦截、端点委托、{@link ScheduleWakeTool} 以及 {@link RecurringCronPlanner} 防会话泄漏边界。
 */
class ScheduleControllerAndPlannerTest {

    @TempDir
    Path root;

    @Test
    void scheduleControllerValidatesArgsAndDelegatesAllEndpoints() {
        assertThrows(IllegalArgumentException.class, () -> new ScheduleController(null));

        ScheduleService service = mock(ScheduleService.class);
        ScheduleController controller = new ScheduleController(service);
        Instant future = Instant.parse("2026-12-30T10:00:00Z");
        ScheduledTask task = new ScheduledTask("schedule_1", "示例", "ses_1", null, "执行检查", null, null, future, "UTC",
            ScheduleState.SCHEDULED.name(), null, 0, 0, null, "等待执行", List.of(), 0, null);
        var createReq = new ScheduleService.Create("示例", "ses_src", "执行检查", future, "UTC", null, null, true, false);
        var updateReq = new ScheduleService.Update("prof_a", "high", future);
        var preview = new GitWorktrees.Preview("base", "HEAD", "HEAD", List.of(), "", false, "rev_1", "");

        when(service.list()).thenReturn(List.of(task));
        when(service.create(createReq)).thenReturn(task);
        when(service.update("schedule_1", updateReq)).thenReturn(task);
        when(service.runNow("schedule_1")).thenReturn(task);
        when(service.handoffPreview("schedule_1")).thenReturn(preview);
        when(service.handoff("schedule_1", "rev_1")).thenReturn(task);
        when(service.handoff("schedule_1", null)).thenReturn(task);
        when(service.control("schedule_1", "pause", future)).thenReturn(task);

        assertEquals(List.of(task), controller.list());
        assertSame(task, controller.create(createReq));
        assertSame(task, controller.update("schedule_1", updateReq));
        assertSame(task, controller.runNow("schedule_1"));
        assertSame(preview, controller.handoffPreview("schedule_1"));
        assertSame(task, controller.handoff("schedule_1", new ScheduleController.Handoff("rev_1")));
        assertSame(task, controller.handoff("schedule_1", null));
        assertSame(task, controller.control("schedule_1", new ScheduleController.Control("pause", future)));

        assertEquals("缺少操作",
            assertThrows(IllegalArgumentException.class, () -> controller.control("schedule_1", null)).getMessage());
        assertEquals("缺少操作", assertThrows(IllegalArgumentException.class,
            () -> controller.control("schedule_1", new ScheduleController.Control(null, null))).getMessage());
    }

    @Test
    void automationControllerValidatesArgsAndDelegatesAllEndpoints() {
        assertThrows(IllegalArgumentException.class, () -> new AutomationController(null));

        RecurringScheduleService service = mock(RecurringScheduleService.class);
        AutomationController controller = new AutomationController(service);
        var taskCreate = new ScheduleService.Create("每日检查", "ses_1", "检查仓库", null, "UTC", null, null, false, false);
        var createReq = new RecurringScheduleService.Create(taskCreate, "0 9 * * *", "ONCE");
        var series = new RecurringScheduleService.Series("series_1", "每日检查", taskCreate, "0 0 9 * * *", "UTC", "ONCE",
            SeriesState.ACTIVE.name(), Instant.parse("2026-12-30T09:00:00Z"), null, 0, "等待首次执行", 1, "/repo", null,
            null);
        var scheduled = new ScheduledTask("schedule_now", "每日检查", "ses_2", null, "检查仓库", null, null,
            Instant.parse("2026-12-30T09:00:00Z"), "UTC", ScheduleState.RUNNING.name(), "run_1", 1, 0, null, "正在执行",
            List.of(), 1, null);
        var times = new RecurringScheduleService.Times(Instant.parse("2026-12-30T09:00:00Z"), List.of(), "UTC");
        var template = new RecurringScheduleService.Template("template_1", "默认模板", 1, taskCreate,
            Instant.parse("2026-12-30T09:00:00Z"));
        var starters = RecurringCronPlanner.starterTemplates();

        when(service.list()).thenReturn(List.of(series));
        when(service.create(createReq)).thenReturn(series);
        when(service.update(eq("series_1"), eq(1L), any())).thenReturn(series);
        when(service.starterTemplates()).thenReturn(starters);
        when(service.control("series_1", 1L, "pause")).thenReturn(series);
        when(service.runNow("series_1")).thenReturn(scheduled);
        when(service.times("2026-12-30T09:00", "UTC", "0 9 * * *")).thenReturn(times);
        when(service.templates()).thenReturn(List.of(template));
        when(service.saveTemplate("template_1", 0L, "默认模板", taskCreate)).thenReturn(template);

        assertEquals(List.of(series), controller.list());
        assertSame(series, controller.create(createReq));
        assertSame(series, controller.update("series_1",
            new AutomationController.UpdateInput(1L, taskCreate, "0 10 * * *", "SKIP", "/repo")));
        assertEquals(starters, controller.starters());
        assertSame(series, controller.control("series_1", new AutomationController.Control(1L, "pause")));
        assertSame(scheduled, controller.runNow("series_1"));
        assertSame(times, controller.times(new AutomationController.TimeInput("2026-12-30T09:00", "UTC", "0 9 * * *")));
        assertEquals(List.of(template), controller.templates());
        assertSame(template,
            controller.template(new AutomationController.TemplateInput("template_1", 0L, "默认模板", taskCreate)));
        controller.remove("template_1", 1L);
        verify(service).deleteTemplate("template_1", 1L);

        assertEquals("缺少周期配置",
            assertThrows(IllegalArgumentException.class, () -> controller.update("series_1", null)).getMessage());
        assertEquals("缺少操作",
            assertThrows(IllegalArgumentException.class, () -> controller.control("series_1", null)).getMessage());
        assertEquals("缺少操作", assertThrows(IllegalArgumentException.class,
            () -> controller.control("series_1", new AutomationController.Control(1L, null))).getMessage());
        assertEquals("请填写执行时间和时区",
            assertThrows(IllegalArgumentException.class, () -> controller.times(null)).getMessage());
        assertEquals("请填写模板名称和目标",
            assertThrows(IllegalArgumentException.class, () -> controller.template(null)).getMessage());
    }

    @Test
    void plannerDoesNotLeakDedicatedSessionWhenCronOrMisfireIsInvalid() {
        Clock clock = Clock.fixed(Instant.parse("2026-06-01T08:00:00Z"), ZoneOffset.UTC);
        SessionService sessions = new SessionService(clock);
        ObjectMapper mapper = JsonMapper.builder().build();
        var db = new SqliteStore(root.resolve("guard.db"));
        var schedules = new ScheduleService(new ScheduleRepository(db, mapper), sessions, mock(RunStarter.class),
            new TaskControlService(mapper, new PilotDataDir(root.resolve("data").toString())), null, clock);
        var recurring = new RecurringScheduleService(new AutomationStore(db), mapper, schedules, sessions, clock);

        int before = sessions.list().size();
        var task = new ScheduleService.Create("孤立会话防护", "", "检查仓库", null, "UTC", null, null, false, false);
        assertThrows(IllegalArgumentException.class, () -> recurring
            .create(new RecurringScheduleService.Create(task, "* * * * * *", "ONCE", root.toString())));
        assertThrows(IllegalArgumentException.class, () -> recurring
            .create(new RecurringScheduleService.Create(task, "0 9 * * *", "INVALID", root.toString())));
        assertEquals(before, sessions.list().size(), "校验失败时不应创建孤立来源会话");
    }

    @Test
    void constructorsAndWakeToolRejectMissingRequiredDependencies() {
        ObjectMapper mapper = JsonMapper.builder().build();
        Clock clock = Clock.fixed(Instant.parse("2026-06-01T08:00:00Z"), ZoneOffset.UTC);
        SessionService sessions = new SessionService(clock);
        RunStarter runs = mock(RunStarter.class);
        TaskControlService tasks = mock(TaskControlService.class);
        ScheduleRepository repo = new ScheduleRepository((SqliteStore)null, mapper);

        assertThrows(IllegalArgumentException.class, () -> new ScheduleRepository((SqliteStore)null, null));
        assertThrows(IllegalArgumentException.class, () -> new ScheduleService(null, sessions, runs, tasks, null, clock));
        assertThrows(IllegalArgumentException.class, () -> new ScheduleService(repo, sessions, runs, tasks, null, null));
        assertThrows(IllegalArgumentException.class,
            () -> new RecurringScheduleService(null, mapper, mock(ScheduleService.class), sessions, clock));
        assertThrows(IllegalArgumentException.class, () -> new ScheduleWakeTool(null, "ses_1"));
        assertThrows(IllegalArgumentException.class, () -> new ScheduleWakeTool(mock(ScheduleService.class), null));

        ScheduleService mockService = mock(ScheduleService.class);
        Instant wakeAt = Instant.parse("2026-06-01T09:00:00Z");
        when(mockService.waitUntil("ses_1", wakeAt, "等待构建")).thenReturn("已保存");
        ScheduleWakeTool tool = new ScheduleWakeTool(mockService, "ses_1");
        assertEquals(ToolNames.WAIT_UNTIL, tool.name());
        assertTrue(tool.readOnly());
        assertTrue(tool.description().contains(String.valueOf(ScheduleLimits.MIN_WAIT_SECONDS)));
        assertEquals("已保存", tool.execute(Map.of("run_at", wakeAt.toString(), "reason", "等待构建")));
    }
}
