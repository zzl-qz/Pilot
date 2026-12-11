package com.pilot.server.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.pilot.core.session.SessionService;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 覆盖定时任务模型档/推理力度持久化与透传、立即运行 (run_now) 幂等防重入与周期不打乱 Cron、以及非法参数边界。 */
class ScheduleModelAndRunNowTest {
    @TempDir
    Path root;
    final MutableClock clock = new MutableClock();
    final JsonMapper mapper = JsonMapper.builder().build();
    SessionService sessions;
    TaskControlService tasks;
    ScheduleRepository repository;
    CapturingRunner runner;
    ScheduleService service;
    RecurringScheduleService recurring;
    String source;

    @BeforeEach
    void setup() {
        sessions = new SessionService(clock);
        source = sessions.createSession("模型档与立即运行测试", root.toString()).id();
        tasks = new TaskControlService(mapper, new PilotDataDir(root.resolve("data").toString()));
        var db = new SqliteStore(root.resolve("schedules.db"));
        repository = new ScheduleRepository(db, mapper);
        runner = new CapturingRunner();
        service = new ScheduleService(repository, sessions, runner, tasks, null, clock);
        recurring = new RecurringScheduleService(new AutomationStore(db), mapper, service, sessions, clock);
    }

    @Test
    void persistsModelOptionsAcrossSqliteReopenAndForwardsStartOptions() {
        var created = service.create(new ScheduleService.Create("高配模型任务", source, "深度审计代码",
            clock.instant().plusSeconds(300), "Asia/Shanghai", null, null, true, false, false, "prof_opus", " HIGH "));
        assertEquals("prof_opus", created.modelProfileId());
        assertEquals("high", created.reasoningEffort());

        var reopened = new ScheduleRepository(new SqliteStore(root.resolve("schedules.db")), mapper);
        var loaded = reopened.find(created.id()).orElseThrow();
        assertEquals("prof_opus", loaded.modelProfileId());
        assertEquals("high", loaded.reasoningEffort());

        clock.at = clock.at.plusSeconds(301);
        service.tick();
        assertEquals(1, runner.starts.get());
        assertEquals(1, runner.capturedOptions.size());
        var opts = runner.capturedOptions.getFirst();
        assertEquals("prof_opus", opts.modelProfileId());
        assertEquals("high", opts.reasoningEffort());
        assertEquals(created.id(), opts.task().automation().scheduleId());
    }

    @Test
    void updatesModelOptionsWhilePendingOrPausedAndRejectsRunningOrFinished() {
        var job = service.create(new ScheduleService.Create("可编辑任务", source, "运行回归", clock.instant().plusSeconds(600),
            "UTC", null, null, true, false, false, "prof_a", "low"));
        var updated = service.update(job.id(), new ScheduleService.Update("prof_b", "max"));
        assertEquals("prof_b", updated.modelProfileId());
        assertEquals("max", updated.reasoningEffort());

        // 清空回到跟随全局默认
        var cleared = service.update(job.id(), new ScheduleService.Update("  ", ""));
        assertNull(cleared.modelProfileId());
        assertNull(cleared.reasoningEffort());

        // 运行中不可修改配置
        service.runNow(job.id());
        assertThrows(IllegalArgumentException.class,
            () -> service.update(job.id(), new ScheduleService.Update("prof_c", "medium")));
    }

