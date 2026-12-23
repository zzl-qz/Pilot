package com.pilot.server.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.GenericApplicationContext;

import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunFailed;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.InterruptedRun;
import com.pilot.core.session.model.Run;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.server.settings.AutonomySettingsStore;
import com.pilot.server.settings.AutonomySettingsStore.AutonomySettingsUpdate;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.json.JsonMapper;

class InterruptedRunRecoveryTest {

    @Test
    void marksSessionInterruptedWhenRunSurvivesRestart() throws Exception {
        SessionService sessions = new SessionService(Clock.systemUTC());
        Session session = sessions.createSession("重启收敛");
        Run run = sessions.sendMessage(session.id(), "跑一个长任务");
        assertEquals(SessionStatus.RUNNING, sessions.find(session.id()).orElseThrow().status());

        try (var context = new GenericApplicationContext()) {
            context.registerBean(InterruptedRunRecovery.class,
                () -> recovery(sessions, List.of(new InterruptedRun(run.runId(), session.id()))));
            context.refresh();
        }

        // 会话不能停在 RUNNING，否则界面永远显示「正在处理」
        assertEquals(SessionStatus.INTERRUPTED, sessions.find(session.id()).orElseThrow().status());
        EventEnvelope last = lastEvent(sessions, session.id());
        RunFailed failed = assertInstanceOf(RunFailed.class, last.payload());
        assertEquals("INTERRUPTED", failed.code());
        assertTrue(failed.retryable(), "重启中断应允许继续");
        assertEquals(run.runId(), last.runId());
    }

    @Test
    void closesSessionEvenWhenRunRowIsMissing() throws Exception {
        SessionService sessions = new SessionService(Clock.systemUTC());
        Session session = sessions.createSession("事件丢失");
        sessions.sendMessage(session.id(), "任务");

        // runs 表里没有对应记录时也要收敛，避免留下僵死的 RUNNING
        recovery(sessions, List.of()).afterSingletonsInstantiated();

        assertEquals(SessionStatus.INTERRUPTED, sessions.find(session.id()).orElseThrow().status());
    }

    @Test
    void leavesTerminalSessionAlone() throws Exception {
        SessionService sessions = new SessionService(Clock.systemUTC());
        Session session = sessions.createSession("已完成");
        Run run = sessions.sendMessage(session.id(), "任务");
        sessions.publish(session.id(), run.runId(), new RunCompleted("完成", List.of(), List.of()));
        int before = sessions.events(session.id()).size();

        recovery(sessions, List.of()).afterSingletonsInstantiated();

        assertEquals(SessionStatus.COMPLETED, sessions.find(session.id()).orElseThrow().status());
        assertEquals(before, sessions.events(session.id()).size(), "终态会话不应再补事件");
    }

    @Test
    void leavesBlankSessionAlone() throws Exception {
        SessionService sessions = new SessionService(Clock.systemUTC());
        // 刚建好、还没发过任何消息的对话：重启不该让它变成「运行已中断」
        Session session = sessions.createSession("还没开始", null, null, true);

        recovery(sessions, List.of(new InterruptedRun("run_blank", session.id()))).afterSingletonsInstantiated();

        assertEquals(SessionStatus.CREATED, sessions.find(session.id()).orElseThrow().status());
        assertEquals(0, sessions.events(session.id()).size(), "空白对话不应被补中断事件");
    }

    @Test
    void leavesIdleSessionAloneEvenWhenRunRowSurvives() throws Exception {
        SessionService sessions = new SessionService(Clock.systemUTC());
        Session session = sessions.createSession("已完成一轮");
        Run run = sessions.sendMessage(session.id(), "任务");
        sessions.publish(session.id(), run.runId(), new RunCompleted("完成", List.of(), List.of()));
        int before = sessions.events(session.id()).size();

        // runs 表里残留一条 RUNNING（历史脏数据）也不该给已结束的会话再造中断卡片
        recovery(sessions, List.of(new InterruptedRun("run_stale", session.id()))).afterSingletonsInstantiated();

        assertEquals(SessionStatus.COMPLETED, sessions.find(session.id()).orElseThrow().status());
        assertEquals(before, sessions.events(session.id()).size());
    }

