package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.server.multi.SubagentService.PendingSubagentApproval;
import com.pilot.server.multi.SubagentService.SubagentSummary;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;
import com.pilot.server.validation.ValidationReason;
import com.pilot.server.validation.ValidationSnapshot;
import com.pilot.server.work.products.WorkProductService;
import com.pilot.server.work.products.WorkProductService.Product;

import tools.jackson.databind.json.JsonMapper;

class AgentManagerServiceTest {
    @TempDir
    Path alphaDir;

    @TempDir
    Path betaDir;

    @TempDir
    Path standaloneDir;

    private AgentManagerService activeService;

    @AfterEach
    void tearDown() {
        if (activeService != null) {
            activeService.shutdown();
            activeService = null;
        }
    }

    @Test
    void aggregatesMultipleProjectsStandaloneAndScratchWhileExcludingSideAndArchived() {
        Instant t0 = Instant.parse("2026-04-01T10:00:00Z");
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        projects.create("proj_alpha", "Alpha 后端", List.of(alphaDir.toString()), t0);
        projects.create("proj_beta", "Beta 前端", List.of(betaDir.toString()), t0.plusSeconds(10));

        SessionRepository sessions = new InMemorySessionRepository();
        sessions.create("ses_alpha", "修复鉴权", alphaDir.toString(), t0, "proj_alpha", false, null);
        sessions.create("ses_beta", "重构表格", betaDir.toString(), t0.plusSeconds(5), "proj_beta", false, null);
        sessions.create("ses_standalone", "脚本排查", standaloneDir.toString(), t0.plusSeconds(8), null, false, null);
        sessions.create("ses_scratch", "随手问一下", null, t0.plusSeconds(12), null, false, null);
        sessions.updateScratch("ses_scratch", true);
        sessions.create("ses_side", "侧边追问", alphaDir.toString(), t0.plusSeconds(15), "proj_alpha", false, "ses_alpha");
        sessions.create("ses_archived", "已归档旧任务", betaDir.toString(), t0.plusSeconds(20), "proj_beta", false, null);
        sessions.setArchived("ses_archived", true);

        RunRegistry runs = new RunRegistry();
        assertTrue(runs.claim("run_alpha", "ses_alpha", alphaDir, false));
        assertTrue(runs.claim("run_beta", "ses_beta", betaDir, true));

        AgentManagerService service = createService(sessions, projects, runs,
            new InMemoryApprovalBroker(Duration.ofMinutes(5)), new QuestionBroker());

        AgentManagerService.Overview overview = service.overview();
        assertEquals(4, overview.summary().totalWorkspaces());
        assertEquals(2, overview.summary().activeRuns());

        List<String> allSessionIds = overview.workspaces().stream().flatMap(w -> w.sessions().stream())
            .map(AgentManagerService.ManagedSessionView::sessionId).toList();
        assertEquals(4, allSessionIds.size());
        assertTrue(allSessionIds.containsAll(List.of("ses_alpha", "ses_beta", "ses_standalone", "ses_scratch")));
        assertFalse(allSessionIds.contains("ses_side"));
        assertFalse(allSessionIds.contains("ses_archived"));

        var alphaView = findSession(overview, "ses_alpha");
        assertTrue(alphaView.running());
        assertEquals("run_alpha", alphaView.runId());
        assertEquals("write", alphaView.mode());

        var betaView = findSession(overview, "ses_beta");
        assertTrue(betaView.running());
        assertEquals("plan", betaView.mode());

        var scratchView = findSession(overview, "ses_scratch");
        assertTrue(scratchView.scratch());
        assertFalse(scratchView.running());
    }