    @Test
    void legacyJsonPayloadsWithoutModelFieldsDeserializeSafely() {
        var job = service.create(new ScheduleService.Create("历史兼容", source, "检查旧数据", clock.instant().plusSeconds(120),
            "UTC", null, null, true, false, false, "prof_x", "medium"));
        ObjectNode jobJson = (ObjectNode)mapper.valueToTree(job);
        jobJson.remove("modelProfileId");
        jobJson.remove("reasoningEffort");
        ScheduledTask restoredJob = mapper.treeToValue(jobJson, ScheduledTask.class);
        assertNull(restoredJob.modelProfileId());
        assertNull(restoredJob.reasoningEffort());

        var series = recurring.create(new RecurringScheduleService.Create(new ScheduleService.Create("历史周期", source,
            "周期检查", clock.instant().plusSeconds(120), "UTC", null, null, true, false, false, "prof_x", "high"),
            "0 0 9 * * *", "ONCE"));
        ObjectNode seriesJson = (ObjectNode)mapper.valueToTree(series);
        seriesJson.remove("modelProfileId");
        seriesJson.remove("reasoningEffort");
        ((ObjectNode)seriesJson.get("task")).remove("modelProfileId");
        ((ObjectNode)seriesJson.get("task")).remove("reasoningEffort");
        var restoredSeries = mapper.treeToValue(seriesJson, RecurringScheduleService.Series.class);
        assertNull(restoredSeries.modelProfileId());
        assertNull(restoredSeries.reasoningEffort());
        assertNull(restoredSeries.task().modelProfileId());
        assertNull(restoredSeries.task().reasoningEffort());
    }

