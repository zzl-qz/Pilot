package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.ConvergenceGuard;
import com.pilot.core.loop.ExecutionPolicy;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.InterruptedRun;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.RunRepository;
import com.pilot.core.session.repository.memory.InMemoryConversationRepository;
import com.pilot.core.session.repository.memory.InMemoryPlanRepository;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ManageServiceTool;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.util.HostOs;
import com.pilot.core.verify.E2eAcceptanceSpec;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.verify.RunE2eSpecTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.observability.RunMetrics;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.GoalAutoResumeConfiguration;
import com.pilot.server.run.InterruptedRunRecovery;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunSubmissionService;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.QueuedMessageRepository;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.json.JsonMapper;

/**
 * 全栈端到端自治闭环与防死循环生产装配集成测试：
 * <ul>
 *   <li>真实受管本地服务（{@code manage_service}）+ 真实 {@code run_e2e_spec}（HTTP/JSONPath/落盘/受限命令/浏览器断言）+ 零泄漏回收；</li>
 *   <li>{@code BrowserTool} 运行态健康信号直连 {@code AgentLoop}/{@code CompletionGate} 硬门禁，以及 {@code A->B->A->B} 震荡有界停机；</li>
 *   <li>{@code AgentRunPreparation} 本地回环自治围栏（Goal 放行非敏感上传，严格保留敏感文件/外网/登录/支付硬边界）；</li>
 *   <li>{@code GoalExecutionPolicy} 配合真实 {@code RunSnapshotService} 的 Green Checkpoint 自动回滚与上限 {@code NO_PROGRESS} 停机；</li>
 *   <li>{@code InterruptedRunRecovery} 配合真实 {@code goalAutoResumeLauncher} 有界自动续跑与快速崩溃环熔断；</li>
 *   <li>{@code AgentRunService} 真实完整运行结束后保留受管服务供同一会话继续使用，会话删除时再回收进程树。</li>
 * </ul>
 */
class FullStackE2eAutonomyIntegrationTest {
    private static final Pattern PORT_LINE = Pattern.compile("(?m)^端口:\\s*(\\d+)");
    private static final Pattern PID_LINE = Pattern.compile("(?m)^PID:\\s*(\\d+)");

    @TempDir
    Path workspace;

    @Test
    void managedServiceAndRunE2eSpecExecuteEndToEndAndReapCleanly() throws Exception {
        writeLoopbackTestServer(workspace.resolve("TestServer.java"));
        JsonMapper mapper = JsonMapper.builder().build();
        PathValidator paths = new PathValidator(workspace);
        String sessionId = "ses_fullstack_e2e";
        String runId = "run_fullstack_e2e";
        try (CommandTaskManager taskManager = new CommandTaskManager(workspace.resolve(".pilot/commands"), mapper);
            ServiceHarness harness = new ServiceHarness(taskManager)) {
            ManageServiceTool manageService =
                new ManageServiceTool(harness, paths, sessionId).withRunId(runId).withSandboxEnabled(() -> false);
            String javaBin = currentJavaBinary();
            String startOut = manageService
                .execute(new ManageServiceTool.Args("start", "demo-api", javaBin + " TestServer.java", null, null, true,
                    "PORT", null, "http://127.0.0.1:${PORT}/health", null, null, 20, null, null, null, null));
            assertFalse(startOut.startsWith("ERROR:"), startOut);
            assertTrue(startOut.contains("状态: READY"), startOut);

            int port = extractInt(PORT_LINE, startOut);
            long pid = extractLong(PID_LINE, startOut);
            assertTrue(port > 0, startOut);
            assertTrue(pid > 0, startOut);

            AtomicInteger browserClosedCount = new AtomicInteger();
            BrowserBackend stubBrowser =
                new StubLoopbackBrowserBackend("Pilot E2E Dashboard Saved=alpha", 0, 0, 0, true, browserClosedCount);
            List<BrowserTool.BrowserRuntimeHealth> healthEvents = new ArrayList<>();
            E2eSpecRunner runner = new E2eSpecRunner(
                E2eRuntimeAdapters.commandExecutor(taskManager, sessionId, paths, () -> false, () -> null),
                E2eRuntimeAdapters.browserAssertionExecutor(stubBrowser, sessionId, runId, paths, null,
                    healthEvents::add));
            RunE2eSpecTool e2eTool = new RunE2eSpecTool(workspace, sessionId, runner);

            Map<String,
                Object> spec = Map.of("name", "fullstack-smoke", "description", "真实全栈 E2E 回归验证", "scenarios", List.of(
                    Map.of("id", "api-persist", "name", "POST 落盘接口", "type", "http", "http",
                        Map.of("url", "http://127.0.0.1:" + port + "/items", "method", "POST", "body",
                            "{\"item\":\"alpha\"}", "expectStatus", 200, "expectJsonPathEquals",
                            Map.of("$.ok", true, "$.saved", "alpha"))),
                    Map.of("id", "disk-check", "name", "落盘文件持久化校验", "type", "file_persistence", "filePersistence",
                        Map.of("path", "data/items.json", "expectExists", true, "expectJsonPathEquals",
                            Map.of("$.saved", "alpha"))),
                    Map.of("id", "cmd-check", "name", "受限命令校验", "type", "command", "command",
                        Map.of("argv", List.of(javaBin, "-version"), "expectExitCode", 0)),
                    Map.of("id", "ui-check", "name", "浏览器运行态与刷新持久化", "type", "browser_assertion", "browserAssertion",
                        Map.of("url", "http://127.0.0.1:" + port + "/", "expectVisibleText",
                            List.of("Pilot E2E Dashboard", "Saved=alpha"), "requireZeroConsoleErrors", true,
                            "requireZeroPageErrors", true, "requireZeroFailedRequests", true, "requireLayoutPassed",
                            true, "verifyReloadPersistence", true))));

            ToolResult e2eResult = e2eTool.executeResult(Map.of("spec", spec, "saveAs", "fullstack-smoke"));
            assertTrue(e2eResult.text().contains("E2E 验收结果 [fullstack-smoke]: PASS（通过 4/4"), e2eResult.text());
            assertEquals(List.of("run_e2e_spec fullstack-smoke → exit 0"), e2eResult.checks());
            assertTrue(Files.isRegularFile(workspace.resolve(".pilot/e2e/fullstack-smoke.json")));
            Path reportFile = workspace.resolve(".pilot/workflows").resolve(sessionId).resolve("e2e-report.md");
            assertTrue(Files.isRegularFile(reportFile), "应落盘 E2E Markdown 报告");
            String reportMd = Files.readString(reportFile, StandardCharsets.UTF_8);
            assertTrue(reportMd.contains("**PASS**"), reportMd);
            assertTrue(
                reportMd.contains("api-persist") && reportMd.contains("disk-check") && reportMd.contains("ui-check"),
                reportMd);
            assertFalse(healthEvents.isEmpty(), "浏览器断言应触发结构化运行态健康事件");
            assertEquals(1, browserClosedCount.get(), "浏览器断言隔离会话必须在 finally 中关闭");

            // 安全回归：受限命令执行器必须拒绝 shell 包装注入
            E2eSpecRunner.CommandExecutionResult blockedShell =
                E2eRuntimeAdapters.commandExecutor(taskManager, sessionId, paths, () -> false, () -> null)
                    .execute(workspace, List.of("sh", "-c", "echo pwned"), Duration.ofSeconds(5));
            assertFalse(blockedShell.error().isBlank(), "必须拦截 shell 包装器注入");

            // 零泄漏回收：stopByRun 后服务列表清空且底层子进程彻底退出
            int stopped = harness.stopByRun(sessionId, runId);
            assertEquals(1, stopped);
            assertTrue(harness.list(sessionId).isEmpty());
            assertProcessExited(pid);
        }
    }

