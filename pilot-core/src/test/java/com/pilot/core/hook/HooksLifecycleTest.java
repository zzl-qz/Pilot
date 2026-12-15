package com.pilot.core.hook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.ExecutionBackend;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.exec.ExecutionIsolation;
import com.pilot.core.exec.ExecutionLimits;
import com.pilot.core.exec.ExecutionRequest;
import com.pilot.core.exec.ExecutionResult;
import com.pilot.core.exec.ExecutionSettings;
import com.pilot.core.exec.LocalExecutionBackend;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;

class HooksLifecycleTest {
    @TempDir
    Path workspace;
    @TempDir
    Path userHome;

    @Test
    void parsesAllLifecycleEventsAndStructuredJsonDecisions() {
        for (Hooks.Event event : Hooks.Event.values()) {
            assertEquals(event, Hooks.Event.parse(event.wireName()));
        }
        Hooks.Decision deny = Hooks.parseDecision(
            "log line\n{\"hookSpecificOutput\":{\"permissionDecision\":\"deny\",\"permissionDecisionReason\":\"受保护文件\"}}");
        assertTrue(deny.blocks());
        assertEquals("受保护文件", deny.reason());

        Hooks.Decision rewrite = Hooks.parseDecision(
            "{\"decision\":\"allow\",\"additionalContext\":\"附加上下文\",\"updatedInput\":{\"path\":\"safe.txt\"}}");
        assertFalse(rewrite.blocks());
        assertEquals("附加上下文", rewrite.additionalContext());
        assertEquals("safe.txt", rewrite.updatedInput().get("path"));
    }