    @Test
    void runNowDispatchesFutureScheduledAndPausedTasksAndRemainsIdempotent() throws Exception {
        // 1. 未来时间的 SCHEDULED 任务立即派发（不受 runAt.isAfter(now) 限制）
        var futureJob = service.create(new ScheduleService.Create("未来任务", source, "立即测试",
            clock.instant().plusSeconds(86400), "UTC", null, null, true, false, false, "prof_fast", "low"));
        var running = service.runNow(futureJob.id());
        assertEquals("RUNNING", running.state());
        assertEquals(clock.instant(), running.runAt());
        assertEquals(1, runner.starts.get());
        assertEquals("prof_fast", runner.capturedOptions.getFirst().modelProfileId());
        assertEquals("low", runner.capturedOptions.getFirst().reasoningEffort());

        // 2. 再次调用 runNow / control("run_now") 与并发重入均幂等不重复派发
        assertEquals(running.runId(), service.runNow(futureJob.id()).runId());
        assertEquals(running.runId(), service.control(futureJob.id(), "run_now", null).runId());
        assertEquals(1, runner.starts.get());

        // 3. PAUSED（未启动过）任务允许立即运行
        var pausedJob = service.create(new ScheduleService.Create("暂停任务", source, "从暂停立即运行",
            clock.instant().plusSeconds(86400), "UTC", null, null, true, false, false, "prof_pro", "max"));
        service.control(pausedJob.id(), "pause", null);
        assertEquals("PAUSED", service.get(pausedJob.id()).state());
        var startedFromPaused = service.control(pausedJob.id(), "run_now", null);
        assertEquals("RUNNING", startedFromPaused.state());
        assertEquals(2, runner.starts.get());
        assertEquals("prof_pro", runner.capturedOptions.getLast().modelProfileId());
        assertEquals("max", runner.capturedOptions.getLast().reasoningEffort());

        // 4. PAUSED（运行中途暂停）任务允许立即续跑
        runner.active.remove(pausedJob.sessionId());
        tasks.status(pausedJob.sessionId(), "PAUSED");
        service.tick();
        assertEquals("PAUSED", service.get(pausedJob.id()).state());
        var resumedNow = service.runNow(pausedJob.id());
        assertEquals("RUNNING", resumedNow.state());
        assertEquals(1, runner.resumes.get());

        // 5. 多线程并发调用 runNow + tick 仍只派发一次
        var concurrentJob = service.create(new ScheduleService.Create("并发防重入", source, "只应启动一次",
            clock.instant().plusSeconds(3600), "UTC", null, null, true, false));
        int threads = 8;
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var gate = new CountDownLatch(1);
            List<Future<ScheduledTask>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    assertTrue(gate.await(5, TimeUnit.SECONDS));
                    return service.runNow(concurrentJob.id());
                }));
            }
            gate.countDown();
            String firstRunId = null;
            for (var f : futures) {
                var result = f.get(5, TimeUnit.SECONDS);
                assertEquals("RUNNING", result.state());
                if (firstRunId == null) {
                    firstRunId = result.runId();
                } else {
                    assertEquals(firstRunId, result.runId());
                }
            }
            assertEquals(3, runner.starts.get());
        } finally {
            pool.shutdownNow();
        }

        // 6. 终态任务拒绝 runNow
        runner.active.remove(futureJob.sessionId());
        tasks.status(futureJob.sessionId(), "COMPLETED");
        service.tick();
        assertEquals("COMPLETED", service.get(futureJob.id()).state());
        assertThrows(IllegalStateException.class, () -> service.runNow(futureJob.id()));
        var cancelledJob = service.create(new ScheduleService.Create("已取消", source, "目标",
            clock.instant().plusSeconds(3600), "UTC", null, null, true, false));
        service.control(cancelledJob.id(), "cancel", null);
        assertThrows(IllegalStateException.class, () -> service.runNow(cancelledJob.id()));
        assertThrows(IllegalArgumentException.class, () -> service.runNow("schedule_nonexistent"));
    }

    @Test
    void recurringInheritsModelOptionsAndRunNowPreservesOriginalCronNextAt() {
        Instant scheduledFirst = Instant.parse("2026-11-04T01:00:00Z");
        var task = new ScheduleService.Create("每日巡检", source, "检查仓库状态", scheduledFirst, "Asia/Shanghai", null, null,
            true, false, false, "prof_nightly", "high");
        var template = recurring.saveTemplate(null, 0, "巡检模板", task);
        assertEquals("prof_nightly", template.task().modelProfileId());
        assertEquals("high", template.task().reasoningEffort());

        var series = recurring.create(new RecurringScheduleService.Create(task, "0 0 9 * * *", "ONCE"));
        assertEquals("prof_nightly", series.modelProfileId());
        assertEquals("high", series.reasoningEffort());
        assertEquals(scheduledFirst, series.nextAt());

        // 提前一天立即触发一次：立即创建并派发，但原 nextAt 丝毫不变！
        var manualJob = recurring.runNow(series.id());
        assertEquals("RUNNING", manualJob.state());
        assertEquals("prof_nightly", manualJob.modelProfileId());
        assertEquals("high", manualJob.reasoningEffort());
        assertEquals(1, runner.starts.get());
        assertEquals("prof_nightly", runner.capturedOptions.getFirst().modelProfileId());
        assertEquals("high", runner.capturedOptions.getFirst().reasoningEffort());

        var afterManual = recurring.get(series.id());
        assertEquals(scheduledFirst, afterManual.nextAt(), "立即运行绝不能打乱原 Cron 下次计划时间");
        assertEquals(1, afterManual.occurrences());
        assertEquals(manualJob.id(), afterManual.activeId());

        // 上一轮尚未结束时拒绝重叠立即运行
        assertThrows(IllegalStateException.class, () -> recurring.runNow(series.id()));

        // 完成手动触发轮次后，通过 control(run_now) 再验证一次也保持 nextAt 不变
        runner.active.remove(manualJob.sessionId());
        tasks.status(manualJob.sessionId(), "COMPLETED");
        service.tick();
        var afterSecondManual = recurring.control(series.id(), afterManual.version(), "run_now");
        assertEquals(scheduledFirst, afterSecondManual.nextAt());
        assertEquals(2, afterSecondManual.occurrences());
        assertNotEquals(manualJob.id(), afterSecondManual.activeId());
        assertEquals(2, runner.starts.get());

        // 完成第二轮手动运行后，推进时钟到原计划时间，原 Cron 仍按期触发并推进到次日
        var secondManualJob = service.get(afterSecondManual.activeId());
        runner.active.remove(secondManualJob.sessionId());
        tasks.status(secondManualJob.sessionId(), "COMPLETED");
        service.tick();

        clock.at = scheduledFirst;
        recurring.tick();
        var afterCron = recurring.get(series.id());
        assertEquals(3, afterCron.occurrences());
        assertEquals(Instant.parse("2026-11-05T01:00:00Z"), afterCron.nextAt());
        var cronOccurrence = service.get(afterCron.activeId());
        assertEquals("prof_nightly", cronOccurrence.modelProfileId());
        assertEquals("high", cronOccurrence.reasoningEffort());

        // 暂停和取消后的周期计划不允许 runNow
        var paused = recurring.control(series.id(), afterCron.version(), "pause");
        assertThrows(IllegalStateException.class, () -> recurring.runNow(series.id()));
        recurring.control(series.id(), paused.version(), "cancel");
        assertThrows(IllegalStateException.class, () -> recurring.runNow(series.id()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ultra", "xhigh", "off", "none", "minimal", "invalid"})
    void rejectsUnsupportedReasoningEffortAndInvalidModelProfileId(String badEffort) {
        int beforeSessions = sessions.list().size();
        assertThrows(IllegalArgumentException.class, () -> service.create(new ScheduleService.Create("非法力度", source,
            "测试", clock.instant().plusSeconds(60), "UTC", null, null, true, false, false, "prof_ok", badEffort)));
        assertThrows(IllegalArgumentException.class,
            () -> recurring.create(new RecurringScheduleService.Create(new ScheduleService.Create("非法周期力度", source,
                "测试", clock.instant().plusSeconds(60), "UTC", null, null, true, false, false, "prof_ok", badEffort),
                "0 0 9 * * *", "ONCE")));
        assertEquals(beforeSessions, sessions.list().size(), "非法参数拒绝时不得泄漏新会话");
    }

    @Test
    void rejectsOverlongOrControlCharModelProfileId() {
        String tooLong = "p".repeat(ScheduleLimits.MAX_MODEL_PROFILE_ID_CHARS + 1);
        assertThrows(IllegalArgumentException.class, () -> service.create(new ScheduleService.Create("超长预设", source,
            "测试", clock.instant().plusSeconds(60), "UTC", null, null, true, false, false, tooLong, "low")));
        assertThrows(IllegalArgumentException.class, () -> service.create(new ScheduleService.Create("控制字符", source,
            "测试", clock.instant().plusSeconds(60), "UTC", null, null, true, false, false, "prof\nbad", "medium")));
        // 合法的四个档位全部接受
        for (String effort : List.of("low", "medium", "high", "max")) {
            var created = service.create(new ScheduleService.Create("档位-" + effort, source, "测试",
                clock.instant().plusSeconds(60), "UTC", null, null, true, false, false, "prof_valid", effort));
            assertNotNull(created.id());
            assertEquals(effort, created.reasoningEffort());
        }
    }

    class CapturingRunner implements RunStarter {
        final Map<String, String> active = new ConcurrentHashMap<>();
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger resumes = new AtomicInteger();
        final List<StartOptions> capturedOptions = new CopyOnWriteArrayList<>();

        @Override
        public Optional<String> activeRun(String session) {
            return Optional.ofNullable(active.get(session));
        }

        @Override
        public Optional<String> claimRun(String session) {
            String id = "run_" + UUID.randomUUID();
            return active.putIfAbsent(session, id) == null ? Optional.of(id) : Optional.empty();
        }

        @Override
        public void abandon(String run) {
            active.values().remove(run);
        }

        @Override
        public void start(String session, String run, String input) {
            throw new AssertionError("必须通过 StartOptions 投递");
        }

        @Override
        public void start(String session, String run, String input, StartOptions options) {
            starts.incrementAndGet();
            capturedOptions.add(options);
            var req = options.task();
            tasks.start(session, input, req.constraints(), req.acceptance());
            tasks.configureAutomation(session, req.automation());
        }

        @Override
        public boolean resumable(String session) {
            return tasks.load(session) != null;
        }

        @Override
        public void resume(String session, String run) {
            resumes.incrementAndGet();
            tasks.status(session, "ACTIVE");
        }
    }

    static class MutableClock extends Clock {
        Instant at = Instant.parse("2026-11-03T00:00:00Z");

        @Override
        public Instant instant() {
            return at;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId z) {
            return this;
        }
    }
}