    @Test
    void aggregatesApprovalsWithSafetyTierOldestFirstAndEnforcesIrreversibleGuard() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-04-01T11:00:00Z"));
        Clock clock = new MutableClock(now);
        InMemoryApprovalBroker approvals = new InMemoryApprovalBroker(Duration.ofMinutes(5), clock);
        SessionRepository sessions = new InMemorySessionRepository();
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        projects.create("p1", "项目一", List.of(alphaDir.toString()), now.get());
        sessions.create("ses_1", "部署发布", alphaDir.toString(), now.get(), "p1");
        sessions.create("ses_2", "本地改文件", alphaDir.toString(), now.get(), "p1");

        AgentManagerService service =
            createService(sessions, projects, new RunRegistry(), approvals, new QuestionBroker(clock));
        AtomicInteger changes = new AtomicInteger();
        service.addChangeListener(changes::incrementAndGet);

        CompletableFuture<Boolean> firstFuture = approvals.register("ses_2", "call_safe", "write_file", "src/App.java",
            Map.of("safetyTier", PermissionTier.IN_SANDBOX.name()));
        now.set(now.get().plusSeconds(30));
        CompletableFuture<Boolean> secondFuture = approvals.register("ses_1", "call_push", "run_command",
            "git push --force origin main", Map.of("command", "git push --force origin main"));
        now.set(now.get().plusSeconds(30));
        CompletableFuture<Boolean> thirdFuture =
            approvals.register("ses_1", "call_fetch", "web_fetch", "https://example.com/docs", Map.of());

        AgentManagerService.Overview overview = service.overview();
        assertEquals(3, overview.summary().pendingApprovals());
        assertEquals(List.of("call_safe", "call_push", "call_fetch"),
            overview.allPendingApprovals().stream().map(AgentManagerService.PendingApprovalItem::callId).toList());
        assertEquals("IN_SANDBOX", overview.allPendingApprovals().get(0).safetyTier());
        assertEquals("OUT_OF_SANDBOX_IRREVERSIBLE", overview.allPendingApprovals().get(1).safetyTier());
        assertEquals("OUT_OF_SANDBOX_REVERSIBLE", overview.allPendingApprovals().get(2).safetyTier());
        assertFalse(overview.allPendingApprovals().get(1).reversibilityNote().isBlank());

        // OUT_OF_SANDBOX_IRREVERSIBLE 禁止自动放行绕过
        assertThrows(IllegalArgumentException.class, () -> service.resolveApproval("call_push", true, "", true));
        assertFalse(secondFuture.isDone());

        // 人工逐次确认允许通过
        AgentManagerService.ApprovalResolution approved = service.resolveApproval("call_push", true, "");
        assertTrue(approved.resolved());
        assertEquals("OUT_OF_SANDBOX_IRREVERSIBLE", approved.safetyTier());
        assertTrue(secondFuture.join());

        // 拒绝并记录理由
        AgentManagerService.ApprovalResolution rejected = service.resolveApproval("call_safe", false, "先跑测试");
        assertTrue(rejected.resolved());
        assertFalse(firstFuture.join());
        assertEquals("先跑测试", approvals.takeRejectionReason("call_safe"));