    @Test
    void approvalWaitIsInterruptedOnRestartAndDoesNotResumeSilently() {
        SessionService sessions = new SessionService(Clock.systemUTC());
        Session session = sessions.createSession("等审批");
        Run run = sessions.sendMessage(session.id(), "需要批准的命令");
        sessions.publish(session.id(), run.runId(), new ApprovalRequired("call_1", "run_command", "需要批准"));
        assertEquals(SessionStatus.WAITING_APPROVAL, sessions.find(session.id()).orElseThrow().status());

        recovery(sessions, List.of(new InterruptedRun(run.runId(), session.id()))).afterSingletonsInstantiated();

        assertEquals(SessionStatus.INTERRUPTED, sessions.find(session.id()).orElseThrow().status());
        RunFailed failed = assertInstanceOf(RunFailed.class, lastEvent(sessions, session.id()).payload());
        assertEquals("INTERRUPTED", failed.code());
    }

    @Test
    void autoResumeGoalsIsOffByDefaultAndResumesOnlyActiveUnfinishedGoalSessionsWhenEnabled(@TempDir Path tempDir) {
        PilotDataDir dataDir = new PilotDataDir(tempDir.toString());
        TaskControlService tasks = new TaskControlService(JsonMapper.builder().build(), dataDir);
        SessionService sessions = new SessionService(Clock.systemUTC());

        Session goalSession = sessions.createSession("活跃 Goal");
        Run goalRun = sessions.sendMessage(goalSession.id(), "完成端到端重构");
        startGoal(tasks, goalSession.id(), ExecutionPhase.EXECUTING.name());

        Session directSession = sessions.createSession("普通 Direct");
        Run directRun = sessions.sendMessage(directSession.id(), "改个文案");
        tasks.start(directSession.id(), "改个文案", List.of(), List.of());

        Session approvalSession = sessions.createSession("等待审批的 Goal");
        Run approvalRun = sessions.sendMessage(approvalSession.id(), "执行敏感命令");
        startGoal(tasks, approvalSession.id(), ExecutionPhase.EXECUTING.name());
        sessions.publish(approvalSession.id(), approvalRun.runId(), new ApprovalRequired("c1", "run_command", "需审批"));

        // 显式关闭开关：绝不触发 resumeLauncher
        List<String> launchedOff = new ArrayList<>();
        recovery(sessions, List.of(new InterruptedRun(goalRun.runId(), goalSession.id()))).withAutoResumeGoals(false)
            .withTaskControls(tasks).withResumeLauncher(launchedOff::add).afterSingletonsInstantiated();
        assertTrue(launchedOff.isEmpty(), "关闭 pilot.recovery.auto-resume-goals 时不应自动续跑");
        assertEquals(SessionStatus.INTERRUPTED, sessions.find(goalSession.id()).orElseThrow().status());

        // 重新进入 RUNNING 后默认开启开关：仅活跃未完成 GOAL 会话触发续跑，DIRECT 与 WAITING_APPROVAL 均不触发
        Run goalRun2 = sessions.sendMessage(goalSession.id(), "继续 Goal");
        List<String> launchedEnabled = new ArrayList<>();
        GoalResumeCircuitBreaker breaker = new GoalResumeCircuitBreaker(dataDir, JsonMapper.builder().build());
        recovery(sessions,
            List.of(new InterruptedRun(goalRun2.runId(), goalSession.id()),
                new InterruptedRun(directRun.runId(), directSession.id()),
                new InterruptedRun(approvalRun.runId(), approvalSession.id())))
            .withTaskControls(tasks).withResumeCircuitBreaker(breaker).withResumeLauncher(launchedEnabled::add)
            .afterSingletonsInstantiated();

        assertEquals(List.of(goalSession.id()), launchedEnabled);
        assertEquals(1, breaker.state(goalSession.id()).resumeAttempts());
    }

