package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.exec.ExecutionBackend;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.exec.ExecutionIsolation;
import com.pilot.core.exec.ExecutionRequest;
import com.pilot.core.exec.ExecutionResult;
import com.pilot.core.exec.ExecutionSettings;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 验证 {@link SubagentService} 对 {@link Hooks.Event#SUBAGENT_START} 与 {@link Hooks.Event#SUBAGENT_STOP}
 * 生命周期钩子的完整接通：正常启动/恢复、payload 完整度、退出码 2 否决与资源回滚、失败/取消单次触发与异常隔离。
 */
class SubagentHooksIntegrationTest {
    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private SubagentService newService(Path workspace, Path userHome, SessionService sessions, String dbName,
        HookTrustStore trustStore, Function<ExecutionRequest, ExecutionResult> handler) {
        SqliteStore sqlite = new SqliteStore(tempDir.resolve(dbName));
        AgentProperties agentProps =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 2, 60_000, false);
        WorkspaceToolFactory factory = new WorkspaceToolFactory(agentProps, new WebSearchProperties(false, "", "", ""),
            SnapshotSink.none(), mapper);
        SubagentService service = new SubagentService(sessions, new InMemoryConversationRepository(),
            new JdbcSubagentStore(sqlite, mapper), factory, (GitWorktrees)null);
        service.setHookTrustStore(trustStore);
        service.hooksLoader = ws -> Hooks.load(ws, userHome);
        service.hookExecutionOverride = new ExecutionBackends.Selection(stubBackend(handler),
            ExecutionIsolation.CONTAINER, false, "", ExecutionSettings.local());
        return service;
    }

    private static ExecutionBackend stubBackend(Function<ExecutionRequest, ExecutionResult> handler) {
        return new ExecutionBackend() {
            @Override
            public String id() {
                return "stub";
            }

            @Override
            public ExecutionIsolation isolation() {
                return ExecutionIsolation.CONTAINER;
            }

            @Override
            public boolean available() {
                return true;
            }

            @Override
            public String unavailableReason() {
                return "";
            }

            @Override
            public ExecutionResult run(ExecutionRequest request) {
                return handler.apply(request);
            }

            @Override
            public List<String> describe(ExecutionRequest request) {
                return List.of();
            }
        };
    }

    private static ExecutionResult okResult(String stdout) {
        return new ExecutionResult(0, stdout, false, false, "stub", ExecutionIsolation.CONTAINER, "");
    }

    private static SubagentService.RunContext runContext(String sessionId, String runId, Path workspace,
        ModelClient model, List<SessionEvent> events, SpawnAgentTool.Budget budget, AgentLoop parentLoop) {
        return new SubagentService.RunContext(sessionId, runId, workspace.toString(), List.of(), false, model, Map.of(),
            () -> "", name -> null, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, summary, args) -> CompletableFuture.completedFuture(true), new AgentLoop.Config(6, 0, 3, "sys"),
            List::of, events::add, () -> false, SpawnAgentTool.UsageSink.none(), AgentProfileCatalog.EMPTY, budget,
            null, SubagentService.Nesting.ROOT, null, () -> parentLoop);
    }

    private HookTrustStore writeAndTrustWorkspaceHooks(Path workspace, Path userHome, String json) throws IOException {
        Path settings = workspace.resolve(".pilot/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, json);
        Hooks loaded = Hooks.load(workspace, userHome);
        HookTrustStore trustStore = new HookTrustStore(userHome.resolve("hook-trust.json"));
        for (Hooks.Command cmd : loaded.commands()) {
            trustStore.trust(workspace, cmd.fingerprint());
        }
        return trustStore;
    }

    @Test
    void subagentStartAndStopFireWithFullPayloadAdditionalContextAndResume() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-normal"));
        Path userHome = Files.createDirectories(tempDir.resolve("home-normal"));
        HookTrustStore trustStore = writeAndTrustWorkspaceHooks(workspace, userHome, """
            {
              "hooks": {
                "SubagentStart": [{"matcher": "*", "command": "on-subagent-start"}],
                "SubagentStop": [{"matcher": "*", "command": "on-subagent-stop"}]
              }
            }
            """);

        List<ExecutionRequest> captured = new CopyOnWriteArrayList<>();
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newService(workspace, userHome, sessions, "normal.db", trustStore, req -> {
            captured.add(req);
            if ("SubagentStart".equals(req.env().get("PILOT_HOOK_EVENT"))) {
                return okResult("{\"additionalContext\":\"遵守只读审阅规范\"}");
            }
            return okResult("stopped");
        });
        String parentSessionId = sessions.createSession("钩子主会话", workspace.toString()).id();
        List<SessionEvent> events = new CopyOnWriteArrayList<>();
        AtomicReference<String> receivedPrompt = new AtomicReference<>();
        ModelClient model = (messages, defs) -> {
            receivedPrompt.set(
                messages.stream().filter(m -> "user".equals(m.role())).map(Message::content).reduce("", (a, b) -> b));
            return new ModelResponse("子代理已完成核查", List.of());
        };
        SubagentService.RunContext ctx =
            runContext(parentSessionId, "run_hooks_1", workspace, model, events, SpawnAgentTool.Budget.DEFAULT, null);

        ToolResult result = service.spawn(ctx,
            new SubagentService.SpawnRequest("核查模块依赖关系", "", "dep-checker", "read", "none", false, "none", "", ""));

        assertTrue(result.text().contains("子代理已完成核查"), result.text());
        assertTrue(receivedPrompt.get().contains("[SubagentStart]\n遵守只读审阅规范"),
            "SubagentStart 返回的 additionalContext 应注入子代理提示词：" + receivedPrompt.get());
        assertEquals(2, captured.size(), "一次完整执行应精确触发 1 次 SubagentStart 与 1 次 SubagentStop");

        ExecutionRequest startReq = captured.get(0);
        ExecutionRequest stopReq = captured.get(1);
        assertEquals("SubagentStart", startReq.env().get("PILOT_HOOK_EVENT"));
        assertEquals(parentSessionId, startReq.env().get("PILOT_SESSION_ID"));
        assertEquals("run_hooks_1", startReq.env().get("PILOT_RUN_ID"));
        assertNotNull(startReq.env().get("PILOT_SUBAGENT_ID"));

        JsonNode startJson = mapper.readTree(startReq.stdin());
        assertEquals("SubagentStart", startJson.path("hook_event_name").asString());
        assertEquals(parentSessionId, startJson.path("session_id").asString());
        assertEquals("run_hooks_1", startJson.path("run_id").asString());
        assertEquals("dep-checker", startJson.path("agent_name").asString());
        assertEquals("read", startJson.path("agent_type").asString());
        assertEquals(1, startJson.path("depth").asInt());
        assertFalse(startJson.path("resuming").asBoolean());
        assertTrue(startJson.path("task").asString().contains("核查模块依赖关系"));
        String agentId = startJson.path("agent_id").asString();
        assertTrue(agentId.startsWith("agent_"));

        JsonNode stopJson = mapper.readTree(stopReq.stdin());
        assertEquals("SubagentStop", stopJson.path("hook_event_name").asString());
        assertEquals(agentId, stopJson.path("agent_id").asString());
        assertEquals("done", stopJson.path("status").asString());
        assertEquals("COMPLETED", stopJson.path("stop_reason").asString());
        assertTrue(stopJson.path("duration_ms").asLong(-1) >= 0L);

        // 通过 sendMessage 恢复执行时，应再次触发 SubagentStart（resuming=true）和 SubagentStop
        captured.clear();
        ToolResult resumed = service.sendMessage(ctx, agentId, "补充检查循环依赖", true);
        assertTrue(resumed.text().contains("子代理已完成核查"), resumed.text());
        assertEquals(2, captured.size(), "恢复执行应触发一次 SubagentStart 与一次 SubagentStop");
        JsonNode resumeStart = mapper.readTree(captured.get(0).stdin());
        assertEquals("SubagentStart", resumeStart.path("hook_event_name").asString());
        assertTrue(resumeStart.path("resuming").asBoolean(), "恢复执行时 resuming 必须为 true");
        assertEquals("SubagentStop", mapper.readTree(captured.get(1).stdin()).path("hook_event_name").asString());
    }

    @Test
    void subagentStartVetoByExitCodeTwoBlocksLaunchAndRollsBackQuotaAndState() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-veto"));
        Path userHome = Files.createDirectories(tempDir.resolve("home-veto"));
        HookTrustStore trustStore = writeAndTrustWorkspaceHooks(workspace, userHome, """
            {
              "hooks": {
                "SubagentStart": [{"matcher": "*", "command": "veto-start"}],
                "SubagentStop": [{"matcher": "*", "command": "on-stop"}]
              }
            }
            """);

        AtomicInteger startCalls = new AtomicInteger();
        AtomicInteger stopCalls = new AtomicInteger();
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newService(workspace, userHome, sessions, "veto.db", trustStore, req -> {
            String ev = req.env().get("PILOT_HOOK_EVENT");
            if ("SubagentStart".equals(ev)) {
                if (startCalls.incrementAndGet() == 1) {
                    return new ExecutionResult(Hooks.VETO_EXIT_CODE, "{\"reason\":\"禁止派生该子代理\"}", false, false, "stub",
                        ExecutionIsolation.CONTAINER, "");
                }
                return okResult("{\"decision\":\"allow\"}");
            }
            stopCalls.incrementAndGet();
            return okResult("ok");
        });

        String parentSessionId = sessions.createSession("否决测试", workspace.toString()).id();
        List<SessionEvent> events = new CopyOnWriteArrayList<>();
        AtomicInteger modelCalls = new AtomicInteger();
        ModelClient model = (messages, defs) -> {
            modelCalls.incrementAndGet();
            return new ModelResponse("允许后的正常完成", List.of());
        };
        // 配额设为 1：首次被否决后应回滚配额，第二次放行仍能成功派生
        SubagentService.RunContext ctx = runContext(parentSessionId, "run_veto", workspace, model, events,
            new SpawnAgentTool.Budget(1, 6, 30), null);

        ToolResult blocked = service.spawn(ctx,
            new SubagentService.SpawnRequest("受限任务", "", "blocked-one", "read", "none", false, "none", "", ""));
        assertTrue(blocked.text().startsWith("ERROR: SubagentStart"), blocked.text());
        assertTrue(blocked.text().contains("禁止派生该子代理"), blocked.text());
        assertEquals(0, modelCalls.get(), "SubagentStart 退出码 2 否决后不得调用子代理模型");
        assertEquals(0, stopCalls.get(), "未启动的子代理不得触发 SubagentStop");
        assertTrue(events.stream().noneMatch(SubagentStarted.class::isInstance), "被否决的启动不得发射 SubagentStarted 事件");
        List<SubagentService.SubagentSummary> afterVeto = service.list(parentSessionId);
        assertEquals(1, afterVeto.size());
        assertEquals("stopped", afterVeto.getFirst().status());
        assertEquals("HOOK_BLOCKED", afterVeto.getFirst().stopReason());

        ToolResult allowed = service.spawn(ctx,
            new SubagentService.SpawnRequest("放行任务", "", "allowed-one", "read", "none", false, "none", "", ""));
        assertTrue(allowed.text().contains("允许后的正常完成"), allowed.text());
        assertEquals(1, modelCalls.get(), "否决后配额应回滚，后续放行可正常启动");
        assertEquals(1, stopCalls.get());
    }

    @Test
    void subagentStartNonZeroExitRespectsBlockOnFailureFlag() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-exit1"));
        Path userHome = Files.createDirectories(tempDir.resolve("home-exit1"));
        HookTrustStore trustStore = writeAndTrustWorkspaceHooks(workspace, userHome, """
            {
              "hooks": {
                "SubagentStart": [
                  {"matcher": "soft", "command": "fail-soft"},
                  {"matcher": "strict", "command": "fail-strict", "blockOnFailure": true}
                ]
              }
            }
            """);

        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newService(workspace, userHome, sessions, "exit1.db", trustStore,
            req -> new ExecutionResult(1, "non-zero", false, false, "stub", ExecutionIsolation.CONTAINER, "err"));
        String parentSessionId = sessions.createSession("错误隔离", workspace.toString()).id();
        ModelClient model = (messages, defs) -> new ModelResponse("正常执行完成", List.of());
        SubagentService.RunContext ctx = runContext(parentSessionId, "run_exit1", workspace, model,
            new CopyOnWriteArrayList<>(), SpawnAgentTool.Budget.DEFAULT, null);

        ToolResult soft = service.spawn(ctx,
            new SubagentService.SpawnRequest("软失败放行", "", "soft", "read", "none", false, "none", "", ""));
        assertTrue(soft.text().contains("正常执行完成"), "未设 blockOnFailure 时退出码 1 不应阻断启动：" + soft.text());

        ToolResult strict = service.spawn(ctx,
            new SubagentService.SpawnRequest("严格失败阻断", "", "strict", "read", "none", false, "none", "", ""));
        assertTrue(strict.text().startsWith("ERROR: SubagentStart"),
            "设 blockOnFailure=true 时退出码 1 必须阻断启动：" + strict.text());
    }

    @Test
    void subagentStopFiresExactlyOnceOnFailureCancelAndCloseAndIsolatesHookErrors() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-stop"));
        Path userHome = Files.createDirectories(tempDir.resolve("home-stop"));
        HookTrustStore trustStore = writeAndTrustWorkspaceHooks(workspace, userHome, """
            {
              "hooks": {
                "SubagentStop": [{"matcher": "*", "command": "audit-stop"}]
              }
            }
            """);

        List<JsonNode> stopPayloads = new CopyOnWriteArrayList<>();
        AtomicInteger stopMode = new AtomicInteger(0);
        SessionService sessions = new SessionService(Clock.systemUTC());
        SubagentService service = newService(workspace, userHome, sessions, "stop.db", trustStore, req -> {
            stopPayloads.add(mapper.readTree(req.stdin()));
            int mode = stopMode.get();
            if (mode == 1) {
                throw new IllegalStateException("SubagentStop 钩子后端异常");
            }
            if (mode == 2) {
                return new ExecutionResult(124, "", true, false, "stub", ExecutionIsolation.CONTAINER, "timeout");
            }
            return okResult("ok");
        });
        String parentSessionId = sessions.createSession("结束钩子测试", workspace.toString()).id();

        // 1. 子代理抛异常 -> SubagentStop 触发一次，status=failed
        ModelClient failingModel = (messages, defs) -> {
            throw new IllegalStateException("模拟模型故障");
        };
        SubagentService.RunContext failCtx = runContext(parentSessionId, "run_fail", workspace, failingModel,
            new CopyOnWriteArrayList<>(), SpawnAgentTool.Budget.DEFAULT, null);
        ToolResult failedResult = service.spawn(failCtx,
            new SubagentService.SpawnRequest("必败任务", "", "fail-agent", "read", "none", false, "none", "", ""));
        assertTrue(failedResult.text().contains("MODEL_ERROR"), failedResult.text());
        assertEquals(1, stopPayloads.size(), "失败路径应精确触发 1 次 SubagentStop");
        assertEquals("failed", stopPayloads.getFirst().path("status").asString());
        assertEquals("MODEL_ERROR", stopPayloads.getFirst().path("stop_reason").asString());

        // 2. 后台子代理运行中被 closeAgent 中止 -> SubagentStop 触发一次，二次 closeAgent 不重复触发
        assertCancelAndDoubleCloseStopHook(service, parentSessionId, workspace, stopPayloads);

        // 3. SubagentStop 钩子自身抛异常或超时不得影响子代理正常返回
        assertStopHookErrorAndTimeoutIsolation(service, parentSessionId, workspace, stopPayloads, stopMode);
    }

    private void assertCancelAndDoubleCloseStopHook(SubagentService service, String parentSessionId, Path workspace,
        List<JsonNode> stopPayloads) throws InterruptedException {
        stopPayloads.clear();
        CountDownLatch entered = new CountDownLatch(1);
        ModelClient blockingModel = (messages, defs) -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("never", List.of());
        };
        SubagentService.RunContext bgCtx = runContext(parentSessionId, "run_bg", workspace, blockingModel,
            new CopyOnWriteArrayList<>(), SpawnAgentTool.Budget.DEFAULT, null);
        service.spawn(bgCtx,
            new SubagentService.SpawnRequest("后台阻塞任务", "", "bg-cancel", "read", "none", true, "none", "", ""));
        assertTrue(entered.await(5, TimeUnit.SECONDS), "后台子代理应已进入执行");
        String bgAgentId = service.list(parentSessionId).stream().filter(s -> "bg-cancel".equals(s.name())).findFirst()
            .orElseThrow().agentId();

        service.closeAgent(parentSessionId, bgAgentId, false);
        assertEquals(1, stopPayloads.size(), "取消路径应精确触发 1 次 SubagentStop");
        assertEquals("stopped", stopPayloads.getFirst().path("status").asString());
        assertEquals(bgAgentId, stopPayloads.getFirst().path("agent_id").asString());

        // 再次关闭已停止子代理不得重复触发 SubagentStop
        service.closeAgent(parentSessionId, bgAgentId, false);
        assertEquals(1, stopPayloads.size(), "重复 closeAgent 不得重复触发 SubagentStop");
    }

    private void assertStopHookErrorAndTimeoutIsolation(SubagentService service, String parentSessionId, Path workspace,
        List<JsonNode> stopPayloads, AtomicInteger stopMode) {
        stopPayloads.clear();
        stopMode.set(1);
        SubagentService.RunContext okCtx = runContext(parentSessionId, "run_ok_err", workspace,
            (messages, defs) -> new ModelResponse("主流程成功", List.of()), new CopyOnWriteArrayList<>(),
            SpawnAgentTool.Budget.DEFAULT, null);
        ToolResult okWithThrowingHook = service.spawn(okCtx,
            new SubagentService.SpawnRequest("异常隔离任务", "", "iso-err", "read", "none", false, "none", "", ""));
        assertTrue(okWithThrowingHook.text().contains("主流程成功"), okWithThrowingHook.text());
        assertEquals(1, stopPayloads.size());

        stopPayloads.clear();
        stopMode.set(2);
        ToolResult okWithTimeoutHook = service.spawn(okCtx,
            new SubagentService.SpawnRequest("超时隔离任务", "", "iso-timeout", "read", "none", false, "none", "", ""));
        assertTrue(okWithTimeoutHook.text().contains("主流程成功"), okWithTimeoutHook.text());
        assertEquals(1, stopPayloads.size());
    }

    @Test
    void subagentServiceDelegatesThroughParentAgentLoopFireLifecycleHook() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-parent-loop"));
        Path userHome = Files.createDirectories(tempDir.resolve("home-parent-loop"));
        HookTrustStore trustStore = writeAndTrustWorkspaceHooks(workspace, userHome, """
            {
              "hooks": {
                "SubagentStart": [{"matcher": "*", "command": "parent-start"}],
                "SubagentStop": [{"matcher": "*", "command": "parent-stop"}]
              }
            }
            """);

        List<String> parentEvents = new CopyOnWriteArrayList<>();
        ExecutionBackend parentBackend = stubBackend(req -> {
            parentEvents.add(req.env().get("PILOT_HOOK_EVENT"));
            return okResult("ok");
        });
        AgentLoop parentLoop = new AgentLoop((m, d) -> new ModelResponse("parent", List.of()), new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(4, 0, 3, "sys")).withHooks(Hooks.load(workspace, userHome))
            .withHookTrustStore(trustStore).withHookExecution(new ExecutionBackends.Selection(parentBackend,
                ExecutionIsolation.CONTAINER, false, "", ExecutionSettings.local()));

        SessionService sessions = new SessionService(Clock.systemUTC());
        // SubagentService 自身不配 hooksLoader（返回 Hooks.none()），证明必须经由 parentLoop.fireLifecycleHook 触发
        SubagentService service = newService(workspace, userHome, sessions, "parent-loop.db", trustStore, req -> {
            throw new AssertionError("提供 parentLoop 时应走 parentLoop.fireLifecycleHook，不应回落独立执行器");
        });
        service.hooksLoader = ws -> Hooks.none();

        String parentSessionId = sessions.createSession("父循环委托", workspace.toString()).id();
        SubagentService.RunContext ctx =
            runContext(parentSessionId, "run_parent_loop", workspace, (m, d) -> new ModelResponse("委托成功", List.of()),
                new CopyOnWriteArrayList<>(), SpawnAgentTool.Budget.DEFAULT, parentLoop);

        ToolResult result = service.spawn(ctx,
            new SubagentService.SpawnRequest("委托测试", "", "delegated", "read", "none", false, "none", "", ""));
        assertTrue(result.text().contains("委托成功"), result.text());
        assertEquals(List.of("SubagentStart", "SubagentStop"), parentEvents);
    }
}