        // 放行第三个
        assertTrue(service.resolveApproval("call_fetch", true, "").resolved());
        assertTrue(thirdFuture.join());
        assertEquals(0, service.overview().summary().pendingApprovals());
        assertTrue(changes.get() >= 3);
    }

    @Test
    void aggregatesSubagentsAndDelegatesSubagentApprovalResolution() {
        Instant now = Instant.parse("2026-04-01T12:00:00Z");
        SessionRepository sessions = new InMemorySessionRepository();
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        projects.create("p1", "主仓库", List.of(alphaDir.toString()), now);
        sessions.create("ses_parent", "多代理重构", alphaDir.toString(), now, "p1");

        SubagentService subagentService = mock(SubagentService.class);
        PendingSubagentApproval pending = new PendingSubagentApproval("agent_sub1:call_9", "run_command", "mvn test",
            "OUT_OF_SANDBOX_REVERSIBLE", "测试命令可逆", now.toString());
        SubagentSummary liveSub = new SubagentSummary("agent_sub1", "ses_parent", "ses_child_1", "验证员", "verifier",
            "read", "none", alphaDir.toString(), "", "", "跑单测", "running", "", "", List.of(), List.of(), true, true,
            false, now.toString(), now.toString(), null, List.of(), List.of(pending), 1, "等待审批");
        SubagentSummary doneSub = new SubagentSummary("agent_sub2", "ses_parent", "ses_child_2", "调研员", "explorer",
            "read", "none", alphaDir.toString(), "", "", "读代码", "done", "DONE", "已完成", List.of(), List.of(), false,
            false, false, now.toString(), now.toString(), now.toString(), List.of(), List.of(), 0, "");
        when(subagentService.list("ses_parent")).thenReturn(List.of(liveSub, doneSub));
        when(subagentService.resolveApproval(eq("ses_parent"), eq("agent_sub1"), eq("agent_sub1:call_9"), eq(true),
            eq(""))).thenReturn(new SubagentService.ApprovalResolution("agent_sub1:call_9", true, liveSub));

        AgentManagerService service = createService(sessions, projects, new RunRegistry(),
            new InMemoryApprovalBroker(Duration.ofMinutes(5)), new QuestionBroker());
        service.setSubagents(subagentService);

        AgentManagerService.Overview overview = service.overview();
        assertEquals(1, overview.summary().activeSubagents());
        assertEquals(1, overview.summary().pendingApprovals());
        assertEquals("agent_sub1", overview.allPendingApprovals().getFirst().agentId());

        AgentManagerService.ApprovalResolution res = service.resolveApproval("agent_sub1:call_9", true, "");
        assertTrue(res.resolved());
        assertEquals("agent_sub1", res.agentId());
        verify(subagentService).resolveApproval("ses_parent", "agent_sub1", "agent_sub1:call_9", true, "");
    }

    @Test
    void aggregatesQuestionsOldestFirstAndAnswersInPlace() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-04-01T13:00:00Z"));
        Clock clock = new MutableClock(now);
        QuestionBroker questions = new QuestionBroker(clock);
        SessionRepository sessions = new InMemorySessionRepository();
        sessions.create("ses_q1", "架构方案", alphaDir.toString(), now.get());
        sessions.create("ses_q2", "样式选择", betaDir.toString(), now.get());

        AgentManagerService service = createService(sessions, new InMemoryProjectRepository(), new RunRegistry(),
            new InMemoryApprovalBroker(Duration.ofMinutes(5), clock), questions);

        CompletableFuture<String> q1 = questions.register("q_old", "ses_q1", "数据库选型？", List.of("SQLite", "Postgres"),
            Duration.ofMinutes(5), new QuestionBroker.Options(0, List.of("轻量零部署"), false, "步骤 1/2"));
        now.set(now.get().plusSeconds(20));
        CompletableFuture<String> q2 = questions.register("q_new", "ses_q2", "主题风格？", List.of("亮色", "暗色"),
            Duration.ofMinutes(5), new QuestionBroker.Options(1, List.of(), false, "步骤 2/2"));

        AgentManagerService.Overview overview = service.overview();
        assertEquals(2, overview.summary().pendingQuestions());
        assertEquals(List.of("q_old", "q_new"),
            overview.allPendingQuestions().stream().map(AgentManagerService.PendingQuestionItem::callId).toList());
        assertEquals(0, overview.allPendingQuestions().get(0).recommendedIndex());
        assertEquals("步骤 1/2", overview.allPendingQuestions().get(0).stepHint());

        AgentManagerService.QuestionAnswerResult answered = service.answerQuestion("q_old", "SQLite");
        assertTrue(answered.resolved());
        assertEquals("SQLite", q1.join());
        assertEquals(1, service.overview().summary().pendingQuestions());
        assertFalse(q2.isDone());
        assertFalse(service.answerQuestion("q_missing", "x").resolved());
    }

    @Test
    void aggregatesUpToThreeLatestArtifactsPerSession() {
        Instant base = Instant.parse("2026-04-01T14:00:00Z");
        SessionRepository sessions = new InMemorySessionRepository();
        sessions.create("ses_art", "交付审阅", alphaDir.toString(), base);

        WorkProductService products = mock(WorkProductService.class);
        ValidationSnapshot verified =
            new ValidationSnapshot(ValidationSnapshot.VERIFIED, "", ValidationReason.OK, "h1", "e1", base);
        ValidationSnapshot stale = new ValidationSnapshot(ValidationSnapshot.STALE, "文件已变",
            ValidationReason.STALE_CANDIDATE, "h2", "e2", base);
        ValidationSnapshot unverified = ValidationSnapshot.unverified("无证据", ValidationReason.NO_EVIDENCE);
        when(products.list("ses_art")).thenReturn(List.of(
            sampleProduct("art_1", "ses_art", "实施计划", WorkProductService.ARTIFACT_IMPLEMENTATION_PLAN, verified,
                base.plusSeconds(40)),
            sampleProduct("art_2", "ses_art", "走查报告", WorkProductService.ARTIFACT_WALKTHROUGH, stale,
                base.plusSeconds(30)),
            sampleProduct("art_3", "ses_art", "任务清单", WorkProductService.ARTIFACT_TASK_LIST, unverified,
                base.plusSeconds(20)),
            sampleProduct("art_4", "ses_art", "旧产物", WorkProductService.ARTIFACT_GENERAL, verified,
                base.plusSeconds(10))));

        AgentManagerService service = createService(sessions, new InMemoryProjectRepository(), new RunRegistry(),
            new InMemoryApprovalBroker(Duration.ofMinutes(5)), new QuestionBroker());
        service.setWorkProducts(products);

        AgentManagerService.Overview overview = service.overview();
        assertEquals(3, overview.summary().recentArtifacts());
        var sessionView = findSession(overview, "ses_art");
        assertEquals(3, sessionView.recentArtifacts().size());
        assertEquals(List.of("art_1", "art_2", "art_3"),
            sessionView.recentArtifacts().stream().map(AgentManagerService.ArtifactPreview::id).toList());
        assertEquals("implementation_plan", sessionView.recentArtifacts().get(0).kind());
        assertEquals("verified", sessionView.recentArtifacts().get(0).status());
        assertEquals("stale", sessionView.recentArtifacts().get(1).status());
        assertEquals("unverified", sessionView.recentArtifacts().get(2).status());
    }

    @Test
    void cancelsRunViaRunStarterOrFallsBackToRunRegistry() {
        Instant now = Instant.parse("2026-04-01T15:00:00Z");
        SessionRepository sessions = new InMemorySessionRepository();
        sessions.create("ses_run", "后台构建", alphaDir.toString(), now);
        RunRegistry runs = new RunRegistry();
        runs.claim("run_1", "ses_run", alphaDir, false);

        AgentManagerService service = createService(sessions, new InMemoryProjectRepository(), runs,
            new InMemoryApprovalBroker(Duration.ofMinutes(5)), new QuestionBroker());
        RunStarter starter = mock(RunStarter.class);
        when(starter.cancel("run_1")).thenReturn(true);
        service.setRunStarter(starter);

        AgentManagerService.CancelRunResult res = service.cancelRun("ses_run");
        assertTrue(res.cancelled());
        assertEquals("run_1", res.runId());
        verify(starter).cancel("run_1");

        // 无 RunStarter 时直接从 RunRegistry 注销
        service.setRunStarter(null);
        AgentManagerService.CancelRunResult fallback = service.cancelRun("ses_run");
        assertTrue(fallback.cancelled());
        assertTrue(runs.activeRun("ses_run").isEmpty());
        assertFalse(service.cancelRun("ses_run").cancelled());
    }

    @Test
    void controllerServesOverviewSseAndInPlaceActions() {
        Instant now = Instant.parse("2026-04-01T16:00:00Z");
        SessionRepository sessions = new InMemorySessionRepository();
        sessions.create("ses_http", "总览接口测试", alphaDir.toString(), now);
        InMemoryApprovalBroker approvals = new InMemoryApprovalBroker(Duration.ofMinutes(5));
        QuestionBroker questions = new QuestionBroker();
        CompletableFuture<Boolean> approvalFuture =
            approvals.register("ses_http", "c_1", "write_file", "README.md", Map.of());
        CompletableFuture<String> questionFuture =
            questions.register("q_1", "ses_http", "继续？", List.of("继续", "暂停"), Duration.ofMinutes(5));

        AgentManagerService service =
            createService(sessions, new InMemoryProjectRepository(), new RunRegistry(), approvals, questions);
        AgentManagerController controller = new AgentManagerController(service, JsonMapper.builder().build());
        try {
            assertEquals(1, controller.overview().summary().pendingApprovals());
            MockHttpServletResponse response = new MockHttpServletResponse();
            SseEmitter emitter = controller.events(response);
            assertEquals("no-store", response.getHeader("Cache-Control"));
            assertEquals("no", response.getHeader("X-Accel-Buffering"));
            assertTrue(emitter.getTimeout() != null && emitter.getTimeout() > 0L);

            assertTrue(controller.resolveApproval("c_1", new AgentManagerController.ApprovalRequest(true, "", false))
                .resolved());
            assertTrue(approvalFuture.join());
            assertTrue(
                controller.answerQuestion("q_1", new AgentManagerController.QuestionRequest("继续", null)).resolved());
            assertEquals("继续", questionFuture.join());
            assertThrows(ResponseStatusException.class, () -> controller.resolveApproval("c_missing",
                new AgentManagerController.ApprovalRequest(true, "", false)));
        } finally {
            controller.shutdown();
        }
    }

    @Test
    void constructorsRejectNullRequiredDependenciesWithIllegalArgument() {
        SessionRepository sessions = new InMemorySessionRepository();
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        RunRegistry runs = new RunRegistry();
        InMemoryApprovalBroker approvals = new InMemoryApprovalBroker(Duration.ofMinutes(5));
        QuestionBroker questions = new QuestionBroker();

        assertThrows(IllegalArgumentException.class,
            () -> new AgentManagerService(null, projects, runs, approvals, questions));
        assertThrows(IllegalArgumentException.class,
            () -> new AgentManagerService(sessions, null, runs, approvals, questions));
        assertThrows(IllegalArgumentException.class,
            () -> new AgentManagerController(null, JsonMapper.builder().build()));
        assertThrows(IllegalArgumentException.class, () -> new SubagentController(null, mock(SubagentService.class)));
        assertThrows(IllegalArgumentException.class, () -> new SubagentCheckouts(null));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceOverviewController(null));
    }

    private AgentManagerService createService(SessionRepository sessions, InMemoryProjectRepository projects,
        RunRegistry runs, InMemoryApprovalBroker approvals, QuestionBroker questions) {
        activeService = new AgentManagerService(sessions, projects, runs, approvals, questions);
        return activeService;
    }

    private static AgentManagerService.ManagedSessionView findSession(AgentManagerService.Overview overview,
        String sessionId) {
        return overview.workspaces().stream().flatMap(w -> w.sessions().stream())
            .filter(s -> sessionId.equals(s.sessionId())).findFirst().orElseThrow();
    }

    private static Product sampleProduct(String id, String sessionId, String title, String kind,
        ValidationSnapshot verification, Instant createdAt) {
        return new Product(id, sessionId, "run_1", title, "summary", "doc.md", "", "text/markdown", 120L, "sha",
            List.of(), createdAt, verification, kind);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(AtomicReference<Instant> current) {
            this.current = current;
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
            return current.get();
        }
    }
}
