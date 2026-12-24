package com.pilot.server.coordination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.coordination.CoordinationClaimKind;
import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.CoordinationScopeResolver;
import com.pilot.core.coordination.CoordinationSettings;
import com.pilot.core.coordination.CoordinationSnapshotStore;
import com.pilot.core.coordination.DelegationPatrolRecord;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.coordination.SessionDelegationService;
import com.pilot.core.coordination.SessionDelegationStatus;
import com.pilot.core.coordination.WorkspaceCoordinationEvent;
import com.pilot.core.coordination.WorkspaceEventDraft;
import com.pilot.core.coordination.WorkspaceEventPublisher;
import com.pilot.core.coordination.WorkspaceEventType;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.server.coordination.SessionDelegationOrchestrator.CollectResult;
import com.pilot.server.coordination.SessionDelegationOrchestrator.DelegationView;
import com.pilot.server.coordination.SessionDelegationOrchestrator.DispatchRequest;
import com.pilot.server.coordination.SessionDelegationOrchestrator.MergeResult;
import com.pilot.server.coordination.SessionDelegationOrchestrator.PatrolSummary;
import com.pilot.server.coordination.SessionDelegationOrchestrator.RuntimeDeps;
import com.pilot.server.coordination.SessionDelegationOrchestrator.SteerResult;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunStarter;
import com.pilot.server.settings.AutonomySettingsStore;
import com.pilot.server.settings.AutonomySettingsStore.AutonomySettingsUpdate;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

/**
 * 真实多会话主从委派与主动看门狗全链路集成测试：
 * 覆盖自动创建可见子会话、去重单次唤醒主会话、停滞催办与 STALLED 防死循环、
 * 崩溃有界重试与零崩溃环、防环/深度/扇出/鉴权拦截、持久化重启恢复以及工具权限边界。
 */
class MultiSessionDelegationWatchdogIntegrationTest {