    @Test
    void browserRuntimeHealthGateBlocksDirtyDeliveryUntilFixed() throws Exception {
        Path sourceFile = workspace.resolve("App.java");
        Files.writeString(sourceFile, "class App { int v() { return 1; } }\n", StandardCharsets.UTF_8);

        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ToolRegistry tools = new ToolRegistry();
        tools.register(new ReadFileTool(paths, reads));
        tools.register(new EditFileTool(paths, SnapshotSink.none(), reads));
        tools.register(new StubPassingTestTool());

        AtomicInteger inspectCall = new AtomicInteger();
        StubLoopbackBrowserBackend backend =
            new StubLoopbackBrowserBackend("Dashboard", 2, 0, 1, false, new AtomicInteger()) {
                @Override
                public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
                    if ("inspect".equals(command.get("op")) && inspectCall.incrementAndGet() >= 2) {
                        return new Reply("DOM 和运行时检查通过", null, Map.of("url", "http://127.0.0.1:4173/", "consoleErrors",
                            0, "pageErrors", 0, "failedRequests", 0, "layoutPass", true));
                    }
                    return super.execute(sessionId, command, timeout);
                }
            };
        BrowserTool browser = new BrowserTool(backend, "ses_gate", paths).withAllowEvaluate(false);
        tools.register(browser);
        tools.enable(List.of(ToolNames.BROWSER));