    @Test
    void crashLoopCircuitBreakerTripsOnMaxAutoResumesAcrossRestartInstances(@TempDir Path tempDir) {
        PilotDataDir dataDir = new PilotDataDir(tempDir.toString());
        JsonMapper mapper = JsonMapper.builder().build();
        TaskControlService tasks = new TaskControlService(mapper, dataDir);
        SessionService sessions = new SessionService(Clock.systemUTC());
        Session goalSession = sessions.createSession("慢崩溃上限测试");
        startGoal(tasks, goalSession.id(), ExecutionPhase.EXECUTING.name());

        Instant base = Instant.parse("2026-12-16T02:00:00Z");
        List<String> launched = new ArrayList<>();

        // 模拟 4 次重启（每次间隔 120s >= 60s，不触发快速崩溃，只撞总上限 3 次），每次都新建恢复实例以验证落盘持久化
        for (int restart = 0; restart < 4; restart++) {
            Run run = sessions.sendMessage(goalSession.id(), "round " + restart);
            // 模拟 TaskControlRecovery 先于本组件把 ACTIVE 收敛为 INTERRUPTED
            tasks.status(goalSession.id(), TaskControlStatus.INTERRUPTED);
            Clock fixedClock = Clock.fixed(base.plusSeconds(restart * 120L), ZoneOffset.UTC);
            GoalResumeCircuitBreaker freshBreaker = new GoalResumeCircuitBreaker(dataDir, mapper);
            recovery(sessions, List.of(new InterruptedRun(run.runId(), goalSession.id()))).withAutoResumeGoals(true)
                .withTaskControls(tasks).withResumeCircuitBreaker(freshBreaker).withClock(fixedClock)
                .withResumeLauncher(launched::add).afterSingletonsInstantiated();
        }

        assertEquals(3, launched.size(), "同一会话最多自动续跑 3 次，第 4 次必须熔断");
        var state = new GoalResumeCircuitBreaker(dataDir, mapper).state(goalSession.id());
        assertTrue(state.tripped(), "触顶后应持久化永久熔断标记");
        assertEquals(3, state.resumeAttempts());
        assertEquals(SessionStatus.INTERRUPTED, sessions.find(goalSession.id()).orElseThrow().status());
    }

    @Test
    void rapidCrashCircuitBreakerTripsPermanentlyAfterTwoSubMinuteCrashes(@TempDir Path tempDir) {
        PilotDataDir dataDir = new PilotDataDir(tempDir.toString());
        JsonMapper mapper = JsonMapper.builder().build();
        TaskControlService tasks = new TaskControlService(mapper, dataDir);
        SessionService sessions = new SessionService(Clock.systemUTC());
        Session goalSession = sessions.createSession("快速崩溃环测试");
        startGoal(tasks, goalSession.id(), ExecutionPhase.EXECUTING.name());

        Instant t0 = Instant.parse("2026-12-16T03:00:00Z");
        List<Instant> crashTimes = List.of(t0, t0.plusSeconds(15), t0.plusSeconds(35), t0.plusSeconds(600));
        List<String> launched = new ArrayList<>();

        for (int i = 0; i < crashTimes.size(); i++) {
            Run run = sessions.sendMessage(goalSession.id(), "crash " + i);
            Clock clock = Clock.fixed(crashTimes.get(i), ZoneOffset.UTC);
            GoalResumeCircuitBreaker freshBreaker = new GoalResumeCircuitBreaker(dataDir, mapper);
            recovery(sessions, List.of(new InterruptedRun(run.runId(), goalSession.id()))).withAutoResumeGoals(true)
                .withTaskControls(tasks).withResumeCircuitBreaker(freshBreaker).withClock(clock)
                .withResumeLauncher(launched::add).afterSingletonsInstantiated();
        }

        // t0: 续跑 #1；t0+15s(<60s): rapid=1, 续跑 #2；t0+35s(<60s): rapid=2 -> 立即熔断！t0+600s: 已永久熔断仍拒绝
        assertEquals(2, launched.size(), "累计快速崩溃达 2 次必须立即熔断，不再进入第 3 次重启循环");
        var state = new GoalResumeCircuitBreaker(dataDir, mapper).state(goalSession.id());
        assertTrue(state.tripped());
        assertEquals(2, state.rapidCrashCount());
        assertEquals(SessionStatus.INTERRUPTED, sessions.find(goalSession.id()).orElseThrow().status());
    }

