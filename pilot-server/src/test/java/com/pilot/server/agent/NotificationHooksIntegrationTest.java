package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.MockMakers.SUBCLASS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.event.RunStarted;
import com.pilot.core.exec.ExecutionBackend;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.exec.ExecutionIsolation;
import com.pilot.core.exec.ExecutionRequest;
import com.pilot.core.exec.ExecutionResult;
import com.pilot.core.exec.ExecutionSettings;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.session.repository.memory.InMemoryPlanRepository;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.observability.RunMetrics;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.QueuedMessageRepository;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 验证 {@link AgentRunService} 中 {@link Hooks.Event#NOTIFICATION} 旁路钩子的完整接通与严格故障隔离，
 * 以及全仓 {@link Hooks.Event} 全部 11 个枚举值均有真实生产触发点。
 */
class NotificationHooksIntegrationTest {
    @TempDir
    Path workspace;
    @TempDir
    Path userHome;
    @TempDir
    Path dataRoot;

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private record Harness(SessionService sessions, AgentRunService service, InMemoryApprovalBroker approvals,
        BlockingQueue<String> doneStatuses, CommandTaskManager cmdTasks) implements AutoCloseable {
        @Override
        public void close() {
            service.shutdown();
            cmdTasks.close();
        }
    }

    private Harness newHarness(ModelClient model, PermissionMode mode, ToolRegistry customTools,
        HookTrustStore trustStore, Function<ExecutionRequest, ExecutionResult> hookHandler) {
        SessionService sessions = new SessionService(Clock.systemUTC(), new InMemorySessionRepository());
        AgentProperties props = new AgentProperties(workspace.toString(), mode, 6, 3, 5, 300, 1, 60_000, false, false,
            null, null, null, null, null, null, null, null, null, "off");
        PilotDataDir dd = new PilotDataDir(dataRoot.resolve("run-" + System.nanoTime()).toString());
        WorkspaceToolFactory factory = mock(WorkspaceToolFactory.class, withSettings().mockMaker(SUBCLASS));
        when(factory.resolve(anyString())).thenReturn(workspace);
        when(factory.registryFor(anyString(), anyList(), any(PlanSink.class)))
            .thenAnswer(inv -> customTools == null ? new ToolRegistry() : customTools);
        when(factory.sessionExtras(anyString(), anyString())).thenReturn(List.of());
        RunSnapshotService snaps = new RunSnapshotService(mapper, dd);
        TaskControlService tc = new TaskControlService(mapper, dd);
        CommandTaskManager cmdTasks = new CommandTaskManager(dd.file("commands"), mapper);
        InMemoryPlanRepository plans = new InMemoryPlanRepository();
        SkillService skills = new SkillService(new SkillProperties(true, null, false), props, dd);
        AgentRunPreparation prep =
            new AgentRunPreparation(sessions, factory, props, tc, cmdTasks, snaps, plans, mapper, skills);
        BlockingQueue<String> doneStatuses = new LinkedBlockingQueue<>();
        RunMetrics metrics = new RunMetrics() {
            @Override
            public void recordRun(String status, long durationMs) {
                super.recordRun(status, durationMs);
                doneStatuses.add(status);
            }
        };
        InMemoryApprovalBroker approvals = new InMemoryApprovalBroker(Duration.ofSeconds(30));
        AgentRunService service =
            new AgentRunService(sessions, model, factory, new PolicyPermissionGate(mode), approvals, props,
                new ModelSettings(new ModelProperties("", "http://localhost", "test", List.of()),
                    new InMemorySettingsStore()),
                snaps, new RunRegistry(), RunRepository.noop(), new InMemoryConversationRepository(), plans, mapper, dd,
                new QueuedMessageRepository(), metrics, tc, cmdTasks, prep, new DeferredToolRegistry(), null, null,
                null);
        service.setHookTrustStore(trustStore);
        service.hooksLoader = ws -> Hooks.load(ws, userHome);
        service.hookExecutionOverride = new ExecutionBackends.Selection(new ExecutionBackend() {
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
                return hookHandler.apply(request);
            }

            @Override
            public List<String> describe(ExecutionRequest request) {
                return List.of();
            }
        }, ExecutionIsolation.CONTAINER, false, "", ExecutionSettings.local());
        return new Harness(sessions, service, approvals, doneStatuses, cmdTasks);
    }

    private HookTrustStore writeAndTrustNotificationHook(String matcher) throws IOException {
        Path settings = workspace.resolve(".pilot/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, """
            {
              "hooks": {
                "Notification": [{"matcher": "%s", "command": "send-notification"}]
              }
            }
            """.formatted(matcher));
        Hooks loaded = Hooks.load(workspace, userHome);
        HookTrustStore trustStore = new HookTrustStore(userHome.resolve("hook-trust.json"));
        for (Hooks.Command cmd : loaded.commands()) {
            trustStore.trust(workspace, cmd.fingerprint());
        }
        return trustStore;
    }

    @Test
    void notificationHookFiresForApprovalRequiredTaskCompletedAndTaskFailed() throws Exception {
        HookTrustStore trustStore = writeAndTrustNotificationHook("*");
        List<JsonNode> payloads = new CopyOnWriteArrayList<>();
        List<Map<String, String>> envs = new CopyOnWriteArrayList<>();
        CountDownLatch approvalNotified = new CountDownLatch(1);
        CountDownLatch completedNotified = new CountDownLatch(1);
        CountDownLatch failedNotified = new CountDownLatch(1);

        Function<ExecutionRequest, ExecutionResult> recorder =
            notificationRecorder(payloads, envs, approvalNotified, completedNotified, failedNotified);

        // 1. 审批等待 + 任务完成
        ToolRegistry tools = new ToolRegistry();
        tools.register(confirmDemoTool());
        AtomicInteger turn = new AtomicInteger();
        ModelClient approveThenComplete = (messages, defs) -> {
            if (turn.getAndIncrement() == 0) {
                return new ModelResponse("", List.of(new ToolCall("call_confirm_1", "confirm_demo", Map.of())));
            }
            return new ModelResponse("审批通过并已完成", List.of());
        };
        try (Harness h = newHarness(approveThenComplete, PermissionMode.AUTO, tools, trustStore, recorder)) {
            String sid = h.sessions().createSession("通知集成测试", workspace.toString()).id();
            String rid = h.service().claimRun(sid).orElseThrow();
            h.sessions().publish(sid, rid, new RunStarted("执行需要审批的任务"));
            h.service().start(sid, rid, "执行需要审批的任务");

            assertTrue(approvalNotified.await(5, TimeUnit.SECONDS), "等待审批时必须触发 approval_required 通知钩子");
            assertTrue(h.approvals().resolve("call_confirm_1", true), "应能批准挂起中的工具调用");
            assertEquals("COMPLETED", h.doneStatuses().poll(5, TimeUnit.SECONDS));
            assertTrue(completedNotified.await(5, TimeUnit.SECONDS), "任务完成时必须触发 task_completed 通知钩子");

            assertApprovalAndCompletedPayloads(payloads, envs, sid, rid);
        }

        // 2. 任务失败（不可重试模型错误）
        ModelClient failingModel = (messages, defs) -> {
            throw new ModelClientException(ModelFailureKind.PERMANENT, "API Key 无效");
        };
        try (Harness h = newHarness(failingModel, PermissionMode.AUTO, null, trustStore, recorder)) {
            String sid = h.sessions().createSession("失败通知测试", workspace.toString()).id();
            String rid = h.service().claimRun(sid).orElseThrow();
            h.sessions().publish(sid, rid, new RunStarted("触发模型鉴权失败"));
            h.service().start(sid, rid, "触发模型鉴权失败");

            assertEquals("FAILED", h.doneStatuses().poll(5, TimeUnit.SECONDS));
            assertTrue(failedNotified.await(5, TimeUnit.SECONDS), "任务失败时必须触发 task_failed 通知钩子");
            JsonNode failedNode = payloads.stream()
                .filter(n -> "task_failed".equals(n.path("notification_type").asString())).findFirst().orElseThrow();
            assertEquals(sid, failedNode.path("session_id").asString());
            assertEquals(rid, failedNode.path("run_id").asString());
            assertEquals("任务失败", failedNode.path("title").asString());
            assertFalse(failedNode.path("failure_code").asString().isBlank());
        }
    }

    private Function<ExecutionRequest, ExecutionResult> notificationRecorder(List<JsonNode> payloads,
        List<Map<String, String>> envs, CountDownLatch approvalNotified, CountDownLatch completedNotified,
        CountDownLatch failedNotified) {
        return req -> {
            envs.add(req.env());
            JsonNode node = mapper.readTree(req.stdin());
            payloads.add(node);
            String type = node.path("notification_type").asString();
            if ("approval_required".equals(type)) {
                approvalNotified.countDown();
            } else if ("task_completed".equals(type)) {
                completedNotified.countDown();
            } else if ("task_failed".equals(type)) {
                failedNotified.countDown();
            }
            return new ExecutionResult(0, "sent", false, false, "stub", ExecutionIsolation.CONTAINER, "");
        };
    }

    private static void assertApprovalAndCompletedPayloads(List<JsonNode> payloads, List<Map<String, String>> envs,
        String sid, String rid) {
        JsonNode approvalNode = payloads.stream()
            .filter(n -> "approval_required".equals(n.path("notification_type").asString())).findFirst().orElseThrow();
        assertEquals("Notification", approvalNode.path("hook_event_name").asString());
        assertEquals(sid, approvalNode.path("session_id").asString());
        assertEquals(rid, approvalNode.path("run_id").asString());
        assertEquals("confirm_demo", approvalNode.path("approval_tool").asString());
        assertTrue(approvalNode.path("title").asString().contains("需要审批"));
        assertTrue(envs.stream().anyMatch(e -> "approval_required".equals(e.get("PILOT_NOTIFICATION_TYPE"))));

        JsonNode completedNode = payloads.stream()
            .filter(n -> "task_completed".equals(n.path("notification_type").asString())).findFirst().orElseThrow();
        assertEquals(sid, completedNode.path("session_id").asString());
        assertEquals(rid, completedNode.path("run_id").asString());
        assertEquals("任务完成", completedNode.path("title").asString());
        assertTrue(completedNode.path("message").asString().contains("审批通过并已完成"));
    }

    private static Tool confirmDemoTool() {
        return new Tool() {
            @Override
            public String name() {
                return "confirm_demo";
            }

            @Override
            public String description() {
                return "需要确认的示例工具";
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public boolean confirm(Map<String, Object> args) {
                return true;
            }

            @Override
            public boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                return "工具执行成功";
            }
        };
    }

    @Test
    void notificationHookFailureTimeoutAndBlockingAreStrictlyIsolatedFromMainTask() throws Exception {
        HookTrustStore trustStore = writeAndTrustNotificationHook("*");
        CountDownLatch slowHookEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowHook = new CountDownLatch(1);
        AtomicInteger scenario = new AtomicInteger(0);

        Function<ExecutionRequest, ExecutionResult> hostileBackend = req -> {
            int mode = scenario.get();
            if (mode == 0) {
                throw new IllegalStateException("Notification 钩子抛异常");
            }
            if (mode == 1) {
                return new ExecutionResult(Hooks.VETO_EXIT_CODE, "{\"decision\":\"block\",\"reason\":\"尝试阻断\"}", true,
                    false, "stub", ExecutionIsolation.CONTAINER, "timeout");
            }
            slowHookEntered.countDown();
            try {
                releaseSlowHook.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return new ExecutionResult(0, "late", false, false, "stub", ExecutionIsolation.CONTAINER, "");
        };

        ModelClient okModel = (messages, defs) -> new ModelResponse("主任务顺利完成", List.of());
        try (Harness h = newHarness(okModel, PermissionMode.AUTO, null, trustStore, hostileBackend)) {
            String sid = h.sessions().createSession("隔离测试", workspace.toString()).id();

            // 场景 0：钩子抛出 RuntimeException -> 主任务仍 COMPLETED
            scenario.set(0);
            String r0 = h.service().claimRun(sid).orElseThrow();
            h.sessions().publish(sid, r0, new RunStarted("t0"));
            h.service().start(sid, r0, "t0");
            assertEquals("COMPLETED", h.doneStatuses().poll(5, TimeUnit.SECONDS));

            // 场景 1：钩子返回退出码 2 + 超时 -> 主任务仍 COMPLETED
            scenario.set(1);
            String r1 = h.service().claimRun(sid).orElseThrow();
            h.sessions().publish(sid, r1, new RunStarted("t1"));
            h.service().start(sid, r1, "t1");
            assertEquals("COMPLETED", h.doneStatuses().poll(5, TimeUnit.SECONDS));

            // 场景 2：钩子长时间阻塞 -> 主任务立即 COMPLETED，绝不被拖死
            scenario.set(2);
            String r2 = h.service().claimRun(sid).orElseThrow();
            h.sessions().publish(sid, r2, new RunStarted("t2"));
            h.service().start(sid, r2, "t2");
            assertEquals("COMPLETED", h.doneStatuses().poll(2, TimeUnit.SECONDS), "阻塞中的 Notification 钩子绝不能卡死主任务完成");
            assertTrue(slowHookEntered.await(2, TimeUnit.SECONDS), "旁路通知钩子应在后台异步执行");
        } finally {
            releaseSlowHook.countDown();
        }
    }

    @Test
    void allElevenHooksEventsHaveProductionTriggerSites() throws IOException {
        Path basedir = Path.of(System.getProperty("basedir", "."));
        List<Path> mainRoots =
            List.of(basedir.resolve("src/main/java"), basedir.resolve("../pilot-core/src/main/java"));
        StringBuilder allProductionSources = new StringBuilder();
        for (Path root : mainRoots) {
            try (Stream<Path> walk = Files.walk(root)) {
                for (Path file : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
                    if (file.getFileName().toString().equals("Hooks.java")) {
                        continue;
                    }
                    allProductionSources.append(Files.readString(file, StandardCharsets.UTF_8)).append('\n');
                }
            }
        }
        String corpus = allProductionSources.toString();
        List<String> untriggered = new ArrayList<>();
        for (Hooks.Event event : Hooks.Event.values()) {
            if (!corpus.contains("Hooks.Event." + event.name())) {
                untriggered.add(event.name() + "(" + event.wireName() + ")");
            }
        }
        assertEquals(11, Hooks.Event.values().length, "Hooks.Event 枚举总数应为 11");
        assertTrue(untriggered.isEmpty(), "存在零生产触发点的死 Hooks.Event：" + untriggered);
    }
}