    private static final String PROJECT_ID = "proj-multi";

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant start) {
            this.current = start;
        }

        void advance(Duration delta) {
            current = current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    private record StartCall(String sessionId, String runId, String input) {
    }

    private record SteerCall(String sessionId, String text) {
    }

    /** 模拟真实多会话运行槽位、steer、followup 排队、resume 与 cancel 的轻量测试桩。 */
    private static final class FakeRunStarter implements RunStarter {
        final ConcurrentMap<String, String> activeRuns = new ConcurrentHashMap<>();
        final ConcurrentMap<String, List<String>> queues = new ConcurrentHashMap<>();
        final List<StartCall> starts = new CopyOnWriteArrayList<>();
        final List<SteerCall> steers = new CopyOnWriteArrayList<>();
        final List<String> resumes = new CopyOnWriteArrayList<>();
        final List<String> cancelledRunIds = new CopyOnWriteArrayList<>();
        volatile RuntimeException failNextStart;

        @Override
        public Optional<String> activeRun(String sessionId) {
            return Optional.ofNullable(activeRuns.get(sessionId));
        }

        @Override
        public Optional<String> claimRun(String sessionId, String mode, boolean collaborative) {
            if (activeRuns.containsKey(sessionId)) {
                return Optional.empty();
            }
            String runId = "run_" + UUID.randomUUID().toString().substring(0, 8);
            return activeRuns.putIfAbsent(sessionId, runId) == null ? Optional.of(runId) : Optional.empty();
        }

        @Override
        public void abandon(String runId) {
            activeRuns.values().removeIf(runId::equals);
        }

        @Override
        public void start(String sessionId, String runId, String input) {
            RuntimeException failure = failNextStart;
            if (failure != null) {
                failNextStart = null;
                throw failure;
            }
            starts.add(new StartCall(sessionId, runId, input));
        }

        @Override
        public void resume(String sessionId, String runId) {
            resumes.add(sessionId);
        }

        @Override
        public boolean steer(String sessionId, String text) {
            if (!activeRuns.containsKey(sessionId)) {
                return false;
            }
            steers.add(new SteerCall(sessionId, text));
            return true;
        }

        @Override
        public boolean followup(String sessionId, QueuedMessage message) {
            queues.computeIfAbsent(sessionId, ignored -> new CopyOnWriteArrayList<>()).add(message.content());
            return true;
        }

        @Override
        public List<String> queued(String sessionId) {
            return List.copyOf(queues.getOrDefault(sessionId, List.of()));
        }

        @Override
        public boolean cancel(String runId) {
            cancelledRunIds.add(runId);
            return activeRuns.values().removeIf(runId::equals);
        }

        void finishSession(String sessionId) {
            activeRuns.remove(sessionId);
        }
    }

    private static final class TestHarness {
        final MutableClock clock = new MutableClock(Instant.parse("2026-12-16T08:00:00Z"));
        final InMemorySessionRepository sessionRepo = new InMemorySessionRepository();
        final SessionService sessions = new SessionService(clock, sessionRepo);
        final InMemoryProjectRepository projects = new InMemoryProjectRepository();
        final InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        final CoordinationScopeResolver scopes = new CoordinationScopeResolver(projects, false);
        final List<WorkspaceEventDraft> events = new ArrayList<>();
        final WorkspaceEventPublisher publisher = draft -> {
            events.add(draft);
            return new WorkspaceCoordinationEvent(events.size(), clock.instant(), draft.type(), draft.projectId(),
                draft.sessionId(), draft.directory(), draft.subject(), draft.details());
        };
        final FakeRunStarter runs = new FakeRunStarter();
        final DelegationStateStore delegationStore;
        final SessionCoordinationService coordination;
        final SessionDelegationService delegationService;
        final SessionDelegationOrchestrator orchestrator;
        final CoordinationWatchdog watchdog;
        final AutonomySettingsStore autonomySettings;
        final GitWorktrees worktrees;
        final Path repoDir;

        TestHarness(Path root) throws Exception {
            this.repoDir = Files.createDirectories(root.resolve("repo"));
            Path dataDirPath = Files.createDirectories(root.resolve("data"));
            PilotDataDir pilotDataDir = new PilotDataDir(dataDirPath.toString());
            ObjectMapper mapper = new ObjectMapper();
            projects.create(PROJECT_ID, "多会话测试项目", List.of(repoDir.toString()), clock.instant());
            this.autonomySettings = new AutonomySettingsStore(pilotDataDir, mapper);
            this.worktrees = new GitWorktrees(pilotDataDir);
            this.delegationStore = new DelegationStateStore(mapper, pilotDataDir);
            this.coordination =
                new SessionCoordinationService(sessionRepo, scopes, publisher, new CoordinationSnapshotStore.InMemory(),
                    new CoordinationSettings(id -> true, clock, Duration.ofMinutes(30), Duration.ofHours(12)));
            this.delegationService =
                new SessionDelegationService(sessionRepo, scopes, publisher, delegationStore, clock);
            this.orchestrator = new SessionDelegationOrchestrator(delegationService, coordination, sessions,
                new RuntimeDeps(runs, conversations, null, worktrees, clock)).withEvents(publisher)
                .withAutonomySettings(autonomySettings);
            this.watchdog =
                new CoordinationWatchdog(coordination, orchestrator, delegationService, publisher, 15_000L, 180L, clock)
                    .withAutonomySettings(autonomySettings);
        }

        Session createVisibleSession(String title) {
            return sessions.createSession(title, repoDir.toString(), PROJECT_ID, false, null);
        }

        SessionDelegationOrchestrator reopenOrchestrator() {
            SessionDelegationService reloaded =
                new SessionDelegationService(sessionRepo, scopes, publisher, delegationStore, clock);
            return new SessionDelegationOrchestrator(reloaded, coordination, sessions,
                new RuntimeDeps(runs, conversations, null, null, clock));
        }

        void completeWorker(String workerId, String summary, List<String> changedFiles, List<String> checks) {
            String runId = runs.activeRun(workerId).orElse("run_done");
            runs.finishSession(workerId);
            sessions.publish(workerId, runId, new RunCompleted(summary, changedFiles, checks));
        }

        void interruptWorker(String workerId, String message) {
            String runId = runs.activeRun(workerId).orElse("run_err");
            runs.finishSession(workerId);
            sessions.publish(workerId, runId, new RunFailed(RunFailureCode.INTERRUPTED, message, true));
        }
    }

    @Test
    void dispatchCreatesTwoVisibleWorkersAndWakesMasterExactlyOnceAfterCompletion(@TempDir Path root) throws Exception {
        TestHarness h = new TestHarness(root);
        Session master = h.createVisibleSession("主规划会话");

        DelegationView d1 =
            h.orchestrator.dispatch(DispatchRequest.of(master.id(), null, "前端模块", "实现委派面板").withCriteria("单测通过"));
        DelegationView d2 =
            h.orchestrator.dispatch(DispatchRequest.of(master.id(), null, "后端模块", "实现巡检接口").withCriteria("契约测试通过"));

        Session w1 = h.sessions.find(d1.workerSessionId()).orElseThrow();
        Session w2 = h.sessions.find(d2.workerSessionId()).orElseThrow();
        assertFalse(w1.isSide(), "自动创建的执行会话必须为真实可见会话而非 side");
        assertFalse(w2.isSide());
        assertFalse(w1.isBlank());
        assertEquals(SessionDelegationStatus.RUNNING, d1.status());
        assertEquals(SessionDelegationStatus.RUNNING, d2.status());
        assertEquals(2, h.runs.starts.size());

        // 两个子会话全部完成后，看门狗汇总唤醒主会话精确 1 次
        h.clock.advance(Duration.ofSeconds(10));
        h.completeWorker(w1.id(), "委派面板开发完成", List.of("DelegationPanel.tsx"), List.of("vitest PASS"));
        h.completeWorker(w2.id(), "巡检接口开发完成", List.of("SessionDelegationController.java"), List.of("mvn test PASS"));

        DelegationPatrolRecord patrol1 = h.watchdog.patrolNow();
        assertEquals(2, patrol1.delegationsChecked());
        assertEquals(1, patrol1.masterWakeupsTriggered(), "两项委派同批完成应精确汇总唤醒主会话 1 次");
        assertTrue(h.runs.starts.stream()
            .anyMatch(c -> c.sessionId().equals(master.id()) && c.input().contains("[巡检看门狗汇总通知]")));

        // 再次巡检不得重复唤醒主会话
        h.runs.finishSession(master.id());
        DelegationPatrolRecord patrol2 = h.watchdog.patrolNow();
        assertEquals(0, patrol2.masterWakeupsTriggered(), "状态未变化时再次巡检绝不得重复唤醒主会话");

        // collect 返回完整产出摘要、变更文件与验证状态
        CollectResult collected = h.orchestrator.collect(master.id(), null);
        assertEquals(2, collected.items().size());
        assertTrue(collected.items().stream()
            .anyMatch(item -> item.changedFileCount() == 1 && "verified".equals(item.verificationStatus())));
        assertEquals(1L, h.watchdog.status().totalMasterWakeups());
        assertEquals(2, h.watchdog.status().recentPatrols().size());
        assertTrue(h.events.stream().anyMatch(e -> e.type() == WorkspaceEventType.WATCHDOG_PATROL));
    }

    @Test
    void stalledWorkerGetsNudgedWithCooldownThenMarkedStalledWithoutLooping(@TempDir Path root) throws Exception {
        TestHarness h = new TestHarness(root);
        Session master = h.createVisibleSession("主会话-停滞测试");

        DelegationView d = h.orchestrator
            .dispatch(new DispatchRequest(master.id(), null, "长耗时任务", "跑全量基准", "", false, true, "", "", 1, 1));
        assertEquals(1, d.maxNudges());

        // 超过 180s 停滞阈值 → 巡检 #1 发出 1 次催办
        h.clock.advance(Duration.ofSeconds(185));
        PatrolSummary p1 = h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        assertEquals(1, p1.nudgesSent());
        assertEquals(0, p1.masterWakeupsTriggered());
        assertEquals(1, h.runs.steers.size());
        assertTrue(h.runs.steers.getFirst().text().contains("[看门狗巡检催办 1/1]"));

        // 冷却与宽限期内（60s）不重复催办也不误标 STALLED
        h.clock.advance(Duration.ofSeconds(60));
        PatrolSummary p2 = h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        assertEquals(0, p2.nudgesSent());
        assertEquals(0, p2.masterWakeupsTriggered());
        assertEquals(SessionDelegationStatus.RUNNING, h.delegationService.find(d.id()).orElseThrow().status());

        // 催办后再超 180s 仍无进展 → 标 STALLED 并唤醒主会话 1 次
        h.clock.advance(Duration.ofSeconds(125));
        PatrolSummary p3 = h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        assertEquals(0, p3.nudgesSent());
        assertEquals(1, p3.masterWakeupsTriggered());
        assertEquals(SessionDelegationStatus.STALLED, h.delegationService.find(d.id()).orElseThrow().status());

        // 后续持续巡检绝不再反复催办或重复唤醒
        h.runs.finishSession(master.id());
        h.clock.advance(Duration.ofMinutes(10));
        PatrolSummary p4 = h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        assertEquals(0, p4.nudgesSent());
        assertEquals(0, p4.masterWakeupsTriggered());
        assertEquals(1, h.runs.steers.size(), "催办总数必须严格保持在 1 次");
    }

    @Test
    void interruptedWorkerRetriesBoundedByCooldownThenFailsCleanly(@TempDir Path root) throws Exception {
        TestHarness h = new TestHarness(root);
        Session master = h.createVisibleSession("主会话-自愈测试");

        DelegationView d = h.orchestrator
            .dispatch(new DispatchRequest(master.id(), null, "易中断任务", "执行集成回归", "", false, true, "", "", 2, 1));
        String workerId = d.workerSessionId();

        // 第 1 次中断 → 立即触发自动重试 1/2
        h.interruptWorker(workerId, "网络瞬断 #1");
        PatrolSummary r1 = h.orchestrator.onSessionRunSettled(workerId);
        assertEquals(1, r1.autoRetriesTriggered());
        assertEquals(0, r1.masterWakeupsTriggered());
        assertEquals(1, h.runs.resumes.size());
        assertEquals(1, h.delegationService.find(d.id()).orElseThrow().retryCount());

        // 第 2 次中断（10s 内处于 30s 冷却期）→ 暂不重试
        h.clock.advance(Duration.ofSeconds(10));
        h.interruptWorker(workerId, "网络瞬断 #2");
        PatrolSummary cooling = h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        assertEquals(0, cooling.autoRetriesTriggered());
        assertEquals(SessionDelegationStatus.INTERRUPTED, h.delegationService.find(d.id()).orElseThrow().status());

        // 冷却满 30s → 触发自动重试 2/2
        h.clock.advance(Duration.ofSeconds(25));
        PatrolSummary r2 = h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        assertEquals(1, r2.autoRetriesTriggered());
        assertEquals(2, h.runs.resumes.size());
        assertEquals(2, h.delegationService.find(d.id()).orElseThrow().retryCount());

        // 第 3 次中断 → 重试耗尽转 FAILED 并唤醒主会话 1 次（零崩溃环）
        h.clock.advance(Duration.ofSeconds(40));
        h.interruptWorker(workerId, "网络瞬断 #3");
        PatrolSummary exhausted = h.orchestrator.onSessionRunSettled(workerId);
        assertEquals(0, exhausted.autoRetriesTriggered());
        assertEquals(1, exhausted.masterWakeupsTriggered());
        assertEquals(SessionDelegationStatus.FAILED, h.delegationService.find(d.id()).orElseThrow().status());

        // 后续巡检零重试、零重复唤醒
        h.runs.finishSession(master.id());
        h.clock.advance(Duration.ofMinutes(5));
        PatrolSummary afterFail = h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        assertEquals(0, afterFail.autoRetriesTriggered());
        assertEquals(0, afterFail.masterWakeupsTriggered());
        assertEquals(2, h.runs.resumes.size());
    }

    @Test
    void enforcesCycleDepthFanoutAndSideSessionGuards(@TempDir Path root) throws Exception {
        TestHarness h = new TestHarness(root);
        Session a = h.createVisibleSession("会话 A");
        Session b = h.createVisibleSession("会话 B");
        Session c = h.createVisibleSession("会话 C");
        Session dSession = h.createVisibleSession("会话 D");
        Session side = h.sessions.createSession("侧边会话", h.repoDir.toString(), PROJECT_ID, false, a.id());

        // 侧边会话禁止作为主会话派发
        assertEquals(CoordinationRefusedException.DENIED, assertThrows(CoordinationRefusedException.class,
            () -> h.orchestrator.dispatch(DispatchRequest.of(side.id(), b.id(), "侧边派活", "禁止侧边派发"))).code());

        // A -> B，拦截 B -> A 互派环
        h.orchestrator.dispatch(DispatchRequest.of(a.id(), b.id(), "任务 AB", "完成 B"));
        assertEquals(CoordinationRefusedException.DENIED, assertThrows(CoordinationRefusedException.class,
            () -> h.orchestrator.dispatch(DispatchRequest.of(b.id(), a.id(), "互派环", "B 回派 A"))).code());

        // B -> C（深度 2），拦截 C -> D（深度 3）
        h.orchestrator.dispatch(DispatchRequest.of(b.id(), c.id(), "任务 BC", "完成 C"));
        assertEquals(CoordinationRefusedException.DENIED, assertThrows(CoordinationRefusedException.class,
            () -> h.orchestrator.dispatch(DispatchRequest.of(c.id(), dSession.id(), "超深委派", "第三层"))).code());

        // 扇出上限 > 8 精确拦截
        Session fanMaster = h.createVisibleSession("扇出主会话");
        for (int i = 1; i <= SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER; i++) {
            h.orchestrator.dispatch(DispatchRequest.of(fanMaster.id(), null, "子任务 " + i, "目标 " + i));
        }
        assertEquals(CoordinationRefusedException.DENIED, assertThrows(CoordinationRefusedException.class,
            () -> h.orchestrator.dispatch(DispatchRequest.of(fanMaster.id(), null, "第9个", "超出扇出"))).code());
    }

    @Test
    void handlesQueueSteerCancelDeliveryFailureAndToolPermissions(@TempDir Path root) throws Exception {
        TestHarness h = new TestHarness(root);
        Session a = h.createVisibleSession("会话 A");
        Session b = h.createVisibleSession("会话 B");

        DelegationView ab = h.orchestrator.dispatch(DispatchRequest.of(a.id(), b.id(), "任务 AB", "完成 B"));

        // 目标运行中再派新任务安全入队，不丢任务不抢锁
        DelegationView queued = h.orchestrator.dispatch(DispatchRequest.of(a.id(), b.id(), "追加任务", "排队执行"));
        assertEquals(SessionDelegationStatus.DISPATCHED, queued.status());
        assertEquals(1, h.runs.queued(b.id()).size());

        // Steer：目标运行中走实时 steer
        SteerResult liveSteer = h.orchestrator.steer(a.id(), ab.id(), "请先补单测");
        assertTrue(liveSteer.delivered());
        assertTrue(h.runs.steers.stream().anyMatch(s -> s.sessionId().equals(b.id()) && s.text().contains("请先补单测")));

        // 非主会话取消被拒绝；主会话取消中止目标运行并释放文件占用
        h.coordination.claim(b.id(), h.repoDir.resolve("Service.java").toString(), CoordinationClaimKind.FILE, null);
        assertEquals(CoordinationRefusedException.DENIED,
            assertThrows(CoordinationRefusedException.class, () -> h.orchestrator.cancel(b.id(), ab.id(), "越权取消"))
                .code());
        DelegationView cancelled = h.orchestrator.cancel(a.id(), ab.id(), "需求变更");
        assertEquals(SessionDelegationStatus.CANCELLED, cancelled.status());
        assertTrue(h.runs.activeRun(b.id()).isEmpty(), "取消委派应中止目标运行中的会话");
        assertTrue(h.coordination.snapshot(a.id()).claims().isEmpty(), "取消委派应释放执行会话占用的文件锁");

        // 投递异常时立即标 FAILED，不留僵尸 PENDING
        h.runs.failNextStart = new IllegalStateException("模拟投递失败");
        Session failMaster = h.createVisibleSession("异常主会话");
        assertThrows(IllegalStateException.class, () -> h.orchestrator
            .dispatch(DispatchRequest.of(failMaster.id(), null, "投递失败任务", "触发异常").withOptions(false, false, "", "")));
        List<DelegationView> failList = h.orchestrator.listMasterViews(failMaster.id());
        assertEquals(1, failList.size());
        assertEquals(SessionDelegationStatus.FAILED, failList.getFirst().status());

        // DelegateSessionTool 只读/写权限边界验证
        DelegateSessionTool tool = new DelegateSessionTool(h.orchestrator, h.watchdog, a.id());
        assertTrue(tool.readOnly(Map.of("action", "status")));
        assertTrue(tool.readOnly(Map.of("action", "collect")));
        assertTrue(tool.readOnly(Map.of("action", "patrol")));
        assertFalse(tool.readOnly(Map.of("action", "dispatch")));
        assertFalse(tool.readOnly(Map.of("action", "steer")));
        assertFalse(tool.readOnly(Map.of("action", "cancel")));
        assertTrue(tool.execute(Map.of("action", "status")).contains("看门狗健康"));
    }

    @Test
    void delegationStateStorePersistsAndRestoresAcrossRestartWithDedupIntact(@TempDir Path root) throws Exception {
        TestHarness h = new TestHarness(root);
        Session master = h.createVisibleSession("持久化主会话");

        DelegationView created = h.orchestrator
            .dispatch(new DispatchRequest(master.id(), null, "持久化任务", "验证重启恢复", "重启后指纹仍去重", false, true, "", "", 2, 2));
        h.clock.advance(Duration.ofSeconds(190));
        h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        h.clock.advance(Duration.ofSeconds(20));
        h.completeWorker(created.workerSessionId(), "已完成并落盘", List.of("Store.java"), List.of("junit"));
        assertEquals(1, h.orchestrator.onSessionRunSettled(created.workerSessionId()).masterWakeupsTriggered());
        h.runs.finishSession(master.id());

        // 模拟服务重启：使用同一磁盘目录重建 SessionDelegationService 与 Orchestrator
        SessionDelegationOrchestrator restarted = h.reopenOrchestrator();
        List<DelegationView> restoredViews = restarted.listMasterViews(master.id());
        assertEquals(1, restoredViews.size());
        DelegationView restored = restoredViews.getFirst();
        assertEquals(created.id(), restored.id());
        assertEquals(SessionDelegationStatus.COMPLETED, restored.status());
        assertEquals(1, restored.nudgeCount());
        assertEquals("已完成并落盘", restored.resultSummary());
        assertNotNull(restored.completedAt());

        // 重启后再次巡检不会因指纹丢失而重复唤醒主会话
        int startsBefore = h.runs.starts.size();
        assertEquals(0, restarted.patrolDelegations(Duration.ofSeconds(180), true).masterWakeupsTriggered());
        assertEquals(startsBefore, h.runs.starts.size());
    }

    @Test
    void retriesMasterWakeupOnNextPatrolAfterTransientDeliveryFailureThenDeduplicates(@TempDir Path root)
        throws Exception {
        TestHarness h = new TestHarness(root);
        Session master = h.createVisibleSession("瞬时失败恢复主会话");

        DelegationView d = h.orchestrator.dispatch(DispatchRequest.of(master.id(), null, "核心子任务", "产出报告"));
        h.clock.advance(Duration.ofSeconds(15));
        h.completeWorker(d.workerSessionId(), "报告已生成", List.of("Report.md"), List.of("mvn test"));

        // 首次唤醒主会话时 deliverPrompt 瞬时抛错：不得污染已通知指纹
        h.runs.failNextStart = new IllegalStateException("主会话工作区锁瞬时忙碌");
        PatrolSummary firstPatrol = h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        assertEquals(0, firstPatrol.masterWakeupsTriggered(), "投递失败不应计为已唤醒");
        assertEquals(SessionDelegationStatus.COMPLETED, h.delegationService.find(d.id()).orElseThrow().status());

        // 下次巡检自动补发并成功唤醒主会话 1 次
        h.clock.advance(Duration.ofSeconds(15));
        PatrolSummary retryPatrol = h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        assertEquals(1, retryPatrol.masterWakeupsTriggered(), "瞬时失败后下次巡检必须自动补发唤醒");
        assertTrue(h.runs.starts.stream()
            .anyMatch(c -> c.sessionId().equals(master.id()) && c.input().contains("[巡检看门狗汇总通知]")));

        // 成功唤醒后再巡检严格去重为 0 次
        h.runs.finishSession(master.id());
        h.clock.advance(Duration.ofSeconds(15));
        PatrolSummary thirdPatrol = h.orchestrator.patrolDelegations(Duration.ofSeconds(180), true);
        assertEquals(0, thirdPatrol.masterWakeupsTriggered(), "成功补发后再次巡检必须严格去重");
    }

    @Test
    void mergesRealWorktreeBranchCleanlyAbortsOnConflictAndRejectsUnauthorized(@TempDir Path root) throws Exception {
        TestHarness h = new TestHarness(root);
        git(h.repoDir, "init", "-b", "main");
        git(h.repoDir, "config", "core.autocrlf", "false");
        git(h.repoDir, "config", "user.name", "Pilot Test");
        git(h.repoDir, "config", "user.email", "test@pilot.local");
        Files.writeString(h.repoDir.resolve("shared.txt"), "line-1\n", StandardCharsets.UTF_8);
        git(h.repoDir, "add", ".");
        git(h.repoDir, "commit", "-m", "init repo");

        Session master = h.createVisibleSession("主规划会话-合并");
        Session other = h.createVisibleSession("旁观会话");

        // 1. 成功合并隔离 worktree 分支 + 审计事件 + DelegateSessionTool(merge)
        DelegationView okDel = h.orchestrator
            .dispatch(DispatchRequest.of(master.id(), null, "新模块", "新增独立文件").withOptions(true, true, "", ""));
        assertTrue(okDel.worktreeIsolated());
        Path okWorktree = Path.of(okDel.workspace());
        Files.writeString(okWorktree.resolve("added.txt"), "from-worktree\n", StandardCharsets.UTF_8);
        git(okWorktree, "add", ".");
        git(okWorktree, "commit", "-m", "feat: add added.txt");
        h.completeWorker(okDel.workerSessionId(), "新增文件完成", List.of("added.txt"), List.of("ok"));
        h.orchestrator.onSessionRunSettled(okDel.workerSessionId());
        h.runs.finishSession(master.id());

        // 非主会话越权合并拒绝
        assertEquals(CoordinationRefusedException.DENIED,
            assertThrows(CoordinationRefusedException.class, () -> h.orchestrator.merge(other.id(), okDel.id()))
                .code());

        // 主工作区脏改动时拒绝合并，不污染主工作区
        Files.writeString(h.repoDir.resolve("shared.txt"), "dirty-uncommitted\n", StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () -> h.orchestrator.merge(master.id(), okDel.id()));
        git(h.repoDir, "checkout", "--", "shared.txt");

        DelegateSessionTool tool = new DelegateSessionTool(h.orchestrator, h.watchdog, master.id());
        assertFalse(tool.readOnly(Map.of("action", "merge")), "merge 必须为写操作");
        String toolOut = tool.execute(Map.of("action", "merge", "delegation_id", okDel.id()));
        assertTrue(toolOut.contains("已安全合并子会话 worktree 分支"), toolOut);
        assertEquals("from-worktree\n", Files.readString(h.repoDir.resolve("added.txt"), StandardCharsets.UTF_8));
        assertTrue(h.events.stream().anyMatch(
            e -> e.type() == WorkspaceEventType.DELEGATION_UPDATED && "merged".equals(e.details().get("action"))));
        DelegationView mergedView = h.orchestrator.listMasterViews(master.id()).stream()
            .filter(d -> d.id().equals(okDel.id())).findFirst().orElseThrow();
        assertTrue(mergedView.worktreeMerged(), "合并成功后应持久化标记 worktreeMerged=true");
        assertNotNull(mergedView.mergedAt(), "合并成功后应记录 mergedAt 时间戳");
        IllegalStateException duplicateMerge = assertThrows(IllegalStateException.class,
            () -> h.orchestrator.merge(master.id(), okDel.id()), "已合并分支不可重复触发合并");
        assertTrue(duplicateMerge.getMessage().contains("已合并"));

        // 2. 冲突场景：必须立即 git merge --abort 恢复主工作区干净状态并返回 conflictFiles
        DelegationView conflictDel = h.orchestrator
            .dispatch(DispatchRequest.of(master.id(), null, "冲突分支", "改同一行").withOptions(true, true, "", ""));
        Path conflictWorktree = Path.of(conflictDel.workspace());
        Files.writeString(conflictWorktree.resolve("shared.txt"), "worker-version\n", StandardCharsets.UTF_8);
        git(conflictWorktree, "add", ".");
        git(conflictWorktree, "commit", "-m", "worker edit shared.txt");
        h.completeWorker(conflictDel.workerSessionId(), "改完 shared.txt", List.of("shared.txt"), List.of());
        h.orchestrator.onSessionRunSettled(conflictDel.workerSessionId());
        h.runs.finishSession(master.id());

        Files.writeString(h.repoDir.resolve("shared.txt"), "master-version\n", StandardCharsets.UTF_8);
        git(h.repoDir, "add", ".");
        git(h.repoDir, "commit", "-m", "master edit shared.txt");

        MergeResult conflictRes = h.orchestrator.merge(master.id(), conflictDel.id());
        assertFalse(conflictRes.merged(), "冲突合并必须返回 merged=false");
        assertEquals(List.of("shared.txt"), conflictRes.conflictFiles(), "必须精确列出冲突文件");
        assertEquals("main", conflictRes.targetBranch());
        assertTrue(conflictRes.branch().startsWith("pilot/wt_"));
        assertTrue(conflictRes.summary().contains("git merge --abort"));
        // 严查主工作区干净：无 MERGE_HEAD、无未提交脏态、无冲突标记
        assertFalse(Files.exists(h.repoDir.resolve(".git").resolve("MERGE_HEAD")), "冲突回滚后绝不可残留 MERGE_HEAD");
        assertEquals("", gitOutput(h.repoDir, "status", "--porcelain"), "冲突回滚后主工作区必须 100% 干净");
        assertEquals("master-version\n", Files.readString(h.repoDir.resolve("shared.txt"), StandardCharsets.UTF_8));
    }

    @Test
    void watchdogAppliesAutonomySettingsDynamicallyWithoutRestart(@TempDir Path root) throws Exception {
        TestHarness h = new TestHarness(root);
        Session master = h.createVisibleSession("动态配置主会话");
        DelegationView del = h.orchestrator.dispatch(DispatchRequest.of(master.id(), null, "配置子任务", "测试动态生效"));

        // 1. 调整巡检周期为 30s：首次执行，+15s 跳过，+30s 执行；再动态降为 5s：+5s 立即执行
        h.autonomySettings.update(new AutonomySettingsUpdate(null, null, true, 30_000L, 60L));
        assertEquals(30_000L, h.watchdog.status().intervalMs());
        assertEquals(60L, h.watchdog.status().stallTimeoutSeconds());
        h.watchdog.patrol();
        assertEquals(1L, h.watchdog.status().totalPatrols());

        h.clock.advance(Duration.ofSeconds(15));
        h.watchdog.patrol();
        assertEquals(1L, h.watchdog.status().totalPatrols(), "未满动态 30s 间隔时定时巡检必须跳过");

        h.clock.advance(Duration.ofSeconds(15));
        h.watchdog.patrol();
        assertEquals(2L, h.watchdog.status().totalPatrols(), "满 30s 间隔后定时巡检应立即执行");

        h.autonomySettings.update(new AutonomySettingsUpdate(null, null, true, 5_000L, 60L));
        h.clock.advance(Duration.ofSeconds(5));
        h.watchdog.patrol();
        assertEquals(3L, h.watchdog.status().totalPatrols(), "调小为 5s 后无需重启即可按 5s 生效");

        // 2. 动态关闭 watchdogEnabled：定时巡检立刻停止
        h.autonomySettings.update(new AutonomySettingsUpdate(null, null, false, null, null));
        assertFalse(h.watchdog.status().enabled());
        h.clock.advance(Duration.ofSeconds(30));
        h.watchdog.patrol();
        assertEquals(3L, h.watchdog.status().totalPatrols(), "关闭 watchdogEnabled 后定时巡检必须跳过");

        // 3. 动态关闭 autoWakeMaster：子会话完成后不唤醒主会话；重新开启后自动补唤醒
        h.autonomySettings.update(new AutonomySettingsUpdate(null, false, true, 5_000L, 60L));
        h.completeWorker(del.workerSessionId(), "任务完成", List.of("A.java"), List.of("mvn test"));
        assertEquals(0, h.orchestrator.onSessionRunSettled(del.workerSessionId()).masterWakeupsTriggered(),
            "关闭 autoWakeMaster 时即时回调不得唤醒主会话");
        assertEquals(0, h.watchdog.patrolNow().masterWakeupsTriggered(), "关闭 autoWakeMaster 时巡检不得唤醒主会话");

        h.autonomySettings.update(new AutonomySettingsUpdate(null, true, true, 5_000L, 60L));
        assertEquals(1, h.watchdog.patrolNow().masterWakeupsTriggered(), "重新开启 autoWakeMaster 后应立即唤醒主会话");
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "git failed: " + String.join(" ", cmd) + "\n" + out);
    }

    private static String gitOutput(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "git failed: " + String.join(" ", cmd) + "\n" + out);
        return out.strip();
    }
}