    @Test
    void corruptedCircuitBreakerStateFailsClosedToPreventCrashLoop(@TempDir Path tempDir) throws Exception {
        Path stateFile = tempDir.resolve("recovery").resolve("goal-auto-resume.json");
        Files.createDirectories(stateFile.getParent());
        Files.writeString(stateFile, "{corrupted-json");

        GoalResumeCircuitBreaker breaker =
            new GoalResumeCircuitBreaker(stateFile, JsonMapper.builder().build(), 3, 60, 2);
        var decision = breaker.evaluateAndRecord("ses_corrupt", Instant.parse("2026-12-16T04:00:00Z"));
        assertFalse(decision.allowed(), "状态文件损坏时必须 fail-closed 拒绝自动续跑");
        assertTrue(decision.tripped());

        // 超大配置与极端窗口值也受硬上限约束，防止 rapidCrashWindowSeconds * 1000L 溢出变负导致熔断失效
        GoalResumeCircuitBreaker capped =
            new GoalResumeCircuitBreaker(tempDir.resolve("capped.json"), JsonMapper.builder().build(), 999, 1, 99);
        assertEquals(GoalResumeCircuitBreaker.HARD_MAX_AUTO_RESUMES, capped.maxAutoResumes());
        assertEquals(GoalResumeCircuitBreaker.MIN_RAPID_CRASH_WINDOW_SECONDS, capped.rapidCrashWindowSeconds());
        assertEquals(GoalResumeCircuitBreaker.HARD_MAX_RAPID_CRASH_THRESHOLD, capped.rapidCrashThreshold());

        GoalResumeCircuitBreaker overflowGuarded = new GoalResumeCircuitBreaker(tempDir.resolve("overflow.json"),
            JsonMapper.builder().build(), 3, Long.MAX_VALUE, 2);
        assertEquals(GoalResumeCircuitBreaker.HARD_MAX_RAPID_CRASH_WINDOW_SECONDS,
            overflowGuarded.rapidCrashWindowSeconds(), "极端大窗口必须受硬上界保护，避免毫秒换算溢出");
        Instant t0 = Instant.parse("2026-12-16T05:00:00Z");
        assertTrue(overflowGuarded.evaluateAndRecord("ses_overflow", t0).allowed());
        assertTrue(overflowGuarded.evaluateAndRecord("ses_overflow", t0.plusSeconds(10)).allowed());
        assertFalse(overflowGuarded.evaluateAndRecord("ses_overflow", t0.plusSeconds(20)).allowed(),
            "受上界保护后快速崩溃熔断必须正常生效");
    }

    @Test
    void readsAutoResumeGoalsDynamicallyFromAutonomySettingsStore(@TempDir Path tempDir) {
        PilotDataDir dataDir = new PilotDataDir(tempDir.toString());
        JsonMapper mapper = JsonMapper.builder().build();
        AutonomySettingsStore store = new AutonomySettingsStore(dataDir, mapper);
        TaskControlService tasks = new TaskControlService(mapper, dataDir);
        SessionService sessions = new SessionService(Clock.systemUTC());

        Session goalSession = sessions.createSession("动态开关 Goal");
        Run run1 = sessions.sendMessage(goalSession.id(), "执行长程任务");
        startGoal(tasks, goalSession.id(), ExecutionPhase.EXECUTING.name());

        // AutonomySettingsStore 默认开启 autoResumeGoals，动态关闭后立即停止触发
        store.update(new AutonomySettingsUpdate(false, null, null, null, null));
        List<String> launchedOff = new ArrayList<>();
        recovery(sessions, List.of(new InterruptedRun(run1.runId(), goalSession.id()))).withAutonomySettings(store)
            .withTaskControls(tasks).withResumeLauncher(launchedOff::add).afterSingletonsInstantiated();
        assertTrue(launchedOff.isEmpty(), "动态关闭 autoResumeGoals 后不应触发续跑");

        store.update(new AutonomySettingsUpdate(true, null, null, null, null));
        Run run2 = sessions.sendMessage(goalSession.id(), "继续执行长程任务");
        List<String> launchedOn = new ArrayList<>();
        recovery(sessions, List.of(new InterruptedRun(run2.runId(), goalSession.id()))).withAutonomySettings(store)
            .withTaskControls(tasks).withResumeCircuitBreaker(new GoalResumeCircuitBreaker(dataDir, mapper))
            .withResumeLauncher(launchedOn::add).afterSingletonsInstantiated();
        assertEquals(List.of(goalSession.id()), launchedOn, "动态开启 autoResumeGoals 后必须立即生效触发续跑");
    }

