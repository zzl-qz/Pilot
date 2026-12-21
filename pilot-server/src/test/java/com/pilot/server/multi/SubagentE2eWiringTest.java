package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.ManageServiceTool;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.core.util.HostOs;
import com.pilot.core.verify.E2eSpecRunner;
import com.pilot.core.verify.RunE2eSpecTool;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 子代理 E2E 工具透传（{@code manage_service} + {@code run_e2e_spec}）与零泄漏回收单测：
 * 1) 只读/Plan/无命令权限子代理绝不注册 E2E 工具且权限门禁拦截；
 * 2) 非只读实现/验证子代理在独立工作目录中可执行真实回环服务与 E2E 契约（含浏览器透传与优雅 unavailable 降级）；
 * 3) 子代理正常退出、异常崩溃或后台取消时，其拉起的本地服务均通过 {@code stopByRun} 100% 回收，不泄漏进程且不误伤父会话服务。
 */
class SubagentE2eWiringTest {
    private static final Pattern PORT_PATTERN = Pattern.compile("^端口:\\s*(\\d+)", Pattern.MULTILINE);
    private static final Pattern PID_PATTERN = Pattern.compile("^PID:\\s*(\\d+)", Pattern.MULTILINE);

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = JsonMapper.builder().build();

    @Test
    void readOnlyAndPlanSubagentsNeverReceiveE2eToolsAndPermissionGateDenies() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-readonly"));
        try (HarnessEnv env = HarnessEnv.create(tempDir, workspace, mapper)) {
            AgentProfileCatalog builtins = AgentProfileCatalog.scanWithBuiltins(List.of());
            for (String role : List.of("explorer", "reviewer", "verifier", "")) {
                List<String> seenTools = new ArrayList<>();
                ModelClient model = (messages, defs) -> {
                    defs.stream().map(ToolDefinition::name).forEach(seenTools::add);
                    return new ModelResponse("只读检查完成", List.of());
                };
                SubagentService.RunContext ctx =
                    env.runContext("ses_ro", "run_ro", workspace, model, false, builtins, SubagentE2eSupport.NONE);
                ToolResult result = env.subagents.spawn(ctx,
                    new SubagentService.SpawnRequest("检查代码", role, role, "read", "none", false, "none", "", ""));
                assertFalse(result.text().startsWith("ERROR:"), role + ": " + result.text());
                assertFalse(seenTools.contains(ToolNames.MANAGE_SERVICE), "只读子代理 " + role + " 绝不能暴露 manage_service");
                assertFalse(seenTools.contains(ToolNames.RUN_E2E_SPEC), "只读子代理 " + role + " 绝不能暴露 run_e2e_spec");
            }

            // Plan 模式下即使派生只读探索子代理也不得拿到 E2E 工具，且可写派生直接拒绝
            List<String> planSeen = new ArrayList<>();
            ModelClient planModel = (messages, defs) -> {
                defs.stream().map(ToolDefinition::name).forEach(planSeen::add);
                return new ModelResponse("规划只读分析完成", List.of());
            };
            SubagentService.RunContext planCtx =
                env.runContext("ses_plan", "run_plan", workspace, planModel, true, builtins, SubagentE2eSupport.NONE);
            ToolResult planRead = env.subagents.spawn(planCtx,
                new SubagentService.SpawnRequest("分析模块", "explorer", "exp", "read", "none", false, "none", "", ""));
            assertFalse(planRead.text().startsWith("ERROR:"), planRead.text());
            assertFalse(planSeen.contains(ToolNames.MANAGE_SERVICE));
            assertFalse(planSeen.contains(ToolNames.RUN_E2E_SPEC));

            // 权限边界：只读、无命令能力可写、显式 denyTools 均不得放行
            AgentScope readOnlyScope = AgentScope.readOnly(List.of(), List.of());
            AgentScope editOnlyWritable = AgentScope.readWrite(List.of(), List.of())
                .withTools(List.of(ToolNames.READ_FILE, ToolNames.EDIT_FILE), List.of());
            AgentScope deniedWritable = AgentScope.readWrite(List.of(), List.of()).withTools(List.of(),
                List.of(ToolNames.MANAGE_SERVICE, ToolNames.RUN_E2E_SPEC));
            assertFalse(SubagentPolicySupport.allowsE2eTool(readOnlyScope, ToolNames.MANAGE_SERVICE));
            assertFalse(SubagentPolicySupport.allowsE2eTool(readOnlyScope, ToolNames.RUN_E2E_SPEC));
            assertFalse(SubagentPolicySupport.allowsE2eTool(editOnlyWritable, ToolNames.MANAGE_SERVICE));
            assertFalse(SubagentPolicySupport.allowsE2eTool(editOnlyWritable, ToolNames.RUN_E2E_SPEC));
            assertFalse(SubagentPolicySupport.allowsE2eTool(deniedWritable, ToolNames.MANAGE_SERVICE));
            assertFalse(SubagentPolicySupport.allowsE2eTool(deniedWritable, ToolNames.RUN_E2E_SPEC));

            PermissionGate roGate = SubagentService.scopedPermissionGate(new PolicyPermissionGate(PermissionMode.AUTO),
                readOnlyScope, "ro");
            ManageServiceTool serviceTool = new ManageServiceTool(env.harness, new PathValidator(workspace), "ses_ro");
            RunE2eSpecTool specTool = new RunE2eSpecTool(workspace, "ses_ro");
            assertEquals(PermissionDecision.DENY, roGate
                .check(new ToolCall("c1", ToolNames.MANAGE_SERVICE, Map.of("action", "list")), serviceTool).decision());
            assertEquals(PermissionDecision.DENY, roGate
                .check(new ToolCall("c2", ToolNames.RUN_E2E_SPEC, Map.of("specPath", "smoke")), specTool).decision());
        }
    }

    @Test
    void writableSubagentRunsManageServiceAndE2eSpecInOwnWorkdirAndReapsOnNormalExit() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-write-e2e"));
        writeLoopbackServer(workspace.resolve("SubServer.java"));
        String javaBin = currentJavaBinary();

        try (HarnessEnv env = HarnessEnv.create(tempDir, workspace, mapper)) {
            // 先在父会话拉起同名服务，确认子代理独立作用域不会误杀父服务
            ManageServiceTool parentService =
                new ManageServiceTool(env.harness, new PathValidator(workspace), "ses_parent").withRunId("run_parent")
                    .withSandboxEnabled(() -> false);
            String parentStart = parentService
                .execute(new ManageServiceTool.Args("start", "app", javaBin + " SubServer.java", null, null, true,
                    "PORT", null, "http://127.0.0.1:${PORT}/health", null, null, 20, null, null, null, null));
            assertTrue(parentStart.contains("状态: READY"), parentStart);
            long parentPid = extractLong(PID_PATTERN, parentStart);

            // 父会话启用浏览器断言时，透传真实浏览器断言执行器到子代理
            AtomicInteger browserCalls = new AtomicInteger();
            SubagentE2eSupport parentE2e = new SubagentE2eSupport(env.harness,
                (svcSession, subRun, childPaths, sbEnabled, sbMode) -> new E2eSpecRunner(
                    (dir, argv, timeout) -> runDirectArgv(env.commandTasks, svcSession, childPaths, dir, argv),
                    (check, timeout) -> {
                        browserCalls.incrementAndGet();
                        return new E2eSpecRunner.BrowserAssertionResult(true, true, "Subagent OK marker=hello", 0, 0, 0,
                            true, true, "browser ok");
                    }));

            AgentProfileCatalog catalog = qaRunnerCatalog();
            AtomicInteger step = new AtomicInteger();
            AtomicReference<Long> childPidRef = new AtomicReference<>();
            AtomicReference<String> e2eOutputRef = new AtomicReference<>();
            ModelClient model = (messages, defs) -> {
                int n = step.incrementAndGet();
                if (n == 1) {
                    assertTrue(defs.stream().anyMatch(d -> ToolNames.MANAGE_SERVICE.equals(d.name())),
                        "非只读验证子代理必须拿到 manage_service");
                    assertTrue(defs.stream().anyMatch(d -> ToolNames.RUN_E2E_SPEC.equals(d.name())),
                        "非只读验证子代理必须拿到 run_e2e_spec");
                    return new ModelResponse("",
                        List.of(new ToolCall("s1", ToolNames.MANAGE_SERVICE,
                            Map.of("action", "start", "name", "app", "command", javaBin + " SubServer.java", "autoPort",
                                true, "readyUrl", "http://127.0.0.1:${PORT}/health", "readyTimeoutSeconds", 20))));
                }
                if (n == 2) {
                    String startOut = lastToolOutput(messages);
                    assertTrue(startOut.contains("状态: READY"), startOut);
                    int port = extractInt(PORT_PATTERN, startOut);
                    childPidRef.set(extractLong(PID_PATTERN, startOut));
                    return new ModelResponse("",
                        List.of(new ToolCall("e1", ToolNames.RUN_E2E_SPEC, Map.of("spec", smokeSpec(port, javaBin)))));
                }
                e2eOutputRef.set(lastToolOutput(messages));
                // 故意不显式调用 stop，验证子代理退出时 finally 自动 stopByRun 回收
                return new ModelResponse("端到端契约全部通过。", List.of());
            };

            SubagentService.RunContext ctx =
                env.runContext("ses_parent", "run_parent", workspace, model, false, catalog, parentE2e);
            ToolResult result = env.subagents.spawn(ctx, new SubagentService.SpawnRequest("启动服务并跑 E2E", "qa-runner",
                "qa", "write", "none", false, "none", "", ""));
            assertFalse(result.text().startsWith("ERROR:"), result.text());
            assertTrue(e2eOutputRef.get().contains("E2E 验收结果 [subagent-smoke]: PASS（通过 4/4"), e2eOutputRef.get());
            assertTrue(result.checks().contains("run_e2e_spec subagent-smoke → exit 0"),
                "子代理 E2E 检查应上报: " + result.checks());
            assertEquals(1, browserCalls.get(), "父会话启用浏览器时必须透传浏览器断言执行器");

            long childPid = childPidRef.get();
            assertProcessExited(childPid);
            String agentId = extractLine(result.text(), "agent_id: ");
            assertTrue(env.harness.list(agentId).isEmpty(), "子代理退出后服务表必须清空");

            // 父会话的同名服务必须完好运行，未被子代理回收误伤
            assertTrue(ProcessHandle.of(parentPid).map(ProcessHandle::isAlive).orElse(false), "父会话同名服务不应被子代理停止");
            assertEquals(1, env.harness.stopByRun("ses_parent", "run_parent"));
            assertProcessExited(parentPid);
        }
    }

    private AgentProfileCatalog qaRunnerCatalog() throws Exception {
        Path agentsDir = Files.createDirectories(tempDir.resolve("agents"));
        Files.writeString(agentsDir.resolve("qa-runner.md"), """
            ---
            name: qa-runner
            description: 非只读端到端验证子代理
            tools: [read_file, run_command]
            writable: true
            isolation: none
            ---
            负责启动本地服务并执行端到端验收契约。
            """, StandardCharsets.UTF_8);
        AgentProfileCatalog catalog = AgentProfileCatalog.scanWithBuiltins(List.of(agentsDir));
        assertTrue(catalog.find("qa-runner").isPresent());
        return catalog;
    }

    private static Map<String, Object> smokeSpec(int port, String javaBin) {
        return Map.of("name", "subagent-smoke", "scenarios",
            List.of(
                Map.of("id", "http-ping", "name", "回环接口校验", "type", "http", "http",
                    Map.of("url", "http://127.0.0.1:" + port + "/write?v=hello", "method", "GET", "expectStatus", 200,
                        "expectBodyContains", List.of("hello"))),
                Map.of("id", "disk-check", "name", "落盘文件校验", "type", "file_persistence", "filePersistence",
                    Map.of("path", "probe.txt", "expectExists", true, "expectContains", List.of("hello"))),
                Map.of("id", "cmd-check", "name", "受限命令校验", "type", "command", "command",
                    Map.of("argv", List.of(javaBin, "-version"), "expectExitCode", 0)),
                Map.of("id", "ui-check", "name", "浏览器透传校验", "type", "browser_assertion", "browserAssertion",
                    Map.of("url", "http://127.0.0.1:" + port + "/health", "expectVisibleText", List.of("Subagent OK"),
                        "requireZeroConsoleErrors", true, "requireLayoutPassed", true))));
    }

    @Test
    void writableSubagentGracefullyDegradesBrowserToUnavailableAndBlocksCommandFences() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-degrade"));
        try (HarnessEnv env = HarnessEnv.create(tempDir, workspace, mapper)) {
            AgentProfileCatalog builtins = AgentProfileCatalog.scanWithBuiltins(List.of());
            AtomicInteger step = new AtomicInteger();
            AtomicReference<String> specOutput = new AtomicReference<>();
            AtomicReference<String> ssrfOutput = new AtomicReference<>();

            ModelClient model = (messages, defs) -> {
                int n = step.incrementAndGet();
                if (n == 1) {
                    Map<String,
                        Object> spec = Map.of("name", "degrade-check", "scenarios",
                            List.of(
                                Map.of("id", "shell-blocked", "name", "拦截 shell 注入", "type", "command", "command",
                                    Map.of("argv", List.of("sh", "-c", "echo bad"), "expectExitCode", 0)),
                                Map.of("id", "browser-unavail", "name", "无浏览器优雅降级", "type", "browser_assertion",
                                    "browserAssertion", Map.of("url", "http://127.0.0.1:9999/"))));
                    return new ModelResponse("",
                        List.of(new ToolCall("e1", ToolNames.RUN_E2E_SPEC, Map.of("spec", spec)),
                            new ToolCall("s1", ToolNames.MANAGE_SERVICE, Map.of("action", "start", "name", "ext",
                                "command", "java -version", "readyUrl", "http://example.com/health"))));
                }
                List<String> outputs =
                    messages.stream().filter(m -> "tool".equals(m.role())).map(Message::content).toList();
                specOutput.set(outputs.get(0));
                ssrfOutput.set(outputs.get(1));
                return new ModelResponse("边界校验完成", List.of());
            };

            // 不注入浏览器运行态（SubagentE2eSupport.NONE）
            SubagentService.RunContext ctx =
                env.runContext("ses_deg", "run_deg", workspace, model, false, builtins, SubagentE2eSupport.NONE);
            ToolResult result = env.subagents.spawn(ctx,
                new SubagentService.SpawnRequest("测试降级与安全边界", "", "writer", "write", "none", false, "none", "", ""));
            assertFalse(result.text().startsWith("ERROR:"), result.text());
            assertTrue(specOutput.get().contains("UNAVAILABLE") && specOutput.get().contains("浏览器运行时未启用"),
                "未启用浏览器时应优雅降级 unavailable：" + specOutput.get());
            assertTrue(specOutput.get().contains("shell") || specOutput.get().contains("FAIL"),
                "受限命令执行器必须拒绝 shell 注入：" + specOutput.get());
            assertTrue(ssrfOutput.get().contains("ERROR") || ssrfOutput.get().contains("回环")
                || ssrfOutput.get().contains("拒绝"), "外网 readyUrl 必须被拦截：" + ssrfOutput.get());

            // 校验子代理命令黑名单同样约束 manage_service(action="start")
            AgentScope denyCurlScope =
                AgentScope.readWrite(List.of(), List.of()).withCommands(List.of(), List.of("curl"));
            PermissionGate denyCurlGate = SubagentService
                .scopedPermissionGate(new PolicyPermissionGate(PermissionMode.AUTO), denyCurlScope, "qa");
            ManageServiceTool serviceTool =
                new ManageServiceTool(env.harness, new PathValidator(workspace, List.of(), denyCurlScope), "ses_deg");
            assertEquals(PermissionDecision.DENY,
                denyCurlGate.check(
                    new ToolCall("s2", ToolNames.MANAGE_SERVICE,
                        Map.of("action", "start", "name", "blocked", "command", "curl http://127.0.0.1:8080")),
                    serviceTool).decision());
        }
    }

    @Test
    void subagentCrashAndBackgroundCancellationForceStopServicesWithZeroLeak() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-reap"));
        writeLoopbackServer(workspace.resolve("SubServer.java"));
        String javaBin = currentJavaBinary();

        try (HarnessEnv env = HarnessEnv.create(tempDir, workspace, mapper)) {
            AgentProfileCatalog builtins = AgentProfileCatalog.scanWithBuiltins(List.of());

            // 场景 1：子代理拉起服务后在下一步抛出 RuntimeException 崩溃
            AtomicInteger crashStep = new AtomicInteger();
            AtomicReference<Long> crashPid = new AtomicReference<>();
            ModelClient crashingModel = (messages, defs) -> {
                if (crashStep.incrementAndGet() == 1) {
                    return new ModelResponse("",
                        List.of(new ToolCall("c1", ToolNames.MANAGE_SERVICE,
                            Map.of("action", "start", "name", "crash-svc", "command", javaBin + " SubServer.java",
                                "autoPort", true, "readyUrl", "http://127.0.0.1:${PORT}/health", "readyTimeoutSeconds",
                                20))));
                }
                String startOut = lastToolOutput(messages);
                assertTrue(startOut.contains("状态: READY"), startOut);
                crashPid.set(extractLong(PID_PATTERN, startOut));
                throw new IllegalStateException("模拟子代理执行异常");
            };

            SubagentService.RunContext crashCtx = env.runContext("ses_crash", "run_crash", workspace, crashingModel,
                false, builtins, SubagentE2eSupport.NONE);
            ToolResult crashOut = env.subagents.spawn(crashCtx,
                new SubagentService.SpawnRequest("触发崩溃回收", "", "crasher", "write", "none", false, "none", "", ""));
            assertTrue(crashOut.text().contains("MODEL_ERROR") || crashOut.text().contains("ERROR:"), crashOut.text());
            assertProcessExited(crashPid.get());
            String crashAgentId = extractLine(crashOut.text(), "agent_id: ");
            assertTrue(env.harness.list(crashAgentId).isEmpty(), "模型异常退出后受管服务表必须清空");
            assertFalse(env.commandTasks.hasRunningInWorkspace(workspace), "异常退出后工作区不得残留运行中服务");

            // 场景 2：后台子代理拉起服务后被 closeAgent 强制取消
            CountDownLatch startedLatch = new CountDownLatch(1);
            CountDownLatch holdLatch = new CountDownLatch(1);
            AtomicInteger cancelStep = new AtomicInteger();
            AtomicReference<Long> cancelPid = new AtomicReference<>();
            ModelClient blockingModel = (messages, defs) -> {
                if (cancelStep.incrementAndGet() == 1) {
                    return new ModelResponse("",
                        List.of(new ToolCall("b1", ToolNames.MANAGE_SERVICE,
                            Map.of("action", "start", "name", "cancel-svc", "command", javaBin + " SubServer.java",
                                "autoPort", true, "readyUrl", "http://127.0.0.1:${PORT}/health", "readyTimeoutSeconds",
                                20))));
                }
                String startOut = lastToolOutput(messages);
                assertTrue(startOut.contains("状态: READY"), startOut);
                cancelPid.set(extractLong(PID_PATTERN, startOut));
                startedLatch.countDown();
                try {
                    holdLatch.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new ModelResponse("已结束", List.of());
            };

            SubagentService.RunContext cancelCtx = env.runContext("ses_cancel", "run_cancel", workspace, blockingModel,
                false, builtins, SubagentE2eSupport.NONE);
            ToolResult bgStarted = env.subagents.spawn(cancelCtx,
                new SubagentService.SpawnRequest("后台起服务后取消", "", "bg-worker", "write", "none", true, "none", "", ""));
            String bgAgentId = extractLine(bgStarted.text(), "agent_id: ");
            assertTrue(startedLatch.await(25, TimeUnit.SECONDS), "后台子代理应在超时前拉起服务");
            assertTrue(ProcessHandle.of(cancelPid.get()).map(ProcessHandle::isAlive).orElse(false), "取消前服务应正在运行");

            ToolResult closed = env.subagents.closeAgent("ses_cancel", bgAgentId, true);
            assertFalse(closed.text().startsWith("ERROR:"), closed.text());
            assertProcessExited(cancelPid.get());
            assertTrue(env.harness.list(bgAgentId).isEmpty(), "取消后受管服务表必须完全清空");
            assertFalse(env.commandTasks.hasRunningInWorkspace(workspace), "取消后工作区不得残留本地服务进程");
        }
    }

    @Test
    void isolatedWorktreeWorkerRunsE2eInOwnWorkdirAndReapsServiceBeforeWorktreeCleanup() throws Exception {
        Assumptions.assumeTrue(gitAvailable(), "环境缺少 git，跳过 worktree 隔离校验");
        Path repo = Files.createDirectories(tempDir.resolve("wt-repo"));
        git(repo, "init");
        git(repo, "config", "user.email", "test@pilot.local");
        git(repo, "config", "user.name", "Pilot Test");
        writeLoopbackServer(repo.resolve("SubServer.java"));
        git(repo, "add", ".");
        git(repo, "commit", "-m", "init server");
        String javaBin = currentJavaBinary();

        try (HarnessEnv env = HarnessEnv.createWithWorktrees(tempDir, repo, mapper)) {
            AgentProfileCatalog builtins = AgentProfileCatalog.scanWithBuiltins(List.of());
            AtomicInteger step = new AtomicInteger();
            AtomicReference<Long> wtPid = new AtomicReference<>();
            AtomicReference<String> serviceWorkdir = new AtomicReference<>();
            ModelClient workerModel = (messages, defs) -> {
                int n = step.incrementAndGet();
                if (n == 1) {
                    assertTrue(defs.stream().anyMatch(d -> ToolNames.MANAGE_SERVICE.equals(d.name())),
                        "内置 worker 必须自动拿到 manage_service");
                    assertTrue(defs.stream().anyMatch(d -> ToolNames.RUN_E2E_SPEC.equals(d.name())),
                        "内置 worker 必须自动拿到 run_e2e_spec");
                    return new ModelResponse("",
                        List.of(new ToolCall("w1", ToolNames.MANAGE_SERVICE,
                            Map.of("action", "start", "name", "wt-svc", "command", javaBin + " SubServer.java",
                                "autoPort", true, "readyUrl", "http://127.0.0.1:${PORT}/health", "readyTimeoutSeconds",
                                20))));
                }
                if (n == 2) {
                    String out = lastToolOutput(messages);
                    assertTrue(out.contains("状态: READY"), out);
                    wtPid.set(extractLong(PID_PATTERN, out));
                    serviceWorkdir.set(extractLine(out, "工作目录: "));
                    int port = extractInt(PORT_PATTERN, out);
                    Map<String,
                        Object> spec = Map.of("name", "wt-smoke", "scenarios",
                            List.of(Map.of("id", "wt-http", "name", "worktree 回环服务探活", "type", "http", "http",
                                Map.of("url", "http://127.0.0.1:" + port + "/health", "method", "GET", "expectStatus",
                                    200, "expectBodyContains", List.of("ok")))));
                    return new ModelResponse("",
                        List.of(new ToolCall("w2", ToolNames.RUN_E2E_SPEC, Map.of("spec", spec))));
                }
                assertTrue(lastToolOutput(messages).contains("PASS（通过 1/1"), lastToolOutput(messages));
                return new ModelResponse("独立 worktree 验证通过。", List.of());
            };

            SubagentService.RunContext ctx =
                env.runContext("ses_wt", "run_wt", repo, workerModel, false, builtins, SubagentE2eSupport.NONE);
            ToolResult result = env.subagents.spawn(ctx, new SubagentService.SpawnRequest("在独立 worktree 启动服务并验证",
                "worker", "wt-worker", "write", "worktree", false, "none", "", ""));
            assertFalse(result.text().startsWith("ERROR:"), result.text());
            Path usedWorkdir = Path.of(serviceWorkdir.get()).toAbsolutePath().normalize();
            assertFalse(usedWorkdir.equals(repo.toAbsolutePath().normalize()),
                "worktree 子代理服务必须运行在独立 worktree 目录而非主仓: " + usedWorkdir);
            assertProcessExited(wtPid.get());
            assertFalse(env.commandTasks.hasRunningInWorkspace(usedWorkdir), "worktree 内不得残留受管服务进程");
            assertFalse(Files.exists(repo.resolve("probe.txt")), "不得污染主工作区");
        }
    }

    private static E2eSpecRunner.CommandExecutionResult runDirectArgv(CommandTaskManager tasks, String sessionId,
        PathValidator paths, Path workingDir, List<String> argv) {
        RunCommandTool.DirectArgvLaunch launch =
            RunCommandTool.prepareDirectArgv(paths, workingDir, argv, () -> false, () -> null);
        if (launch.error() != null) {
            return new E2eSpecRunner.CommandExecutionResult(-1, "", "", false, launch.error());
        }
        CommandTaskManager.Task task =
            tasks.start(sessionId, launch.displayCommand(), launch.builder(), false, 15_000L, null, false, null);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            CommandTaskManager.Task current = tasks.get(sessionId, task.taskId());
            if (current == null || (!"RUNNING".equals(current.status()) && !"STOPPING".equals(current.status()))) {
                CommandTaskManager.LogChunk logs = tasks.tail(sessionId, task.taskId(), 16_000, null);
                return new E2eSpecRunner.CommandExecutionResult(
                    current != null && current.exitCode() != null ? current.exitCode() : -1,
                    logs == null ? "" : logs.text(), "", false, "");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return new E2eSpecRunner.CommandExecutionResult(-1, "", "", true, "timeout");
    }

    private static final class HarnessEnv implements AutoCloseable {
        final CommandTaskManager commandTasks;
        final ServiceHarness harness;
        final WorkspaceToolFactory toolFactory;
        final SubagentService subagents;

        private HarnessEnv(CommandTaskManager commandTasks, ServiceHarness harness, WorkspaceToolFactory toolFactory,
            SubagentService subagents) {
            this.commandTasks = commandTasks;
            this.harness = harness;
            this.toolFactory = toolFactory;
            this.subagents = subagents;
        }

        static HarnessEnv create(Path tempDir, Path workspace, ObjectMapper mapper) {
            return build(tempDir, workspace, mapper, false);
        }

        static HarnessEnv createWithWorktrees(Path tempDir, Path workspace, ObjectMapper mapper) {
            return build(tempDir, workspace, mapper, true);
        }

        private static HarnessEnv build(Path tempDir, Path workspace, ObjectMapper mapper, boolean withWorktrees) {
            JdbcSubagentStore store = new JdbcSubagentStore((SqliteStore)null, mapper);
            AgentProperties props =
                new AgentProperties(workspace.toString(), PermissionMode.AUTO, 20, 3, 5, 300, 2, 60_000, false);
            WorkspaceToolFactory factory = new WorkspaceToolFactory(props, new WebSearchProperties(false, "", "", ""),
                SnapshotSink.none(), mapper);
            CommandTaskManager tasks = new CommandTaskManager(tempDir.resolve("cmd-" + System.nanoTime()), mapper);
            ServiceHarness harness = new ServiceHarness(tasks);
            factory.setCommandTasks(tasks);
            GitWorktrees worktrees = withWorktrees
                ? new GitWorktrees(new PilotDataDir(tempDir.resolve("data-" + System.nanoTime()).toString()),
                    new RunRegistry(), tasks)
                : null;
            SubagentService service = new SubagentService(null, null, store, factory, worktrees);
            service.setCommandTasks(tasks);
            service.setServiceHarness(harness);
            return new HarnessEnv(tasks, harness, factory, service);
        }

        SubagentService.RunContext runContext(String sessionId, String runId, Path workspace, ModelClient model,
            boolean planMode, AgentProfileCatalog profiles, SubagentE2eSupport e2eSupport) {
            AgentLoop.Config cfg =
                new AgentLoop.Config(10, 0, 5, AgentLoop.DEFAULT_SYSTEM_PROMPT, List::of, 60_000, false);
            SubagentService.Nesting nesting =
                SubagentService.Nesting.root(null, sessionId, () -> true, false).withE2eSupport(e2eSupport);
            return new SubagentService.RunContext(sessionId, runId, workspace.toString(), List.of(), planMode, model,
                Map.of(), () -> "", name -> null, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO),
                ApprovalBroker.denyAll(), cfg, List::of, ignored -> {
                }, () -> false, SpawnAgentTool.UsageSink.none(), profiles, SpawnAgentTool.Budget.DEFAULT, null,
                nesting);
        }

        @Override
        public void close() {
            subagents.shutdown();
            harness.close();
            commandTasks.close();
            toolFactory.close();
        }
    }

    private static boolean gitAvailable() {
        try {
            return new ProcessBuilder("git", "--version").start().waitFor(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            return false;
        }
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException("git 失败: " + out);
        }
    }

    private static void writeLoopbackServer(Path target) throws Exception {
        String source =
            """
                import com.sun.net.httpserver.HttpServer;
                import java.io.OutputStream;
                import java.net.InetAddress;
                import java.net.InetSocketAddress;
                import java.nio.charset.StandardCharsets;
                import java.nio.file.Files;
                import java.nio.file.Path;

                public class SubServer {
                    public static void main(String[] args) throws Exception {
                        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "0"));
                        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
                        server.createContext("/health", ex -> respond(ex, "ok"));
                        server.createContext("/write", ex -> {
                            String q = ex.getRequestURI().getQuery();
                            String val = q != null && q.startsWith("v=") ? q.substring(2) : "empty";
                            Files.writeString(Path.of("probe.txt"), val, StandardCharsets.UTF_8);
                            respond(ex, "saved:" + val);
                        });
                        server.start();
                        Thread.sleep(600_000L);
                    }

                    private static void respond(com.sun.net.httpserver.HttpExchange ex, String body) throws java.io.IOException {
                        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(200, bytes.length);
                        try (OutputStream out = ex.getResponseBody()) {
                            out.write(bytes);
                        }
                    }
                }
                """;
        Files.writeString(target, source, StandardCharsets.UTF_8);
    }

    private static String currentJavaBinary() {
        String exe = HostOs.isWindows() ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", exe).toAbsolutePath().normalize().toString();
    }

    private static String lastToolOutput(List<Message> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("tool".equals(messages.get(i).role())) {
                return messages.get(i).content();
            }
        }
        return "";
    }

    private static int extractInt(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        assertTrue(m.find(), "未找到整数匹配 " + pattern + " in:\n" + text);
        return Integer.parseInt(m.group(1));
    }

    private static long extractLong(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        assertTrue(m.find(), "未找到长整数匹配 " + pattern + " in:\n" + text);
        return Long.parseLong(m.group(1));
    }

    private static String extractLine(String text, String prefix) {
        return text.lines().filter(l -> l.startsWith(prefix)).map(l -> l.substring(prefix.length()).strip()).findFirst()
            .orElseThrow(() -> new AssertionError("未找到行前缀 " + prefix + " in:\n" + text));
    }

    private static void assertProcessExited(long pid) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            Optional<ProcessHandle> handle = ProcessHandle.of(pid);
            if (handle.isEmpty() || !handle.get().isAlive()) {
                return;
            }
            Thread.sleep(50);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "子进程 PID " + pid + " 未被彻底回收");
    }
}