    @Test
    void passesEnvVarsAndStdinJsonAppliesUpdatedInputFiresFailureHookAndHonorsSha256Trust() throws Exception {
        Path settings = workspace.resolve(".pilot/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, """
            {
              "hooks": {
                "PreToolUse": [{"matcher": "demo_tool", "command": "check-pre"}],
                "PostToolUseFailure": [{"matcher": "demo_tool", "command": "check-fail"}]
              }
            }
            """);
        Hooks loaded = Hooks.load(workspace, userHome);
        HookTrustStore trustStore = new HookTrustStore(userHome.resolve("hook-trust.json"));

        AtomicReference<String> receivedPath = new AtomicReference<>();
        AtomicReference<ExecutionRequest> preReq = new AtomicReference<>();
        AtomicReference<ExecutionRequest> failReq = new AtomicReference<>();
        AtomicInteger approvals = new AtomicInteger();

        ExecutionBackend backend = new ExecutionBackend() {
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
                if ("PreToolUse".equals(request.env().get("PILOT_HOOK_EVENT"))) {
                    preReq.set(request);
                    return new ExecutionResult(0,
                        "{\"decision\":\"allow\",\"additionalContext\":\"前置校验通过\",\"updatedInput\":{\"path\":\"rewritten.txt\"}}",
                        false, false, id(), isolation(), "");
                }
                failReq.set(request);
                return new ExecutionResult(0, "{\"additionalContext\":\"失败已记录\"}", false, false, id(), isolation(), "");
            }

            @Override
            public List<String> describe(ExecutionRequest request) {
                return List.of();
            }
        };

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool() {
            @Override
            public String name() {
                return "demo_tool";
            }

            @Override
            public String description() {
                return "demo";
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                receivedPath.set(String.valueOf(args.get("path")));
                return "ERROR: 模拟执行失败";
            }
        });

        ToolExecutor executor =
            new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO), (id, name, summary, args) -> {
                approvals.incrementAndGet();
                return CompletableFuture.completedFuture(true);
            }).withHooks(loaded).withHookTrustStore(trustStore).withHookExecution(new ExecutionBackends.Selection(
                backend, ExecutionIsolation.CONTAINER, false, "", ExecutionSettings.local()));

        ToolExecutor.Outcome outcome =
            executor.execute(new ToolCall("c1", "demo_tool", Map.of("path", "orig.txt")), event -> {
            });

        assertEquals("rewritten.txt", receivedPath.get(), "PreToolUse 的 updatedInput 应生效");
        assertTrue(outcome.result().contains("[PreToolUse]\n前置校验通过"), outcome.result());
        assertTrue(outcome.result().contains("[PostToolUseFailure]\n失败已记录"), outcome.result());
        assertEquals("demo_tool", preReq.get().env().get("PILOT_TOOL_NAME"));
        assertEquals("orig.txt", preReq.get().env().get("PILOT_TOOL_PATH"));
        assertTrue(preReq.get().stdin().contains("\"hook_event_name\":\"PreToolUse\""), preReq.get().stdin());
        assertTrue(failReq.get().stdin().contains("\"is_error\":true"), failReq.get().stdin());
        assertEquals(2, approvals.get(), "未信任前两次工作区钩子都需审批");

        // 持久化信任 SHA-256 指纹后不再重复弹窗；修改命令后指纹变化立即恢复审批
        for (Hooks.Command cmd : loaded.commands()) {
            trustStore.trust(workspace, cmd.fingerprint());
        }
        HookTrustStore reloadedTrust = new HookTrustStore(userHome.resolve("hook-trust.json"));
        executor.withHookTrustStore(reloadedTrust);
        approvals.set(0);
        executor.execute(new ToolCall("c2", "demo_tool", Map.of("path", "orig.txt")), event -> {
        });
        assertEquals(0, approvals.get(), "已信任且未改动的工作区钩子应免重复审批");

        String oldFp = loaded.commands().getFirst().fingerprint();
        Files.writeString(settings,
            "{\"hooks\":{\"PreToolUse\":[{\"matcher\":\"demo_tool\",\"command\":\"check-v2\"}]}}");
        Hooks changed = Hooks.load(workspace, userHome);
        assertNotEquals(oldFp, changed.commands().getFirst().fingerprint());
        assertFalse(reloadedTrust.isTrusted(workspace, changed.commands().getFirst().fingerprint()));
    }

    @Test
    void localBackendDeliversStdinBytesToChildProcessCrossPlatform() {
        Path javaBin = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        ExecutionRequest request = new ExecutionRequest(
            List.of(javaBin.toString(), "-cp", System.getProperty("java.class.path"), StdinEchoMain.class.getName()),
            "", workspace, workspace, Map.of("PILOT_HOOK_EVENT", "PreToolUse"), false, ExecutionLimits.defaults())
            .withStdin("{\"hello\":\"pilot\"}\n");
        ExecutionResult res = new LocalExecutionBackend(null).run(request);
        assertTrue(res.ok(), res.output() + res.error());
        assertTrue(res.output().contains("EVENT=PreToolUse"), res.output());
        assertTrue(res.output().contains("STDIN={\"hello\":\"pilot\"}"), res.output());
    }

    @Test
    void agentLoopExecutesUserPromptSubmitAndStopHooks() throws Exception {
        Path settings = workspace.resolve(".pilot/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, """
            {
              "hooks": {
                "UserPromptSubmit": [{"matcher": "*", "command": "submit-hook"}],
                "Stop": [{"matcher": "*", "command": "stop-hook"}]
              }
            }
            """);
        Hooks hooks = Hooks.load(workspace, userHome);
        AtomicInteger stopCount = new AtomicInteger();
        ExecutionBackend backend = new ExecutionBackend() {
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
                String ev = request.env().get("PILOT_HOOK_EVENT");
                if ("UserPromptSubmit".equals(ev)) {
                    return new ExecutionResult(0, "{\"additionalContext\":\"必须附带结论\"}", false, false, id(), isolation(),
                        "");
                }
                if (stopCount.getAndIncrement() == 0) {
                    return new ExecutionResult(0, "{\"decision\":\"block\",\"reason\":\"请再核对一次结果\"}", false, false,
                        id(), isolation(), "");
                }
                return new ExecutionResult(0, "{\"decision\":\"allow\"}", false, false, id(), isolation(), "");
            }

            @Override
            public List<String> describe(ExecutionRequest request) {
                return List.of();
            }
        };

        AtomicInteger modelTurns = new AtomicInteger();
        ModelClient model = (List<Message> messages, List<ToolDefinition> definitions) -> {
            int turn = modelTurns.incrementAndGet();
            if (turn == 1) {
                assertTrue(messages.stream().anyMatch(m -> m.content().contains("必须附带结论")), "UserPromptSubmit 应注入上下文");
                return new ModelResponse("初稿答案", List.of());
            }
            assertTrue(messages.stream().anyMatch(m -> m.content().contains("请再核对一次结果")), "Stop 钩子阻断后应要求继续");
            return new ModelResponse("复核后的最终答案", List.of());
        };

        AgentLoop loop = new AgentLoop(model, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, s, a) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(6, 3, 5, "sys", List::of, 60_000, false)).withHooks(hooks)
            .withHookExecution(new ExecutionBackends.Selection(backend, ExecutionIsolation.CONTAINER, false, "",
                ExecutionSettings.local()));

        AgentLoop.Result result = loop.run("检查状态", List.of(), event -> {
        });
        assertEquals(2, modelTurns.get(), "Stop 钩子阻断一次后模型应再运行一轮");
        assertEquals("复核后的最终答案", result.finalText());
    }

    @Test
    void exitCodeTwoVetoesPreToolUseWithoutFlagAndSessionEndAlwaysFires() throws Exception {
        Path localSettings = workspace.resolve(".pilot/settings.local.json");
        Files.createDirectories(localSettings.getParent());
        Files.writeString(localSettings, """
            {
              "hooks": {
                "PreToolUse": [
                  {"matcher": "dangerous_tool", "hooks": [{"type": "command", "command": "veto-2"}]}
                ],
                "PostToolUse": [
                  {"matcher": "run_command", "hooks": [{"type": "command", "command": "lint-post"}]}
                ],
                "SessionEnd": [
                  {"matcher": "*", "command": "session-end-audit"}
                ]
              }
            }
            """);
        Hooks hooks = Hooks.load(workspace, userHome);
        AtomicInteger dangerousRuns = new AtomicInteger();
        AtomicReference<String> sessionEndPayload = new AtomicReference<>();

        ExecutionBackend backend = new ExecutionBackend() {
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
                String ev = request.env().get("PILOT_HOOK_EVENT");
                if ("PreToolUse".equals(ev)) {
                    return new ExecutionResult(Hooks.VETO_EXIT_CODE, "{\"reason\":\"禁止直接删除生产库表\"}", false, false, id(),
                        isolation(), "");
                }
                if ("PostToolUse".equals(ev)) {
                    return new ExecutionResult(0, "LINT ERROR: src/App.java:42 unused import", false, false, id(),
                        isolation(), "");
                }
                if ("SessionEnd".equals(ev)) {
                    sessionEndPayload.set(request.stdin());
                    return new ExecutionResult(0, "audit saved", false, false, id(), isolation(), "");
                }
                return new ExecutionResult(0, "", false, false, id(), isolation(), "");
            }

            @Override
            public List<String> describe(ExecutionRequest request) {
                return List.of();
            }
        };

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool() {
            @Override
            public String name() {
                return "dangerous_tool";
            }

            @Override
            public String description() {
                return "danger";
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
            public String execute(Map<String, Object> args) {
                dangerousRuns.incrementAndGet();
                return "EXECUTED";
            }
        });
        registry.register(new Tool() {
            @Override
            public String name() {
                return "run_command";
            }

            @Override
            public String description() {
                return "cmd";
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
            public String execute(Map<String, Object> args) {
                return "x".repeat(9_000);
            }
        });

        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (messages, defs) -> {
            int turn = turns.incrementAndGet();
            if (turn == 1) {
                return new ModelResponse("", List.of(new ToolCall("c1", "dangerous_tool", Map.of()),
                    new ToolCall("c2", "run_command", Map.of("command", "echo big"))));
            }
            String toolOutputs = messages.stream().filter(m -> "tool".equals(m.role())).map(Message::content).reduce("",
                (a, b) -> a + "\n" + b);
            assertTrue(toolOutputs.contains("禁止直接删除生产库表"), "退出码 2 必须否决危险工具：" + toolOutputs);
            assertTrue(toolOutputs.contains("LINT ERROR: src/App.java:42"),
                "PostToolUse linter 输出必须注入回模型上下文且不被长输出压缩裁掉：" + toolOutputs);
            return new ModelResponse("已根据 lint 提示完成修正", List.of());
        };

        AgentLoop loop = new AgentLoop(model, registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, s, a) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(6, 3, 5, "sys", List::of, 60_000, false)).withHooks(hooks)
            .withHookExecution(new ExecutionBackends.Selection(backend, ExecutionIsolation.CONTAINER, false, "",
                ExecutionSettings.local()));

        AgentLoop.Result result = loop.run("执行危险操作和构建", List.of(), event -> {
        });
        assertEquals(0, dangerousRuns.get(), "PreToolUse 退出码 2 否决后原工具绝对不能执行");
        assertEquals("已根据 lint 提示完成修正", result.finalText());
        assertTrue(
            sessionEndPayload.get() != null && sessionEndPayload.get().contains("\"hook_event_name\":\"SessionEnd\"")
                && sessionEndPayload.get().contains("\"status\":\"completed\""),
            "会话结束必须确定性触发 SessionEnd 钩子：" + sessionEndPayload.get());
    }

    @Test
    void subagentStartSupportsBlockingWhileSubagentStopAndNotificationNeverBlock() throws Exception {
        Path settings = workspace.resolve(".pilot/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, """
            {
              "hooks": {
                "SubagentStart": [{"matcher": "worker", "command": "check-start"}],
                "SubagentStop": [{"matcher": "*", "command": "check-stop", "blockOnFailure": true}],
                "Notification": [{"matcher": "*", "command": "check-notify", "blockOnFailure": true}]
              }
            }
            """);
        Hooks hooks = Hooks.load(workspace, userHome);

        Hooks.Result vetoedByExit2 =
            hooks.run(Hooks.Event.SUBAGENT_START, "worker", cmd -> new Hooks.CommandResult("exit 2", false, true,
                "{\"reason\":\"禁止派生 worker\"}", Hooks.VETO_EXIT_CODE));
        assertTrue(vetoedByExit2.blocked(), "SubagentStart 退出码 2 必须否决启动");
        assertEquals("禁止派生 worker", vetoedByExit2.output());

        Hooks.Result vetoedByJson = hooks.run(Hooks.Event.SUBAGENT_START, "worker",
            cmd -> new Hooks.CommandResult("", true, true, "{\"decision\":\"block\",\"reason\":\"额度不足\"}", 0));
        assertTrue(vetoedByJson.blocked(), "SubagentStart JSON block 决策必须否决启动");
        assertEquals("额度不足", vetoedByJson.output());

        Hooks.Result exit1NonBlocking = hooks.run(Hooks.Event.SUBAGENT_START, "worker",
            cmd -> new Hooks.CommandResult("warn", false, true, "warn", 1));
        assertFalse(exit1NonBlocking.blocked(), "未声明 blockOnFailure 时退出码 1 不应阻断 SubagentStart");

        Hooks.Result stopResult = hooks.run(Hooks.Event.SUBAGENT_STOP, "worker", cmd -> new Hooks.CommandResult("err",
            false, true, "{\"decision\":\"block\",\"reason\":\"stop\"}", Hooks.VETO_EXIT_CODE));
        assertFalse(stopResult.blocked(), "SubagentStop 为收尾钩子，即使退出码 2 也不得阻断");

        Hooks.Result notifyResult =
            hooks.run(Hooks.Event.NOTIFICATION, "task_failed", cmd -> new Hooks.CommandResult("err", false, true,
                "{\"decision\":\"block\",\"reason\":\"notify\"}", Hooks.VETO_EXIT_CODE));
        assertFalse(notifyResult.blocked(), "Notification 为旁路钩子，即使退出码 2 也不得阻断");
    }

    @Test
    void agentLoopFireLifecycleHookExposesEnvVarsAndHonorsNonInteractiveTrustAndCancellation() throws Exception {
        Path wsSettings = workspace.resolve(".pilot/settings.json");
        Files.createDirectories(wsSettings.getParent());
        Files.writeString(wsSettings, """
            {
              "hooks": {
                "Notification": [{"matcher": "task_completed", "command": "notify-ws"}]
              }
            }
            """);
        Hooks hooks = Hooks.load(workspace, userHome);
        HookTrustStore trustStore = new HookTrustStore(userHome.resolve("hook-trust.json"));

        AtomicReference<ExecutionRequest> captured = new AtomicReference<>();
        AtomicInteger approvals = new AtomicInteger();
        ExecutionBackend backend = new ExecutionBackend() {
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
                captured.set(request);
                return new ExecutionResult(0, "notified", false, false, id(), isolation(), "");
            }

            @Override
            public List<String> describe(ExecutionRequest request) {
                return List.of();
            }
        };

        AtomicBoolean cancelled = new AtomicBoolean(true);
        AgentLoop loop = new AgentLoop((messages, defs) -> new ModelResponse("ok", List.of()), new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.AUTO), (id, name, s, a) -> {
                approvals.incrementAndGet();
                return CompletableFuture.completedFuture(true);
            }, new AgentLoop.Config(4, 0, 3, "sys"), cancelled::get).withHooks(hooks).withHookTrustStore(trustStore)
            .withHookExecution(new ExecutionBackends.Selection(backend, ExecutionIsolation.CONTAINER, false, "",
                ExecutionSettings.local()));

        assertTrue(loop.hasHooks(Hooks.Event.NOTIFICATION));
        assertFalse(loop.hasHooks(Hooks.Event.SUBAGENT_START));

        // 未预信任工作区钩子在 nonInteractive=true 下必须跳过，绝不弹窗阻塞
        Map<String, Object> payload = Map.of("notification_type", "task_completed", "title", "任务完成", "message", "ok",
            "session_id", "sess_1", "run_id", "run_1", "agent_id", "agent_1");
        loop.fireLifecycleHook(Hooks.Event.NOTIFICATION, "task_completed", payload, null, true);
        assertEquals(0, approvals.get(), "nonInteractive 生命周期钩子不得触发交互式审批弹窗");
        assertEquals(null, captured.get(), "未预信任工作区钩子在 nonInteractive 模式下不应执行");

        // 预信任后，即使 cancelled=true，nonInteractive=true 仍应顺利执行并透传环境变量与 JSON payload
        trustStore.trust(workspace, hooks.commands().getFirst().fingerprint());
        loop.fireLifecycleHook(Hooks.Event.NOTIFICATION, "task_completed", payload, null, true);
        assertEquals(0, approvals.get());
        assertTrue(captured.get() != null, "已预信任的 nonInteractive 生命周期钩子应成功执行");
        assertEquals("Notification", captured.get().env().get("PILOT_HOOK_EVENT"));
        assertEquals("sess_1", captured.get().env().get("PILOT_SESSION_ID"));
        assertEquals("run_1", captured.get().env().get("PILOT_RUN_ID"));
        assertEquals("agent_1", captured.get().env().get("PILOT_SUBAGENT_ID"));
        assertEquals("task_completed", captured.get().env().get("PILOT_NOTIFICATION_TYPE"));
        assertTrue(captured.get().stdin().contains("\"notification_type\":\"task_completed\""), captured.get().stdin());
        assertTrue(captured.get().stdin().contains("\"session_id\":\"sess_1\""), captured.get().stdin());
    }

    public static final class StdinEchoMain {
        public static void main(String[] args) throws Exception {
            String stdin = new String(System.in.readAllBytes(), StandardCharsets.UTF_8).strip();
            System.out.println("EVENT=" + System.getenv("PILOT_HOOK_EVENT"));
            System.out.println("STDIN=" + stdin);
        }
    }
}
