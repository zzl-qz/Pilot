package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class SubagentApprovalAndConsoleTest {
    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private SubagentService newSubagentService(Path workspace, SessionService sessions,
        InMemoryConversationRepository conversations, String dbName) {
        SqliteStore sqlite = new SqliteStore(tempDir.resolve(dbName));
        JdbcSubagentStore store = new JdbcSubagentStore(sqlite, mapper);
        AgentProperties agentProps =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 2, 60_000, false);
        WorkspaceToolFactory factory = new WorkspaceToolFactory(agentProps, new WebSearchProperties(false, "", "", ""),
            SnapshotSink.none(), mapper);
        return new SubagentService(sessions, conversations, store, factory, (GitWorktrees)null);
    }

    @Test
    void parentCancellationDuringWorktreeFinalizationDiscardsLateSuccess() throws Exception {
        var fixture = mergeFixture();
        var service =
            newSubagentService(fixture.base(), fixture.sessions(), new InMemoryConversationRepository(), "late.db");
        service.setWorktrees(fixture.worktrees());
        Mockito.when(fixture.worktrees().isGitRepository(fixture.base())).thenReturn(true);
        Mockito.when(fixture.worktrees().create(fixture.base(), "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED))
            .thenReturn(new GitWorktrees.Created("wt", fixture.copy().toString(), fixture.base().toString(), "main",
                "base", "pilot/wt", false));
        AtomicBoolean cancelled = new AtomicBoolean();
        List<SessionEvent> events = new ArrayList<>();
        Mockito.when(fixture.worktrees().preview(fixture.copy())).thenAnswer(invocation -> {
            cancelled.set(true);
            return fixture.preview("late", "src/App.java");
        });
        var ctx = new SubagentService.RunContext(fixture.parentId(), "run", fixture.base().toString(), List.of(), false,
            (messages, tools) -> new ModelResponse("全部完成", List.of()), null, null, null, new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(6, 0, 3, "sys"), List::of, events::add, cancelled::get, null, null, null);
        var result = service.spawn(ctx,
            new SubagentService.SpawnRequest("编辑文件", "", "late", "write", "worktree", false, "none", "", ""));
        assertTrue(cancelled.get(), result.text());
        var finished = events.stream().filter(SubagentFinished.class::isInstance).map(SubagentFinished.class::cast)
            .findFirst().orElseThrow();
        assertFalse(finished.ok(), result.text());
        assertEquals("stopped", service.list(fixture.parentId()).getFirst().status());
        assertTrue(result.checks().isEmpty());
        fixture.verifyNoHandoff();
    }

    @Test
    void repeatedWaitKeepsHistoryButOnlyForwardsChecksFromSuccessfulChildrenOfThisRun() {
        var store = new JdbcSubagentStore((SqliteStore)null, mapper);
        var service =
            new SubagentService(null, null, store, Mockito.mock(WorkspaceToolFactory.class), (GitWorktrees)null);
        var ctx = new SubagentService.RunContext("parent", "current", tempDir.toString(), List.of(), false, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null);
        var ids = List.of("stopped", "partial", "failed", "running", "old", "done");
        for (String id : ids) {
            String run = "old".equals(id) ? "previous" : "current";
            String status = "old".equals(id) ? "done" : id;
            store.save(new JdbcSubagentStore.SubagentRecord(id, "parent", "", run, "", "verifier", "read", "none",
                tempDir.toString(), "", "", "复测", status, "done".equals(status) ? "COMPLETED" : "CANCELLED",
                "已有记录 " + id, "stopped".equals(id) ? List.of("App.java") : List.of(),
                List.of("mvn test -Dtest=" + id + " → exit 0"), true, "", "", ""));
        }
        for (int read = 0; read < 2; read++) {
            var result = service.waitAgents(ctx, ids, 1, false);
            assertEquals(List.of("mvn test -Dtest=done → exit 0"), result.checks());
            assertEquals(List.of("App.java"), result.changedPaths());
            for (String id : ids) {
                assertTrue(result.text().contains("已有记录 " + id));
                assertEquals(1, store.find(id).orElseThrow().checks().size());
            }
        }
    }

    @Test
    void mergeUsesReviewedRevisionAndNeverForwardsWorktreeChecks() throws Exception {
        var fixture = mergeFixture();
        var ctx = fixture.context(() -> false);
        var tool = new MergeAgentWorktreeTool(fixture.service(), ctx);
        var waited = fixture.service().waitAgents(ctx, List.of("agent"), 1, false);
        assertTrue(waited.text().contains("preview_revision: candidate"), waited.text());
        assertTrue(waited.text().contains("base_commit: base"), waited.text());
        assertTrue(waited.checks().isEmpty());
        var result = tool.executeResult(Map.of("agent_id", "agent"));
        assertEquals(List.of("src/App.java"), result.changedPaths(), result.text());
        assertTrue(result.checks().isEmpty());
        Mockito.verify(fixture.worktrees()).handoff(fixture.copy(),
            new GitWorktrees.HandoffOptions("candidate", "run", true, false, true, true));
    }

    @Test
    void changedPreviewCannotBeForcedFromToolOrConsole() throws Exception {
        var fixture = mergeFixture();
        var ctx = fixture.context(() -> false);
        fixture.service().waitAgents(ctx, List.of("agent"), 1, false);
        Mockito.when(fixture.worktrees().preview(fixture.copy())).thenReturn(fixture.preview("later", "src/App.java"));
        var tool = new MergeAgentWorktreeTool(fixture.service(), ctx);
        var result = tool.executeResult(Map.of("agent_id", "agent", "allow_conflicts", true));
        assertTrue(result.text().startsWith("ERROR:") && result.text().contains("重新预览"), result.text());
        assertTrue(result.changedPaths().isEmpty());
        MockMvc mvc =
            MockMvcBuilders.standaloneSetup(new SubagentController(fixture.sessions(), fixture.service())).build();
        mvc.perform(
            post("/api/sessions/{id}/subagents/agent/merge", fixture.parentId()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"allowConflicts\":true,\"expectedRevision\":\"candidate\"}"))
            .andExpect(status().isConflict());
        fixture.verifyNoHandoff();

        var refreshed = fixture.service().waitAgents(ctx, List.of("agent"), 1, false);
        assertTrue(refreshed.text().contains("preview_revision: later"), refreshed.text());
        var oldReview = tool.executeResult(Map.of("agent_id", "agent", "expected_revision", "candidate"));
        assertTrue(oldReview.text().contains("重新预览"), oldReview.text());
        fixture.verifyNoHandoff();
        var retried = tool.executeResult(Map.of("agent_id", "agent", "expected_revision", "later"));
        assertEquals(List.of("src/App.java"), retried.changedPaths());
    }

    @Test
    void mergeRejectsUnexpectedPathsAndNeverFallsBackToRecordedFiles() throws Exception {
        var fixture = mergeFixture();
        Mockito.when(fixture.worktrees().preview(fixture.copy()))
            .thenReturn(fixture.preview("changed", "src/App.java", "outside.txt"))
            .thenThrow(new IllegalStateException("无法生成预览"));
        var outside = assertThrows(IllegalStateException.class,
            () -> fixture.service().mergeWorktree(fixture.parentId(), "agent", true, true));
        assertTrue(outside.getMessage().contains("outside.txt"), outside.getMessage());
        assertThrows(IllegalStateException.class,
            () -> fixture.service().mergeWorktree(fixture.parentId(), "agent", true, true));
        fixture.verifyNoHandoff();
    }

    @Test
    void mergeRefusesCancelledParentOrMovedWorkspace() throws Exception {
        var fixture = mergeFixture();
        var tool = new MergeAgentWorktreeTool(fixture.service(), fixture.context(() -> true));
        var cancelled = tool.executeResult(Map.of("agent_id", "agent"));
        assertTrue(cancelled.text().startsWith("ERROR:") && cancelled.text().contains("取消"), cancelled.text());
        fixture.sessions().moveToWorkspace(fixture.parentId(),
            Files.createDirectory(tempDir.resolve("other")).toString());
        assertThrows(IllegalStateException.class,
            () -> fixture.service().mergeWorktree(fixture.parentId(), "agent", false, true));
        fixture.verifyNoHandoff();
    }

    private MergeFixture mergeFixture() throws Exception {
        Path base = Files.createDirectory(tempDir.resolve("base"));
        Path copy = Files.createDirectory(tempDir.resolve("copy"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        String id = sessions.createSession("合入测试", base.toString()).id();
        var store = new JdbcSubagentStore((SqliteStore)null, mapper);
        store.save(new JdbcSubagentStore.SubagentRecord("agent", id, "", "run", "", "", "write", "worktree",
            copy.toString(), copy.toString(), "pilot/wt_test", "编辑文件", "done", "COMPLETED", "完成", List.of("stale.txt"),
            List.of("worktree test passed"), false, "", "", "", List.of("src/**")));
        GitWorktrees worktrees = Mockito.mock(GitWorktrees.class);
        var service = new SubagentService(sessions, null, store, Mockito.mock(WorkspaceToolFactory.class), worktrees);
        var fixture = new MergeFixture(base, copy, sessions, id, worktrees, service);
        Mockito.when(worktrees.preview(copy)).thenReturn(fixture.preview("candidate", "src/App.java"));
        Mockito.when(worktrees.handoff(Mockito.eq(copy), Mockito.any(GitWorktrees.HandoffOptions.class)))
            .thenReturn(new GitWorktrees.Handoff(base.toString(), 1, "合入成功", true, List.of(), "pilot/wt_test", true));
        return fixture;
    }

    private record MergeFixture(Path base, Path copy, SessionService sessions, String parentId, GitWorktrees worktrees,
        SubagentService service) {
        private GitWorktrees.Preview preview(String revision, String... names) {
            return new GitWorktrees.Preview(base.toString(), copy.toString(), "base", List.of(names), "diff", false,
                revision, "");
        }

        private SubagentService.RunContext context(BooleanSupplier cancelled) {
            return new SubagentService.RunContext(parentId, "run", base.toString(), List.of(), false, null, null, null,
                null, null, null, null, null, null, null, cancelled, null, null, null);
        }

        private void verifyNoHandoff() {
            Mockito.verify(worktrees, Mockito.never()).handoff(Mockito.any(),
                Mockito.any(GitWorktrees.HandoffOptions.class));
        }
    }

    @Test
    void forwardChildEventPopulatesAgentIdSafetyTierAndReversibilityNote() {
        List<SessionEvent> forwarded = new ArrayList<>();
        ApprovalRequired rawWrite =
            new ApprovalRequired("c1", ToolNames.CREATE_FILE, "create a.txt", Map.of("path", "a.txt"));
        SubagentSupport.forwardChildEvent(forwarded::add, rawWrite, "agent_11223344", null, true);

        ApprovalRequired first = (ApprovalRequired)forwarded.getFirst();
        assertEquals("agent_11223344:c1", first.callId());
        assertEquals("agent_11223344", first.agentId());
        assertEquals(PermissionTier.IN_SANDBOX.name(), first.safetyTier());
        assertEquals(PermissionTier.IN_SANDBOX.reversibilityNote(), first.reversibilityNote());

        ApprovalRequired rawDangerous = new ApprovalRequired("c2", ToolNames.RUN_COMMAND, "rm -rf /tmp/demo",
            Map.of("command", "rm -rf /tmp/demo"));
        SubagentSupport.forwardChildEvent(forwarded::add, rawDangerous, "agent_11223344", null, true);

        ApprovalRequired second = (ApprovalRequired)forwarded.get(1);
        assertEquals("agent_11223344:c2", second.callId());
        assertEquals("agent_11223344", second.agentId());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.name(), second.safetyTier());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.reversibilityNote(), second.reversibilityNote());

        ApprovalRequired explicit = new ApprovalRequired("c3", ToolNames.WEB_FETCH, "fetch docs",
            Map.of("url", "https://example.com"), null, "OUT_OF_SANDBOX_REVERSIBLE", "自定义可逆性说明");
        SubagentSupport.forwardChildEvent(forwarded::add, explicit, "agent_11223344", null, true);

        ApprovalRequired third = (ApprovalRequired)forwarded.get(2);
        assertEquals("agent_11223344", third.agentId());
        assertEquals("OUT_OF_SANDBOX_REVERSIBLE", third.safetyTier());
        assertEquals("自定义可逆性说明", third.reversibilityNote());
    }

    @Test
    void backgroundApprovalSuspendsExposesPendingSummaryApprovesInPlaceAndReturnsFullTranscript() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-approve"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService subagents = newSubagentService(workspace, sessions, conversations, "approve.db");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new SubagentController(sessions, subagents)).build();

        String sessionId = sessions.createSession("审批操控台会话", workspace.toString()).id();
        InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(30));
        CountDownLatch approvalArrived = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<ApprovalRequired> captured = new AtomicReference<>();
        String longConclusion = "完整结论正文：".concat("详细诊断与验证记录。".repeat(90));
        AtomicInteger step = new AtomicInteger();

        ModelClient model = (messages, defs) -> {
            if (step.incrementAndGet() == 1) {
                return new ModelResponse("准备写入配置文件", List.of(new ToolCall("call_write_1", ToolNames.CREATE_FILE,
                    Map.of("path", "config.txt", "content", "v1"))));
            }
            return new ModelResponse(longConclusion, List.of());
        };

        SubagentService.RunContext ctx = buildAskContext(sessionId, "run_approve", workspace, model, broker, event -> {
            if (event instanceof ApprovalRequired req) {
                captured.set(req);
                approvalArrived.countDown();
            }
        }, finished::countDown);

        subagents.spawn(ctx, new SubagentService.SpawnRequest("后台生成 config.txt", "", "config-worker", "write", "none",
            true, "none", "", ""));
        assertTrue(approvalArrived.await(10, TimeUnit.SECONDS), "后台子代理应触发 ApprovalRequired");

        ApprovalRequired req = captured.get();
        assertNotNull(req);
        String agentId = req.agentId();
        assertNotNull(agentId);

        mvc.perform(get("/api/sessions/{id}/subagents", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].agentId").value(agentId))
            .andExpect(jsonPath("$[0].pendingApprovalCount").value(1))
            .andExpect(jsonPath("$[0].pendingApprovals[0].callId").value(req.callId()))
            .andExpect(jsonPath("$[0].pendingApprovals[0].toolName").value(ToolNames.CREATE_FILE))
            .andExpect(jsonPath("$[0].pendingApprovals[0].safetyTier").value(PermissionTier.IN_SANDBOX.name()))
            .andExpect(jsonPath("$[0].pendingApprovals[0].reversibilityNote").isNotEmpty())
            .andExpect(jsonPath("$[0].pendingApprovals[0].requestedAt").isNotEmpty())
            .andExpect(jsonPath("$[0].currentStep").value(Matchers.containsString("等待审批")));

        mvc.perform(get("/api/sessions/{id}/subagents/{agentId}", sessionId, agentId).param("full", "true"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.pendingApprovalCount").value(1))
            .andExpect(jsonPath("$.pendingApprovals[0].callId").value(req.callId()))
            .andExpect(jsonPath("$.currentStep").value(Matchers.containsString("等待审批")));

        // 缺少 approved 字段返回 400
        mvc.perform(post("/api/sessions/{id}/subagents/{agentId}/approvals/{callId}", sessionId, agentId, req.callId())
            .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isBadRequest());

        // 就地批准后唤醒后台子代理继续执行
        mvc.perform(post("/api/sessions/{id}/subagents/{agentId}/approvals/{callId}", sessionId, agentId, req.callId())
            .contentType(MediaType.APPLICATION_JSON).content("{\"approved\":true}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.agentId").value(agentId)).andExpect(jsonPath("$.callId").value(req.callId()))
            .andExpect(jsonPath("$.approved").value(true)).andExpect(jsonPath("$.resolved").value(true))
            .andExpect(jsonPath("$.agent.pendingApprovalCount").value(0));

        assertTrue(finished.await(10, TimeUnit.SECONDS), "批准后后台子代理必须完成执行");
        assertEquals("v1", Files.readString(workspace.resolve("config.txt")));
        assertTrue(broker.pending().isEmpty());

        // 完整无截断对话流：保留 > 600 字全文与工具调用记录
        mvc.perform(get("/api/sessions/{id}/subagents/{agentId}", sessionId, agentId).param("full", "true"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.pendingApprovalCount").value(0))
            .andExpect(jsonPath("$.messages[?(@.role=='assistant')].toolCalls[0].name",
                Matchers.hasItem(ToolNames.CREATE_FILE)))
            .andExpect(jsonPath("$.messages[?(@.role=='assistant')].content", Matchers.hasItem(longConclusion)));
    }

    @Test
    void inPlaceRejectWithReasonDeniesToolAndClearsPendingState() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-reject"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService subagents = newSubagentService(workspace, sessions, conversations, "reject.db");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new SubagentController(sessions, subagents)).build();

        String sessionId = sessions.createSession("拒绝测试会话", workspace.toString()).id();
        InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(30));
        CountDownLatch rejectArrived = new CountDownLatch(1);
        CountDownLatch rejectFinished = new CountDownLatch(1);
        AtomicReference<ApprovalRequired> rejectReq = new AtomicReference<>();
        List<ApprovalResolved> resolvedEvents = new CopyOnWriteArrayList<>();
        AtomicInteger rejectStep = new AtomicInteger();

        ModelClient rejectModel = (messages, defs) -> {
            if (rejectStep.incrementAndGet() == 1) {
                return new ModelResponse("尝试写入", List.of(
                    new ToolCall("c_rej", ToolNames.CREATE_FILE, Map.of("path", "denied.txt", "content", "blocked"))));
            }
            return new ModelResponse("收到拒绝，已放弃写入。", List.of());
        };
        SubagentService.RunContext rejectCtx =
            buildAskContext(sessionId, "run_reject", workspace, rejectModel, broker, event -> {
                if (event instanceof ApprovalRequired req) {
                    rejectReq.set(req);
                    rejectArrived.countDown();
                } else if (event instanceof ApprovalResolved res) {
                    resolvedEvents.add(res);
                }
            }, rejectFinished::countDown);

        subagents.spawn(rejectCtx, new SubagentService.SpawnRequest("后台尝试创建 denied.txt", "", "reject-worker", "write",
            "none", true, "none", "", ""));
        assertTrue(rejectArrived.await(10, TimeUnit.SECONDS));

        ApprovalRequired pendingReject = rejectReq.get();
        mvc.perform(post("/api/sessions/{id}/subagents/{agentId}/approvals/{callId}", sessionId,
            pendingReject.agentId(), pendingReject.callId()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"approved\":false,\"reason\":\"禁止写入敏感文件\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.approved").value(false)).andExpect(jsonPath("$.resolved").value(true))
            .andExpect(jsonPath("$.agent.pendingApprovalCount").value(0));

        // 重复审批已处理的 callId 返回 404
        mvc.perform(
            post("/api/sessions/{id}/subagents/{agentId}/approvals/{callId}", sessionId, pendingReject.agentId(),
                pendingReject.callId()).contentType(MediaType.APPLICATION_JSON).content("{\"approved\":true}"))
            .andExpect(status().isNotFound());

        assertTrue(rejectFinished.await(10, TimeUnit.SECONDS));
        assertFalse(Files.exists(workspace.resolve("denied.txt")));
        assertTrue(resolvedEvents.stream()
            .anyMatch(res -> res.decision() == ApprovalDecision.DENIED && "禁止写入敏感文件".equals(res.reason())));
    }

    @Test
    void cancelWhileAwaitingApprovalUnblocksImmediatelyAndClearsBroker() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-cancel"));
        SessionService sessions = new SessionService(Clock.systemUTC());
        InMemoryConversationRepository conversations = new InMemoryConversationRepository();
        SubagentService subagents = newSubagentService(workspace, sessions, conversations, "cancel.db");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new SubagentController(sessions, subagents)).build();

        String sessionId = sessions.createSession("中止测试会话", workspace.toString()).id();
        InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(30));
        CountDownLatch cancelArrived = new CountDownLatch(1);
        AtomicReference<ApprovalRequired> cancelReq = new AtomicReference<>();
        AtomicInteger cancelStep = new AtomicInteger();

        ModelClient cancelModel = (messages, defs) -> {
            if (cancelStep.incrementAndGet() == 1) {
                return new ModelResponse("等待审批中", List.of(
                    new ToolCall("c_can", ToolNames.CREATE_FILE, Map.of("path", "cancelled.txt", "content", "never"))));
            }
            return new ModelResponse("不会执行到这里", List.of());
        };
        SubagentService.RunContext cancelCtx =
            buildAskContext(sessionId, "run_cancel", workspace, cancelModel, broker, event -> {
                if (event instanceof ApprovalRequired req) {
                    cancelReq.set(req);
                    cancelArrived.countDown();
                }
            }, () -> {
            });

        subagents.spawn(cancelCtx, new SubagentService.SpawnRequest("后台尝试创建 cancelled.txt", "", "cancel-worker",
            "write", "none", true, "none", "", ""));
        assertTrue(cancelArrived.await(10, TimeUnit.SECONDS));

        String cancelAgentId = cancelReq.get().agentId();
        assertEquals(1, broker.pending().size());

        mvc.perform(post("/api/sessions/{id}/subagents/{agentId}/cancel", sessionId, cancelAgentId))
            .andExpect(status().isOk()).andExpect(jsonPath("$.agent.status").value("stopped"))
            .andExpect(jsonPath("$.agent.pendingApprovalCount").value(0));

        assertTrue(broker.pending().isEmpty(), "中止子代理后必须同步清理 ApprovalBroker 中的挂起项");
        assertFalse(Files.exists(workspace.resolve("cancelled.txt")));
    }

    private SubagentService.RunContext buildAskContext(String sessionId, String runId, Path workspace,
        ModelClient model, ApprovalBroker broker, Consumer<SessionEvent> events, Runnable onNotify) {
        return new SubagentService.RunContext(sessionId, runId, workspace.toString(), List.of(), false, model, Map.of(),
            () -> "", name -> null, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.ASK), broker,
            new AgentLoop.Config(6, 0, 3, "sys"), List::of, events, () -> false, SpawnAgentTool.UsageSink.none(),
            AgentProfileCatalog.EMPTY, SpawnAgentTool.Budget.DEFAULT, null,
            SubagentService.Nesting.root(ignored -> onNotify.run()));
    }
}
