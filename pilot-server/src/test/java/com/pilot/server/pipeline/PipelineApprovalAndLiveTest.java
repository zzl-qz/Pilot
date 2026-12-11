package com.pilot.server.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.PipelineUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.session.SessionService;
import com.pilot.server.store.PilotDataDir;

class PipelineApprovalAndLiveTest {
    @TempDir
    Path root;

    @Test
    void preRunApprovalAllowsExecutionAndExposesActiveWaitingSnapshot() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-prerun-allow"));
        PipelineDefinition gated = gatedPipeline();
        PipelineRunner runner = new PipelineRunner(null);
        runner.setCommandExecutorForTest((ws, cmd) -> new PipelineRunner.CommandOutcome(0, "lint ok"));
        InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(10));
        List<SessionEvent> allowEvents = new CopyOnWriteArrayList<>();
        AtomicReference<PipelineRunner.RunSnapshot> waitingSnapshot = new AtomicReference<>();

        PipelineRunner.PipelineReport allowed =
            runner.execute(new PipelineRunner.ExecutionRequest(gated, "ses_pre_allow", "run_1", workspace, List.of(),
                null, null, (role, name, task, writeMode) -> "PASS"), broker, event -> {
                    allowEvents.add(event);
                    if (event instanceof PipelineUpdated upd
                        && PipelineRunner.STATUS_WAITING_APPROVAL.equals(upd.status())
                        && !upd.waitingApprovalCallId().isBlank()) {
                        List<PipelineRunner.RunSnapshot> active = runner.activeRuns("ses_pre_allow");
                        if (!active.isEmpty()) {
                            waitingSnapshot.set(active.getFirst());
                        }
                        Thread.ofVirtual().start(() -> broker.resolve(upd.waitingApprovalCallId(), true));
                    }
                });

        assertTrue(allowed.passed(), "运行前审批放行后应执行通过");
        assertEquals(2, allowed.steps().size());
        assertNotNull(waitingSnapshot.get(), "等待审批期间应可通过 activeRuns 查询到卡点快照");
        assertEquals(PipelineRunner.STATUS_WAITING_APPROVAL, waitingSnapshot.get().status());
        assertFalse(waitingSnapshot.get().waitingApprovalCallId().isBlank());
        assertTrue(runner.activeRuns("ses_pre_allow").isEmpty(), "完成后不再处于 activeRuns");
        assertEquals(PipelineRunner.STATUS_COMPLETED, runner.recentRuns("ses_pre_allow").getFirst().status());
        List<PipelineUpdated> allowUpdates = pipelineEvents(allowEvents);
        assertEquals(PipelineRunner.STATUS_WAITING_APPROVAL, allowUpdates.getFirst().status());
        assertEquals(PipelineRunner.STATUS_COMPLETED, allowUpdates.getLast().status());
        assertTrue(allowEvents.stream().anyMatch(e -> e instanceof ApprovalRequired));
        assertTrue(allowEvents.stream()
            .anyMatch(e -> e instanceof ApprovalResolved res && res.decision() == ApprovalDecision.APPROVED));
    }

    @Test
    void preRunApprovalRejectAndMissingBrokerCancelWithoutRunningSteps() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-prerun-deny"));
        PipelineDefinition gated = gatedPipeline();
        PipelineRunner runner = new PipelineRunner(null);
        AtomicInteger executedSteps = new AtomicInteger();
        runner.setCommandExecutorForTest((ws, cmd) -> {
            executedSteps.incrementAndGet();
            return new PipelineRunner.CommandOutcome(0, "should not run");
        });
        InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(10));
        List<SessionEvent> denyEvents = new CopyOnWriteArrayList<>();

        PipelineRunner.PipelineReport denied = runner.execute(new PipelineRunner.ExecutionRequest(gated, "ses_pre_deny",
            "run_2", workspace, List.of(), null, null, (role, name, task, writeMode) -> {
                executedSteps.incrementAndGet();
                return "should not run";
            }), broker, event -> {
                denyEvents.add(event);
                if (event instanceof PipelineUpdated upd && PipelineRunner.STATUS_WAITING_APPROVAL.equals(upd.status())
                    && !upd.waitingApprovalCallId().isBlank()) {
                    Thread.ofVirtual().start(() -> broker.resolve(upd.waitingApprovalCallId(), false, "暂不执行发布"));
                }
            });

        assertFalse(denied.passed());
        assertEquals(0, executedSteps.get(), "运行前审批被拒不得执行任何步骤");
        assertTrue(denied.steps().isEmpty());
        assertTrue(denied.summary().contains("暂不执行发布"));
        assertEquals(PipelineRunner.STATUS_CANCELLED, pipelineEvents(denyEvents).getLast().status());
        assertTrue(denyEvents.stream().anyMatch(e -> e instanceof ApprovalResolved res
            && res.decision() == ApprovalDecision.DENIED && "暂不执行发布".equals(res.reason())));

        List<SessionEvent> noBrokerEvents = new CopyOnWriteArrayList<>();
        PipelineRunner.PipelineReport noBroker =
            runner.execute(new PipelineRunner.ExecutionRequest(gated, "ses_no_broker", "run_3", workspace, List.of(),
                null, null, (r, n, t, w) -> "never"), null, noBrokerEvents::add);
        assertFalse(noBroker.passed());
        assertEquals(0, executedSteps.get());
        assertEquals(PipelineRunner.STATUS_CANCELLED, pipelineEvents(noBrokerEvents).getLast().status());
    }

    private static PipelineDefinition gatedPipeline() {
        return new PipelineDefinition("release-gate", "带运行前审批的流水线", "project",
            List.of(
                new PipelineDefinition.Step("lint", PipelineDefinition.KIND_COMMAND, "代码检查", "echo lint", "", "", 1,
                    false, false, ""),
                new PipelineDefinition.Step("check", PipelineDefinition.KIND_SUBAGENT, "复核结论", "", "explorer", "确认改动",
                    1, false, false, "")),
            true);
    }

    @Test
    void stepLevelRequireApprovalBlocksAndHandlesApproveOrDeny() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-step-gate"));
        PipelineDefinition def = new PipelineDefinition("two-stage", "带步骤卡点的流水线", "project",
            List.of(
                new PipelineDefinition.Step("build", PipelineDefinition.KIND_COMMAND, "构建编译", "echo build", "", "", 1,
                    false, false, ""),
                new PipelineDefinition.Step("deploy-note", PipelineDefinition.KIND_SUBAGENT, "变更汇总", "", "explorer",
                    "总结变更", 1, false, true, "确认进入第 2 步变更汇总？")),
            false);

        PipelineRunner runner = new PipelineRunner(null);
        runner.setCommandExecutorForTest((ws, cmd) -> new PipelineRunner.CommandOutcome(0, "build ok"));
        InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(10));

        // 1. 第 2 步审批放行：卡点期间快照显示第 1 步 COMPLETED、第 2 步 WAITING_APPROVAL
        List<SessionEvent> allowEvents = new CopyOnWriteArrayList<>();
        AtomicReference<PipelineRunner.RunSnapshot> midSnapshot = new AtomicReference<>();
        PipelineRunner.PipelineReport passed = runner.execute(new PipelineRunner.ExecutionRequest(def, "ses_step_ok",
            "run_1", workspace, List.of(), null, null, (role, name, task, writeMode) -> "汇总完成"), broker, event -> {
                allowEvents.add(event);
                if (event instanceof PipelineUpdated upd && PipelineRunner.STATUS_WAITING_APPROVAL.equals(upd.status())
                    && upd.stepIndex() == 2) {
                    midSnapshot.set(runner.activeRuns("ses_step_ok").getFirst());
                    Thread.ofVirtual().start(() -> broker.resolve(upd.waitingApprovalCallId(), true));
                }
            });

        assertTrue(passed.passed());
        assertNotNull(midSnapshot.get());
        assertEquals(PipelineRunner.STATUS_COMPLETED, midSnapshot.get().steps().get(0).status());
        assertEquals(PipelineRunner.STATUS_WAITING_APPROVAL, midSnapshot.get().steps().get(1).status());
        assertTrue(midSnapshot.get().steps().get(1).summary().contains("确认进入第 2 步变更汇总"));
        assertEquals(PipelineRunner.STATUS_COMPLETED, pipelineEvents(allowEvents).getLast().status());

        // 2. 第 2 步审批拒绝：第 1 步完成，第 2 步失败中止且不派发子代理
        AtomicBoolean step2Ran = new AtomicBoolean(false);
        List<SessionEvent> denyEvents = new CopyOnWriteArrayList<>();
        PipelineRunner.PipelineReport denied = runner.execute(new PipelineRunner.ExecutionRequest(def, "ses_step_deny",
            "run_2", workspace, List.of(), null, null, (role, name, task, writeMode) -> {
                step2Ran.set(true);
                return "should not run";
            }), broker, event -> {
                denyEvents.add(event);
                if (event instanceof PipelineUpdated upd && PipelineRunner.STATUS_WAITING_APPROVAL.equals(upd.status())
                    && upd.stepIndex() == 2) {
                    Thread.ofVirtual().start(() -> broker.resolve(upd.waitingApprovalCallId(), false, "人工拦截第 2 步"));
                }
            });

        assertFalse(denied.passed());
        assertFalse(step2Ran.get(), "步骤审批被拒绝后不得执行该步骤");
        assertEquals(2, denied.steps().size());
        assertTrue(denied.steps().get(0).passed());
        assertFalse(denied.steps().get(1).passed());
        assertTrue(denied.steps().get(1).summary().contains("人工拦截第 2 步"));
        List<PipelineUpdated> denyUpdates = pipelineEvents(denyEvents);
        assertTrue(denyUpdates.stream()
            .anyMatch(u -> u.stepIndex() == 2 && PipelineRunner.STATUS_FAILED.equals(u.stepStatus())));
        assertEquals(PipelineRunner.STATUS_FAILED, denyUpdates.getLast().status());
    }

    @Test
    void highRiskCommandRequiresExplicitIrreversibleApprovalWhenBrokerPresent() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-highrisk"));
        PipelineDefinition risky =
            new PipelineDefinition("risky-push", "高危命令测试", "project", List.of(new PipelineDefinition.Step("push",
                PipelineDefinition.KIND_COMMAND, "强推分支", "git push --force origin main", "", "", 1, false, false, "")));

        // 1. 无 ApprovalBroker 时保留原有静态拦截（fail-closed 126）
        PipelineRunner runner = new PipelineRunner(null);
        AtomicInteger execCount = new AtomicInteger();
        runner.setCommandExecutorForTest((ws, cmd) -> {
            execCount.incrementAndGet();
            return new PipelineRunner.CommandOutcome(0, "pushed");
        });
        PipelineRunner.PipelineReport blocked = runner.execute(new PipelineRunner.ExecutionRequest(risky, "ses_risk_0",
            "run_0", workspace, List.of(), null, null, (r, n, t, w) -> "ok"));
        assertFalse(blocked.passed());
        assertEquals(0, execCount.get(), "无 ApprovalBroker 时高危命令必须静默拦截不执行");

        // 2. 有 ApprovalBroker 时走 OUT_OF_SANDBOX_IRREVERSIBLE 人工审批，批准后放行
        InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(10));
        List<SessionEvent> allowEvents = new CopyOnWriteArrayList<>();
        AtomicReference<ApprovalRequired> capturedApproval = new AtomicReference<>();
        PipelineRunner.PipelineReport approved = runner.execute(new PipelineRunner.ExecutionRequest(risky, "ses_risk_1",
            "run_1", workspace, List.of(), null, null, (r, n, t, w) -> "ok"), broker, event -> {
                allowEvents.add(event);
                if (event instanceof ApprovalRequired req) {
                    capturedApproval.set(req);
                }
                if (event instanceof PipelineUpdated upd && PipelineRunner.STATUS_WAITING_APPROVAL.equals(upd.status())
                    && !upd.waitingApprovalCallId().isBlank()) {
                    Thread.ofVirtual().start(() -> broker.resolve(upd.waitingApprovalCallId(), true));
                }
            });

        assertTrue(approved.passed(), "高危命令人工审批通过后应允许执行");
        assertEquals(1, execCount.get());
        assertNotNull(capturedApproval.get());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.name(), capturedApproval.get().safetyTier());
        assertFalse(capturedApproval.get().reversibilityNote().isBlank());
        assertTrue(pipelineEvents(allowEvents).stream().anyMatch(
            u -> PipelineRunner.STATUS_WAITING_APPROVAL.equals(u.status()) && !u.waitingApprovalCallId().isBlank()));

        // 3. 高危命令被人工拒绝时不执行命令
        PipelineRunner.PipelineReport rejected = runner.execute(new PipelineRunner.ExecutionRequest(risky, "ses_risk_2",
            "run_2", workspace, List.of(), null, null, (r, n, t, w) -> "ok"), broker, event -> {
                if (event instanceof PipelineUpdated upd && PipelineRunner.STATUS_WAITING_APPROVAL.equals(upd.status())
                    && !upd.waitingApprovalCallId().isBlank()) {
                    Thread.ofVirtual().start(() -> broker.resolve(upd.waitingApprovalCallId(), false, "严禁强推 main"));
                }
            });
        assertFalse(rejected.passed());
        assertEquals(1, execCount.get(), "高危命令被拒绝后不得再次执行");
    }

    @Test
    void liveEventsCoverStartStepRetryAndFinishViaToolAndControllerSnapshots() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-live"));
        PipelineStore store = new PipelineStore(new PilotDataDir(root.resolve("data-live").toString()));
        PipelineDefinition multiStep = new PipelineDefinition("live-ci", "两步实时直播测试", "project",
            List.of(
                new PipelineDefinition.Step("prep", PipelineDefinition.KIND_COMMAND, "准备环境", "echo prep", "", "", 1,
                    false, false, ""),
                new PipelineDefinition.Step("verify", PipelineDefinition.KIND_TEST_THEN_FIX, "先测后修", "mvn test",
                    "worker", "修复编译错误", 2, false, false, "")),
            false);
        store.save(workspace, "project", multiStep);

        PipelineRunner runner = new PipelineRunner(null);
        AtomicInteger testCalls = new AtomicInteger();
        runner.setCommandExecutorForTest((ws, cmd) -> {
            if ("echo prep".equals(cmd)) {
                return new PipelineRunner.CommandOutcome(0, "prep done");
            }
            if (testCalls.incrementAndGet() == 1) {
                return new PipelineRunner.CommandOutcome(1, "src/App.java:12: error: cannot find symbol");
            }
            return new PipelineRunner.CommandOutcome(0, "Tests run: 3, Failures: 0, Errors: 0");
        });

        List<SessionEvent> events = new CopyOnWriteArrayList<>();
        RunPipelineTool tool = new RunPipelineTool(store, runner, "ses_live", "run_live", workspace,
            (role, name, task, writeMode) -> "已补齐缺失导入").withEvents(events::add);

        String summary = tool.execute(new RunPipelineTool.Args("run", "live-ci", null, null, null, null, null, null));
        assertTrue(summary.contains("执行通过"));
        assertRetryLiveSequence(pipelineEvents(events));

        PipelineController controller = new PipelineController(store, null, runner);
        assertTrue(controller.activeRuns("ses_live").isEmpty());
        List<PipelineRunner.RunSnapshot> recent = controller.recentRuns("ses_live", false);
        assertEquals(1, recent.size());
        assertEquals("live-ci", recent.getFirst().pipelineName());
        assertEquals(2, recent.getFirst().steps().size());
        assertEquals(2, recent.getFirst().steps().get(1).attempt());
    }

    @Test
    void sessionServiceFallbackPublishesLiveEventsAndStorePersistsApprovalYaml() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-sse-yaml"));
        PipelineStore store = new PipelineStore(new PilotDataDir(root.resolve("data-sse-yaml").toString()));
        PipelineDefinition gated =
            new PipelineDefinition("yaml-approval", "YAML 审批持久化", "project", List.of(new PipelineDefinition.Step("s1",
                PipelineDefinition.KIND_COMMAND, "单步", "echo ok", "", "", 1, false, true, "确认执行单步命令")), true);
        store.save(workspace, "project", gated);
        PipelineDefinition reloaded = store.find(workspace, "yaml-approval").orElseThrow();
        assertTrue(reloaded.requireApproval());
        assertTrue(reloaded.steps().getFirst().requireApproval());
        assertEquals("确认执行单步命令", reloaded.steps().getFirst().approvalPrompt());

        SessionService sessionService = new SessionService();
        String sesId = sessionService.createSession("pipeline-sse-fallback").id();
        PipelineRunner springRunner = new PipelineRunner(null);
        springRunner.setSessions(sessionService);
        springRunner.setCommandExecutorForTest((ws, cmd) -> new PipelineRunner.CommandOutcome(0, "ok"));
        PipelineDefinition simple =
            new PipelineDefinition("simple-sse", "SSE 兜底", "project", List.of(new PipelineDefinition.Step("s1",
                PipelineDefinition.KIND_COMMAND, "单步", "echo ok", "", "", 1, false, false, "")));
        springRunner.execute(
            new PipelineRunner.ExecutionRequest(simple, sesId, "run_sse", workspace, List.of(), null, null, null));
        long publishedCount = sessionService.eventsAfter(sesId, 0).stream()
            .filter(env -> env.payload() instanceof PipelineUpdated).count();
        assertEquals(4, publishedCount, "未传显式 events 时应通过 SessionService 自动落库并推 SSE（启动+单步开始+单步完成+整体完成）");
    }

    private static void assertRetryLiveSequence(List<PipelineUpdated> updates) {
        assertEquals(7, updates.size(), "完整事件序列应包含：启动→步1开始→步1完成→步2开始→步2重试→步2完成→整体结束");
        assertEquals(PipelineRunner.STATUS_RUNNING, updates.get(0).status());
        assertEquals(0, updates.get(0).stepIndex());
        assertEquals(2, updates.get(0).totalSteps());
        assertEquals(1, updates.get(1).stepIndex());
        assertEquals(PipelineRunner.STATUS_RUNNING, updates.get(1).stepStatus());
        assertEquals(PipelineRunner.STATUS_COMPLETED, updates.get(2).stepStatus());
        assertEquals(2, updates.get(3).stepIndex());
        assertEquals(1, updates.get(3).attempt());
        assertEquals(2, updates.get(4).attempt());
        assertEquals(PipelineRunner.STATUS_COMPLETED, updates.get(5).stepStatus());
        assertEquals(PipelineRunner.STATUS_COMPLETED, updates.get(6).status());
    }

    private static List<PipelineUpdated> pipelineEvents(List<SessionEvent> events) {
        return events.stream().filter(PipelineUpdated.class::isInstance).map(PipelineUpdated.class::cast).toList();
    }
}