        AtomicInteger step = new AtomicInteger();
        ModelClient model = (messages, defs) -> switch (step.getAndIncrement()) {
            case 0 ->
                new ModelResponse("", List.of(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "App.java"))));
            case 1 -> new ModelResponse("", List.of(new ToolCall("e1", ToolNames.EDIT_FILE,
                Map.of("path", "App.java", "old_text", "return 1;", "new_text", "return 2;"))));
            case 2 -> new ModelResponse("", List.of(new ToolCall("t1", "stub_test", Map.of())));
            case 3 -> new ModelResponse("",
                List.of(new ToolCall("b1", ToolNames.BROWSER, Map.of("action", "inspect", "layout", true))));
            case 4 -> new ModelResponse("我已完成修改并测试通过。", List.of());
            case 5 -> new ModelResponse("", List.of(new ToolCall("e2", ToolNames.EDIT_FILE,
                Map.of("path", "App.java", "old_text", "return 2;", "new_text", "return 3;"))));
            case 6 -> new ModelResponse("", List.of(new ToolCall("t2", "stub_test", Map.of())));
            case 7 -> new ModelResponse("",
                List.of(new ToolCall("b2", ToolNames.BROWSER, Map.of("action", "inspect", "layout", true))));
            default -> new ModelResponse("已修复浏览器运行态报错并通过全部验证。", List.of());
        };

        AgentLoop.Config cfg = new AgentLoop.Config(20, 0, 5, AgentLoop.DEFAULT_SYSTEM_PROMPT, List::of, 60_000, true);
        AgentLoop loop =
            new AgentLoop(model, tools, new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(), cfg)
                .withSelfReview(false);
        browser.withRuntimeHealthListener(loop::recordBrowserRuntimeHealth);

        AgentLoop.Result result = loop.run("修复 App 并验证页面", List.of(), event -> {
        });
        assertFalse(result.failed(), "修复后应正常完成，实际 failureCode=" + result.failureCode());
        assertTrue(step.get() >= 8, "首次声称完成必须被浏览器运行态硬门禁拦下再修复");
        assertTrue(result.finalText().contains("已修复浏览器运行态报错"), result.finalText());
    }

    @Test
    void oscillatingE2eFailuresHaltDeterministicallyInFiniteSteps() throws Exception {
        Path sourceFile = workspace.resolve("App.java");
        Files.writeString(sourceFile, "class App { int v() { return 3; } }\n", StandardCharsets.UTF_8);

        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ToolRegistry tools = new ToolRegistry();
        tools.register(new ReadFileTool(paths, reads));
        tools.register(new EditFileTool(paths, SnapshotSink.none(), reads));

        AtomicInteger e2eAttempt = new AtomicInteger();
        E2eSpecRunner oscillatingRunner = new E2eSpecRunner((wd, argv, timeout) -> {
            int n = e2eAttempt.incrementAndGet();
            String err = (n % 2 == 1) ? "ERR_A: button missing" : "ERR_B: toast mismatch";
            return new E2eSpecRunner.CommandExecutionResult(1, err, "", false, "");
        }, null);
        tools.register(new RunE2eSpecTool(workspace, "ses_osc", oscillatingRunner));

        Map<String, Object> spec = Map.of("name", "osc-suite", "scenarios", List.of(Map.of("id", "cmd1", "name",
            "osc-check", "type", "command", "command", Map.of("argv", List.of("echo", "check"), "expectExitCode", 0))));

        AtomicInteger turn = new AtomicInteger();
        ModelClient model = (messages, defs) -> switch (turn.getAndIncrement()) {
            case 0 ->
                new ModelResponse("", List.of(new ToolCall("r0", ToolNames.READ_FILE, Map.of("path", "App.java"))));
            case 1 -> new ModelResponse("", List.of(new ToolCall("e1", ToolNames.EDIT_FILE,
                Map.of("path", "App.java", "old_text", "return 3;", "new_text", "return 4;"))));
            case 2 -> new ModelResponse("", List.of(new ToolCall("s1", ToolNames.RUN_E2E_SPEC, Map.of("spec", spec))));
            case 3 -> new ModelResponse("", List.of(new ToolCall("e2", ToolNames.EDIT_FILE,
                Map.of("path", "App.java", "old_text", "return 4;", "new_text", "return 5;"))));
            case 4 -> new ModelResponse("", List.of(new ToolCall("s2", ToolNames.RUN_E2E_SPEC, Map.of("spec", spec))));
            case 5 -> new ModelResponse("", List.of(new ToolCall("e3", ToolNames.EDIT_FILE,
                Map.of("path", "App.java", "old_text", "return 5;", "new_text", "return 6;"))));
            case 6 -> new ModelResponse("", List.of(new ToolCall("s3", ToolNames.RUN_E2E_SPEC, Map.of("spec", spec))));
            case 7 -> new ModelResponse("", List.of(new ToolCall("e4", ToolNames.EDIT_FILE,
                Map.of("path", "App.java", "old_text", "return 6;", "new_text", "return 7;"))));
            case 8 -> new ModelResponse("", List.of(new ToolCall("s4", ToolNames.RUN_E2E_SPEC, Map.of("spec", spec))));
            default -> new ModelResponse("尝试交付但 E2E 仍在震荡。", List.of());
        };

        AgentLoop.Config cfg = new AgentLoop.Config(30, 0, 8, AgentLoop.DEFAULT_SYSTEM_PROMPT, List::of, 60_000, true);
        AgentLoop loop =
            new AgentLoop(model, tools, new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(), cfg)
                .withSelfReview(false).withConvergenceGuards(new ConvergenceGuard(),
                    new ConvergenceGuard(new ConvergenceGuard.Config(2, 2, 3, 12, 6, 12, 60_000L)));

        List<SessionEvent> events = new ArrayList<>();
        AgentLoop.Result result = loop.run("修复 E2E 震荡问题", List.of(), events::add);
        assertTrue(result.failed(), "A -> B -> A -> B 震荡必须触发确定性硬停而非放行");
        assertTrue(turn.get() <= 12, "必须在有限步内熔断中止，实际轮数=" + turn.get());
        assertTrue(events.stream().anyMatch(e -> e instanceof RunEnded || e instanceof RunFailed), "应发出明确停机事件");
    }

    @Test
    void autonomousLocalFenceEnablesInGoalAutoEditWhilePreservingHardSafetyBoundaries() throws Exception {
        Files.writeString(workspace.resolve("fixture.txt"), "safe-payload", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve(".env"), "SECRET_KEY=topsecret", StandardCharsets.UTF_8);

        JsonMapper mapper = JsonMapper.builder().build();
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("fence-test", workspace.toString()).id();
        PilotDataDir dataDir = new PilotDataDir(workspace.resolve(".pilot").toString());
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        AtomicInteger uploadCount = new AtomicInteger();
        BrowserRuntime runtime = mockUploadBrowserRuntime(uploadCount);

        try (CommandTaskManager commandTasks = new CommandTaskManager(workspace.resolve(".pilot/commands"), mapper);
            ServiceHarness harness = new ServiceHarness(commandTasks)) {
            AgentRunPreparation preparation =
                buildFencePreparation(sessions, taskControls, commandTasks, harness, dataDir, mapper, runtime);
            AtomicInteger approvalPrompts = new AtomicInteger();
            ApprovalBroker denyBroker = (id, name, summary, args) -> {
                approvalPrompts.incrementAndGet();
                return CompletableFuture.completedFuture(false);
            };
            ModelClient childModel = uploadCheckChildModel();
            String goalInput = "/goal 自主验收本机表单上传";
            taskControls.start(sessionId, goalInput, List.of(), List.of());
            AgentRunPreparation.PreparedRun prepared =
                preparation.prepare(new AgentRunPreparation.PreparationInput(sessionId, "run_fence", goalInput, null,
                    false, List.of(), false, null, false, Set.of(), List.of()), (items, explanation) -> {
                    }, ignored -> {
                    }, false);
            GoalExecutionPolicy policy =
                new GoalExecutionPolicy(childModel, mapper, taskControls, sessionId, workspace, () -> false, 20)
                    .withExplicitGoal(prepared.goalMode());
            AgentRunPreparation.ExecutionToolsContext ctx = new AgentRunPreparation.ExecutionToolsContext(prepared,
                policy, sessionId, "run_fence", workspace.toString(), false, taskControls.load(sessionId), childModel,
                name -> childModel,
                preparation.sessionPermissionGate(sessionId, false, false,
                    new PolicyPermissionGate(PermissionMode.AUTO_EDIT), workspace),
                preparation.loopConfig(prepared, sessionId), () -> false, SpawnAgentTool.UsageSink.none(), null, ev -> {
                }, denyBroker, null, stubModelSettings("main"), null);
            preparation.configureExecutionTools(ctx);

            assertTrue(preparation.autonomousLocalBrowserFenceEnabled(ctx), "Goal + AUTO_EDIT 应启用本地回环自治围栏");
            assertTrue(prepared.tools().find(ToolNames.MANAGE_SERVICE).isPresent());
            assertTrue(prepared.tools().find(ToolNames.RUN_E2E_SPEC).isPresent());

            prepared.tools().find(ToolNames.BROWSER_AGENT).orElseThrow().execute(Map.of("task", "验证上传安全边界"));
            assertEquals(1, uploadCount.get(), "工作区内非敏感文件应在本机回环自治围栏下免弹窗放行");
            assertEquals(1, approvalPrompts.get(), "敏感文件 .env 绝不可被自治围栏豁免，必须触发人工审批");
        }
    }

    @Test
    void goalExecutionPolicyRollsBackToRealRunSnapshotGreenCheckpointAndHaltsOnNoProgress() throws Exception {
        Path appFile = workspace.resolve("src/App.java");
        Files.createDirectories(appFile.getParent());
        Files.writeString(appFile, "class App { int calc() { return 42; } }\n", StandardCharsets.UTF_8);

        JsonMapper mapper = JsonMapper.builder().build();
        PilotDataDir dataDir = new PilotDataDir(workspace.resolve(".pilot").toString());
        RunSnapshotService snapshots = new RunSnapshotService(mapper, dataDir);
        TaskControlService tasks = new TaskControlService(mapper, dataDir);
        String sessionId = "ses_green_cp";
        tasks.start(sessionId, "实现并验证 calc", List.of(), List.of());

        AtomicInteger reviewRound = new AtomicInteger();
        ModelClient reviewer = (messages, defs) -> {
            int r = reviewRound.incrementAndGet();
            String reviewTool = defs.getFirst().name();
            return new ModelResponse("",
                List.of(new ToolCall("rev_" + r, reviewTool,
                    Map.of("decision", "CONTINUE", "gap", "calc 测试持续失败", "next_action", "修复 calc 返回值并重跑 mvn test",
                        "expected_observation", "mvn test 退出码为 0", "coverage",
                        List.of(Map.of("criterion", 0, "satisfied", false, "evidence", List.of()))))));
        };

        GoalExecutionPolicy policy = new GoalExecutionPolicy(reviewer, mapper, tasks, sessionId, workspace, () -> false,
            30).withExplicitGoal(true, "实现并验证 calc")
            .withGreenCheckpoints((version, checks) -> snapshots.captureCheckpoint(workspace),
                cp -> !cp.snapshotHandle().isEmpty() && snapshots.restoreCheckpoint(workspace, cp.snapshotHandle()));

        snapshots.bind("run_gcp_1", workspace);
        try {
            policy.beforeRequest(List.of(Message.user("/goal 实现并验证 calc")));

            // 1. v1 全绿：记录 Green Checkpoint（捕获真实工作区快照）
            ToolCall passCall = new ToolCall("c_pass", ToolNames.RUN_COMMAND, Map.of("command", "mvn test"));
            policy.beforeTool(passCall);
            policy.observed(passCall, new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "退出码: 0", List.of(),
                List.of("mvn test → exit 0"), ToolExecutor.OutcomeStatus.SUCCESS));
            assertEquals(1, policy.greenCheckpointManager().checkpoints().size());
            assertFalse(policy.greenCheckpointManager().latestCheckpoint().orElseThrow().snapshotHandle().isEmpty(),
                "应记录真实 RunSnapshotService 快照句柄");

            // 2. 修改源码引入坏改动 v2 并记录失败验证
            snapshots.beforeWrite(appFile);
            Files.writeString(appFile, "class App { int calc() { return -999; } }\n", StandardCharsets.UTF_8);
            snapshots.afterWrite(appFile);
            ToolCall editCall = new ToolCall("c_edit", ToolNames.EDIT_FILE, Map.of("path", "src/App.java"));
            policy.beforeTool(editCall);
            policy.observed(editCall, new ToolExecutor.Outcome(ToolNames.EDIT_FILE, "ok", List.of("src/App.java"),
                List.of(), ToolExecutor.OutcomeStatus.SUCCESS));

            ToolCall failCall = new ToolCall("c_fail", ToolNames.RUN_COMMAND, Map.of("command", "mvn test"));
            policy.beforeTool(failCall);
            policy.observed(failCall, new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "退出码: 1", List.of(),
                List.of("mvn test → exit 1"), ToolExecutor.OutcomeStatus.PERMANENT_FAILURE));

            // 3. 首次停滞（idle=0）-> 推进一轮；二次停滞（idle=1 + failing checks）-> 触发真实 Green Checkpoint 回滚！
            String firstContinue = policy.review(List.of(), Set.of("src/App.java"), List.of("mvn test → exit 1"));
            assertNotNull(firstContinue);
            String rollbackContinue = policy.review(List.of(), Set.of("src/App.java"), List.of("mvn test → exit 1"));
            assertNotNull(rollbackContinue);
            assertTrue(rollbackContinue.contains("Green Checkpoint 自动回滚与换路指令"), rollbackContinue);
            assertEquals(1, policy.greenCheckpointManager().totalRollbacks());
            assertTrue(Files.readString(appFile, StandardCharsets.UTF_8).contains("return 42;"),
                "真实工作区文件必须回滚恢复到全绿检查点 v1");

            // 4. 若仍持续无进展，同一检查点不可重复回滚，触顶后优雅 NO_PROGRESS 停机
            ExecutionPolicy.Stop stop = assertThrows(ExecutionPolicy.Stop.class,
                () -> policy.review(List.of(), Set.of("src/App.java"), List.of("mvn test → exit 1")));
            assertTrue(RunFailureCode.NO_PROGRESS.is(stop.code()), stop.code());
            assertEquals(ExecutionPhase.NO_PROGRESS.name(), tasks.load(sessionId).execution().phase());
        } finally {
            snapshots.finish();
            snapshots.clear();
        }
    }

    @Test
    void interruptedRunRecoveryAutoResumesGoalAndTripsCircuitBreakerOnRapidCrashes() {
        JsonMapper mapper = JsonMapper.builder().build();
        PilotDataDir dataDir = new PilotDataDir(workspace.resolve(".pilot").toString());
        InMemorySessionRepository sessionRepo = new InMemorySessionRepository();
        SessionService sessions = new SessionService(Clock.systemUTC(), sessionRepo);
        TrackingRunRepository runRepo = new TrackingRunRepository();
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);

        String sessionId = sessions.createSession("goal-auto-resume", workspace.toString()).id();
        taskControls.start(sessionId, "/goal 长时间自治构建任务", List.of(), List.of());
        taskControls.execution(sessionId, taskControls.load(sessionId), new TaskControlService.Execution("GOAL",
            ExecutionPhase.EXECUTING.name(), List.of(), List.of(), 1, 0L, List.of(), "", "", 0, "explicit"));

        AtomicInteger resumedCount = new AtomicInteger();
        RunStarter stubStarter = mock(RunStarter.class);
        when(stubStarter.resumable(sessionId)).thenReturn(true);
        when(stubStarter.resumableExecutionMode(sessionId)).thenReturn("act");
        when(stubStarter.claimRun(sessionId, "act"))
            .thenAnswer(inv -> Optional.of("run_resumed_" + resumedCount.incrementAndGet()));

        GoalAutoResumeConfiguration config = new GoalAutoResumeConfiguration();
        @SuppressWarnings("unchecked")
        ObjectProvider<RunStarter> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(stubStarter);
        var launcher = config.goalAutoResumeLauncher(sessions, provider);

        // 1. 默认关闭（autoResumeGoals=false）：仅收敛为 INTERRUPTED，不触发自动续跑
        Instant t0 = Instant.parse("2026-12-16T00:00:00Z");
        sessions.publish(sessionId, "run_crash_0", new RunStarted("开始任务"));
        runRepo.started("run_crash_0", sessionId, t0);
        InterruptedRunRecovery disabledRecovery =
            new InterruptedRunRecovery(runRepo, sessions).withTaskControls(taskControls).withResumeLauncher(launcher)
                .withAutoResumeGoals(false).withClock(Clock.fixed(t0.plusSeconds(5), ZoneOffset.UTC));
        disabledRecovery.afterSingletonsInstantiated();
        assertEquals(0, resumedCount.get(), "默认关闭时不得自动续跑");
        assertEquals(SessionStatus.INTERRUPTED, sessions.find(sessionId).orElseThrow().status());

        // 2. 开启后首次崩溃：触发真实 RunSubmissionService.resume 续跑
        sessions.publish(sessionId, "run_crash_1", new RunStarted("运行 1"));
        runRepo.started("run_crash_1", sessionId, t0.plusSeconds(10));
        InterruptedRunRecovery enabledRecovery = new InterruptedRunRecovery(runRepo, sessions)
            .withTaskControls(taskControls).withResumeLauncher(launcher).withAutoResumeGoals(true)
            .withAutoResumeLimits(3, 60, 2).withClock(Clock.fixed(t0.plusSeconds(15), ZoneOffset.UTC));
        enabledRecovery.afterSingletonsInstantiated();
        assertEquals(1, resumedCount.get(), "开启配置后首次崩溃应触发自动续跑");

        // 3. 连续快速崩溃（10s 内再崩两次）命中 rapidCrashThreshold=2 触发崩溃环熔断，停止自动续跑
        sessions.publish(sessionId, "run_crash_2", new RunStarted("运行 2"));
        runRepo.started("run_crash_2", sessionId, t0.plusSeconds(20));
        enabledRecovery.withClock(Clock.fixed(t0.plusSeconds(25), ZoneOffset.UTC));
        enabledRecovery.afterSingletonsInstantiated();
        assertEquals(2, resumedCount.get(), "第 1 次窗口内快速崩溃计入计数 1/2，允许有界续跑");

        sessions.publish(sessionId, "run_crash_3", new RunStarted("运行 3"));
        runRepo.started("run_crash_3", sessionId, t0.plusSeconds(30));
        enabledRecovery.withClock(Clock.fixed(t0.plusSeconds(35), ZoneOffset.UTC));
        enabledRecovery.afterSingletonsInstantiated();
        assertEquals(2, resumedCount.get(), "第 2 次窗口内快速崩溃必须触发 GoalResumeCircuitBreaker 熔断，禁止第 3 次自动续跑");
        assertEquals(SessionStatus.INTERRUPTED, sessions.find(sessionId).orElseThrow().status());
    }

    @Test
    void agentRunServiceKeepsManagedServicesAcrossRunCompletion() throws Exception {
        writeLoopbackTestServer(workspace.resolve("RunServiceServer.java"));
        JsonMapper mapper = JsonMapper.builder().build();
        PilotDataDir dataDir = new PilotDataDir(workspace.resolve(".pilot").toString());
        SessionService sessions = new SessionService(Clock.systemUTC(), new InMemorySessionRepository());
        String sessionId = sessions.createSession("run-service-cleanup", workspace.toString()).id();
        AgentProperties properties = testProperties(PermissionMode.AUTO, false);
        RunSnapshotService snapshots = new RunSnapshotService(mapper, dataDir);
        WorkspaceToolFactory factory =
            new WorkspaceToolFactory(properties, new WebSearchProperties(false, "", "", ""), snapshots, mapper);
        TaskControlService taskControls = new TaskControlService(mapper, dataDir);
        InMemoryPlanRepository plans = new InMemoryPlanRepository();
        RunRegistry registry = new RunRegistry();
        AtomicReference<Long> startedPid = new AtomicReference<>();
        ModelClient model = managedServiceE2eModel(startedPid);

        try (CommandTaskManager commandTasks = new CommandTaskManager(workspace.resolve(".pilot/commands"), mapper);
            ServiceHarness harness = new ServiceHarness(commandTasks)) {
            AgentRunPreparation preparation =
                new AgentRunPreparation(sessions, factory, properties, taskControls, commandTasks, snapshots, plans,
                    mapper, new SkillService(new SkillProperties(false, null), properties, dataDir));
            preparation.setServiceHarness(harness);
            AgentRunService service =
                new AgentRunService(sessions, model, factory, new PolicyPermissionGate(PermissionMode.AUTO),
                    new InMemoryApprovalBroker(Duration.ofSeconds(10)), properties, stubModelSettings("stub"),
                    snapshots, registry, new TrackingRunRepository(), new InMemoryConversationRepository(), plans,
                    mapper, dataDir, new QueuedMessageRepository(), new RunMetrics(), taskControls, commandTasks,
                    preparation, new DeferredToolRegistry(), null, null, null);
            service.setServiceHarness(harness);

            CountDownLatch done = new CountDownLatch(1);
            sessions.subscribe(sessionId, 0L, envelope -> {
                if (envelope.payload() instanceof RunCompleted || envelope.payload() instanceof RunEnded
                    || envelope.payload() instanceof RunFailed) {
                    done.countDown();
                }
            });
            String runId = service.claimRun(sessionId).orElseThrow();
            RunSubmissionService.start(sessions, service, sessionId, runId, "启动服务并跑 E2E 验证", List.of(), List.of(), null,
                null);
            assertTrue(done.await(30, TimeUnit.SECONDS), "AgentRunService 运行应在 30 秒内完成");
            awaitRunRelease(registry, sessionId);

            assertNotNull(startedPid.get(), "本轮应成功启动受管服务并获得 PID");
            assertTrue(startedPid.get() > 0);
            assertEquals(1, harness.list(sessionId).size(), "受管服务应跨运行保留给同一会话继续使用");
            assertTrue(ProcessHandle.of(startedPid.get()).map(ProcessHandle::isAlive).orElse(false),
                "运行结束后服务进程不应被自动回收");
            assertTrue(
                Files.isRegularFile(workspace.resolve(".pilot/workflows").resolve(sessionId).resolve("e2e-report.md")),
                "应生成落盘的 E2E 验收报告");
            assertEquals(1, harness.stopBySession(sessionId), "会话清理时才回收受管服务");
            assertTrue(harness.list(sessionId).isEmpty());
            assertProcessExited(startedPid.get());
            service.shutdown();
        }
    }

    @Test
    void browserAssertionExecutorFailsClosedOnSnapshotErrorAndBlockedInspect() {
        PathValidator paths = new PathValidator(workspace);

        // 1. snapshot 返回非不可用错误（如页面崩溃/超时）时，即使 expectVisibleText 为空也必须判 FAIL 且 reachable=false
        BrowserBackend crashedSnapshotBackend = mock(BrowserBackend.class);
        when(crashedSnapshotBackend.availability()).thenReturn(Availability.ready());
        when(crashedSnapshotBackend.currentUrl(anyString())).thenReturn("http://127.0.0.1:4173/");
        when(crashedSnapshotBackend.execute(anyString(), any(), any(Duration.class))).thenAnswer(inv -> {
            String op = String.valueOf(((Map<?, ?>)inv.getArgument(1)).get("op"));
            if ("snapshot".equals(op)) {
                throw new IllegalStateException("renderer crashed while capturing DOM");
            }
            return new BrowserBackend.Reply("ok", null, Map.of("url", "http://127.0.0.1:4173/"));
        });
        E2eSpecRunner.BrowserAssertionExecutor crashedExec = E2eRuntimeAdapters
            .browserAssertionExecutor(crashedSnapshotBackend, "ses_fail_snap", "run_1", paths, null, null);
        E2eSpecRunner.BrowserAssertionResult crashedRes =
            crashedExec.execute(new E2eAcceptanceSpec.BrowserAssertionCheck("http://127.0.0.1:4173/", List.of(),
                List.of(), true, true, true, true, false), Duration.ofSeconds(10));
        assertTrue(crashedRes.available());
        assertFalse(crashedRes.reachable(), "snapshot 非不可用报错必须直接判为页面不可达失败，绝不能吞错放行");
        assertTrue(crashedRes.detail().contains("renderer crashed"), crashedRes.detail());

        // 2. inspect(layout=true) 返回 blocked 且 layoutPass=null（且无 ERROR: 前缀）时，layoutPassed 必须为 false
        BrowserBackend blockedInspectBackend = mock(BrowserBackend.class);
        when(blockedInspectBackend.availability()).thenReturn(Availability.ready());
        when(blockedInspectBackend.currentUrl(anyString())).thenReturn("http://127.0.0.1:4173/login");
        when(blockedInspectBackend.execute(anyString(), any(), any(Duration.class))).thenAnswer(inv -> {
            String op = String.valueOf(((Map<?, ?>)inv.getArgument(1)).get("op"));
            if ("snapshot".equals(op)) {
                return new BrowserBackend.Reply("Login Form", null, Map.of("url", "http://127.0.0.1:4173/login",
                    "consoleErrors", 0, "pageErrors", 0, "failedRequests", 0));
            }
            if ("inspect".equals(op)) {
                return new BrowserBackend.Reply("敏感页面已拦截", null,
                    Map.of("url", "http://127.0.0.1:4173/login", "blocked", true));
            }
            return new BrowserBackend.Reply("ok", null, Map.of("url", "http://127.0.0.1:4173/login"));
        });
        E2eSpecRunner.BrowserAssertionExecutor blockedExec = E2eRuntimeAdapters
            .browserAssertionExecutor(blockedInspectBackend, "ses_fail_insp", "run_2", paths, null, null);
        E2eSpecRunner.BrowserAssertionResult blockedRes =
            blockedExec.execute(new E2eAcceptanceSpec.BrowserAssertionCheck("http://127.0.0.1:4173/login",
                List.of("Login Form"), List.of(), true, true, true, true, false), Duration.ofSeconds(10));
        assertTrue(blockedRes.available());
        assertFalse(blockedRes.layoutPassed(), "inspect 返回 blocked 或 layoutPass=null 时必须判布局不通过");
    }

    @Test
    void browserAssertionExecutorExecutesMultiStepJourneyAndVerifiesReloadPersistence() {
        PathValidator paths = new PathValidator(workspace);
        List<Map<String, Object>> recorded = new ArrayList<>();
        AtomicInteger closedSessions = new AtomicInteger();
        StubLoopbackBrowserBackend backend =
            new StubLoopbackBrowserBackend("Todo Saved: Alpha-99", 0, 0, 0, true, closedSessions) {
                @Override
                public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
                    recorded.add(Map.copyOf(command));
                    return super.execute(sessionId, command, timeout);
                }
            };

        List<E2eAcceptanceSpec.BrowserAction> journey = List.of(
            new E2eAcceptanceSpec.BrowserAction("fill", "#todo-input", null, null, null, "Alpha-99", null, null, null,
                null, null),
            new E2eAcceptanceSpec.BrowserAction("select", "#priority", null, null, null, null, null, List.of("high"),
                null, null, null),
            new E2eAcceptanceSpec.BrowserAction("click", null, "保存条目", "button", true, null, null, null, null, null,
                null),
            new E2eAcceptanceSpec.BrowserAction("press", null, null, null, null, null, "Enter", null, null, null, null),
            new E2eAcceptanceSpec.BrowserAction("wait", "#todo-list", null, null, null, "Alpha-99", null, null, null,
                "visible", 2500),
            new E2eAcceptanceSpec.BrowserAction("navigate", null, null, null, null, null, null, null,
                "http://127.0.0.1:4173/todos", null, null));

        E2eAcceptanceSpec.BrowserAssertionCheck check =
            new E2eAcceptanceSpec.BrowserAssertionCheck("http://127.0.0.1:4173/", List.of("Todo Saved: Alpha-99"),
                List.of("ERR"), true, true, true, true, true, journey);
        E2eSpecRunner.BrowserAssertionResult result =
            E2eRuntimeAdapters.browserAssertionExecutor(backend, "ses_journey", "run_j1", paths, null, null)
                .execute(check, Duration.ofSeconds(15));

        assertTrue(result.available() && result.reachable() && result.layoutPassed() && result.reloadPersisted(),
            result.detail());
        assertEquals(0, result.consoleErrors() + result.pageErrors() + result.failedRequests());
        assertEquals(1, closedSessions.get(), "多步旅程结束后必须关闭隔离浏览器会话");
        assertEquals(List.of("navigate", "fill", "select", "click", "press", "wait", "navigate", "snapshot", "inspect",
            "reload", "snapshot", "inspect"), recorded.stream().map(cmd -> String.valueOf(cmd.get("op"))).toList());
        assertEquals("#todo-input", recorded.get(1).get("selector"));
        assertEquals("Alpha-99", recorded.get(1).get("text"));
        assertEquals(List.of("high"), recorded.get(2).get("values"));
        assertEquals("保存条目", recorded.get(3).get("targetText"));
        assertEquals("button", recorded.get(3).get("role"));
        assertEquals(Boolean.TRUE, recorded.get(3).get("exact"));
        assertEquals("Enter", recorded.get(4).get("key"));
        assertEquals("Alpha-99", recorded.get(5).get("text"));
        assertEquals("#todo-list", recorded.get(5).get("selector"));
        assertEquals("visible", recorded.get(5).get("state"));
        assertEquals(2500L, ((Number)recorded.get(5).get("ms")).longValue());
        assertEquals("http://127.0.0.1:4173/todos", recorded.get(6).get("url"));
    }

    @Test
    void browserAssertionExecutorFailsFastOnStepErrorAndNeverWashesOutMidJourneyErrors() {
        PathValidator paths = new PathValidator(workspace);
        List<String> failFastOps = new ArrayList<>();
        StubLoopbackBrowserBackend failingStepBackend =
            new StubLoopbackBrowserBackend("ok", 0, 0, 0, true, new AtomicInteger()) {
                @Override
                public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
                    String op = String.valueOf(command.get("op"));
                    failFastOps.add(op);
                    if ("click".equals(op)) {
                        throw new BrowserException("button #missing not found");
                    }
                    return super.execute(sessionId, command, timeout);
                }
            };
        E2eAcceptanceSpec.BrowserAssertionCheck failFastCheck = new E2eAcceptanceSpec.BrowserAssertionCheck(
            "http://127.0.0.1:4173/", List.of(), List.of(), true, true, true, true, false,
            List.of(
                new E2eAcceptanceSpec.BrowserAction("fill", "#in", null, null, null, "v", null, null, null, null, null),
                new E2eAcceptanceSpec.BrowserAction("click", "#missing", null, null, null, null, null, null, null, null,
                    null),
                new E2eAcceptanceSpec.BrowserAction("press", null, null, null, null, null, "Enter", null, null, null,
                    null)));
        E2eSpecRunner.BrowserAssertionResult failFastRes =
            E2eRuntimeAdapters.browserAssertionExecutor(failingStepBackend, "ses_ff", "run_ff", paths, null, null)
                .execute(failFastCheck, Duration.ofSeconds(10));
        assertTrue(failFastRes.available());
        assertFalse(failFastRes.reachable(), "单步交互失败必须立即 fail-fast 判定失败");
        assertTrue(failFastRes.detail().contains("#2") && failFastRes.detail().contains("click")
            && failFastRes.detail().contains("#missing"), failFastRes.detail());
        assertEquals(List.of("navigate", "fill", "click"), failFastOps, "单步失败后绝不能继续执行后续步骤或 snapshot");

        // 防御性校验：即使绕过 E2eSpecRunner 直接调用执行器，非回环 navigate 动作也必须立即拦截
        E2eAcceptanceSpec.BrowserAssertionCheck ssrfCheck =
            new E2eAcceptanceSpec.BrowserAssertionCheck("http://127.0.0.1:4173/", List.of(), List.of(), true, true,
                true, true, false, List.of(new E2eAcceptanceSpec.BrowserAction("navigate", null, null, null, null, null,
                    null, null, "https://evil.example.com/exfil", null, null)));
        E2eSpecRunner.BrowserAssertionResult ssrfRes = E2eRuntimeAdapters
            .browserAssertionExecutor(new StubLoopbackBrowserBackend("ok", 0, 0, 0, true, new AtomicInteger()),
                "ses_ssrf", "run_ssrf", paths, null, null)
            .execute(ssrfCheck, Duration.ofSeconds(10));
        assertFalse(ssrfRes.reachable(), "非回环 navigate 动作必须被防御性拦截");
        assertTrue(ssrfRes.detail().contains("#1") && ssrfRes.detail().contains("navigate"), ssrfRes.detail());

        // 中途交互步产生 consoleErrors 时，后续干净步骤与刷新绝不可洗白错误计数
        StubLoopbackBrowserBackend dirtyMidStepBackend =
            new StubLoopbackBrowserBackend("Done", 0, 0, 0, true, new AtomicInteger()) {
                @Override
                public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
                    if ("click".equals(command.get("op"))) {
                        return new Reply("clicked", null, Map.of("url", "http://127.0.0.1:4173/", "consoleErrors", 2,
                            "pageErrors", 1, "failedRequests", 0));
                    }
                    return super.execute(sessionId, command, timeout);
                }
            };
        E2eAcceptanceSpec.BrowserAssertionCheck dirtyCheck = new E2eAcceptanceSpec.BrowserAssertionCheck(
            "http://127.0.0.1:4173/", List.of("Done"), List.of(), true, true, true, true, true,
            List.of(
                new E2eAcceptanceSpec.BrowserAction("click", "#submit", null, null, null, null, null, null, null, null,
                    null),
                new E2eAcceptanceSpec.BrowserAction("wait", null, null, null, null, null, null, null, null, null,
                    100)));
        E2eSpecRunner.BrowserAssertionResult dirtyRes = E2eRuntimeAdapters
            .browserAssertionExecutor(dirtyMidStepBackend, "ses_dirty", "run_dirty", paths, null, null)
            .execute(dirtyCheck, Duration.ofSeconds(10));
        assertEquals(2, dirtyRes.consoleErrors(), "中途步骤产生的 consoleErrors 绝不能被后续干净步骤或刷新洗白");
        assertEquals(1, dirtyRes.pageErrors(), "中途步骤产生的 pageErrors 绝不能被后续干净步骤或刷新洗白");
    }

    private static String currentJavaBinary() {
        return Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java").toString();
    }

    private AgentProperties testProperties(PermissionMode mode, boolean goalModeEnabled) {
        return new AgentProperties(workspace.toString(), mode, 10, 3, 5, 30, 1, 60_000, false, goalModeEnabled, null,
            null, null, null, null, null, null, null, null, null);
    }

    private static ModelSettings stubModelSettings(String modelName) {
        return new ModelSettings(new ModelProperties("k", "https://api.example.com/v1", modelName, List.of()),
            new InMemorySettingsStore());
    }

    private BrowserRuntime mockUploadBrowserRuntime(AtomicInteger uploadCount) {
        BrowserRuntime runtime = mock(BrowserRuntime.class);
        when(runtime.availability()).thenReturn(Availability.ready());
        when(runtime.currentUrl(anyString())).thenReturn("http://127.0.0.1:5173/dashboard");
        when(runtime.execute(anyString(), any(), any(Duration.class))).thenAnswer(inv -> {
            Map<String, Object> cmd = inv.getArgument(1);
            if ("upload".equals(cmd.get("op"))) {
                uploadCount.incrementAndGet();
            }
            return new BrowserBackend.Reply("ok", null, Map.of("url", "http://127.0.0.1:5173/dashboard"));
        });
        return runtime;
    }

    private AgentRunPreparation buildFencePreparation(SessionService sessions, TaskControlService taskControls,
        CommandTaskManager commandTasks, ServiceHarness harness, PilotDataDir dataDir, JsonMapper mapper,
        BrowserRuntime runtime) {
        AgentProperties properties = testProperties(PermissionMode.AUTO_EDIT, true);
        WorkspaceToolFactory factory = new WorkspaceToolFactory(properties, new WebSearchProperties(false, "", "", ""),
            new RunSnapshotService(mapper, dataDir), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(sessions, factory, properties, taskControls,
            commandTasks, new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));
        preparation.setServiceHarness(harness);
        preparation.setBrowserServices(runtime, null, new BrowserHandoffBroker());
        PermissionSettings permSettings = mock(PermissionSettings.class);
        when(permSettings.mode()).thenReturn(PermissionMode.AUTO_EDIT);
        preparation.setPermissionExtensions(new EffectivePermissionResolver(permSettings, null, sessions, null), null);
        return preparation;
    }

    private static ModelClient uploadCheckChildModel() {
        AtomicInteger childTurn = new AtomicInteger();
        return (msgs, defs) -> switch (childTurn.getAndIncrement()) {
            case 0 -> new ModelResponse("", List.of(new ToolCall("u1", ToolNames.BROWSER,
                Map.of("action", "upload", "selector", "#f", "files", List.of("fixture.txt")))));
            case 1 -> new ModelResponse("", List.of(new ToolCall("u2", ToolNames.BROWSER,
                Map.of("action", "upload", "selector", "#f", "files", List.of(".env")))));
            default -> new ModelResponse("done", List.of());
        };
    }

    private static ModelClient managedServiceE2eModel(AtomicReference<Long> startedPid) {
        String javaBin = currentJavaBinary();
        AtomicInteger turn = new AtomicInteger();
        return (messages, defs) -> {
            int t = turn.getAndIncrement();
            if (t == 0) {
                return new ModelResponse("",
                    List.of(new ToolCall("svc_start", ToolNames.MANAGE_SERVICE,
                        Map.of("action", "start", "name", "run-api", "command", javaBin + " RunServiceServer.java",
                            "autoPort", true, "readyUrl", "http://127.0.0.1:${PORT}/health"))));
            }
            if (t == 1) {
                String toolOut = messages.stream().filter(m -> "tool".equals(m.role())).map(Message::content)
                    .reduce((a, b) -> b).orElse("");
                startedPid.set(extractLong(PID_LINE, toolOut));
                int port = extractInt(PORT_LINE, toolOut);
                Map<String, Object> spec =
                    Map.of("name", "run-reap-check", "scenarios", List.of(Map.of("id", "h1", "name", "health", "type",
                        "http", "http", Map.of("url", "http://127.0.0.1:" + port + "/health", "expectStatus", 200))));
                return new ModelResponse("",
                    List.of(new ToolCall("e2e_1", ToolNames.RUN_E2E_SPEC, Map.of("spec", spec))));
            }
            return new ModelResponse("服务启动并完成 E2E 验证。", List.of());
        };
    }

    private static void awaitRunRelease(RunRegistry registry, String sessionId) throws InterruptedException {
        long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (registry.activeRun(sessionId).isPresent() && System.nanoTime() < waitDeadline) {
            Thread.sleep(25L);
        }
        assertTrue(registry.activeRun(sessionId).isEmpty(), "运行槽位应在 worker 收尾后释放");
    }

    private static void writeLoopbackTestServer(Path file) throws IOException {
        String className = file.getFileName().toString().replace(".java", "");
        String code = """
            import com.sun.net.httpserver.HttpServer;
            import java.io.OutputStream;
            import java.net.InetSocketAddress;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Path;

            public class %s {
                public static void main(String[] args) throws Exception {
                    int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "0"));
                    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                    server.createContext("/health", ex -> {
                        byte[] body = "{\\"status\\":\\"ok\\"}".getBytes(StandardCharsets.UTF_8);
                        ex.getResponseHeaders().add("Content-Type", "application/json");
                        ex.sendResponseHeaders(200, body.length);
                        try (OutputStream out = ex.getResponseBody()) { out.write(body); }
                    });
                    server.createContext("/items", ex -> {
                        Path dataFile = Path.of("data", "items.json");
                        Files.createDirectories(dataFile.getParent());
                        String payload = "{\\"saved\\":\\"alpha\\"}";
                        Files.writeString(dataFile, payload, StandardCharsets.UTF_8);
                        byte[] body = "{\\"ok\\":true,\\"saved\\":\\"alpha\\"}".getBytes(StandardCharsets.UTF_8);
                        ex.getResponseHeaders().add("Content-Type", "application/json");
                        ex.sendResponseHeaders(200, body.length);
                        try (OutputStream out = ex.getResponseBody()) { out.write(body); }
                    });
                    server.createContext("/", ex -> {
                        byte[] body = "<html><body><h1>Pilot E2E Dashboard</h1><p>Saved=alpha</p></body></html>"
                            .getBytes(StandardCharsets.UTF_8);
                        ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                        ex.sendResponseHeaders(200, body.length);
                        try (OutputStream out = ex.getResponseBody()) { out.write(body); }
                    });
                    server.start();
                    Thread.sleep(600_000L);
                }
            }
            """.formatted(className);
        Files.writeString(file, code, StandardCharsets.UTF_8);
    }

    private static int extractInt(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        assertTrue(m.find(), "未匹配到整数模式 " + pattern + "，原文：\n" + text);
        return Integer.parseInt(m.group(1));
    }

    private static long extractLong(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        assertTrue(m.find(), "未匹配到长整数模式 " + pattern + "，原文：\n" + text);
        return Long.parseLong(m.group(1));
    }

    private static void assertProcessExited(long pid) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            boolean alive = ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
            if (!alive) {
                return;
            }
            Thread.sleep(50L);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),
            "受管服务子进程 PID=" + pid + " 在回收后仍存活（进程泄漏）");
    }

    private static final class StubPassingTestTool implements Tool, ProducesCheck {
        @Override
        public String name() {
            return "stub_test";
        }

        @Override
        public String description() {
            return "stub passing unit test";
        }

        @Override
        public Map<String, Object> parameters() {
            return Map.of("type", "object", "properties", Map.of());
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public String execute(Map<String, Object> args) {
            return "退出码: 0";
        }

        @Override
        public String checkSummary(ToolCall call, String result) {
            return "mvn test → exit 0";
        }
    }

    private static class StubLoopbackBrowserBackend implements BrowserBackend {
        private final String pageText;
        private final int consoleErrors;
        private final int pageErrors;
        private final int failedRequests;
        private final boolean layoutPass;
        private final AtomicInteger closedSessions;
        private volatile String lastUrl = "http://127.0.0.1:4173/";

        StubLoopbackBrowserBackend(String pageText, int consoleErrors, int pageErrors, int failedRequests,
            boolean layoutPass, AtomicInteger closedSessions) {
            this.pageText = pageText;
            this.consoleErrors = consoleErrors;
            this.pageErrors = pageErrors;
            this.failedRequests = failedRequests;
            this.layoutPass = layoutPass;
            this.closedSessions = closedSessions;
        }

        @Override
        public Availability availability() {
            return Availability.ready();
        }

        @Override
        public String currentUrl(String sessionId) {
            return lastUrl;
        }

        @Override
        public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
            String op = String.valueOf(command.get("op"));
            if ("navigate".equals(op) && command.get("url") != null) {
                lastUrl = String.valueOf(command.get("url"));
                return new Reply("已打开 " + lastUrl, null, Map.of("url", lastUrl));
            }
            if ("reload".equals(op)) {
                return new Reply("已刷新 " + lastUrl, null, Map.of("url", lastUrl));
            }
            if ("snapshot".equals(op) || "observe".equals(op)) {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("url", lastUrl);
                meta.put("consoleErrors", consoleErrors);
                meta.put("pageErrors", pageErrors);
                meta.put("failedRequests", failedRequests);
                return new Reply(pageText, null, meta);
            }
            if ("inspect".equals(op)) {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("url", lastUrl);
                meta.put("consoleErrors", consoleErrors);
                meta.put("pageErrors", pageErrors);
                meta.put("failedRequests", failedRequests);
                meta.put("layoutPass", layoutPass);
                return new Reply(layoutPass ? "DOM 和运行时检查通过" : "浏览器布局检查未通过", null, meta);
            }
            return new Reply("ok", null, Map.of("url", lastUrl));
        }

        @Override
        public void closeSession(String sessionId) {
            closedSessions.incrementAndGet();
        }
    }

    private static final class TrackingRunRepository implements RunRepository {
        private final Map<String, String> running = new LinkedHashMap<>();

        @Override
        public synchronized void started(String runId, String sessionId, Instant at) {
            running.put(runId, sessionId);
        }

        @Override
        public synchronized void finished(String runId, String status, Instant at) {
            running.remove(runId);
        }

        @Override
        public synchronized List<InterruptedRun> markInterrupted(Instant at) {
            List<InterruptedRun> interrupted =
                running.entrySet().stream().map(entry -> new InterruptedRun(entry.getKey(), entry.getValue())).toList();
            running.clear();
            return interrupted;
        }
    }
}
