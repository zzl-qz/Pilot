package com.pilot.core.coordination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.coordination.SessionDelegationService.CreateCommand;
import com.pilot.core.message.ToolNames;
import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;

import tools.jackson.databind.ObjectMapper;

/**
 * 多会话主从任务委派与看门狗状态机单测：覆盖 DAG 防环、深度与扇出硬上限、作用域隔离、
 * 幂等防重派、催办/重试冷却与上限、权限校验、唤醒指纹去重与滑动窗口熔断、快照重启及终态淘汰。
 */
class SessionDelegationServiceTest {

    private static final String PROJECT_A = "proj-a";
    private static final String PROJECT_B = "proj-b";

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant start) {
            this.current = start;
        }

        void advance(Duration duration) {
            current = current.plus(duration);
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

    private static final class CountingStore implements DelegationSnapshotStore {
        private final InMemory delegate = new InMemory();
        private final AtomicInteger saves = new AtomicInteger();

        @Override
        public Snapshot load() {
            return delegate.load();
        }

        @Override
        public void save(Snapshot snapshot) {
            saves.incrementAndGet();
            delegate.save(snapshot);
        }

        int saveCount() {
            return saves.get();
        }
    }

    private static final class Env {
        final MutableClock clock = new MutableClock(Instant.parse("2026-12-16T00:00:00Z"));
        final InMemorySessionRepository sessions = new InMemorySessionRepository();
        final InMemoryProjectRepository projects = new InMemoryProjectRepository();
        final CountingStore store = new CountingStore();
        final List<WorkspaceEventDraft> events = new ArrayList<>();
        final CoordinationScopeResolver scopes = new CoordinationScopeResolver(projects, false);
        final WorkspaceEventPublisher publisher = draft -> {
            events.add(draft);
            return new WorkspaceCoordinationEvent(events.size(), clock.instant(), draft.type(), draft.projectId(),
                draft.sessionId(), draft.directory(), draft.subject(), draft.details());
        };
        final SessionDelegationService service =
            new SessionDelegationService(sessions, scopes, publisher, store, clock);

        SessionDelegationService reopen() {
            return new SessionDelegationService(sessions, scopes, publisher, store, clock);
        }

        void project(String id, Path dir) {
            projects.create(id, "项目 " + id, List.of(dir.toString()), clock.instant());
        }

        Session session(String id, Path workspace, String projectId) {
            return sessions.create(id, "会话 " + id, workspace.toString(), clock.instant(), projectId, false);
        }
    }

    @Test
    void statusPartitionAndRecordClampingAndJacksonRoundTrip() throws Exception {
        for (SessionDelegationStatus status : SessionDelegationStatus.values()) {
            assertNotEquals(status.active(), status.terminal(), "每个状态必须严格归属活跃或终态之一: " + status);
        }
        assertTrue(SessionDelegationStatus.STALLED.active());
        assertTrue(SessionDelegationStatus.INTERRUPTED.active());
        assertTrue(SessionDelegationStatus.COMPLETED.terminal());
        assertTrue(SessionDelegationStatus.FAILED.terminal());
        assertTrue(SessionDelegationStatus.CANCELLED.terminal());

        assertEquals("delegation.created", WorkspaceEventType.DELEGATION_CREATED.wireName());
        assertEquals("delegation.updated", WorkspaceEventType.DELEGATION_UPDATED.wireName());
        assertEquals("watchdog.patrol", WorkspaceEventType.WATCHDOG_PATROL.wireName());
        assertEquals("delegate_session", ToolNames.DELEGATE_SESSION);

        Instant now = Instant.parse("2026-12-16T01:00:00Z");
        String huge = "x".repeat(5_000);
        SessionDelegation clamped = new SessionDelegation("del_1", PROJECT_A, "m1", "w1", huge, huge, "", huge, "/repo",
            true, SessionDelegationStatus.RUNNING, true, -3, 99, -1, 50, huge, huge, "RUNNING", now, null, null, now,
            now, null, null);
        assertEquals(SessionDelegation.MAX_RETRIES_LIMIT, clamped.maxRetries());
        assertEquals(0, clamped.retryCount());
        assertEquals(SessionDelegation.MAX_NUDGES_LIMIT, clamped.maxNudges());
        assertEquals(0, clamped.nudgeCount());
        assertEquals(SessionDelegation.MAX_TITLE_LENGTH, clamped.title().length());
        assertEquals(SessionDelegation.MAX_OBJECTIVE_LENGTH, clamped.objective().length());
        assertEquals(SessionDelegation.MAX_ACCEPTANCE_LENGTH, clamped.acceptanceCriteria().length());
        assertEquals(SessionDelegation.MAX_SUMMARY_LENGTH, clamped.resultSummary().length());
        assertEquals(SessionDelegation.MAX_ERROR_LENGTH, clamped.errorDetail().length());
        assertFalse(clamped.objectiveHash().isBlank());

        ObjectMapper mapper = new ObjectMapper();
        DelegationSnapshotStore.Snapshot snapshot =
            new DelegationSnapshotStore.Snapshot(List.of(clamped), Map.of("m1", "digest-abc"));
        String snapshotJson = mapper.writeValueAsString(snapshot);
        DelegationSnapshotStore.Snapshot restored =
            mapper.readValue(snapshotJson, DelegationSnapshotStore.Snapshot.class);
        assertEquals(snapshot, restored);

        DelegationPatrolRecord patrol = new DelegationPatrolRecord(now, -5L, 2, 1, 3, 4, 1, 1, 2, "巡检完成");
        assertEquals(0L, patrol.durationMs());
        String patrolJson = mapper.writeValueAsString(patrol);
        assertEquals(patrol, mapper.readValue(patrolJson, DelegationPatrolRecord.class));
    }

    @Test
    void rejectsSelfTwoHopAndThreeHopDelegationCycles(@TempDir Path root) throws Exception {
        Env env = new Env();
        Path repo = Files.createDirectories(root.resolve("repo"));
        env.project(PROJECT_A, repo);
        env.session("A", repo, PROJECT_A);
        env.session("B", repo, PROJECT_A);
        env.session("C", repo, PROJECT_A);

        assertTrue(env.service.wouldCreateDelegationCycle("A", "A"));
        CoordinationRefusedException selfRefused = assertThrows(CoordinationRefusedException.class,
            () -> env.service.createDelegation(CreateCommand.of("A", "A", "自派", "自己给自己派活")));
        assertEquals(CoordinationRefusedException.DENIED, selfRefused.code());

        SessionDelegation ab = env.service.createDelegation(CreateCommand.of("A", "B", "任务 AB", "完成模块 B"));
        assertTrue(env.service.wouldCreateDelegationCycle("B", "A"));
        CoordinationRefusedException twoHop = assertThrows(CoordinationRefusedException.class,
            () -> env.service.createDelegation(CreateCommand.of("B", "A", "回派 A", "反向派给 A")));
        assertEquals(CoordinationRefusedException.DENIED, twoHop.code());

        env.service.createDelegation(CreateCommand.of("B", "C", "任务 BC", "完成模块 C"));
        assertTrue(env.service.wouldCreateDelegationCycle("C", "A"));
        CoordinationRefusedException threeHop = assertThrows(CoordinationRefusedException.class,
            () -> env.service.createDelegation(CreateCommand.of("C", "A", "三跳闭环", "C 反向派回 A")));
        assertEquals(CoordinationRefusedException.DENIED, threeHop.code());
        assertTrue(threeHop.getMessage().contains("环路"));

        // 终态后不再阻塞合法的新委派
        env.service.syncWorkerState(ab.id(), SessionDelegationStatus.COMPLETED, "IDLE", env.clock.instant(), "完成", "");
        assertFalse(env.service.wouldCreateDelegationCycle("B", "A"));
        assertNotNull(env.service.createDelegation(CreateCommand.of("B", "A", "新任务", "B 委派给 A")));
    }

    @Test
    void enforcesDepthHardLimitIncludingSubtreeGrafting(@TempDir Path root) throws Exception {
        Env env = new Env();
        Path repo = Files.createDirectories(root.resolve("repo"));
        env.project(PROJECT_A, repo);
        for (String id : List.of("A", "B", "C", "D", "X", "Y")) {
            env.session(id, repo, PROJECT_A);
        }

        SessionDelegation ab = env.service.createDelegation(CreateCommand.of("A", "B", "L1", "第一层"));
        env.service.createDelegation(CreateCommand.of("B", "C", "L2", "第二层"));
        assertEquals(0, env.service.delegationDepth("A"));
        assertEquals(1, env.service.delegationDepth("B"));
        assertEquals(2, env.service.delegationDepth("C"));

        CoordinationRefusedException depthExceeded = assertThrows(CoordinationRefusedException.class,
            () -> env.service.createDelegation(CreateCommand.of("C", "D", "L3", "第三层套娃")));
        assertEquals(CoordinationRefusedException.DENIED, depthExceeded.code());

        // 子树拼接也会突破深度 2（A -> B -> X -> Y），必须拦截
        env.service.createDelegation(CreateCommand.of("X", "Y", "子树", "X 派给 Y"));
        CoordinationRefusedException grafted = assertThrows(CoordinationRefusedException.class,
            () -> env.service.createDelegation(CreateCommand.of("B", "X", "拼接", "B 派给已有下级的 X")));
        assertEquals(CoordinationRefusedException.DENIED, grafted.code());

        // 上游完成后深度下降，C 可重新向下委派
        env.service.syncWorkerState(ab.id(), SessionDelegationStatus.COMPLETED, "IDLE", env.clock.instant(), "完成", "");
        assertEquals(1, env.service.delegationDepth("C"));
        assertNotNull(env.service.createDelegation(CreateCommand.of("C", "D", "L2-after", "上游完成后允许")));
    }

    @Test
    void enforcesFanoutLimitIdempotencyAndScopeIsolation(@TempDir Path root) throws Exception {
        Env env = new Env();
        Path dirA = Files.createDirectories(root.resolve("dirA"));
        Path dirB = Files.createDirectories(root.resolve("dirB"));
        env.project(PROJECT_A, dirA);
        env.project(PROJECT_B, dirB);
        env.session("master", dirA, PROJECT_A);
        env.session("outsider", dirB, PROJECT_B);

        // 跨项目越权委派直接拒绝
        CoordinationRefusedException outOfScope = assertThrows(CoordinationRefusedException.class,
            () -> env.service.createDelegation(CreateCommand.of("master", "outsider", "越权", "跨工作区派活")));
        assertEquals(CoordinationRefusedException.OUT_OF_SCOPE, outOfScope.code());

        List<SessionDelegation> created = new ArrayList<>();
        for (int i = 1; i <= SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER; i++) {
            String workerId = "worker-" + i;
            env.session(workerId, dirA, PROJECT_A);
            created.add(env.service.createDelegation(CreateCommand.of("master", workerId, "任务 " + i, "目标 " + i)));
        }
        assertEquals(8, env.service.listByMaster("master").size());
        assertEquals(8, env.service.listActive().size());

        // 满额时幂等重派仍应返回已有记录，不写盘不刷事件
        int savesBefore = env.store.saveCount();
        int eventsBefore = env.events.size();
        SessionDelegation duplicate =
            env.service.createDelegation(CreateCommand.of("master", "worker-1", "任务 1", "目标 1"));
        assertEquals(created.getFirst().id(), duplicate.id());
        assertEquals(savesBefore, env.store.saveCount());
        assertEquals(eventsBefore, env.events.size());

        // 第 9 个新活跃委派触发扇出硬上限
        env.session("worker-9", dirA, PROJECT_A);
        CoordinationRefusedException fanout = assertThrows(CoordinationRefusedException.class,
            () -> env.service.createDelegation(CreateCommand.of("master", "worker-9", "任务 9", "超出扇出")));
        assertEquals(CoordinationRefusedException.DENIED, fanout.code());

        // 释放 1 个终态名额后恢复可创建
        env.service.syncWorkerState(created.getFirst().id(), SessionDelegationStatus.COMPLETED, "IDLE",
            env.clock.instant(), "完成", "");
        assertNotNull(env.service.createDelegation(CreateCommand.of("master", "worker-9", "任务 9", "名额释放后允许")));
    }

    @Test
    void lifecycleNoopSyncAndNudgeCooldownLimits(@TempDir Path root) throws Exception {
        Env env = new Env();
        Path repo = Files.createDirectories(root.resolve("repo"));
        env.project(PROJECT_A, repo);
        env.session("master", repo, PROJECT_A);
        env.session("worker", repo, PROJECT_A);

        SessionDelegation created =
            env.service.createDelegation(CreateCommand.of("master", "worker", "实现状态机", "完成核心单测").withLimits(2, 2));
        assertEquals(SessionDelegationStatus.PENDING, created.status());
        assertTrue(env.service.tryRecordNudge(created.id()).isEmpty(), "PENDING 状态不允许催办");

        SessionDelegation running = env.service.markDispatched(created.id(), "RUNNING");
        assertEquals(SessionDelegationStatus.RUNNING, running.status());

        // 无实质变化同步不写盘、不发事件
        int savesBeforeSync = env.store.saveCount();
        int eventsBeforeSync = env.events.size();
        SessionDelegation unchanged = env.service.syncWorkerState(created.id(), SessionDelegationStatus.RUNNING,
            "RUNNING", running.lastActivityAt(), "", "");
        assertEquals(running, unchanged);
        assertEquals(savesBeforeSync, env.store.saveCount());
        assertEquals(eventsBeforeSync, env.events.size());

        // 催办冷却（90s）与上限（2 次）
        Optional<SessionDelegation> nudge1 = env.service.tryRecordNudge(created.id());
        assertTrue(nudge1.isPresent());
        assertEquals(1, nudge1.get().nudgeCount());
        env.clock.advance(Duration.ofSeconds(89));
        assertTrue(env.service.tryRecordNudge(created.id()).isEmpty(), "冷却未满 90s 不得再次催办");
        env.clock.advance(Duration.ofSeconds(1));
        Optional<SessionDelegation> nudge2 = env.service.tryRecordNudge(created.id());
        assertTrue(nudge2.isPresent());
        assertEquals(2, nudge2.get().nudgeCount());
        env.clock.advance(Duration.ofMinutes(5));
        assertTrue(env.service.tryRecordNudge(created.id()).isEmpty(), "达到 maxNudges 上限后不得再催办");
    }

    @Test
    void stalledRetryCooldownLimitsAndCancelPermissions(@TempDir Path root) throws Exception {
        Env env = new Env();
        Path repo = Files.createDirectories(root.resolve("repo"));
        env.project(PROJECT_A, repo);
        env.session("master", repo, PROJECT_A);
        env.session("worker", repo, PROJECT_A);
        env.session("other", repo, PROJECT_A);

        SessionDelegation created =
            env.service.createDelegation(CreateCommand.of("master", "worker", "自愈与取消", "验证重试与权限").withLimits(2, 1));
        env.service.markDispatched(created.id(), "RUNNING");

        // 标记停滞并测试重试冷却（30s）与上限（2 次）
        SessionDelegation stalled = env.service.markStalled(created.id(), "连续 3 分钟无进展");
        assertEquals(SessionDelegationStatus.STALLED, stalled.status());
        assertTrue(env.service.tryRecordNudge(created.id()).isEmpty(), "STALLED 状态不允许催办");

        Optional<SessionDelegation> retry1 = env.service.tryRecordRetry(created.id());
        assertTrue(retry1.isPresent());
        assertEquals(SessionDelegationStatus.DISPATCHED, retry1.get().status());
        assertEquals(1, retry1.get().retryCount());
        assertTrue(env.service.tryRecordRetry(created.id()).isEmpty(), "DISPATCHED 非可重试状态");

        env.service.syncWorkerState(created.id(), SessionDelegationStatus.FAILED, "FAILED", env.clock.instant(), "",
            "崩溃");
        env.clock.advance(Duration.ofSeconds(29));
        assertTrue(env.service.tryRecordRetry(created.id()).isEmpty(), "冷却未满 30s 不得重试");
        env.clock.advance(Duration.ofSeconds(1));
        Optional<SessionDelegation> retry2 = env.service.tryRecordRetry(created.id());
        assertTrue(retry2.isPresent());
        assertEquals(2, retry2.get().retryCount());
        assertNull(retry2.get().completedAt());

        env.service.markStalled(created.id(), "再次停滞");
        env.clock.advance(Duration.ofMinutes(2));
        assertTrue(env.service.tryRecordRetry(created.id()).isEmpty(), "达到 maxRetries 上限后不得重试");

        // 仅 masterSessionId 可取消
        CoordinationRefusedException workerCancel =
            assertThrows(CoordinationRefusedException.class, () -> env.service.cancel("worker", created.id(), "越权取消"));
        assertEquals(CoordinationRefusedException.DENIED, workerCancel.code());
        assertEquals("master", workerCancel.ownerSessionId());

        CoordinationRefusedException otherCancel = assertThrows(CoordinationRefusedException.class,
            () -> env.service.cancel("other", created.id(), "第三方越权取消"));
        assertEquals(CoordinationRefusedException.DENIED, otherCancel.code());

        SessionDelegation cancelled = env.service.cancel("master", created.id(), "人工终止");
        assertEquals(SessionDelegationStatus.CANCELLED, cancelled.status());
        assertNotNull(cancelled.completedAt());
        assertTrue(env.service.tryRecordRetry(created.id()).isEmpty(), "已取消终态绝不允许重试");

        // 迟到 sync 不能覆写终态；重复取消抛 CLOSED
        SessionDelegation afterLateSync = env.service.syncWorkerState(created.id(), SessionDelegationStatus.COMPLETED,
            "IDLE", env.clock.instant().plusSeconds(10), "迟到完成", "");
        assertEquals(SessionDelegationStatus.CANCELLED, afterLateSync.status());
        assertEquals(CoordinationRefusedException.CLOSED,
            assertThrows(CoordinationRefusedException.class, () -> env.service.cancel("master", created.id(), "重复取消"))
                .code());
    }

    @Test
    void retryCannotReactivateFailedDelegationIntoActiveCycle(@TempDir Path root) throws Exception {
        Env env = new Env();
        Path repo = Files.createDirectories(root.resolve("repo"));
        env.project(PROJECT_A, repo);
        env.session("A", repo, PROJECT_A);
        env.session("B", repo, PROJECT_A);

        SessionDelegation ab = env.service.createDelegation(CreateCommand.of("A", "B", "A->B", "目标 AB"));
        env.service.syncWorkerState(ab.id(), SessionDelegationStatus.FAILED, "FAILED", env.clock.instant(), "", "失败");
        env.service.createDelegation(CreateCommand.of("B", "A", "B->A", "反向活跃委派"));

        assertTrue(env.service.tryRecordRetry(ab.id(), Duration.ZERO).isEmpty(),
            "存在反向活跃边 B->A 时，重试 FAILED 的 A->B 必须被拒以防形成活环");
    }

    @Test
    void masterWakeupDigestDedupSlidingWindowBreakerAndRestartPersistence(@TempDir Path root) throws Exception {
        Env env = new Env();
        Path repo = Files.createDirectories(root.resolve("repo"));
        env.project(PROJECT_A, repo);
        env.session("master", repo, PROJECT_A);
        env.session("worker", repo, PROJECT_A);

        SessionDelegation item = env.service.createDelegation(CreateCommand.of("master", "worker", "巡检", "跑测试"));
        String digest1 = env.service.computeMasterDigest("master");
        assertEquals(digest1, env.service.computeMasterDigest("master"));
        assertTrue(env.service.tryAcquireMasterWakeup("master", digest1));
        assertFalse(env.service.tryAcquireMasterWakeup("master", digest1), "相同指纹必须去重");

        // 服务重启后从快照恢复委派与已通知指纹，仍不得重复唤醒
        SessionDelegationService restarted = env.reopen();
        assertEquals(1, restarted.listByWorker("worker").size());
        assertEquals(digest1, restarted.computeMasterDigest("master"));
        assertFalse(restarted.tryAcquireMasterWakeup("master", digest1), "重启后相同指纹仍须保持去重");

        // 状态/摘要变化后指纹变化，滑动 10 分钟窗口内最多放行 12 次
        restarted.syncWorkerState(item.id(), SessionDelegationStatus.RUNNING, "RUNNING", env.clock.instant(), "进展1",
            "");
        String digest2 = restarted.computeMasterDigest("master");
        assertNotEquals(digest1, digest2);

        for (int i = 1; i <= SessionDelegationService.MAX_MASTER_WAKEUPS_PER_WINDOW; i++) {
            assertTrue(restarted.tryAcquireMasterWakeup("master", "digest-" + i), "窗口内第 " + i + " 次应放行");
            env.clock.advance(Duration.ofSeconds(10));
        }
        assertFalse(restarted.tryAcquireMasterWakeup("master", "digest-overflow"), "10 分钟滑动窗口内超过 12 次必须熔断");

        // 推进时钟使最早时间戳滑出 10 分钟窗口后恢复放行
        env.clock.advance(Duration.ofMinutes(10));
        assertTrue(restarted.tryAcquireMasterWakeup("master", "digest-after-window"));
    }

    @Test
    void prunesOldestTerminalDelegationsBeyondLimitWhileKeepingActiveOnes(@TempDir Path root) throws Exception {
        Env env = new Env();
        Path repo = Files.createDirectories(root.resolve("repo"));
        env.project(PROJECT_A, repo);
        env.session("master", repo, PROJECT_A);
        env.session("worker", repo, PROJECT_A);

        SessionDelegation active1 = env.service.createDelegation(CreateCommand.of("master", "worker", "活跃1", "保持活跃 1"));
        SessionDelegation active2 = env.service.createDelegation(CreateCommand.of("master", "worker", "活跃2", "保持活跃 2"));

        List<String> terminalIds = new ArrayList<>();
        int totalTerminal = SessionDelegationService.MAX_RETAINED_TERMINAL + 5;
        for (int i = 0; i < totalTerminal; i++) {
            env.clock.advance(Duration.ofSeconds(1));
            SessionDelegation task =
                env.service.createDelegation(CreateCommand.of("master", "worker", "历史 " + i, "完成目标 " + i));
            env.service.syncWorkerState(task.id(), SessionDelegationStatus.COMPLETED, "IDLE", env.clock.instant(),
                "结果 " + i, "");
            terminalIds.add(task.id());
        }

        assertEquals(2 + SessionDelegationService.MAX_RETAINED_TERMINAL, env.service.listAll().size());
        assertTrue(env.service.find(active1.id()).isPresent());
        assertTrue(env.service.find(active2.id()).isPresent());
        for (int i = 0; i < 5; i++) {
            assertTrue(env.service.find(terminalIds.get(i)).isEmpty(), "最旧终态记录应被淘汰: index=" + i);
        }
        assertTrue(env.service.find(terminalIds.get(5)).isPresent(), "边界第 6 条终态记录应保留");
        assertTrue(env.service.find(terminalIds.getLast()).isPresent(), "最新终态记录应保留");

        SessionDelegationService reloaded = env.reopen();
        assertEquals(2 + SessionDelegationService.MAX_RETAINED_TERMINAL, reloaded.listAll().size());
    }

    @Test
    void worktreeIsolatedRejectsUnrelatedNonProjectSessionsAndAllowsRealLinkedWorktree(@TempDir Path root)
        throws Exception {
        Env env = new Env();
        Path repoA = Files.createDirectories(root.resolve("repoA"));
        Path repoB = Files.createDirectories(root.resolve("repoB"));
        Path linkedWt = Files.createDirectories(root.resolve("worktrees/wt-1"));
        Path fakeWt = Files.createDirectories(root.resolve("worktrees/fake-wt"));
        Path repoAGitWorktreeMeta = Files.createDirectories(repoA.resolve(".git/worktrees/wt-1"));
        Files.writeString(linkedWt.resolve(".git"), "gitdir: " + repoAGitWorktreeMeta.toAbsolutePath() + "\n");
        Files.createDirectories(repoB.resolve(".git")); // 普通仓库 .git 是目录，不是 linked worktree
        Files.writeString(fakeWt.resolve(".git"), "gitdir: " + repoB.resolve(".git/worktrees/other") + "\n");

        env.session("master-standalone", repoA, null);
        env.session("unrelated-standalone", repoB, null);
        env.session("fake-wt-session", fakeWt, null);
        env.session("real-wt-session", linkedWt, null);

        // 两个无关的非项目目录会话即使传 worktreeIsolated=true 仍必须抛 OUT_OF_SCOPE
        CreateCommand bypassUnrelated = new CreateCommand("master-standalone", "unrelated-standalone", "越权绕过",
            "试图跨目录派发", "", repoB.toString(), true, true, 1, 1);
        assertEquals(CoordinationRefusedException.OUT_OF_SCOPE,
            assertThrows(CoordinationRefusedException.class, () -> env.service.createDelegation(bypassUnrelated))
                .code());

        // .git 指向无关仓库的假 worktree 也必须拒绝
        CreateCommand bypassFake = new CreateCommand("master-standalone", "fake-wt-session", "伪造 worktree", "指向 repoB",
            "", fakeWt.toString(), true, true, 1, 1);
        assertEquals(CoordinationRefusedException.OUT_OF_SCOPE,
            assertThrows(CoordinationRefusedException.class, () -> env.service.createDelegation(bypassFake)).code());

        // 指向主仓库 .git/worktrees/... 的真实 linked worktree 合法放行
        CreateCommand legitimate = new CreateCommand("master-standalone", "real-wt-session", "合法隔离工作树",
            "在主仓库真实 worktree 执行", "", linkedWt.toString(), true, true, 1, 1);
        SessionDelegation created = env.service.createDelegation(legitimate);
        assertTrue(created.worktreeIsolated());
        assertEquals("real-wt-session", created.workerSessionId());

        // canAcquireMasterWakeup 只读预检不消耗窗口额度且不持久化指纹
        String digest = env.service.computeMasterDigest("master-standalone");
        int savesBefore = env.store.saveCount();
        assertTrue(env.service.canAcquireMasterWakeup("master-standalone", digest));
        assertTrue(env.service.canAcquireMasterWakeup("master-standalone", digest));
        assertEquals(savesBefore, env.store.saveCount(), "只读预检不得写盘");
        assertTrue(env.service.tryAcquireMasterWakeup("master-standalone", digest));
        assertFalse(env.service.canAcquireMasterWakeup("master-standalone", digest));
    }
}