    @Test
    void resetClearsCircuitBreakerAndAuxiliaryRecoveryTypesRespectContracts(@TempDir Path tempDir) {
        PilotDataDir dataDir = new PilotDataDir(tempDir.toString());
        JsonMapper mapper = JsonMapper.builder().build();
        GoalResumeCircuitBreaker breaker = new GoalResumeCircuitBreaker(dataDir, mapper);
        Instant t0 = Instant.parse("2026-12-16T06:00:00Z");

        assertTrue(breaker.evaluateAndRecord("ses_reset", t0).allowed());
        assertEquals(1, breaker.state("ses_reset").resumeAttempts());
        breaker.reset("ses_reset");
        assertEquals(0, breaker.state("ses_reset").resumeAttempts());
        assertFalse(breaker.evaluateAndRecord(" ", t0).allowed());

        RecoveryReportService report = new RecoveryReportService();
        assertFalse(report.latest().completed());
        assertEquals(0, report.latest().count());
        RunStateTracker.RecoveryEntry entry =
            new RunStateTracker.RecoveryEntry("run_1", "ses_1", "第 2 步", "编译完成", "继续测试", "/ws", "已释放本机遗留租约", t0);
        report.record("inst-1", List.of(entry), "已收敛 1 个遗留运行");
        assertTrue(report.latest().completed());
        assertEquals(1, report.latest().count());

        WorkspaceBusyException emptyBusy = new WorkspaceBusyException(null);
        assertEquals(RunStarter.WorkspaceConflict.CODE, emptyBusy.code());
        assertTrue(emptyBusy.fields().isEmpty());
        RunStarter.WorkspaceConflict conflict = new RunStarter.WorkspaceConflict(RunStarter.WorkspaceConflict.CODE,
            "ses_a", "会话 A", "run_a", "/ws", true, false, "工作区正被占用");
        WorkspaceBusyException detailedBusy = new WorkspaceBusyException(conflict);
        assertEquals("ses_a", detailedBusy.fields().get("occupantSessionId"));
        assertEquals("run_a", detailedBusy.fields().get("occupantRunId"));

        SessionService sessions = new SessionService(Clock.systemUTC());
        assertThrows(IllegalArgumentException.class, () -> new InterruptedRunRecovery(null, sessions));
        assertThrows(IllegalArgumentException.class, () -> new InterruptedRunRecovery(RunRepository.noop(), null));
        assertFalse(GoalAutoResumeConfiguration.launchGoalAutoResume(null, null, "ses_1"));
    }

    private static void startGoal(TaskControlService tasks, String sessionId, String phase) {
        var contract = tasks.start(sessionId, "无人值守长程目标", List.of(), List.of());
        var exec = new TaskControlService.Execution(ExecutionMode.GOAL.name(), "explicit goal",
            List.of(new TaskControlService.Criterion("完成目标", "验证通过", true)), List.of(), 1, 100L, List.of(), phase, "",
            0, "", 0, 0L, 7, TaskControlService.Usage.empty(), List.of(), "", "", 0);
        tasks.execution(sessionId, contract, exec);
    }

    private static InterruptedRunRecovery recovery(SessionService sessions, List<InterruptedRun> interrupted) {
        RunRepository runs = new RunRepository() {
            @Override
            public void started(String runId, String sessionId, Instant at) {
            }

            @Override
            public void finished(String runId, String status, Instant at) {
            }

            @Override
            public List<InterruptedRun> markInterrupted(Instant at) {
                return interrupted;
            }
        };
        return new InterruptedRunRecovery(runs, sessions);
    }

    private static EventEnvelope lastEvent(SessionService sessions, String sessionId) {
        List<EventEnvelope> events = sessions.events(sessionId);
        return events.get(events.size() - 1);
    }
}
