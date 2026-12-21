package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.ContextCompacted;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.RunRetrying;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.exec.ExecutionBackend;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.exec.ExecutionIsolation;
import com.pilot.core.exec.ExecutionRequest;
import com.pilot.core.exec.ExecutionResult;
import com.pilot.core.exec.ExecutionSettings;
import com.pilot.core.flow.ClassifyRequestTool;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.hook.Hooks;
import com.pilot.core.lint.LintGate;
import com.pilot.core.lint.LintRunner;
import com.pilot.core.lint.LintRunner.LintResult;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.file.PostEditDiagnostics;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class AgentLoopTest {
    private final List<SessionEvent> events = new ArrayList<>();

    @Test
    void executesToolCallThenReturnsFinalAnswer() {
        CountingTool tool = new CountingTool("list_dir", "a.txt\nsrc/");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "list_dir", Map.of("path", ".")))),
            new ModelResponse("工作区有 a.txt 和 src 目录。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("列出目录", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("工作区有 a.txt 和 src 目录。", result.finalText());
        assertEquals(1, tool.executions.get());
        assertEquals(List.of("tool.started", "tool.completed", "assistant.block", "assistant.block", "run.completed"),
            eventTypesWithoutUsage());
        assertEquals(4, events.stream().filter(RunUsageUpdated.class::isInstance).count());

        List<Message> secondRequest = client.requests.get(1);
        Message toolMessage = secondRequest.get(secondRequest.size() - 1);
        assertEquals("tool", toolMessage.role());
        assertEquals("call_1", toolMessage.toolCallId());
        assertEquals("a.txt\nsrc/", toolMessage.content());
        assertTrue(secondRequest.get(secondRequest.size() - 2).hasToolCalls());
    }

    @Test
    void doesNotAppendIntermediateToolRoundTextToFinalReply() {
        CountingTool tool = new CountingTool("list_dir", "a.txt");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("中间轮次文字", List.of(new ToolCall("call_1", "list_dir", Map.of("path", ".")))),
            new ModelResponse("最终答复", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("列出目录", List.of(), events::add);

        assertEquals("最终答复", result.finalText());
        assertEquals(List.of("assistant.block", "tool.started", "tool.completed", "assistant.block", "assistant.block",
            "run.completed"), eventTypesWithoutUsage());
        assertEquals("最终答复",
            events.stream().filter(AssistantBlockEvent.class::isInstance).map(AssistantBlockEvent.class::cast)
                .filter(b -> b.kind() == AssistantBlockKind.TEXT && b.phase() == AssistantBlockPhase.FINAL)
                .map(AssistantBlockEvent::text).findFirst().orElseThrow());
    }

    @Test
    void oversizedCompleteRequestDoesNotReachModelClient() {
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("不应到达", List.of()));
        AgentLoop.Config constrained = new AgentLoop.Config(2, 0, 3, "系统提示".repeat(200), List::of, 1_000, false);

        AgentLoop.Result result =
            new AgentLoop(client, registry(), readOnlyGate(), constrained).run("目标", List.of(), events::add);

        assertEquals("CONTEXT_TOO_LARGE", result.failureCode());
        assertTrue(client.requests.isEmpty());
    }

    @Test
    void rejectsOversizedCompleteRequestBeforeCallingModel() {
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("不应到达", List.of()));
        AgentLoop.Config small = new AgentLoop.Config(2, 0, 3, "系统提示".repeat(200), List::of, 1_000, false);
        AgentLoop.Result result =
            new AgentLoop(client, registry(), readOnlyGate(), small).run("目标", List.of(), events::add);

        assertEquals("CONTEXT_TOO_LARGE", result.failureCode());
        assertTrue(client.requests.isEmpty(), "超预算请求不能发送给模型");
        assertEquals(1, events.stream()
            .filter(event -> event instanceof RunFailed failed && "CONTEXT_TOO_LARGE".equals(failed.code())).count());
        assertFalse(events.stream().anyMatch(RunCompleted.class::isInstance));
        assertTrue(result.conversation().getLast().content().contains("未发送请求"));
    }

    /** 本地估算仍判定放得下、服务端却拒绝超长时，必须先真实收缩再重试，不能原样重发同一份请求。 */
    @Test
    void serverContextOverflowForcesRealShrinkEvenWhenLocalEstimateFits() {
        List<Message> history = new ArrayList<>();
        for (int round = 0; round < 3; round++) {
            history.add(
                Message.assistant("", List.of(new ToolCall("call_" + round, "read_file", Map.of("path", "a.txt")))));
            history.add(Message.tool("call_" + round, "旧的大块工具输出".repeat(600)));
        }
        List<List<Message>> requests = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            requests.add(List.copyOf(messages));
            if (calls.getAndIncrement() == 0) {
                throw new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "HTTP 400：context_length_exceeded");
            }
            return new ModelResponse("收缩后成功", List.of());
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("继续", history, events::add);

        assertNull(result.failureCode());
        assertEquals("收缩后成功", result.finalText());
        assertEquals(2, requests.size(), "服务端拒绝后只应重试一次");
        assertTrue(ContextCompactor.totalChars(requests.get(1)) < ContextCompactor.totalChars(requests.get(0)),
            "重试前必须按服务端拒绝值真实收缩历史");
        long shrunkTools = requests.get(1).stream()
            .filter(message -> "tool".equals(message.role()) && message.content().length() < 400).count();
        assertTrue(shrunkTools >= 2, "旧工具输出应被换成占位符");
    }

    /** 收缩后仍放不下时立刻失败：既不重发同一份超限请求，也不空转重试。 */
    @Test
    void serverContextOverflowFailsImmediatelyWhenHistoryCannotShrink() {
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            calls.incrementAndGet();
            throw new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "HTTP 400：context_length_exceeded");
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("继续", List.of(), events::add);

        assertEquals("CONTEXT_TOO_LARGE", result.failureCode());
        assertEquals(1, calls.get(), "历史无法再收缩时不能把同一份超限请求原样重发");
        assertTrue(result.finalText().contains("没有可以再收缩"), result.finalText());
    }

    @Test
    void serverOverflowNeverRetriesWithTheMiddleOfAnUnseenRequestRemoved() {
        String goal = "甲".repeat(1_500) + "。更正：只展示，不得修改。" + "乙".repeat(1_500);
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            calls.incrementAndGet();
            throw new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "context_length_exceeded");
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run(goal, List.of(), events::add);

        assertEquals("CONTEXT_TOO_LARGE", result.failureCode());
        assertEquals(1, calls.get());
        assertTrue(result.conversation().contains(Message.user(goal)));
    }

    @Test
    void resumeKeepsEveryPendingCorrectionWhenTheWholeBatchCannotFit() {
        List<Message> pending = List.of(Message.user("甲".repeat(6_000) + "。更正：仅展示。" + "乙".repeat(6_000)),
            Message.user("以最新版本为准"), Message.user("继续"));
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("不应到达", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(),
            new AgentLoop.Config(4, 3, "sys", List::of, 2_000, false));

        AgentLoop.Result result = loop.resume(pending, events::add, ignored -> {
        });

        assertEquals("CONTEXT_TOO_LARGE", result.failureCode());
        assertTrue(client.requests.isEmpty());
        assertTrue(result.conversation().containsAll(pending));
    }

    @Test
    void foldsEarlierHistoryWhenTheWireBudgetIsExceeded() {
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("交接摘要", List.of()), new ModelResponse("继续做", List.of()));
        List<Message> history = new ArrayList<>();
        history.add(Message.user("继续把任务做完"));
        String page = "字".repeat(8_000);
        for (int i = 0; i < 20; i++) {
            history.add(Message.assistant("第" + i + "段 " + page, List.of()));
        }
        AgentLoop.Config wide = new AgentLoop.Config(2, 0, 3, "系统", List::of, 2_000_000, false);

        AgentLoop.Result result =
            new AgentLoop(client, registry(), readOnlyGate(), wide).run("接着做", history, events::add);

        assertFalse(result.failed(), result.finalText());
        assertEquals("继续做", result.finalText());
        assertTrue(result.conversation().stream().anyMatch(message -> message.content().contains("交接摘要")),
            "超窗后应先留下交接摘要，而不是只丢历史");
        assertTrue(events.stream().anyMatch(event -> event instanceof ContextCompacted
            || event instanceof RunContinued continued && continued.reason().contains("折叠")), "超窗后应留下压缩记录");
    }

    @Test
    void shavesTheLongestHistoryWhenDroppingGroupsStillMissesTheBudget() {
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("还能继续", List.of()));
        List<Message> history = new ArrayList<>();
        history.add(Message.user("较早的说明 " + "字".repeat(2_500)));
        history.add(Message.assistant("最近的记录 " + "字".repeat(2_500), List.of()));
        AgentLoop.Config tight = new AgentLoop.Config(2, 0, 3, "系统", List::of, 4_000, false);

        AgentLoop.Result result =
            new AgentLoop(client, registry(), readOnlyGate(), tight).run("接着做", history, events::add);

        assertFalse(result.failed(), result.finalText());
        assertEquals("还能继续", result.finalText());
        assertFalse(client.requests.isEmpty(), "只差一点点预算时应截短历史后继续请求");
    }

    @Test
    void independentReadsRunConcurrentlyButResultsKeepCallOrder() {
        CountDownLatch bothStarted = new CountDownLatch(2);
        Tool reader = new Tool() {
            @Override
            public String name() {
                return "read_file";
            }

            @Override
            public String description() {
                return "测试并行读取";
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
            public boolean parallelSafe() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                bothStarted.countDown();
                try {
                    return bothStarted.await(2, TimeUnit.SECONDS) ? String.valueOf(args.get("path"))
                        : "ERROR: 读取没有并发执行";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "ERROR: 读取被中断";
                }
            }
        };
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("",
                List.of(new ToolCall("first", "read_file", Map.of("path", "a.txt")),
                    new ToolCall("second", "read_file", Map.of("path", "b.txt")))),
            new ModelResponse("已读取", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(reader), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("读取两个文件", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(List.of("a.txt", "b.txt"), client.requests.get(1).stream()
            .filter(message -> "tool".equals(message.role())).map(Message::content).toList());
    }

    @Test
    void readsAfterAnEditRunTogetherAndStayInCallOrder() {
        CountDownLatch firstPair = new CountDownLatch(2);
        CountDownLatch secondPair = new CountDownLatch(2);
        AtomicBoolean edited = new AtomicBoolean();
        Tool reader = new Tool() {
            @Override
            public String name() {
                return "read_file";
            }

            @Override
            public String description() {
                return "读取";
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
            public boolean parallelSafe() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                String path = String.valueOf(args.get("path"));
                CountDownLatch pair = path.equals("c.txt") || path.equals("d.txt") ? secondPair : firstPair;
                if (pair == secondPair && !edited.get()) {
                    return "ERROR: 编辑还没结束";
                }
                pair.countDown();
                try {
                    return pair.await(2, TimeUnit.SECONDS) ? path : "ERROR: 这一组没有一起执行";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "ERROR: 读取被中断";
                }
            }
        };
        Tool editor = new Tool() {
            @Override
            public String name() {
                return "edit_file";
            }

            @Override
            public String description() {
                return "编辑";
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
                edited.set(true);
                return "edited";
            }
        };
        AtomicBoolean commandRunning = new AtomicBoolean();
        Tool command = new Tool() {
            @Override
            public String name() {
                return "run_command";
            }

            @Override
            public String description() {
                return "命令";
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
                commandRunning.set(true);
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                commandRunning.set(false);
                return "ran";
            }
        };
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("",
            List.of(new ToolCall("a", "read_file", Map.of("path", "a.txt")),
                new ToolCall("b", "read_file", Map.of("path", "b.txt")),
                new ToolCall("e", "edit_file", Map.of("path", "a.txt")),
                new ToolCall("c", "read_file", Map.of("path", "c.txt")),
                new ToolCall("d", "read_file", Map.of("path", "d.txt")))),
            new ModelResponse("完成", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(reader, editor), new PolicyPermissionGate(PermissionMode.AUTO),
            config(8, 3));

        AgentLoop.Result result = loop.run("读改再读", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(List.of("a.txt", "b.txt", "edited", "c.txt", "d.txt"), client.requests.get(1).stream()
            .filter(message -> "tool".equals(message.role())).map(Message::content).toList());

        AtomicBoolean overlapped = new AtomicBoolean();
        Tool watchingRead = new Tool() {
            @Override
            public String name() {
                return "read_file";
            }

            @Override
            public String description() {
                return "读取";
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            @Override
            public boolean parallelSafe() {
                return true;
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                if (commandRunning.get()) {
                    overlapped.set(true);
                }
                return "seen";
            }
        };
        ScriptedModelClient mixed =
            new ScriptedModelClient(
                new ModelResponse("",
                    List.of(new ToolCall("cmd", "run_command", Map.of("command", "echo")),
                        new ToolCall("read", "read_file", Map.of("path", "a.txt")))),
                new ModelResponse("完成", List.of()));
        new AgentLoop(mixed, registry(command, watchingRead), new PolicyPermissionGate(PermissionMode.AUTO),
            config(8, 3)).run("不要重叠", List.of(), events::add);
        assertFalse(overlapped.get());
    }

    @Test
    void customPermissionGateKeepsReadBatchSequential() {
        AtomicInteger checks = new AtomicInteger();
        PermissionGate customGate = (call, tool) -> {
            checks.incrementAndGet();
            return PermissionResult.allow();
        };
        Tool reader = new Tool() {
            @Override
            public String name() {
                return "read_file";
            }

            @Override
            public String description() {
                return "测试读取";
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
            public boolean parallelSafe() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                return String.valueOf(args.get("path"));
            }
        };
        ScriptedModelClient client =
            new ScriptedModelClient(
                new ModelResponse("",
                    List.of(new ToolCall("first", "read_file", Map.of("path", "a.txt")),
                        new ToolCall("second", "read_file", Map.of("path", "b.txt")))),
                new ModelResponse("完成", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(reader), customGate, config(8, 3));

        assertNull(loop.run("读取两个文件", List.of(), events::add).failureCode());
        assertEquals(2, checks.get(), "自定义权限门不应被额外预检或并行调用");
    }

    @Test
    void sendsSystemPromptUserInputAndToolDefinitions() {
        CountingTool tool = new CountingTool("read_file", "content");
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("不需要工具", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        loop.run("读 pom.xml", List.of(), events::add);

        List<Message> firstRequest = client.requests.get(0);
        assertEquals("system", firstRequest.get(0).role());
        assertEquals("user", firstRequest.get(1).role());
        assertEquals("读 pom.xml", firstRequest.get(1).content());
        assertEquals(List.of("read_file"), client.toolDefinitions.get(0).stream().map(ToolDefinition::name).toList());
        assertEquals(List.of("assistant.block", "run.completed"), eventTypesWithoutUsage());
        assertEquals(2, events.stream().filter(RunUsageUpdated.class::isInstance).count());
    }

    @Test
    void injectsExecutionPolicyGuidanceAsEphemeralSystemContext() {
        // 目标含「修改」且没有任何文件改动：收尾门会按实现类目标催办一次，脚本要多备一条回复
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("已按现有证据实施。", List.of()),
            new ModelResponse("已按现有证据实施。", List.of()));
        AtomicBoolean delivered = new AtomicBoolean();
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public String requestGuidance() {
                return delivered.compareAndSet(false, true) ? "[执行效率检查] 立即实施或交付。" : null;
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3)).withExecutionPolicy(policy);

        AgentLoop.Result result = loop.run("按方案开始修改", List.of(), events::add);

        assertNull(result.failureCode());
        assertTrue(
            client.requests.getFirst().stream()
                .anyMatch(message -> message.isEphemeralRuntimeContext() && message.content().contains("执行效率检查")),
            client.requests.getFirst().getLast().content());
        assertFalse(
            client.requests.getFirst().stream()
                .anyMatch(message -> message.isRealUserTurn() && message.content().contains("执行效率检查")),
            "运行时 guidance 不能伪装成真实用户请求");
        assertEquals(1, client.requests.getFirst().stream().filter(m -> "system".equals(m.role())).count(),
            "运行时 guidance 不得追加 system 消息击穿前缀缓存");
        assertFalse(result.conversation().stream().anyMatch(message -> message.content().contains("执行效率检查")),
            "运行时 guidance 不能进入持久会话");
    }

    @Test
    void injectsPolicyContinuationAsEphemeralSystemContext() {
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("候选结果。", List.of()), new ModelResponse("最终结果。", List.of()));
        AtomicInteger reviews = new AtomicInteger();
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return reviews.getAndIncrement() == 0 ? "只执行唯一下一动作：补充针对性验证。" : null;
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3)).withExecutionPolicy(policy);

        AgentLoop.Result result = loop.run("完成任务", List.of(), events::add);

        assertNull(result.failureCode());
        assertTrue(client.requests.get(1).stream()
            .anyMatch(message -> message.isEphemeralRuntimeContext() && message.content().contains("补充针对性验证")));
        assertFalse(client.requests.get(1).stream()
            .anyMatch(message -> message.isRealUserTurn() && message.content().contains("补充针对性验证")));
        assertEquals(1, client.requests.get(1).stream().filter(m -> "system".equals(m.role())).count());
        assertFalse(result.conversation().stream().anyMatch(message -> message.content().contains("补充针对性验证")));
    }

    /** 重复调用只提醒、不再中断：与 Codex / OpenCode 一致，是否换理由模型自己决定。 */
    @Test
    void neverAbortsOnIdenticalToolCalls() {
        CountingTool tool = new CountingTool("read_file", "content");
        ToolCall call = new ToolCall("call_1", "read_file", Map.of("path", "pom.xml"));
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("", List.of(call)), new ModelResponse("", List.of(call)),
                new ModelResponse("", List.of(call)), new ModelResponse("", List.of(call)),
                new ModelResponse("", List.of(call)), new ModelResponse("按已有结果收尾", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("读 pom.xml", List.of(), events::add);

        assertNull(result.failureCode(), "重复调用不再让运行失败");
        assertEquals(5, tool.executions.get());
        assertEquals(6, client.requests.size());
        assertFalse(events.stream().anyMatch(event -> event instanceof RunFailed));
        assertTrue(eventTypes().contains("run.completed"));
    }

    /** 相同参数的失败工具调用连续达到 repeatAbortAt 时硬熔断，防止死循环烧光步数与预算。 */
    @Test
    void abortsOnIdenticalRepeatedErrorCallsAtRepeatAbortAt() {
        CountingTool tool = new CountingTool("edit_file", "ERROR: 原文未匹配");
        ToolCall call = new ToolCall("e1", "edit_file", Map.of("path", "a.txt", "old", "x", "new", "y"));
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("", List.of(call)), new ModelResponse("", List.of(call)),
                new ModelResponse("", List.of(call)), new ModelResponse("不该执行到这里", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(20, 2, 3, "你是测试代理"));

        AgentLoop.Result result = loop.run("修改 a.txt", List.of(), events::add);

        assertEquals("NO_PROGRESS", result.failureCode());
        assertEquals(3, tool.executions.get());
        assertTrue(result.finalText().contains("熔断停止"), result.finalText());
    }

    /** 即使不是 ERROR，完全相同的无新结果调用连续超过兜底安全上限也要硬熔断，防止 500 步空转。 */
    @Test
    void abortsRunawayNonErrorRepeatLoopAtSafetyCeiling() {
        CountingTool tool = new CountingTool("read_file", "same-content");
        ToolCall call = new ToolCall("r1", "read_file", Map.of("path", "pom.xml"));
        List<ModelResponse> responses = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            responses.add(new ModelResponse("", List.of(call)));
        }
        ScriptedModelClient client = new ScriptedModelClient(responses.toArray(ModelResponse[]::new));
        AgentLoop loop =
            new AgentLoop(client, registry(tool), readOnlyGate(), new AgentLoop.Config(30, 3, 5, "你是测试代理"));

        AgentLoop.Result result = loop.run("读 pom.xml", List.of(), events::add);

        assertEquals("NO_PROGRESS", result.failureCode());
        assertEquals(12, tool.executions.get());
    }

    @Test
    void stopsWhenTheBrowserPageHasNothingToClickThreeTimes() {
        String empty = "页面: Pilot\n地址: http://localhost:5185/\n可交互元素: 0（用 [ref=eN] 作为 click/fill 的 ref）";
        CountingTool tool = new CountingTool("browser", empty);
        ToolCall call = new ToolCall("b", "browser", Map.of("action", "snapshot"));
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("", List.of(call)), new ModelResponse("", List.of(call)),
                new ModelResponse("", List.of(call)), new ModelResponse("还要再打开一次", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(tool), new PolicyPermissionGate(PermissionMode.AUTO), config(8, 3));

        AgentLoop.Result result = loop.run("验收页面", List.of(), events::add);

        assertEquals("NO_PROGRESS", result.failureCode());
        assertEquals(3, tool.executions.get());
        assertEquals(3, client.requests.size(), "空页面停止后不再进入收尾催办");
        assertTrue(result.finalText().contains("没有可点击元素"), result.finalText());
    }

    @Test
    void idleDedupRemindsAtFourRoundsWithoutAbortingAndStopsAtHighSafetyFuse() {
        CountingTool remindTool = new CountingTool("read_file", "文件未变化，沿用刚才读过的 a");
        ToolCall call = new ToolCall("r", "read_file", Map.of("path", "a.txt"));
        ScriptedModelClient remindClient = new ScriptedModelClient(new ModelResponse("", List.of(call)),
            new ModelResponse("", List.of(call)), new ModelResponse("", List.of(call)),
            new ModelResponse("", List.of(call)), new ModelResponse("已根据上下文收尾。", List.of()));
        AgentLoop remindLoop = new AgentLoop(remindClient, registry(remindTool), readOnlyGate(), config(12, 3));

        AgentLoop.Result reminded = remindLoop.run("再看一遍", List.of(), events::add);

        assertNull(reminded.failureCode(), "连续 4 轮去重命中只应温和提醒，不得过早硬熔断 NO_PROGRESS");
        assertEquals(4, remindTool.executions.get());
        assertTrue(lastContent(remindClient.requests.get(4)).contains("命中未变化缓存"),
            lastContent(remindClient.requests.get(4)));

        // 连续达到高安全上限（IDLE_OBSERVATION_ABORT_AT=10）才触发 NO_PROGRESS 兜底熔断
        events.clear();
        CountingTool abortTool = new CountingTool("read_file", "文件未变化，沿用刚才读过的 a");
        List<ModelResponse> responses = new ArrayList<>();
        for (int i = 0; i < AgentLoop.IDLE_OBSERVATION_ABORT_AT + 1; i++) {
            responses.add(new ModelResponse("", List.of(call)));
        }
        ScriptedModelClient abortClient = new ScriptedModelClient(responses.toArray(ModelResponse[]::new));
        AgentLoop abortLoop = new AgentLoop(abortClient, registry(abortTool), readOnlyGate(), config(16, 15));

        AgentLoop.Result aborted = abortLoop.run("再看一遍", List.of(), events::add);

        assertEquals("NO_PROGRESS", aborted.failureCode());
        assertEquals(AgentLoop.IDLE_OBSERVATION_ABORT_AT, abortTool.executions.get());
    }

    @Test
    void aFreshObservationResetsTheIdleStreak() {
        SequencedTool tool = new SequencedTool("read_file", "文件未变化，沿用刚才读过的 a", "文件未变化，沿用刚才读过的 a", "文件未变化，沿用刚才读过的 a",
            "看到新的一行", "文件未变化，沿用刚才读过的 a", "文件未变化，沿用刚才读过的 a", "文件未变化，沿用刚才读过的 a");
        ToolCall call = new ToolCall("r", "read_file", Map.of("path", "a.txt"));
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("", List.of(call)), new ModelResponse("", List.of(call)),
                new ModelResponse("", List.of(call)), new ModelResponse("", List.of(call)),
                new ModelResponse("", List.of(call)), new ModelResponse("", List.of(call)),
                new ModelResponse("", List.of(call)), new ModelResponse("收尾", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(12, 3));

        AgentLoop.Result result = loop.run("再看一遍", List.of(), events::add);

        assertNull(result.failureCode(), result.finalText());
        assertEquals("收尾", result.finalText());
    }

    @Test
    void admissionLimitFollowsTheActiveModelWindow() {
        ModelCapacity.activate(ModelCapacity.of(32_000L, 4_000));
        try {
            AgentLoop loop = new AgentLoop(new ScriptedModelClient(new ModelResponse("好", List.of())), registry(),
                readOnlyGate(), config(2, 3));
            assertEquals(ModelCapacity.active().inputBudget(), loop.admissionLimit());
            assertTrue(loop.admissionLimit() < 104_000);
        } finally {
            ModelCapacity.activate(null);
        }
    }

    /** 渐进提醒：第 3 次起每次相同结果都提醒，但绝不中断。 */
    @Test
    void remindsOnEveryRepeatedCallWithoutAborting() {
        CountingTool tool = new CountingTool("read_file", "content");
        ToolCall call = new ToolCall("call_1", "read_file", Map.of("path", "pom.xml"));
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("", List.of(call)), // 1: 执行
            new ModelResponse("", List.of(call)), // 2: 执行
            new ModelResponse("", List.of(call)), // 3: 执行 + 注入提醒
            new ModelResponse("", List.of(call)), // 4: 执行 + 继续提醒
            new ModelResponse("", List.of(call)), // 5: 执行 + 继续提醒
            new ModelResponse("", List.of(call)), // 6: 执行 + 继续提醒
            new ModelResponse("", List.of(call)), // 7: 执行 + 继续提醒
            new ModelResponse("按已有结果收尾", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), new AgentLoop.Config(8, 3, 5, "你是测试代理"));

        AgentLoop.Result result = loop.run("读 pom.xml", List.of(), events::add);

        assertNull(result.failureCode(), "重复调用不再中断运行");
        assertEquals(7, tool.executions.get(), "停滞判断必须依据实际返回结果");
        assertEquals(8, client.requests.size());
        // 第 4 次请求通过尾部临时运行上下文收到提醒；不能伪装成真实用户消息或写入会话，也不得追加 system 消息。
        assertTrue(client.requests.get(3).stream()
            .anyMatch(message -> message.isEphemeralRuntimeContext() && message.content().contains("连续第 3 次")));
        assertFalse(client.requests.get(3).stream()
            .anyMatch(message -> message.isRealUserTurn() && message.content().contains("连续第 3 次")));
        assertFalse(result.conversation().stream().anyMatch(message -> message.content().contains("连续第 3 次")));
        assertTrue(events.stream().anyMatch(
            event -> event instanceof RunContinued continued && continued.reason().contains("重复调用提醒")), "提醒应有对应事件");
        assertFalse(events.stream().anyMatch(event -> event instanceof RunFailed), "重复调用不应产生失败事件");
        assertTrue(client.requests.get(3).stream().anyMatch(
            message -> "tool".equals(message.role()) && "content".equals(message.content())), "提醒前的工具结果应是真实观察");
    }

    /** 换一个调用后计数重置，提醒也随之中止，任务照常继续。 */
    @Test
    void differentCallResetsRepetitionCounterAndContinues() {
        CountingTool tool = new CountingTool("read_file", "content");
        ToolCall same = new ToolCall("call_1", "read_file", Map.of("path", "pom.xml"));
        ToolCall other = new ToolCall("call_2", "read_file", Map.of("path", "other.xml"));
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("", List.of(same)),
            new ModelResponse("", List.of(same)), new ModelResponse("", List.of(same)), // 第 3 次到达阈值，进入缓冲 1
            new ModelResponse("", List.of(other)), // 换了调用：计数与缓冲重置
            new ModelResponse("完成", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("读 pom.xml", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(4, tool.executions.get());
    }

    @Test
    void changedToolOutputResetsRepetitionCounter() {
        SequencedTool tool = new SequencedTool("read_file", "one", "one", "two", "two");
        ToolCall call = new ToolCall("call_1", "read_file", Map.of("path", "status.txt"));
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("", List.of(call)),
            new ModelResponse("", List.of(call)), new ModelResponse("", List.of(call)),
            new ModelResponse("", List.of(call)), new ModelResponse("完成", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("读取会变化的状态", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(4, tool.executions.get());
    }

    /** 后台状态是动态观察：相同参数仍需真正执行，不能在第三次就按静态重复读取吞掉。 */
    @Test
    void allowsBoundedRepeatedPollingWhileBackgroundCommandIsRunning() {
        String running = "任务ID: cmd_1\n状态: RUNNING\n命令: mvn test";
        SequencedTool status = new SequencedTool("command_status", running, running, running, running, running,
            "任务ID: cmd_1\n状态: COMPLETED\n退出码: 0");
        ToolCall poll = new ToolCall("poll", "command_status", Map.of("taskId", "cmd_1", "waitSeconds", 5));
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("", List.of(poll)),
            new ModelResponse("", List.of(poll)), new ModelResponse("", List.of(poll)),
            new ModelResponse("", List.of(poll)), new ModelResponse("", List.of(poll)),
            new ModelResponse("", List.of(poll)), new ModelResponse("后台测试已经完成。", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(status), readOnlyGate(), new AgentLoop.Config(12, 3, 5, "你是测试代理"));

        AgentLoop.Result result = loop.run("等待后台任务完成", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(6, status.executions.get(), "每次动态观察都应真正执行，包括最终完成状态");
        assertTrue(events.stream().anyMatch(
            event -> event instanceof RunContinued continued && continued.reason().contains("后台状态连续 3 次未变化")));
        assertFalse(events.stream().anyMatch(event -> event instanceof RunFailed));
    }

    @Test
    void treatsNonEofCommandLogsAsDynamicObservation() {
        String open = "任务ID: cmd_1\noffset: 0\nnextOffset: 0\neof: false\n输出:\n";
        SequencedTool logs = new SequencedTool("command_logs", open, open, open,
            "任务ID: cmd_1\noffset: 0\nnextOffset: 4\neof: true\n输出:\ndone");
        ToolCall poll = new ToolCall("logs", "command_logs", Map.of("taskId", "cmd_1", "offset", 0));
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("", List.of(poll)),
            new ModelResponse("", List.of(poll)), new ModelResponse("", List.of(poll)),
            new ModelResponse("", List.of(poll)), new ModelResponse("日志读取完成。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(logs), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("等待后台日志", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(4, logs.executions.get());
    }

    /** 动态观察也必须有保险丝：长期完全不变时先提醒，最终停止高频轮询。 */
    @Test
    void stopsAfterExtendedUnchangedDynamicPolling() {
        String running = "任务ID: cmd_1\n状态: RUNNING\n命令: mvn test";
        SequencedTool status =
            new SequencedTool("command_status", running, running, running, running, running, running, running, running);
        ToolCall poll = new ToolCall("poll", "command_status", Map.of("taskId", "cmd_1"));
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("", List.of(poll)),
            new ModelResponse("", List.of(poll)), new ModelResponse("", List.of(poll)),
            new ModelResponse("", List.of(poll)), new ModelResponse("", List.of(poll)),
            new ModelResponse("", List.of(poll)), new ModelResponse("", List.of(poll)),
            new ModelResponse("", List.of(poll)), new ModelResponse("后台任务仍在运行，稍后可继续查询。", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(status), readOnlyGate(), new AgentLoop.Config(12, 3, 4, "你是测试代理"));

        AgentLoop.Result result = loop.run("等待后台任务完成", List.of(), events::add);

        assertEquals("WAITING", result.failureCode());
        assertEquals(8, status.executions.get(), "动态轮询保险丝前不应伪造跳过结果");
        assertTrue(events.stream().anyMatch(event -> event instanceof RunEnded ended
            && ended.outcome() == RunOutcome.WAITING && ended.code().equals("WAITING")));
        assertTrue(result.finalText().contains("taskId") || result.finalText().contains("稍后"), result.finalText());
    }

    @Test
    void stopsAtMaxSteps() {
        CountingTool tool = new CountingTool("read_file", "content");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "read_file", Map.of("path", "a")))),
            new ModelResponse("", List.of(new ToolCall("call_2", "read_file", Map.of("path", "b")))),
            new ModelResponse("done", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(2, 3));

        AgentLoop.Result result = loop.run("读两个文件", List.of(), events::add);

        assertEquals("MAX_STEPS", result.failureCode());
        assertEquals(3, client.requests.size());
        assertEquals(2, tool.executions.get());
        assertEquals("done", result.finalText());
        assertTrue(client.toolDefinitions.getLast().isEmpty());
    }

    @Test
    void warnsBeforeLastStepsWithoutExtendingBudgetOrPersistingTheReminder() {
        CountingTool tool = new CountingTool("read_file", "content");
        List<ModelResponse> replies = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            replies.add(new ModelResponse("",
                List.of(new ToolCall("read_" + index, "read_file", Map.of("path", "file-" + index)))));
        }
        replies.add(new ModelResponse("仍有剩余工作，可继续。", List.of()));
        ScriptedModelClient client = new ScriptedModelClient(replies.toArray(ModelResponse[]::new));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("逐个读取文件并保存要求的进度", List.of(), events::add);

        for (int index = 0; index < 8; index++) {
            assertEquals(index >= 6, client.requests.get(index).stream()
                .anyMatch(message -> message.isEphemeralRuntimeContext() && message.content().contains("执行额度提醒")));
        }
        assertEquals("MAX_STEPS", result.failureCode());
        assertEquals(8, tool.executions.get());
        assertEquals(9, client.requests.size(), "提醒不额外消费模型调用，也不延长硬上限");
        assertFalse(client.requests.getLast().getFirst().content().contains("执行额度提醒"));
        assertTrue(client.toolDefinitions.getLast().isEmpty());
        assertTrue(result.conversation().stream().noneMatch(message -> message.content().contains("执行额度提醒")));
    }

    @Test
    void unchangedNoProgressStopsWithoutAnotherModelRequest() {
        ScriptedModelClient client = new ScriptedModelClient();
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
                throw new Stop("NO_PROGRESS", "没有新增证据；需要补充信息");
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3)).withExecutionPolicy(policy);

        AgentLoop.Result result = loop.run("继续", List.of(), events::add);

        assertEquals("NO_PROGRESS", result.failureCode());
        assertTrue(client.requests.isEmpty());
        assertTrue(result.finalText().contains("没有新增证据"));
    }

    @Test
    void deniedToolIsReportedWithoutExecution() {
        CountingTool tool = new CountingTool("write_file", "written");
        PermissionGate denyAll = (call, candidate) -> PermissionResult.deny("Sprint 2 只支持只读");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "write_file", Map.of("path", "a.txt")))),
            new ModelResponse("好的，我不写文件。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), denyAll, config(8, 3));

        AgentLoop.Result result = loop.run("写个文件", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(0, tool.executions.get());
        List<Message> secondRequest = client.requests.get(1);
        String toolResult = secondRequest.get(secondRequest.size() - 1).content();
        assertTrue(toolResult.startsWith("ERROR: 权限拒绝"), toolResult);
        ToolCompleted completed =
            (ToolCompleted)events.stream().filter(event -> event instanceof ToolCompleted).findFirst().orElseThrow();
        assertTrue(completed.resultSummary().contains("权限拒绝"), completed.resultSummary());
    }

    @Test
    void restoredCodeDoesNotTriggerBuildAndKeepsTheToolHistory() {
        WritingTool write = new WritingTool("edit_file", "src/A.java", null);
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("", List.of(new ToolCall("edit", "edit_file", Map.of()))),
                new ModelResponse("", List.of(new ToolCall("restore", "edit_file", Map.of()))),
                new ModelResponse("已还原，给出评估。", List.of()), new ModelResponse("评估和证据完整列在此处。", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(write), new PolicyPermissionGate(PermissionMode.AUTO), config(8, 3))
                .withRestoredPaths(() -> Set.of("src/A.java"));
        AgentLoop.Result result = loop.run("只评估，不修改代码", List.of(), events::add);
        assertNull(result.failureCode());
        RunCompleted completed = events.stream().filter(RunCompleted.class::isInstance).map(RunCompleted.class::cast)
            .findFirst().orElseThrow();
        assertTrue(completed.changedFiles().isEmpty());
        assertTrue(completed.checks().isEmpty());
        assertEquals(2, events.stream().filter(ToolCompleted.class::isInstance).count());
        assertFalse(client.requests.stream().flatMap(List::stream)
            .anyMatch(m -> m.content() != null && m.content().contains("[收尾前验证]")));
    }

    @Test
    void reportsChangedFilesAndChecksOnCompletion() {
        WritingTool tool = new WritingTool("edit_file", "a.txt", "mvn -q test → exit 0");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "edit_file", Map.of("path", "a.txt")))),
            new ModelResponse("改好了，测试通过。", List.of()), new ModelResponse("核对完毕，目标已完成。", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(tool), new PolicyPermissionGate(PermissionMode.AUTO), config(8, 3));

        loop.run("改一下 a.txt", List.of(), events::add);

        RunCompleted completed =
            (RunCompleted)events.stream().filter(event -> event instanceof RunCompleted).findFirst().orElseThrow();
        assertEquals(List.of("a.txt"), completed.changedFiles());
        assertEquals(List.of("mvn -q test → exit 0"), completed.checks());
        // 有文件改动时，收尾前会先自审一轮
        assertEquals(3, client.requests.size());
        assertTrue(lastContent(client.requests.get(2)).contains("收尾前自查"));
    }

    /** 改了代码却没验证就想收尾：先被推回一轮，跑通构建后才允许结束。 */
    @Test
    void asksForVerificationBeforeCompletingCodeChange() {
        WritingTool write = new WritingTool("edit_file", "src/main/java/A.java", null);
        WritingTool run = new WritingTool("run_command", null, "mvn -q test → exit 0");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "edit_file", Map.of("path", "src/main/java/A.java")))),
            new ModelResponse("改完了。", List.of()),
            new ModelResponse("", List.of(new ToolCall("call_2", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("测试通过。", List.of()), new ModelResponse("核对完毕，完成。", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(write, run), new PolicyPermissionGate(PermissionMode.AUTO), config(12, 3));

        AgentLoop.Result result = loop.run("修一下 A", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(5, client.requests.size(), "验证一轮 + 自审一轮");
        assertTrue(lastContent(client.requests.get(2)).contains("收尾前验证"));
        assertTrue(lastContent(client.requests.get(4)).contains("收尾前自查"));
        assertEquals(2, events.stream().filter(RunContinued.class::isInstance).count());
    }

    @Test
    void backgroundTestsStartedBeforeEditingCannotValidateTheEditedCode(
        @org.junit.jupiter.api.io.TempDir Path workspace) throws Exception {
        Files.writeString(workspace.resolve("package.json"), "{\"scripts\":{\"test\":\"node --test\"}}");
        for (boolean editAfterLaunch : List.of(true, false)) {
            var launch = new SequencedTool("run_command", "任务ID: cmd_old\n状态: RUNNING\n命令: npm test");
            var status = new WritingTool("command_status", null, "npm test → exit 0");
            var edit = new WritingTool("edit_file", "app.js", null);
            var start = new ModelResponse("",
                List.of(new ToolCall("start", "run_command", Map.of("command", "npm test", "background", true))));
            var change = new ModelResponse("", List.of(new ToolCall("edit", "edit_file", Map.of("path", "app.js"))));
            var end =
                new ModelResponse("", List.of(new ToolCall("end", "command_status", Map.of("taskId", "cmd_old"))));
            var client = new ScriptedModelClient(editAfterLaunch ? start : change, editAfterLaunch ? change : start,
                end, new ModelResponse("已核对。", List.of()), new ModelResponse("完成。", List.of()));
            var reruns = new AtomicInteger();
            var gate = IndependentVerificationGate.create(workspace, "late", "修复计算", 3, 2, (dir, command) -> {
                reruns.incrementAndGet();
                return new IndependentVerificationGate.CommandExecution(0, "# pass 1");
            });
            var loop =
                new AgentLoop(client, registry(launch, status, edit), new PolicyPermissionGate(PermissionMode.AUTO),
                    config(12, 3)).withSelfReview(false).withIndependentVerificationGate(gate);
            var result = loop.run("修复 app.js 的计算", List.of(), events::add);
            assertNull(result.failureCode());
            assertEquals(editAfterLaunch ? 1 : 0, reruns.get(), "复用范围应由启动和完成之间的代码改动决定");
        }
    }

    /** 只改文档不强制跑构建，但同样要自审一轮。 */
    @Test
    void docOnlyChangeSkipsVerification() {
        WritingTool write = new WritingTool("edit_file", "README.md", null);
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "edit_file", Map.of("path", "README.md")))),
            new ModelResponse("文档更新完。", List.of()), new ModelResponse("核对完毕。", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(write), new PolicyPermissionGate(PermissionMode.AUTO), config(8, 3));

        loop.run("更新 README", List.of(), events::add);

        assertEquals(3, client.requests.size());
        assertTrue(lastContent(client.requests.get(2)).contains("收尾前自查"));
        assertFalse(lastContent(client.requests.get(2)).contains("收尾前验证"));
    }

    @Test
    void deniedWriteDoesNotCountAsChange() {
        WritingTool tool = new WritingTool("edit_file", "a.txt", "mvn -q test → exit 0");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "edit_file", Map.of("path", "a.txt")))),
            new ModelResponse("没改成。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        loop.run("改一下 a.txt", List.of(), events::add);

        RunCompleted completed =
            (RunCompleted)events.stream().filter(event -> event instanceof RunCompleted).findFirst().orElseThrow();
        assertTrue(completed.changedFiles().isEmpty(), completed.changedFiles().toString());
        assertTrue(completed.checks().isEmpty(), completed.checks().toString());
    }

    @Test
    void cancellationStopsBeforeCallingModel() {
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("不该被调用", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3), () -> true);

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertEquals("CANCELLED", result.failureCode());
        assertTrue(client.requests.isEmpty(), "取消后不应再请求模型");
        assertTrue(events.stream().anyMatch(event -> event instanceof RunCancelled));
    }

    @Test
    void protectsNewestToolObservationUntilItHasBeenSent() {
        CountingTool tool = new CountingTool("read_file", "x".repeat(20_000));
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "read_file", Map.of("path", "big.txt")))),
            new ModelResponse("读完了", List.of()));
        AgentLoop.Result result =
            new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3)).run("读大文件", List.of(), events::add);
        String toolResult = result.conversation().stream()
            .filter(message -> "tool".equals(message.role()) && message.content().startsWith("x")).findFirst()
            .orElseThrow().content();
        assertEquals("x".repeat(20_000), toolResult);
    }

    @Test
    void unknownToolIsReportedToModel() {
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("", List.of(new ToolCall("call_1", "drop_database", Map.of()))),
                new ModelResponse("工具不存在。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("删库", List.of(), events::add);

        assertNull(result.failureCode());
        String toolResult = client.requests.get(1).getLast().content();
        assertTrue(toolResult.contains("未知工具 drop_database"), toolResult);
    }

    @Test
    void permanentModelFailureEndsRun() {
        ModelClient failing = (messages, tools) -> {
            throw new ModelClientException("模型接口返回 HTTP 401（20 ms, model=gpt）：invalid api key");
        };
        AgentLoop loop = new AgentLoop(failing, registry(), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertEquals("MODEL_ERROR", result.failureCode());
        assertEquals(List.of("assistant.block", "run.failed"), eventTypesWithoutUsage());
        assertEquals(2, events.stream().filter(RunUsageUpdated.class::isInstance).count(), "永久模型故障后不能为生成收尾说明再次请求同一端点");
        assertTrue(result.finalText().contains("已有进度已保存"));
        RunFailed failed =
            events.stream().filter(RunFailed.class::isInstance).map(RunFailed.class::cast).findFirst().orElseThrow();
        assertTrue(failed.message().contains("HTTP 401"), failed.message());
        assertTrue(failed.retryable());
    }

    @Test
    void permanentModelFailureIsNotRetriedButStaysManuallyResumable() {
        AtomicInteger calls = new AtomicInteger();
        ModelClient failing = (messages, tools) -> {
            calls.incrementAndGet();
            throw ModelClientException.httpError(ModelFailureKind.PERMANENT, 401, -1L, "invalid api key");
        };
        AgentLoop loop = new AgentLoop(failing, registry(), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertEquals("MODEL_ERROR", result.failureCode());
        assertEquals(1, calls.get(), "鉴权类永久错误重试也不会变好，只能请求一次");
        RunFailed failed =
            events.stream().filter(RunFailed.class::isInstance).map(RunFailed.class::cast).findFirst().orElseThrow();
        assertTrue(failed.retryable(), "内存记忆已保留，修好凭证后可以人工继续");
        assertFalse(ModelRetryPolicy.classify(new ModelClientException(ModelFailureKind.PERMANENT, "HTTP 401", null))
            .retryable(), "永久错误本身不应被重试策略当作可重试");
    }

    @Test
    void retriesTransientModelFailureUntilItSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            int n = calls.getAndIncrement();
            if (n == 0) {
                throw new ModelClientException("模型请求失败（138 ms, model=gpt）：HTTP/1.1 header parser received no bytes");
            }
            if (n == 1) {
                throw new ModelClientException("模型接口返回 HTTP 503（40 ms, model=gpt）：unavailable");
            }
            return new ModelResponse("恢复了", List.of());
        };
        ArrayList<Long> waited = new ArrayList<Long>();
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, waited::add);

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("恢复了", result.finalText());
        assertEquals(3, calls.get());
        assertFalse(eventTypes().contains("run.failed"));
        List<RunRetrying> retries =
            events.stream().filter(RunRetrying.class::isInstance).map(RunRetrying.class::cast).toList();
        assertEquals(2, retries.size());
        // 指数退避 + 抖动：第一次 0.5~1 秒，第二次 1~2 秒，且必须与真实等待一致
        assertTrue(retries.get(0).delayMs() >= 500 && retries.get(0).delayMs() <= 1_000,
            "第一次退避应在 0.5~1 秒: " + retries.get(0).delayMs());
        assertTrue(retries.get(1).delayMs() >= 1_000 && retries.get(1).delayMs() <= 2_000,
            "第二次退避应在 1~2 秒: " + retries.get(1).delayMs());
        assertEquals(retries.get(0).delayMs() + retries.get(1).delayMs(),
            waited.stream().mapToLong(Long::longValue).sum());
        assertNotNull(retries.get(1).maxAttempts(), "重试事件要带上预算，界面才能显示进度");
        assertNotNull(retries.get(1).remainingMs());
        assertNotNull(retries.get(1).elapsedMs());
    }

    /** 模型把同一行反复吐出来时要当场止损：作废界面预览、带提示重试，而不是刷满整个回答。 */
    @Test
    void abortsRepeatedStreamAndRetriesOnce() {
        String repeated = "**减少简历中的方案细节。**\n".repeat(12);
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
                Consumer<String> reasoningDelta) {
                if (calls.getAndIncrement() == 0) {
                    for (String line : repeated.split("\\n")) {
                        textDelta.accept(line + "\n");
                    }
                    return new ModelResponse(repeated, List.of());
                }
                return new ModelResponse("简历建议已重新整理。", List.of());
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", List::of, 120_000, false));

        AgentLoop.Result result = loop.run("优化简历", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("简历建议已重新整理。", result.finalText());
        assertEquals(2, calls.get(), "复读应中止当前请求并重试一次");
        assertTrue(events.stream().anyMatch(event -> event instanceof AssistantBlockEvent b && b.isAborted()),
            "重试前必须作废旧预览块，否则界面会把两段内容拼在一起");
        assertTrue(
            events.stream()
                .anyMatch(event -> event instanceof RunContinued continued && continued.reason().contains("重复")),
            "要告诉界面这次生成被中止的原因");
    }

    @Test
    void abortsRepeatedReasoningAndResetsTheVisibleThoughtBeforeRetry() {
        String repeated = "正在检查当前方案是否覆盖全部场景。\n".repeat(12);
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
                Consumer<String> reasoningDelta) {
                if (calls.getAndIncrement() == 0) {
                    for (String line : repeated.split("\\n")) {
                        reasoningDelta.accept(line + "\n");
                    }
                }
                return new ModelResponse(calls.get() == 1 ? "" : "已重新检查并给出结论。", List.of());
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", List::of, 120_000, false));

        AgentLoop.Result result = loop.run("检查方案", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("已重新检查并给出结论。", result.finalText());
        assertTrue(events.stream().anyMatch(event -> event instanceof AssistantBlockEvent b
            && b.kind() == AssistantBlockKind.REASONING && b.isAborted()), "推理复读中止后必须作废已经显示的旧思考块");
    }

    @Test
    void preservesDistinctRulesInBothReplyAndReasoningWithoutRetry() {
        String explanation = "When parsing CSV, commas inside quoted fields are preserved.\n"
            + "When parsing CSV, a doubled quote represents one literal quote.\n"
            + "When parsing CSV, line breaks inside quotes belong to the field.\n"
            + "When parsing CSV, an empty trailing field must remain in the row.\n";
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
                Consumer<String> reasoningDelta) {
                calls.incrementAndGet();
                for (String line : explanation.split("\\n")) {
                    reasoningDelta.accept(line + "\n");
                    textDelta.accept(line + "\n");
                }
                return new ModelResponse(explanation, List.of());
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", List::of, 120_000, false));

        AgentLoop.Result result = loop.run("解释 CSV 解析规则", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(explanation, result.finalText());
        assertEquals(1, calls.get(), "共同前缀不能触发重新采样或丢弃有效回答");
        assertFalse(events.stream().anyMatch(RunContinued.class::isInstance));
    }

    @Test
    void abortsScreenshotLikeGrowingNumberedItemsBeforeTheyBecomeTheReply() {
        String base = "3. 按产品方向建立 PO 真实任务评测。这比继续堆局部功能更能决定后续该优化什么：覆盖调研、Excel";
        List<String> chunks = List.of(base.substring(0, 30), base.substring(0, 35), base.substring(0, 40),
            base.substring(0, 45), base, base + " 工作流");
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
                Consumer<String> reasoningDelta) {
                if (calls.getAndIncrement() == 0) {
                    for (String chunk : chunks) {
                        textDelta.accept(chunk + "\n\n");
                    }
                    return new ModelResponse(String.join("\n\n", chunks) + "\n", List.of());
                }
                return new ModelResponse("我会按产品方向评估当前工作。", List.of());
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", List::of, 120_000, false), Cancellation.none(), () -> null,
            (call, result, latencyMs) -> {
            });

        AgentLoop.Result result = loop.run("你看一下接下来要怎么优化", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("我会按产品方向评估当前工作。", result.finalText());
        assertTrue(events.stream().anyMatch(event -> event instanceof AssistantBlockEvent b && b.isAborted()),
            "作废事件必须清掉用户已看到的重复流式片段");
        assertFalse(events.stream().filter(AssistantBlockEvent.class::isInstance).map(AssistantBlockEvent.class::cast)
            .filter(b -> b.settled() && !b.isAborted() && b.text() != null)
            .anyMatch(b -> b.text().contains("PO 真实任务评测")), "重复内容不能落入最终回复");
    }

    /** 重试后仍然复读就不是偶发抖动：停下并给出可继续的失败码，避免反复烧上下文。 */
    @Test
    void stopsAfterRepeatedStreamsPersist() {
        String repeated = "**减少简历中的方案细节。**\n".repeat(12);
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse(repeated, List.of()),
            new ModelResponse(repeated, List.of()), new ModelResponse("阶段交付。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", List::of, 120_000, false));

        AgentLoop.Result result = loop.run("优化简历", List.of(), events::add);

        assertEquals("MODEL_REPEATED", result.failureCode());
        assertEquals(3, client.requests.size(), "前两次是复读中止，第三次是收尾请求；不再自动重试");
        RunFailed failed =
            events.stream().filter(RunFailed.class::isInstance).map(RunFailed.class::cast).findFirst().orElseThrow();
        assertTrue(failed.retryable(), "失败后可继续执行");
    }

    @Test
    void retainsEphemeralGuidanceAcrossTransientRetry() {
        AtomicInteger calls = new AtomicInteger();
        ArrayList<List<Message>> requests = new ArrayList<>();
        ModelClient client = (messages, tools) -> {
            requests.add(List.copyOf(messages));
            if (calls.getAndIncrement() == 0) {
                throw new ModelClientException("模型接口返回 HTTP 503：unavailable");
            }
            return new ModelResponse("恢复完成。", List.of());
        };
        AtomicBoolean issued = new AtomicBoolean();
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public String requestGuidance() {
                return issued.compareAndSet(false, true) ? "本次唯一动作：运行定向验证。" : null;
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            }).withExecutionPolicy(policy);

        AgentLoop.Result result = loop.run("继续", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(2, requests.size());
        assertTrue(
            requests.stream()
                .allMatch(request -> request.stream()
                    .anyMatch(message -> message.isEphemeralRuntimeContext() && message.content().contains("运行定向验证"))),
            "瞬时重试必须保留同一份一次性 guidance");
        assertFalse(result.conversation().stream().anyMatch(message -> message.content().contains("运行定向验证")));
    }

    @Test
    void cancelStopsModelRetry() {
        AtomicBoolean cancelled = new AtomicBoolean();
        ModelClient client = (messages, tools) -> {
            throw new ModelClientException("模型请求失败（10 ms, model=gpt）：connection reset");
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            cancelled::get, () -> null, (call, result, latencyMs) -> {
            }, millis -> cancelled.set(true));

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertEquals("CANCELLED", result.failureCode());
        assertTrue(eventTypes().contains("run.retrying"));
        assertTrue(eventTypes().contains("run.cancelled"));
        assertFalse(eventTypes().contains("run.failed"));
    }

    @Test
    void keepsRetryingServerErrorsUntilCancelled() {
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();
        ModelClient client = (messages, tools) -> {
            if (calls.incrementAndGet() >= 8) {
                cancelled.set(true);
            }
            throw new ModelClientException(ModelFailureKind.TRANSIENT, "模型接口返回 HTTP 503（10 ms, model=gpt）：unavailable");
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            cancelled::get, () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            });

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertEquals("CANCELLED", result.failureCode());
        assertEquals(8, calls.get(), "5xx 也不再限制次数，由用户决定什么时候停");
        assertEquals(7, events.stream().filter(RunRetrying.class::isInstance).count());
        assertFalse(eventTypes().contains("run.failed"));
    }

    @Test
    void recoversFromOneNetworkDropWithoutFailingRun() {
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            if (calls.getAndIncrement() == 0) {
                // 流式读到一半断连：不该让整个任务判死
                throw new ModelClientException(ModelFailureKind.NETWORK, "流式模型请求失败（12 ms, model=gpt）：connection reset",
                    new IOException("connection reset"));
            }
            return new ModelResponse("继续干活。", List.of());
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            });

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("继续干活。", result.finalText());
        assertEquals(2, calls.get());
        assertFalse(eventTypes().contains("run.failed"));
    }

    @Test
    void recoversFromExternalInterruptWithoutCancellation() {
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            if (calls.getAndIncrement() == 0) {
                // 服务重启/关停会 interrupt 工作线程，客户端抛错前还重新置了中断位
                Thread.currentThread().interrupt();
                throw new ModelClientException(ModelFailureKind.INTERRUPTED, "模型请求被中断");
            }
            return new ModelResponse("中断后恢复。", List.of());
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            });

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(2, calls.get());
        assertFalse(Thread.currentThread().isInterrupted(), "残留的中断位必须清掉，否则后续请求会立刻失败");
        assertFalse(eventTypes().contains("run.failed"));
    }

    @Test
    void keepsRetryingExternalInterruptsUntilCancelled() {
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();
        ModelClient client = (messages, tools) -> {
            if (calls.incrementAndGet() >= 5) {
                cancelled.set(true);
            }
            Thread.currentThread().interrupt();
            throw new ModelClientException(ModelFailureKind.INTERRUPTED, "模型请求被中断");
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            cancelled::get, () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            });

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertEquals("CANCELLED", result.failureCode());
        assertEquals(5, calls.get());
        assertFalse(Thread.currentThread().isInterrupted());
        assertFalse(eventTypes().contains("run.failed"));
    }

    @Test
    void keepsReconnectingNetworkFailuresUntilCancelled() {
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();
        ModelClient client = (messages, tools) -> {
            if (calls.incrementAndGet() >= 6) {
                cancelled.set(true);
            }
            throw new ModelClientException(ModelFailureKind.NETWORK, "流式模型请求失败（10 ms, model=gpt）：read timed out",
                new IOException("read timed out"));
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            cancelled::get, () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            });

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertEquals("CANCELLED", result.failureCode());
        assertEquals(6, calls.get(), "预算内持续重连，直到用户取消");
        assertEquals(5, events.stream().filter(RunRetrying.class::isInstance).count());
        assertFalse(eventTypes().contains("run.failed"));
        List<Long> delays = events.stream().filter(RunRetrying.class::isInstance).map(RunRetrying.class::cast)
            .map(RunRetrying::delayMs).toList();
        assertTrue(delays.stream().allMatch(delay -> delay > 0 && delay <= 30_000), "指数退避不超过上限: " + delays);
        assertTrue(delays.getLast() > delays.getFirst(), "连续失败应逐步放慢: " + delays);
    }

    /** 同一端点连续握手失败/断流：达到熔断阈值即停止重试，不能让用户干等完退避预算。 */
    @Test
    void stopsRetryingAfterThreeConnectionFailures() {
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            calls.incrementAndGet();
            throw new ModelClientException(ModelFailureKind.NETWORK, "流式模型请求失败（10 ms, model=gpt）：handshake timeout",
                new IOException("handshake timeout"));
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            });

        AgentLoop.Result result = loop.run("你好", List.of(), events::add);

        assertEquals("MODEL_NETWORK", result.failureCode());
        assertEquals(RunOutcome.FAILED, result.outcome());
        assertEquals(ModelRetryPolicy.CONNECTION_BREAKER_FAILURES, calls.get(), "同一端点连续达到熔断次数连接级失败即停止重试，且收尾不再额外请求模型");
        RunFailed failed =
            events.stream().filter(RunFailed.class::isInstance).map(RunFailed.class::cast).findFirst().orElseThrow();
        assertEquals("MODEL_NETWORK", failed.code());
        assertTrue(failed.retryable(), "熔断后进度已保存，可继续执行");
    }

    @Test
    void respectsRetryAfterOn429AndRecoversAfterSleepWakeupWithoutTrippingBreaker() {
        AtomicLong wall = new AtomicLong(1_000_000L);
        AtomicLong mono = new AtomicLong(1_000_000_000L);
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                throw ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, 9_000L, "HTTP 429 rate limit");
            }
            if (n == 2 || n == 3) {
                throw new ModelClientException(ModelFailureKind.NETWORK, "流式模型请求失败：connection reset",
                    new IOException("connection reset"));
            }
            if (n == 4) {
                // 第 4 次前系统发生 5 分钟休眠（墙钟跳 300s，单调钟几乎不动），唤醒后旧连接 EOF 不应触发 3 次熔断
                wall.addAndGet(300_000L);
                mono.addAndGet(10_000_000L);
                throw new ModelClientException(ModelFailureKind.NETWORK, "流式模型请求失败：EOF", new IOException("EOF"));
            }
            return new ModelResponse("休眠唤醒并限流恢复后完成。", List.of(), null, ModelResponse.FinishReason.STOP);
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            }).withClocks(wall::get, mono::get);

        AgentLoop.Result result = loop.run("继续分析", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("休眠唤醒并限流恢复后完成。", result.finalText());
        assertEquals(5, calls.get());
        List<RunRetrying> retries =
            events.stream().filter(RunRetrying.class::isInstance).map(RunRetrying.class::cast).toList();
        assertEquals(4, retries.size());
        assertTrue(retries.getFirst().delayMs() >= 9_000L, "429 Retry-After=9s 应生效: " + retries.getFirst());
        assertTrue(retries.get(3).delayMs() >= 2_000L, "唤醒后首次重连应保留网络稳定等待: " + retries.get(3));
        assertTrue(events.stream().filter(RunContinued.class::isInstance).map(RunContinued.class::cast)
            .anyMatch(c -> c.reason().contains("休眠唤醒")), "休眠唤醒应推送明确恢复事件");
    }

    /** 无计划的长程多步任务：提醒一次 update_plan，但不判失败、也不反复催。 */
    @Test
    void remindsOnceToUpdatePlanWhenRunHasNoPlan() {
        ScriptedModelClient client = new ScriptedModelClient(multiStepReplies(9, "按文件逐个看完了。"));
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(12, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            });

        AgentLoop.Result result = loop.run("把这几个文件都看一遍", List.of(), events::add);

        assertNull(result.failureCode());
        long reminded = client.requests.stream()
            .filter(request -> request.stream()
                .anyMatch(message -> message.isEphemeralRuntimeContext() && message.content().contains("update_plan")))
            .count();
        assertEquals(1, reminded, "无计划的长程多步任务只提醒一次");
    }

    /** 已经维护过计划的 run 不该收到计划提醒。 */
    @Test
    void staysQuietWhenRunAlreadyHasPlan() {
        ScriptedModelClient client = new ScriptedModelClient(multiStepReplies(9, "按计划看完了。"));
        List<PlanItem> plan = List.of(new PlanItem("逐个读文件", PlanItem.IN_PROGRESS));
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(),
            new AgentLoop.Config(12, 0, 3, "你是测试代理", () -> plan, 120_000, false));

        AgentLoop.Result result = loop.run("把这几个文件都看一遍", List.of(), events::add);

        assertNull(result.failureCode());
        assertTrue(
            client.requests.stream()
                .noneMatch(request -> request.stream().anyMatch(message -> message.content().contains("update_plan"))),
            "已有计划的任务不该被打扰");
    }

    /** 普通小改（含首轮并行多读与 1–2 个文件编辑）不得在验证/收尾前闪现瞬态补计划提醒。 */
    @Test
    void doesNotFlashPlanReminderForParallelReadsAndSmallEdit() {
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("",
                List.of(new ToolCall("r1", "read_file", Map.of("path", "src/a.js")),
                    new ToolCall("r2", "read_file", Map.of("path", "src/b.js")),
                    new ToolCall("r3", "read_file", Map.of("path", "test/a.test.js")),
                    new ToolCall("r4", "read_file", Map.of("path", "package.json")))),
            new ModelResponse("",
                List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/a.js")),
                    new ToolCall("e2", "edit_file", Map.of("path", "src/b.js")))),
            new ModelResponse("", List.of(new ToolCall("r5", "read_file", Map.of("path", "README.md")))),
            new ModelResponse("小改动已完成。", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(pathWritingTool()), new PolicyPermissionGate(PermissionMode.AUTO),
                new AgentLoop.Config(10, 0, 3, "你是测试代理", List::of, 120_000, false)).withLintGate(LintGate.disabled());

        AgentLoop.Result result = loop.run("修复小问题", List.of(), events::add);

        assertNull(result.failureCode());
        assertTrue(
            client.requests.stream()
                .noneMatch(request -> request.stream().anyMatch(
                    message -> message.isEphemeralRuntimeContext() && message.content().contains("update_plan"))),
            "并行只读 + 2 文件小改不应闪现补计划瞬态提醒");
    }

    /** 跨多文件（>=3）且持续 >=4 轮仍无计划时，只提醒一次 update_plan。 */
    @Test
    void remindsOnceForComplexMultiFileEditWithoutPlan() {
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("r1", "read_file", Map.of("path", "src/a.js")))),
            new ModelResponse("", List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/a.js")))),
            new ModelResponse("", List.of(new ToolCall("e2", "edit_file", Map.of("path", "src/b.js")))),
            new ModelResponse("", List.of(new ToolCall("e3", "edit_file", Map.of("path", "src/c.js")))),
            new ModelResponse("", List.of(new ToolCall("r2", "read_file", Map.of("path", "src/d.js")))),
            new ModelResponse("跨模块改动已完成。", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(pathWritingTool()), new PolicyPermissionGate(PermissionMode.AUTO),
                new AgentLoop.Config(10, 0, 3, "你是测试代理", List::of, 120_000, false)).withLintGate(LintGate.disabled());

        AgentLoop.Result result = loop.run("重构三个模块", List.of(), events::add);

        assertNull(result.failureCode());
        long reminded = client.requests.stream()
            .filter(request -> request.stream()
                .anyMatch(message -> message.isEphemeralRuntimeContext() && message.content().contains("update_plan")))
            .count();
        assertEquals(1, reminded, "跨 3 文件且持续 >=4 轮无计划应只提醒一次");
    }

    /** post-response steering 作废的工具批与 LENGTH 截断的工具批均未执行，不得计入 PlanGate.toolTurns。 */
    @Test
    void discardedSteeringAndTruncatedToolBatchesDoNotCountTowardPlanGate() {
        AtomicInteger steeringDeliveries = new AtomicInteger();
        AtomicInteger callSeq = new AtomicInteger();
        List<List<Message>> seen = new ArrayList<>();
        ModelClient client = (request, tools) -> {
            seen.add(List.copyOf(request));
            return switch (callSeq.getAndIncrement()) {
                // Turn 1: 真实编辑 3 个文件（toolTurns -> 1, changedFiles -> 3）
                case 0 -> new ModelResponse("",
                    List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/a.js")),
                        new ToolCall("e2", "edit_file", Map.of("path", "src/b.js")),
                        new ToolCall("e3", "edit_file", Map.of("path", "src/c.js"))));
                // Turn 2: 返回工具批，但在响应后立刻收到 steering，整批作废（toolTurns 保持 1）
                case 1 -> {
                    steeringDeliveries.set(1);
                    yield new ModelResponse("", List.of(new ToolCall("s1", "read_file", Map.of("path", "src/a.js"))));
                }
                // Turn 3: 响应被 LENGTH 截断，工具批作废（toolTurns 保持 1）
                case 2 -> new ModelResponse("", List.of(new ToolCall("l1", "read_file", Map.of("path", "src/b.js"))),
                    ModelUsage.unknown(), ModelResponse.FinishReason.LENGTH);
                // Turn 4 & 5: 再执行 2 轮真实工具（toolTurns -> 2 -> 3，仍 < 4）
                case 3 -> new ModelResponse("", List.of(new ToolCall("r1", "read_file", Map.of("path", "src/a.js"))));
                case 4 -> new ModelResponse("", List.of(new ToolCall("r2", "read_file", Map.of("path", "src/b.js"))));
                default -> new ModelResponse("全部处理完毕。", List.of());
            };
        };
        AgentLoop loop = new AgentLoop(client, registry(pathWritingTool()),
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(12, 0, 3, "你是测试代理", List::of, 120_000, false), Cancellation.none(),
            () -> steeringDeliveries.compareAndSet(1, 0) ? "继续按当前方向处理" : null, (call, result, latencyMs) -> {
            }, millis -> {
            }).withLintGate(LintGate.disabled());

        AgentLoop.Result result = loop.run("修改三个文件", List.of(), events::add);

        assertNull(result.failureCode());
        assertTrue(
            seen.stream()
                .noneMatch(request -> request.stream().anyMatch(
                    message -> message.isEphemeralRuntimeContext() && message.content().contains("update_plan"))),
            "被 steering 作废或 LENGTH 截断的未执行工具批不得推动 PlanGate 误触发");
    }

    /** 单步内的瞬时模型重试不得通胀 PlanGate.modelRequests 而误触发补计划提醒。 */
    @Test
    void transientModelRetriesDoNotInflatePlanGateModelRequests() {
        AtomicInteger attempts = new AtomicInteger();
        List<List<Message>> seen = new ArrayList<>();
        ModelClient flaky = (request, tools) -> {
            seen.add(List.copyOf(request));
            if (attempts.getAndIncrement() < PlanGate.MODEL_REQUEST_THRESHOLD + 1) {
                throw new ModelClientException(ModelFailureKind.TRANSIENT, "HTTP 503 service unavailable");
            }
            return new ModelResponse("重试恢复后直接完成。", List.of());
        };
        AgentLoop loop = new AgentLoop(flaky, registry(), readOnlyGate(), ApprovalBroker.denyAll(),
            new AgentLoop.Config(10, 0, 3, "你是测试代理", List::of, 120_000, false), Cancellation.none(), () -> null,
            (call, result, latencyMs) -> {
            }, millis -> {
            }).withRetryBudget(new RetryBudget(new RetryBudget.Settings(20, 60_000, 1, 1, 0)));

        AgentLoop.Result result = loop.run("回答一个简单问题", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(PlanGate.MODEL_REQUEST_THRESHOLD + 2, seen.size());
        assertTrue(
            seen.stream()
                .noneMatch(request -> request.stream().anyMatch(
                    message -> message.isEphemeralRuntimeContext() && message.content().contains("update_plan"))),
            "同一步内多次瞬时重试不应通胀 modelRequests 触发 update_plan 提醒");
    }

    /** resume 继承的 priorChangedPaths 与 pruneRestoredPaths 还原必须与 PlanGate 改动文件数保持同步。 */
    @Test
    void planGateSyncsPriorChangedPathsOnResumeAndRestoredPathDrops() {
        // 场景 A：resume 继承 3 个历史改动文件后持续 4 轮只读，PlanGate 显式继承基线并在第 5 次请求提醒一次
        ScriptedModelClient resumeClient = new ScriptedModelClient(multiStepReplies(4, "续跑复核完成。"));
        ExecutionPolicy inheritedPolicy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public Set<String> priorChangedPaths() {
                return Set.of("src/a.js", "src/b.js", "src/c.js");
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        };
        AgentLoop resumed = new AgentLoop(resumeClient, registry(), readOnlyGate(),
            new AgentLoop.Config(10, 0, 3, "你是测试代理", List::of, 120_000, false)).withExecutionPolicy(inheritedPolicy)
            .withLintGate(LintGate.disabled());
        AgentLoop.Result resumeResult = resumed.resume(List.of(Message.user("继续完成三个模块的改动")), events::add, ignored -> {
        });
        assertNull(resumeResult.failureCode());
        long resumeReminded = resumeClient.requests.stream()
            .filter(request -> request.stream()
                .anyMatch(message -> message.isEphemeralRuntimeContext() && message.content().contains("update_plan")))
            .count();
        assertEquals(1, resumeReminded, "resume 显式继承 >=3 个历史改动文件且继续执行 >=4 轮应提醒一次");

        // 场景 B：3 轮内改了 3 个文件，随后其中 2 个被还原为原内容；收尾复核继续推进到第 4 轮时净改动仅 1 个，不应误触
        AtomicInteger reviewCalls = new AtomicInteger();
        ExecutionPolicy continueOncePolicy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return reviewCalls.getAndIncrement() == 0 ? "再核对一下 README" : null;
            }
        };
        ScriptedModelClient restoreClient = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/a.js")))),
            new ModelResponse("", List.of(new ToolCall("e2", "edit_file", Map.of("path", "src/b.js")))),
            new ModelResponse("", List.of(new ToolCall("e3", "edit_file", Map.of("path", "src/c.js")))),
            new ModelResponse("先尝试收尾触发 pruneRestoredPaths", List.of()),
            new ModelResponse("", List.of(new ToolCall("r1", "read_file", Map.of("path", "README.md")))),
            new ModelResponse("最终收尾。", List.of()));
        AgentLoop restoredLoop =
            new AgentLoop(restoreClient, registry(pathWritingTool()), new PolicyPermissionGate(PermissionMode.AUTO),
                new AgentLoop.Config(10, 0, 3, "你是测试代理", List::of, 120_000, false))
                .withExecutionPolicy(continueOncePolicy).withRestoredPaths(() -> Set.of("src/b.js", "src/c.js"))
                .withLintGate(LintGate.disabled());

        AgentLoop.Result restoreResult = restoredLoop.run("尝试修改后回退无关文件", List.of(), events::add);
        assertNull(restoreResult.failureCode());
        assertTrue(
            restoreClient.requests.stream()
                .noneMatch(request -> request.stream().anyMatch(
                    message -> message.isEphemeralRuntimeContext() && message.content().contains("update_plan"))),
            "文件还原使净改动降回 1 个后，后续回合不应按旧高水位误触 update_plan 提醒");
    }

    private static Tool pathWritingTool() {
        class PathEditStub implements Tool, WritesFiles {
            @Override
            public String name() {
                return "edit_file";
            }

            @Override
            public String description() {
                return "edit";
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
                return "已修改 " + args.get("path");
            }

            @Override
            public String changedPath(ToolCall call) {
                return String.valueOf(call.args().get("path"));
            }
        }
        return new PathEditStub();
    }

    /** 多步脚本：每轮只调一次 read_file（路径不同，避免被判成重复调用），最后一轮收尾。 */
    private static ModelResponse[] multiStepReplies(int steps, String finalText) {
        List<ModelResponse> replies = new ArrayList<>();
        for (int i = 0; i < steps; i++) {
            replies.add(new ModelResponse("",
                List.of(new ToolCall("call_" + i, "read_file", Map.of("path", "file-" + i + ".txt")))));
        }
        replies.add(new ModelResponse(finalText, List.of()));
        return replies.toArray(ModelResponse[]::new);
    }

    @Test
    void outputLengthIsContinuedInsteadOfBeingMistakenForCompletion() {
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("第一段", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.LENGTH),
            new ModelResponse("第二段", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.LENGTH),
            new ModelResponse("最终完整结果", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP));
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("输出完整结果", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("最终完整结果", result.finalText());
        assertEquals(3, client.requests.size());
        assertEquals(2, events.stream().filter(RunContinued.class::isInstance).count());
        assertTrue(client.requests.get(1).stream()
            .anyMatch(message -> message.isEphemeralRuntimeContext() && message.content().contains("输出长度上限")));
        assertTrue(client.requests.get(2).stream()
            .anyMatch(message -> message.isEphemeralRuntimeContext() && message.content().contains("输出长度上限")));
        assertFalse(result.conversation().stream()
            .anyMatch(message -> "user".equals(message.role()) && message.content().contains("输出长度上限")));
        assertFalse(events.stream()
            .anyMatch(event -> event instanceof RunCompleted completed && completed.summary().equals("第一段")));
    }

    @Test
    void unknownFinishNeverExecutesToolsOrCommitsPartialAnswer() {
        CountingTool tool = new CountingTool("list_dir", "a.txt");
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("半截回复", List.of(new ToolCall("partial", "list_dir", Map.of())),
                ModelUsage.unknown(), ModelResponse.FinishReason.UNKNOWN));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("列出目录", List.of(), events::add);

        assertEquals("MODEL_INCOMPLETE", result.failureCode());
        assertEquals(0, tool.executions.get());
        assertFalse(result.conversation().stream()
            .anyMatch(message -> message.content().contains("半截回复") || message.hasToolCalls()));
        assertFalse(eventTypes().contains("run.completed"));
    }

    @Test
    void incompleteResponseRetriesWithoutRepeatingCompletedTools() {
        CountingTool tool = new CountingTool("list_dir", "a.txt");
        AtomicInteger requests = new AtomicInteger();
        List<List<Message>> snapshots = new ArrayList<>();
        ModelClient client = (messages, tools) -> {
            snapshots.add(List.copyOf(messages));
            return switch (requests.incrementAndGet()) {
                case 1 -> new ModelResponse("", List.of(new ToolCall("done", "list_dir", Map.of())));
                case 2 -> throw new ModelClientException(ModelFailureKind.INCOMPLETE, "缺少 finish_reason");
                default -> new ModelResponse("已完成", List.of());
            };
        };
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            });

        AgentLoop.Result result = loop.run("列出目录", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("已完成", result.finalText());
        assertEquals(1, tool.executions.get());
        assertEquals(3, requests.get());
        assertEquals(snapshots.get(1), snapshots.get(2), "未完成的响应不能污染重试上下文");
        assertEquals(1, events.stream().filter(RunRetrying.class::isInstance).count());
    }

    @Test
    void incompleteResponseStopsAtRetryBudgetAndKeepsPriorProgress() {
        AtomicInteger requests = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            requests.incrementAndGet();
            throw new ModelClientException(ModelFailureKind.INCOMPLETE, "缺少 finish_reason");
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            }).withRetryBudget(new RetryBudget(new RetryBudget.Settings(2, 60_000, 1, 1, 0)));
        Message prior = Message.assistant("上一步已保存", List.of());

        AgentLoop.Result result = loop.run("继续", List.of(prior), events::add);

        assertEquals("MODEL_ERROR", result.failureCode());
        assertEquals(3, requests.get());
        assertTrue(result.conversation().contains(prior));
        assertEquals(2, events.stream().filter(RunRetrying.class::isInstance).count());
        assertFalse(eventTypes().contains("run.completed"));
    }

    @Test
    void malformedToolCallJsonRetriesWithGuidanceAndStopsAfterCap() {
        AtomicInteger attempts = new AtomicInteger();
        List<List<Message>> captured = new ArrayList<>();
        ModelClient recovering = (messages, tools) -> {
            captured.add(List.copyOf(messages));
            if (attempts.incrementAndGet() <= 2) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用参数不是合法 JSON");
            }
            return new ModelResponse("已按合法 JSON 完成", List.of());
        };
        AgentLoop loop = new AgentLoop(recovering, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            });

        AgentLoop.Result recovered = loop.run("列出目录", List.of(), events::add);
        assertNull(recovered.failureCode());
        assertEquals("已按合法 JSON 完成", recovered.finalText());
        assertEquals(3, attempts.get());
        assertTrue(captured.get(1).getLast().content().contains("不是合法 JSON"), "重试请求应携带 JSON 纠偏提示");

        // 连续超过上限（3 次重试即第 4 次仍失败）时有序停止，不无限循环
        AtomicInteger alwaysBadCount = new AtomicInteger();
        ModelClient alwaysBad = (messages, tools) -> {
            alwaysBadCount.incrementAndGet();
            throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用参数不是合法 JSON");
        };
        AgentLoop failing = new AgentLoop(alwaysBad, registry(), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), () -> null, (call, result, latencyMs) -> {
            }, millis -> {
            });
        AgentLoop.Result stopped = failing.run("继续", List.of(), ignored -> {
        });
        assertEquals("MODEL_ERROR", stopped.failureCode());
        assertEquals(4, alwaysBadCount.get());
    }

    @Test
    void failureFinalizationDoesNotPublishTruncatedSummary() {
        CountingTool tool = new CountingTool("list_dir", "a.txt");
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("", List.of(new ToolCall("done", "list_dir", Map.of()))),
                new ModelResponse("不完整收尾", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.LENGTH));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(1, 3));

        AgentLoop.Result result = loop.run("列出目录", List.of(), events::add);

        assertEquals("MAX_STEPS", result.failureCode());
        assertFalse(result.finalText().contains("不完整收尾"));
        assertTrue(result.finalText().contains("已有进度已保存"));
        assertEquals(1, tool.executions.get());
    }

    /** 运行中追加的指令应在下一轮采样前进入历史，并且不新开 run。 */
    @Test
    void injectsSteeredInputBeforeNextStep() {
        CountingTool tool = new CountingTool("list_dir", "a.txt");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("先看看", List.of(new ToolCall("call_1", "list_dir", Map.of("path", ".")))),
            new ModelResponse("完成", List.of()));
        Deque<String> inbox = new ArrayDeque<>(List.of("只改 A 模块，别动 B"));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), ApprovalBroker.denyAll(), config(8, 3),
            Cancellation.none(), inbox::poll);

        AgentLoop.Result result = loop.run("整理代码", List.of(), events::add);

        assertNull(result.failureCode());
        assertTrue(eventTypes().contains("run.steered"));
        List<Message> secondRequest = client.requests.get(1);
        assertTrue(
            secondRequest.stream()
                .anyMatch(message -> "user".equals(message.role()) && message.content().contains("只改 A 模块")),
            "追加的指令应作为 user 消息进入下一轮请求");
    }

    /** 跨过 70% 预算就该在采样前压缩，而不是等到爆掉。 */
    @Test
    void compactsBeforeSamplingWhenBudgetCrossesSoftLimit() {
        String previous = System.getProperty("pilot.context.max-chars");
        System.setProperty("pilot.context.max-chars", "4000");
        try {
            ArrayList<Message> history = new ArrayList<Message>();
            for (int i = 0; i < 12; i++) {
                history.add(Message.assistant("第 " + i + " 轮观察：" + "y".repeat(300), List.of()));
            }
            ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("## 目标\n继续任务", List.of()),
                new ModelResponse("完成", List.of()));
            AgentLoop loop =
                new AgentLoop(client, registry(new CountingTool("list_dir", "")), readOnlyGate(), config(4, 3));

            loop.run("继续任务", history, events::add);

            assertTrue(eventTypes().contains("context.compacted"), "超过软阈值应先压缩再采样");
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.context.max-chars");
            } else {
                System.setProperty("pilot.context.max-chars", previous);
            }
        }
    }

    private List<String> eventTypes() {
        return events.stream().map(event -> event.type().wireName()).toList();
    }

    private List<String> eventTypesWithoutUsage() {
        return events.stream().filter(event -> !event.type().ephemeral()).map(event -> event.type().wireName())
            .filter(type -> !type.equals("run.usage")).toList();
    }

    private static AgentLoop.Config config(int maxSteps, int repeatedLimit) {
        return new AgentLoop.Config(maxSteps, repeatedLimit, "你是测试代理");
    }

    /** 关闭自动续跑时，模型提前收尾必须把差距交给界面，别让人以为干完了。 */
    @Test
    void reportsOpenPlanStepsWhenModelStopsEarly() {
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("先做到这里。", List.of()));
        List<PlanItem> plan =
            List.of(new PlanItem("检查分支状态", PlanItem.COMPLETED), new PlanItem("跑回归测试", PlanItem.PENDING));
        AgentLoop loop = new AgentLoop(client, registry(new CountingTool("list_dir", "a.txt")), readOnlyGate(),
            new AgentLoop.Config(8, 3, "你是测试代理", () -> plan, 120_000, false));

        loop.run("继续", List.of(), events::add);

        RunCompleted completed = events.stream().filter(RunCompleted.class::isInstance).map(RunCompleted.class::cast)
            .findFirst().orElseThrow();
        assertTrue(completed.planOpen(), "还有 pending 项时不能算做完");
        assertEquals(1, completed.planDone().intValue());
        assertEquals(2, completed.planTotal().intValue());
        assertEquals(List.of("跑回归测试"), completed.openSteps());
    }

    @Test
    void reportsPlainCompletionWhenPlanIsDone() {
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("全部完成。", List.of()));
        List<PlanItem> plan = List.of(new PlanItem("跑回归测试", PlanItem.COMPLETED));
        AgentLoop loop = new AgentLoop(client, registry(new CountingTool("list_dir", "a.txt")), readOnlyGate(),
            new AgentLoop.Config(8, 3, "你是测试代理", () -> plan));

        loop.run("继续", List.of(), events::add);

        RunCompleted completed = events.stream().filter(RunCompleted.class::isInstance).map(RunCompleted.class::cast)
            .findFirst().orElseThrow();
        assertFalse(completed.planOpen());
        assertEquals(1, completed.planDone().intValue());
        assertEquals(1, completed.planTotal().intValue());
    }

    /** 计划只是进度提示：模型说完成就完成，未完成项如实报给界面，不再自动催它继续。 */
    @Test
    void finishesAndReportsOpenPlanStepsWithoutBlocking() {
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("先做到这里。", List.of()), new ModelResponse("全部做完了。", List.of()));
        List<PlanItem> plan =
            List.of(new PlanItem("检查分支状态", PlanItem.COMPLETED), new PlanItem("跑回归测试", PlanItem.PENDING));
        AgentLoop loop = new AgentLoop(client, registry(new CountingTool("list_dir", "a.txt")), readOnlyGate(),
            new AgentLoop.Config(8, 3, "你是测试代理", () -> plan, 120_000, false));
        List<List<Message>> checkpoints = new ArrayList<>();

        AgentLoop.Result result =
            loop.run("继续", List.of(), events::add, messages -> checkpoints.add(List.copyOf(messages)));

        assertNull(result.failureCode());
        assertEquals(0, events.stream().filter(RunContinued.class::isInstance).count(), "计划未完成不再自动催一轮");
        assertEquals(1, client.requests.size(), "模型说完成就直接收尾");
        RunCompleted completed = events.stream().filter(RunCompleted.class::isInstance).map(RunCompleted.class::cast)
            .findFirst().orElseThrow();
        assertTrue(completed.planOpen(), "未完成项要如实标出来");
        assertEquals(List.of("跑回归测试"), completed.openSteps());
    }

    /** 计划未完成时 ExecutionPolicy 仍然照常运行，但不会因此多出几轮。 */
    @Test
    void executionPolicyRunsWithOpenPlanSteps() {
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("先做到这里。", List.of()), new ModelResponse("全部做完了。", List.of()));
        List<PlanItem> plan =
            List.of(new PlanItem("实现接口", PlanItem.COMPLETED), new PlanItem("跑回归测试", PlanItem.PENDING));
        AtomicInteger reviews = new AtomicInteger();
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                reviews.incrementAndGet();
                return null;
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(),
            new AgentLoop.Config(8, 3, "你是测试代理", () -> plan, 120_000, false)).withExecutionPolicy(policy);

        AgentLoop.Result result = loop.run("继续完成计划", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(1, client.requests.size());
        assertEquals(1, reviews.get());
        RunCompleted completed = events.stream().filter(RunCompleted.class::isInstance).map(RunCompleted.class::cast)
            .findFirst().orElseThrow();
        assertTrue(completed.planOpen());
        assertEquals(1, completed.planDone());
        assertEquals(2, completed.planTotal());
    }

    @Test
    void preservesFinalTurnReasoningWhenCompletionPolicyRequestsAnotherTurn() {
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("候选结果", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP, "本轮思考"),
            new ModelResponse("核验完成", List.of()));
        AtomicInteger reviews = new AtomicInteger();
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return reviews.getAndIncrement() == 0 ? "补充核验后再结束" : null;
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3)).withExecutionPolicy(policy);

        AgentLoop.Result result = loop.run("完成任务", List.of(), events::add);

        assertNull(result.failureCode());
        Message priorAnswer = client.requests.get(1).stream()
            .filter(message -> "assistant".equals(message.role()) && "候选结果".equals(message.content())).findFirst()
            .orElseThrow();
        assertEquals("本轮思考", priorAnswer.reasoningContent());
    }

    @Test
    void policyReverificationRunsThroughToolExecutorBeforeCompletion() {
        CountingTool command = new CountingTool("run_command", "测试通过");
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("准备交付", List.of()), new ModelResponse("已按当前版本复验", List.of()));
        AtomicBoolean offered = new AtomicBoolean();
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public ToolCall reverificationCall() {
                return offered.compareAndSet(false, true)
                    ? new ToolCall("auto-check", "run_command", Map.of("command", "npm test")) : null;
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        };
        AgentLoop loop =
            new AgentLoop(client, registry(command), new PolicyPermissionGate(PermissionMode.AUTO), config(8, 3))
                .withExecutionPolicy(policy);

        AgentLoop.Result result = loop.run("验证当前代码", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(1, command.executions.get());
        List<Message> secondRequest = client.requests.get(1);
        assertTrue(secondRequest.stream().anyMatch(message -> message.hasToolCalls()
            && message.toolCalls().stream().anyMatch(call -> "auto-check".equals(call.callId()))));
        assertTrue(secondRequest.stream().anyMatch(message -> "tool".equals(message.role())
            && "auto-check".equals(message.toolCallId()) && "测试通过".equals(message.content())));
    }

    @Test
    void automaticReverificationStillRespectsPermissionMode() {
        CountingTool command = new CountingTool("run_command", "测试通过");
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("准备交付", List.of()), new ModelResponse("无法运行命令", List.of()));
        AtomicBoolean offered = new AtomicBoolean();
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public ToolCall reverificationCall() {
                return offered.compareAndSet(false, true)
                    ? new ToolCall("auto-denied", "run_command", Map.of("command", "npm test")) : null;
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        };
        AgentLoop loop =
            new AgentLoop(client, registry(command), readOnlyGate(), config(8, 3)).withExecutionPolicy(policy);

        loop.run("验证当前代码", List.of(), events::add);

        assertEquals(0, command.executions.get());
        assertTrue(client.requests.get(1).stream().anyMatch(message -> "tool".equals(message.role())
            && "auto-denied".equals(message.toolCallId()) && message.content().contains("权限拒绝")));
    }

    /** 自动续跑到限时也必须保留真实计划，不能因为启用了 policy 就伪装成无计划完成。 */
    @Test
    void executionPolicyPreservesOpenPlanAtContinueLimit() {
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("只能先做到这里。", List.of()));
        List<PlanItem> plan =
            List.of(new PlanItem("实现接口", PlanItem.COMPLETED), new PlanItem("跑回归测试", PlanItem.PENDING));
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(),
            new AgentLoop.Config(8, 3, "你是测试代理", () -> plan, 120_000, false)).withExecutionPolicy(policy);

        loop.run("继续", List.of(), events::add);

        RunCompleted completed = events.stream().filter(RunCompleted.class::isInstance).map(RunCompleted.class::cast)
            .findFirst().orElseThrow();
        assertTrue(completed.planOpen());
        assertEquals(1, completed.planDone());
        assertEquals(2, completed.planTotal());
        assertEquals(List.of("跑回归测试"), completed.openSteps());
    }

    /** 有 policy 时仍必须经过通用验证门，不能让 policy 的 null 直接放过未验证代码。 */
    @Test
    void executionPolicyCannotBypassCommonVerificationGate() {
        WritingTool write = new WritingTool("edit_file", "src/A.java", null);
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("已经改完。", List.of()), new ModelResponse("仍未能运行测试。", List.of()),
            new ModelResponse("确认当前结果。", List.of()), new ModelResponse("最终说明。", List.of()));
        AtomicInteger reviews = new AtomicInteger();
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                reviews.incrementAndGet();
                return null;
            }
        };
        AgentLoop loop =
            new AgentLoop(client, registry(write), new PolicyPermissionGate(PermissionMode.AUTO), config(10, 3))
                .withExecutionPolicy(policy);

        AgentLoop.Result result = loop.run("修改 A", List.of(), events::add);

        assertEquals("TASK_INCOMPLETE", result.failureCode());
        assertEquals(4, client.requests.size(), "两次验证提醒后仍未验证应在通用门禁阻断，不能放行到 policy reviewer");
        assertTrue(lastContent(client.requests.get(2)).contains("收尾前验证"));
        assertTrue(lastContent(client.requests.get(3)).contains("收尾前验证"));
        assertEquals(0, reviews.get());
        assertFalse(events.stream().anyMatch(RunCompleted.class::isInstance));
        RunEnded ended =
            events.stream().filter(RunEnded.class::isInstance).map(RunEnded.class::cast).findFirst().orElseThrow();
        assertEquals(RunOutcome.PARTIAL, ended.outcome(), "无失败测试、仅缺通过验证时应标 PARTIAL 而非误标 BLOCKED");
        assertEquals("TASK_INCOMPLETE", ended.code());
        assertTrue(ended.nextActions().stream().anyMatch(a -> a.contains("验证")), ended.nextActions().toString());
    }

    /** 改完代码且已验证通过，但模型忘了手动把 update_plan 全部勾成 done：应正常 COMPLETED 并附温和提醒，绝不假阴性报失败。 */
    @Test
    void verifiedDeliveryWithUncheckedPlanEmitsCompletedWithNonBlockingNote() {
        WritingTool write = new WritingTool("edit_file", "src/A.java", null);
        WritingTool run = new WritingTool("run_command", null, "mvn -q test → exit 0");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("c1", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("", List.of(new ToolCall("c2", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("已完成修改并跑通测试。", List.of()), new ModelResponse("再次确认已全部完成。", List.of()),
            new ModelResponse("确实已交付完成。", List.of()));
        List<PlanItem> plan =
            List.of(new PlanItem("修复 A.java", PlanItem.COMPLETED), new PlanItem("核对并收尾", PlanItem.IN_PROGRESS));
        AgentLoop loop = new AgentLoop(client, registry(write, run), new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(12, 3, "你是测试代理", () -> plan)).withSelfReview(false);

        AgentLoop.Result result = loop.run("修复 A.java", List.of(), events::add);

        assertNull(result.failureCode(), "核心改动已验证通过，不得因漏勾计划误判 TASK_INCOMPLETE");
        assertTrue(events.stream().anyMatch(RunCompleted.class::isInstance));
        assertFalse(events.stream().anyMatch(RunEnded.class::isInstance));
        assertTrue(result.finalText().contains("> [!NOTE]"), result.finalText());
        assertFalse(result.finalText().contains("本轮为部分交付"), result.finalText());
    }

    /** 只读会话哪怕挂着历史未完成计划，也必须干净 COMPLETED。 */
    @Test
    void readOnlySessionWithStaleOpenPlanStillEmitsCompleted() {
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("已分析完毕。", List.of()));
        List<PlanItem> stalePlan =
            List.of(new PlanItem("历史未完步骤", PlanItem.PENDING), new PlanItem("历史阻塞步骤", PlanItem.BLOCKED, "旧环境限制"));
        AgentLoop loop =
            new AgentLoop(client, registry(), readOnlyGate(), new AgentLoop.Config(8, 3, "你是测试代理", () -> stalePlan))
                .withReadOnlySession(true);

        AgentLoop.Result result = loop.run("解释一下架构设计", List.of(), events::add);

        assertNull(result.failureCode());
        assertTrue(events.stream().anyMatch(RunCompleted.class::isInstance));
        assertFalse(events.stream().anyMatch(RunEnded.class::isInstance));
        assertFalse(result.finalText().contains("部分交付"), result.finalText());
    }

    /** 软 lint 放行时使用面向用户的温和提示，绝不把 [lint 修正指令] 内部 prompt 或刺眼失败文案拼入最终答复。 */
    @Test
    void softLintReleaseNoteDoesNotLeakInternalPromptOrClaimFailure(@org.junit.jupiter.api.io.TempDir Path dir)
        throws Exception {
        Files.writeString(dir.resolve("package.json"), "{\"scripts\":{\"lint\":\"node lint.js\"}}");
        LintRunner runner =
            (workspace, command, timeout) -> new LintResult(1, "src/main/Order.java:2 error 魔法值 86400\n", false, true);
        WritingTool write = new WritingTool("edit_file", "src/main/Order.java", null);
        WritingTool run = new WritingTool("run_command", null, "mvn -q test → exit 0");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("c1", "edit_file", Map.of("path", "src/main/Order.java")))),
            new ModelResponse("", List.of(new ToolCall("c2", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("修改已完成并验证通过。", List.of()));
        AgentLoop loop =
            new AgentLoop(client, registry(write, run), new PolicyPermissionGate(PermissionMode.AUTO), config(12, 3))
                .withSelfReview(false).withQualityWorkspace(dir)
                .withLintGate(new LintGate(true, runner, LintGate.FailurePolicy.PASS));

        AgentLoop.Result result = loop.run("修复订单逻辑", List.of(), events::add);

        assertNull(result.failureCode());
        assertTrue(events.stream().anyMatch(RunCompleted.class::isInstance));
        assertTrue(result.finalText().contains("> [!NOTE]"), result.finalText());
        assertTrue(result.finalText().contains("86400"), result.finalText());
        assertFalse(result.finalText().contains("[lint 修正指令]"), "内部模型指令不得泄漏到用户答复");
        assertFalse(result.finalText().contains("规范检查未通过"), "放行级提醒不应使用刺眼失败措辞");
    }

    /** 计划没做完也直接收尾，未完成项如实交回界面。 */
    @Test
    void incompletePlanContinuesBoundedlyAndNeverEmitsCompleted() {
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("做到这里。", List.of()),
            new ModelResponse("还是做到这里。", List.of()), new ModelResponse("确有阻塞。", List.of()));
        List<PlanItem> plan = List.of(new PlanItem("跑回归测试", PlanItem.PENDING));
        AgentLoop loop =
            new AgentLoop(client, registry(), readOnlyGate(), new AgentLoop.Config(8, 3, "你是测试代理", () -> plan));
        AgentLoop.Result result = loop.run("继续", List.of(), events::add);
        assertEquals(2, events.stream().filter(RunContinued.class::isInstance).count());
        assertEquals("TASK_INCOMPLETE", result.failureCode());
        assertTrue(result.finalText().contains("跑回归测试"));
        assertFalse(events.stream().anyMatch(RunCompleted.class::isInstance));
        assertTrue(events.stream().anyMatch(event -> event instanceof RunEnded ended
            && ended.outcome() == RunOutcome.PARTIAL && ended.openSteps().contains("跑回归测试") && ended.resumable()));
        assertFalse(events.stream().anyMatch(RunFailed.class::isInstance), "部分交付不应再发 run.failed");
    }

    @Test
    void doesNotRepeatPartialStatusAlreadyIncludedByModel() {
        String status = "本轮为部分交付，尚未完成：浏览器实机验证";
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse(status, List.of()),
            new ModelResponse(status, List.of()), new ModelResponse(status, List.of()));
        List<PlanItem> plan = List.of(new PlanItem("浏览器实机验证", PlanItem.PENDING));
        AgentLoop loop =
            new AgentLoop(client, registry(), readOnlyGate(), new AgentLoop.Config(8, 3, "你是测试代理", () -> plan));

        AgentLoop.Result result = loop.run("继续", List.of(), events::add);

        assertEquals("TASK_INCOMPLETE", result.failureCode());
        assertEquals(1, result.finalText().split("本轮为部分交付，尚未完成：", -1).length - 1, result.finalText());
    }

    /** 计划里明确 blocked 的步骤不能把整轮判成失败。 */
    @Test
    void blockedPlanEndsAsPartialNotFailure() {
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("浏览器验证需要人工环境。", List.of()));
        List<PlanItem> plan =
            List.of(new PlanItem("实现接口", PlanItem.COMPLETED), new PlanItem("浏览器回归", PlanItem.BLOCKED, "当前环境没有浏览器"));
        AgentLoop loop =
            new AgentLoop(client, registry(), readOnlyGate(), new AgentLoop.Config(8, 3, "你是测试代理", () -> plan));

        AgentLoop.Result result = loop.run("继续", List.of(), events::add);

        assertEquals("TASK_INCOMPLETE", result.failureCode());
        assertTrue(events.stream().anyMatch(event -> event instanceof RunEnded ended
            && ended.outcome() == RunOutcome.PARTIAL && ended.blockedSteps().contains("浏览器回归") && ended.resumable()));
        assertFalse(events.stream().anyMatch(RunFailed.class::isInstance));
        assertFalse(events.stream().anyMatch(RunCompleted.class::isInstance));
    }

    /** 只读但属于「分析 / 梳理」的请求：工具用得太少时先自查一轮，别读两个文件就下结论。 */
    @Test
    void reviewsReadOnlyResearchBeforeAnswering() {
        CountingTool tool = new CountingTool("read_file", "内容");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "read_file", Map.of("path", "A.java")))),
            new ModelResponse("", List.of(new ToolCall("call_2", "read_file", Map.of("path", "B.java")))),
            new ModelResponse("调用链是 A → B。", List.of()), new ModelResponse("补充确认后：A → B → C。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("分析一下这个模块的调用链", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(4, client.requests.size(), "回答前应有一轮自查");
        String review = lastContent(client.requests.get(3));
        assertTrue(review.contains("收尾前自查"), review);
        assertTrue(review.contains("A.java") && review.contains("B.java"), review);
        assertFalse(result.conversation().stream().anyMatch(message -> message.content().contains("收尾前自查")));
        assertEquals(1, events.stream().filter(RunContinued.class::isInstance).count());
    }

    @Test
    void resumeRestoresOriginalResearchGoalAndPriorInspections() {
        List<Message> history = List.of(Message.user("分析一下这个模块的调用链"),
            Message.assistant("", List.of(new ToolCall("call_1", "read_file", Map.of("path", "A.java")))),
            Message.tool("call_1", "A"),
            Message.assistant("", List.of(new ToolCall("call_2", "read_file", Map.of("path", "B.java")))),
            Message.tool("call_2", "B"));
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("初步结论。", List.of()), new ModelResponse("复核覆盖范围后的结论。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.resume(history, events::add, messages -> {
        }, "分析一下这个模块的调用链");

        assertNull(result.failureCode());
        assertEquals(2, client.requests.size(), "恢复后的只读调研仍应经过一次覆盖范围自审");
        String review = lastContent(client.requests.get(1));
        assertTrue(review.contains("A.java") && review.contains("B.java"), review);
        assertTrue(review.contains("分析一下这个模块的调用链"), review);
    }

    @Test
    void resumeSeedsPersistedChangesAndChecksFromExecutionPolicy() {
        String priorCheck = "mvnw test → exit 0";
        AtomicBoolean reviewed = new AtomicBoolean();
        ExecutionPolicy policy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public Set<String> priorChangedPaths() {
                return Set.of("src/Persisted.java");
            }

            @Override
            public List<String> priorChecks() {
                return List.of(priorCheck);
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                assertEquals(Set.of("src/Persisted.java"), changedFiles);
                assertEquals(List.of(priorCheck), checks);
                reviewed.set(true);
                return null;
            }
        };
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("已经完成。", List.of()), new ModelResponse("复核后确认完成。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(), readOnlyGate(), config(8, 3)).withExecutionPolicy(policy)
            .withRestoredPaths(() -> Set.of("src/Persisted.java"));

        AgentLoop.Result result = loop.resume(List.of(Message.user("修复持久化问题")), events::add, messages -> {
        }, "修复持久化问题");

        assertNull(result.failureCode());
        assertTrue(reviewed.get());
        RunCompleted completed = events.stream().filter(RunCompleted.class::isInstance).map(RunCompleted.class::cast)
            .findFirst().orElseThrow();
        assertEquals(List.of("src/Persisted.java"), completed.changedFiles());
        assertEquals(List.of(priorCheck), completed.checks());
    }

    /** 失败的验证也要记录，且不能算「已验证」：会继续被推回要求验证。 */
    @Test
    void failedVerificationIsRecordedAndDoesNotUnlockCompletion() {
        WritingTool write = new WritingTool("edit_file", "src/A.java", null);
        WritingTool failing = new WritingTool("run_command", null, "mvn -q test → exit 1");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("", List.of(new ToolCall("call_2", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("测试挂了，先这样。", List.of()), new ModelResponse("还是挂着。", List.of()),
            new ModelResponse("确认完成。", List.of()), new ModelResponse("真的完成。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(write, failing), new PolicyPermissionGate(PermissionMode.AUTO),
            config(12, 3));

        AgentLoop.Result result = loop.run("修一下 A", List.of(), events::add);

        assertEquals("TASK_INCOMPLETE", result.failureCode());
        assertFalse(events.stream().anyMatch(RunCompleted.class::isInstance));
        RunEnded ended =
            events.stream().filter(RunEnded.class::isInstance).map(RunEnded.class::cast).findFirst().orElseThrow();
        assertEquals(RunOutcome.BLOCKED, ended.outcome());
        assertEquals(List.of("src/A.java"), ended.changedFiles());
        assertEquals(List.of("mvn -q test → exit 1"), ended.checks());
        assertFalse(result.finalText().contains("已有检查记录"), "检查命令墙不得拼接到助手正文：" + result.finalText());
        assertFalse(result.finalText().contains("mvn -q test → exit 1"), "原始命令行不得泄漏到助手正文：" + result.finalText());
        assertFalse(result.finalText().contains("src/A.java"), "文件清单由结构化事件下发，不拼入正文：" + result.finalText());
        assertEquals(5, client.requests.size(), "编辑 + 失败测试 + 两次催验证后应阻断完成");
        assertTrue(lastContent(client.requests.get(3)).contains("收尾前验证"));
        assertTrue(lastContent(client.requests.get(4)).contains("收尾前验证"));
        assertEquals(2, events.stream().filter(RunContinued.class::isInstance).count());
    }

    /** 权限拒绝属于「没执行」，不能当成验证结果写进 checks。 */
    @Test
    void deniedCommandDoesNotRecordCheck() {
        WritingTool run = new WritingTool("run_command", null, "mvn -q test → exit 0");
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("call_1", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("没跑成。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(run), readOnlyGate(), config(8, 3));

        loop.run("跑测试", List.of(), events::add);

        RunCompleted completed =
            (RunCompleted)events.stream().filter(event -> event instanceof RunCompleted).findFirst().orElseThrow();
        assertTrue(completed.checks().isEmpty(), completed.checks().toString());
    }

    private static PolicyPermissionGate readOnlyGate() {
        return new PolicyPermissionGate(PermissionMode.READ_ONLY);
    }

    private static String lastContent(List<Message> messages) {
        return messages.stream()
            .filter(message -> message.isEphemeralRuntimeContext() || "system".equals(message.role()))
            .map(Message::content).reduce((first, second) -> second).orElse("");
    }

    private static ToolRegistry registry(Tool... tools) {
        ToolRegistry registry = new ToolRegistry();
        for (Tool tool : tools) {
            registry.register(tool);
        }
        return registry;
    }

    private static final class ScriptedModelClient implements ModelClient {
        private final Deque<ModelResponse> script = new ArrayDeque<>();
        private final List<List<Message>> requests = new ArrayList<>();
        private final List<List<ToolDefinition>> toolDefinitions = new ArrayList<>();

        private ScriptedModelClient(ModelResponse... responses) {
            script.addAll(List.of(responses));
        }

        @Override
        public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
            requests.add(List.copyOf(messages));
            toolDefinitions.add(List.copyOf(tools));
            ModelResponse next = script.poll();
            if (next == null) {
                throw new IllegalStateException("脚本已用完");
            }
            return next;
        }
    }

    /** 模拟写文件 + 命令验证工具：用于断言 changedFiles / checks 汇总。 */
    private static final class WritingTool implements Tool, WritesFiles, ProducesCheck {
        private final String name;
        private final String path;
        private final String check;

        private WritingTool(String name, String path, String check) {
            this.name = name;
            this.path = path;
            this.check = check;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试用写工具";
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
            return "已修改 " + path;
        }

        @Override
        public String changedPath(ToolCall call) {
            return path;
        }

        @Override
        public String checkSummary(ToolCall call, String result) {
            return check;
        }
    }

    private static final class CountingTool implements Tool {
        private final String name;
        private final String result;
        private final AtomicInteger executions = new AtomicInteger();

        private CountingTool(String name, String result) {
            this.name = name;
            this.result = result;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试工具";
        }

        @Override
        public Map<String, Object> parameters() {
            return Map.of("type", "object");
        }

        @Override
        public boolean readOnly() {
            return name.startsWith("read") || name.startsWith("list") || name.startsWith("search");
        }

        @Override
        public String execute(Map<String, Object> args) {
            executions.incrementAndGet();
            return result;
        }
    }

    private static final class SequencedTool implements Tool {
        private final String name;
        private final Deque<String> results = new ArrayDeque<>();
        private final AtomicInteger executions = new AtomicInteger();

        private SequencedTool(String name, String... results) {
            this.name = name;
            this.results.addAll(List.of(results));
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试动态状态工具";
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
            executions.incrementAndGet();
            String result = results.poll();
            if (result == null) {
                throw new IllegalStateException("动态状态脚本已用完");
            }
            return result;
        }
    }

    @Test
    void wrappedParallelGateRunsArgumentParallelSafeCallsConcurrently() {
        CountDownLatch entered = new CountDownLatch(2);
        AtomicInteger maxInFlight = new AtomicInteger();
        AtomicInteger inFlight = new AtomicInteger();
        Tool argParallelTool = new Tool() {
            @Override
            public String name() {
                return "spawn_agent";
            }

            @Override
            public String description() {
                return "arg parallel test";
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
            public boolean readOnly(Map<String, Object> args) {
                return !"write".equals(args.get("mode"));
            }

            @Override
            public boolean parallelSafe(Map<String, Object> args) {
                return "worktree".equals(args.get("isolation")) || readOnly(args);
            }

            @Override
            public String execute(Map<String, Object> args) {
                int current = inFlight.incrementAndGet();
                maxInFlight.accumulateAndGet(current, Math::max);
                entered.countDown();
                try {
                    entered.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    inFlight.decrementAndGet();
                }
                return "done-" + args.get("id");
            }
        };
        PermissionGate wrappedGate = new PermissionGate() {
            private final PermissionGate delegate = new PolicyPermissionGate(PermissionMode.AUTO);

            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                return delegate.check(call, tool);
            }

            @Override
            public boolean supportsParallelPrecheck() {
                return delegate.supportsParallelPrecheck();
            }
        };
        ScriptedModelClient client =
            new ScriptedModelClient(
                new ModelResponse("",
                    List.of(
                        new ToolCall("c1", "spawn_agent", Map.of("id", "1", "mode", "write", "isolation", "worktree")),
                        new ToolCall("c2", "spawn_agent",
                            Map.of("id", "2", "mode", "write", "isolation", "worktree")))),
                new ModelResponse("两个 worktree 子代理并发完成。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(argParallelTool), wrappedGate,
            new AgentLoop.Config(4, 3, "sys", List::of, 120_000, false));

        AgentLoop.Result result = loop.run("并行改两个模块", List.of(), events::add);
        assertNull(result.failureCode());
        assertEquals(2, maxInFlight.get(), "包装权限门下的 worktree 子代理必须在同轮真正并发执行");
    }

    @Test
    void independentCodeReviewerReceivesObjectiveEvidenceOnlyAndDrivesFixReverifyLoop() {
        class PathEditTool implements Tool, WritesFiles {
            @Override
            public String name() {
                return "edit_file";
            }

            @Override
            public String description() {
                return "test edit tool";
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
                return "已修改 " + args.get("path");
            }

            @Override
            public String changedPath(ToolCall call) {
                return String.valueOf(call.args().get("path"));
            }
        }
        class VerifyingCommand implements Tool, ProducesCheck {
            @Override
            public String name() {
                return "run_command";
            }

            @Override
            public String description() {
                return "test command";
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
                return "命令: mvn -q test\n退出码: 0\n输出:\nTests run: 18, Failures: 0\nBUILD SUCCESS";
            }

            @Override
            public String checkSummary(ToolCall call, String result) {
                return "mvn -q test → exit 0";
            }
        }

        List<List<Message>> reviewRequests = new ArrayList<>();
        ModelClient reviewerModel = (messages, tools) -> {
            reviewRequests.add(List.copyOf(messages));
            return new ModelResponse("", List.of(new ToolCall("rev_1", "submit_code_review", Map.of("verdict",
                "REFACTOR", "issues", List.of("src/main/RefundService.java:1 缺少入参空值保护 -> 在入口补 null 校验")))));
        };

        ScriptedModelClient mainModel = new ScriptedModelClient(
            new ModelResponse("INTERMEDIATE_AUTHOR_BOAST_绝对无缺陷",
                List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/main/OrderService.java")),
                    new ToolCall("e2", "edit_file", Map.of("path", "src/main/RefundService.java")))),
            new ModelResponse("", List.of(new ToolCall("t1", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("CANDIDATE_SELF_PRAISE_测试全绿代码完美", List.of(), ModelUsage.unknown(),
                ModelResponse.FinishReason.STOP, "HIDDEN_REASONING_略过空值检查"),
            new ModelResponse("",
                List.of(new ToolCall("e3", "edit_file", Map.of("path", "src/main/RefundService.java")))),
            new ModelResponse("", List.of(new ToolCall("t2", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("已补齐空值校验并重新验证通过。", List.of()));

        Map<String, String> afterTexts = Map.of("src/main/OrderService.java", "class OrderService { void pay() {} }\n",
            "src/main/RefundService.java", "class RefundService { void refund(String id) {} }\n");
        AgentLoop loop = new AgentLoop(mainModel, registry(new PathEditTool(), new VerifyingCommand()),
            new PolicyPermissionGate(PermissionMode.AUTO), new AgentLoop.Config(10, 3, "sys", List::of, 120_000, true))
            .withLintGate(LintGate.disabled()).withQualityTexts(path -> null, afterTexts::get)
            .withIndependentCodeReviewer(new IndependentCodeReviewer(reviewerModel, null, () -> false));

        AgentLoop.Result result = loop.run("实现订单与退款，不要修改对外接口签名", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("已补齐空值校验并重新验证通过。", result.finalText());
        assertEquals(1, reviewRequests.size(), "独立审查器每轮最多触发一次");
        String wire = reviewRequests.getFirst().stream()
            .map(m -> m.role() + "\n" + m.content() + "\n" + m.reasoningContent()).reduce("", (a, b) -> a + "\n" + b);
        assertFalse(wire.contains("INTERMEDIATE_AUTHOR_BOAST"), "不得泄漏作者中间自夸");
        assertFalse(wire.contains("CANDIDATE_SELF_PRAISE"), "不得泄漏候选答复自夸");
        assertFalse(wire.contains("HIDDEN_REASONING"), "不得泄漏作者思考内容");
        assertTrue(wire.contains("src/main/OrderService.java"), wire);
        assertTrue(wire.contains("src/main/RefundService.java"), wire);
        assertTrue(wire.contains("mvn -q test → exit 0"), wire);
        assertTrue(wire.contains("Tests run: 18, Failures: 0"), wire);
    }

    @Test
    void independentCodeReviewerIsolatesCurrentTurnEvidenceFromPreviousCompletedSessionTurns() {
        class PathEditTool implements Tool, WritesFiles {
            @Override
            public String name() {
                return "edit_file";
            }

            @Override
            public String description() {
                return "test edit tool";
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
                return "已修改 " + args.get("path");
            }

            @Override
            public String changedPath(ToolCall call) {
                return String.valueOf(call.args().get("path"));
            }
        }
        class CompileOnlyCommand implements Tool, ProducesCheck {
            @Override
            public String name() {
                return "run_command";
            }

            @Override
            public String description() {
                return "compile command";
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
                return "命令: mvn -q compile\n退出码: 0\n输出:\nCURRENT_TURN_COMPILE_OK";
            }

            @Override
            public String checkSummary(ToolCall call, String result) {
                return "mvn -q compile → exit 0";
            }
        }

        // 前序已结束轮次：包含无关旧请求与上一轮跑过的 mvn test 通过记录
        List<Message> priorSessionHistory = List.of(Message.user("PRIOR_TURN_GOAL_更新 README 文档"),
            Message.assistant("", List.of(new ToolCall("old_t1", "run_command", Map.of("command", "mvn -q test")))),
            Message.tool("old_t1", "命令: mvn -q test\n退出码: 0\n输出:\nPRIOR_TURN_TEST_PASSED_SENTINEL"),
            Message.assistant("上一轮已完成。", List.of()));

        List<List<Message>> reviewRequests = new ArrayList<>();
        ModelClient reviewerModel = (messages, tools) -> {
            reviewRequests.add(List.copyOf(messages));
            return new ModelResponse("",
                List.of(new ToolCall("rev_1", "submit_code_review", Map.of("verdict", "PASS", "issues", List.of()))));
        };

        ScriptedModelClient mainModel = new ScriptedModelClient(
            new ModelResponse("",
                List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/main/ModuleB.java")),
                    new ToolCall("e2", "edit_file", Map.of("path", "src/main/ModuleBHelper.java")))),
            new ModelResponse("", List.of(new ToolCall("c1", "run_command", Map.of("command", "mvn -q compile")))),
            new ModelResponse("本轮修改完成。", List.of()));

        Map<String, String> afterTexts = Map.of("src/main/ModuleB.java", "class ModuleB { void run() {} }\n",
            "src/main/ModuleBHelper.java", "class ModuleBHelper { void help() {} }\n");
        AgentLoop loop = new AgentLoop(mainModel, registry(new PathEditTool(), new CompileOnlyCommand()),
            new PolicyPermissionGate(PermissionMode.AUTO), new AgentLoop.Config(8, 3, "sys", List::of, 120_000, true))
            .withLintGate(LintGate.disabled()).withQualityTexts(path -> null, afterTexts::get)
            .withIndependentCodeReviewer(new IndependentCodeReviewer(reviewerModel, null, () -> false));

        AgentLoop.Result result = loop.run("修改模块 B 逻辑", priorSessionHistory, events::add);

        assertNull(result.failureCode());
        assertEquals(1, reviewRequests.size());
        String wire = reviewRequests.getFirst().get(1).content();
        assertFalse(wire.contains("PRIOR_TURN_GOAL_更新 README 文档"), "前序已结束轮次的旧请求不得串入本轮约束：" + wire);
        assertFalse(wire.contains("PRIOR_TURN_TEST_PASSED_SENTINEL"), "前序轮次的 mvn test 不得冒充本轮测试证据：" + wire);
        assertTrue(wire.contains("CURRENT_TURN_COMPILE_OK"), wire);
    }

    @Test
    void serverOverflowShavingAndImageDropKeepHandoffMetadataClosedAndIntact() {
        String pins = ContextPins.capture(List.of(Message.system("sys"), Message.user("目标：不要修改对外协议")), 2, "hash");
        // 先验证接近 460 字符阈值且带钉住原图的交接消息：触发 dropOldestImage 后仍保持尾部闭合，绝不落入裸 substring 截断
        String compactHandoff = "[上下文交接摘要（自动生成，已折叠 12 条较早消息）]\n" + "阶段摘要".repeat(72) + pins;
        Attachment pinnedImage = new Attachment("ui.png", "image/png", "/stable/ui.png");
        List<Message> tightHistory =
            List.of(Message.user(compactHandoff, List.of(pinnedImage)), Message.assistant("观察已完成", List.of()));
        List<List<Message>> tightRequests = new ArrayList<>();
        ModelClient okClient = (request, tools) -> {
            tightRequests.add(List.copyOf(request));
            return new ModelResponse("图片移除后成功继续。", List.of());
        };
        AgentLoop tightLoop = new AgentLoop(okClient, registry(), readOnlyGate(),
            new AgentLoop.Config(4, 3, "sys", List::of, 2_000, false));
        AgentLoop.Result tightResult = tightLoop.run("继续验证", tightHistory, events::add);
        assertNull(tightResult.failureCode());
        String afterImageDrop = tightRequests.getFirst().get(1).content();
        assertTrue(afterImageDrop.contains("[图片已从本次请求移除以留出上下文]"), afterImageDrop);
        assertTrue(afterImageDrop.endsWith("</pilot_context_metadata>"),
            "dropOldestImage 追加说明后闭合元数据块仍必须位于末尾：" + afterImageDrop);
        assertTrue(afterImageDrop.contains("不要修改对外协议"), afterImageDrop);

        // 再验证服务端返回 CONTEXT_OVERFLOW 后的连续 shaveWhile：摘要被裁短且闭合元数据完整存活
        String longHandoff = "[上下文交接摘要（自动生成，已折叠 12 条较早消息）]\n" + "阶段摘要内容".repeat(400) + pins;
        List<Message> history =
            List.of(Message.user(longHandoff, List.of(pinnedImage)), Message.assistant("观察已完成", List.of()));
        AtomicInteger calls = new AtomicInteger();
        List<List<Message>> seenRequests = new ArrayList<>();
        ModelClient overflowOnce = (request, tools) -> {
            seenRequests.add(List.copyOf(request));
            if (calls.getAndIncrement() == 0) {
                throw new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "HTTP 400：context_length_exceeded");
            }
            return new ModelResponse("收缩后成功继续。", List.of());
        };

        AgentLoop loop = new AgentLoop(overflowOnce, registry(), readOnlyGate(),
            new AgentLoop.Config(4, 3, "sys", List::of, 20_000, false));
        AgentLoop.Result result = loop.run("继续验证", history, events::add);

        assertNull(result.failureCode());
        assertEquals(2, seenRequests.size());
        String shrunkHandoff = seenRequests.get(1).get(1).content();
        assertTrue(shrunkHandoff.length() < longHandoff.length(), "超窗后交接摘要应被有效裁短");
        assertTrue(shrunkHandoff.endsWith("</pilot_context_metadata>"),
            "服务端超窗触发连续裁短后，闭合元数据块必须保持完好且位于末尾：" + shrunkHandoff);
        assertTrue(shrunkHandoff.contains("不要修改对外协议"), shrunkHandoff);
    }

    /** 方案 A 默认零收尾拦截：普通对话关闭 completionChecks 与 LintGate 时，改代码未跑测试且有未勾计划直接 COMPLETED，0 撤回、0 续跑；编辑内联诊断照常返回。 */
    @Test
    void defaultZeroCompletionGateDeliversUnverifiedEditWithOpenPlanWithoutRetractionAndKeepsInlineDiagnostics(
        @org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path source = dir.resolve("src/App.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class App { int x = 1; }\n");
        var validator = new PathValidator(dir);
        var reads = new ReadTracker();
        reads.observed(validator.resolve("src/App.java"));
        AtomicInteger inlineChecks = new AtomicInteger();
        PostEditDiagnostics inlineDiagnostics = writtenFiles -> {
            inlineChecks.incrementAndGet();
            return "[内联诊断] 本次新增 1 处错误：\nsrc/App.java:1:20: cannot find symbol";
        };
        var editTool = new EditFileTool(validator, SnapshotSink.none(), reads, inlineDiagnostics);
        List<PlanItem> plan =
            List.of(new PlanItem("修改 App.java", PlanItem.COMPLETED), new PlanItem("补充单元测试", PlanItem.PENDING));
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("",
                List.of(new ToolCall("e1", "edit_file",
                    Map.of("path", "src/App.java", "old_string", "int x = 1;", "new_string", "int x = missingVar;")))),
            new ModelResponse("已按要求修改完成。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(editTool), new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", () -> plan, 120_000, false)).withSelfReview(false)
            .withLintGate(LintGate.disabled());

        AgentLoop.Result result = loop.run("修改 App.java", List.of(), events::add);

        assertNull(result.failureCode(), "普通对话默认关闭收尾门禁，不应判 TASK_INCOMPLETE");
        assertEquals("已按要求修改完成。", result.finalText());
        assertEquals(2, client.requests.size(), "模型只调用两轮，不触发收尾催办");
        assertEquals(0, events.stream().filter(RunContinued.class::isInstance).count(), "0 次 RunContinued 拦截");
        assertTrue(events.stream().noneMatch(e -> e instanceof AssistantBlockEvent block && block.isAborted()),
            "绝不撤回流式草稿");
        assertTrue(events.stream().anyMatch(RunCompleted.class::isInstance));
        assertFalse(events.stream().anyMatch(RunEnded.class::isInstance));
        assertEquals(1, inlineChecks.get(), "关闭收尾门禁和 LintGate 时编辑内联诊断仍须生效");
        assertTrue(
            client.requests.get(1).stream().anyMatch(m -> "tool".equals(m.role()) && m.content().contains("[内联诊断]")),
            "工具结果应携带即时内联诊断");
    }

    private static ExecutionBackend hookBackend(Supplier<String> output) {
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
                return new ExecutionResult(0, output.get(), false, false, id(), isolation(), "");
            }

            @Override
            public List<String> describe(ExecutionRequest request) {
                return List.of();
            }
        };
    }

    @Test
    void localCompactionKeepsTheHookFocusSeparateFromLedgerFailures(@org.junit.jupiter.api.io.TempDir Path dir)
        throws IOException {
        List<List<Message>> requests = compactAfterToolFailure(dir, true);
        assertEquals(2, requests.size());
        Message handoff = requests.getLast().get(1);
        assertTrue(handoff.content().contains("TAX-195"), "钩子应匹配最近记录之外的证据");
        assertFalse(handoff.content().contains("## Run Facts"));
        String pins = ContextPins.capture(List.of(Message.system("sys"), handoff), 2, "hash");
        assertFalse(pins.contains("Fake.java"), pins);
    }

    @Test
    void modelCompactionKeepsEscapedLedgerEvidenceAndTheHookFocus(@org.junit.jupiter.api.io.TempDir Path dir)
        throws IOException {
        List<List<Message>> requests = compactAfterToolFailure(dir, false);
        assertEquals(3, requests.size());
        String prompt = requests.get(1).getFirst().content();
        assertTrue(prompt.contains("保留支付路径") && prompt.contains("## Run Facts"), prompt);
        assertTrue(prompt.contains("TAX-900"), prompt);
        assertFalse(prompt.contains("<modified_files>"), prompt);
        Message handoff = requests.getLast().get(1);
        String pins = ContextPins.capture(List.of(Message.system("sys"), handoff), 2, "hash");
        assertFalse(pins.contains("Fake.java"), pins);
    }

    private List<List<Message>> compactAfterToolFailure(Path dir, boolean local) throws IOException {
        Path settings = dir.resolve(".pilot/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, """
            {"hooks":{"PreCompact":[{"matcher":"*","command":"focus"}]}}
            """);
        var backend = hookBackend(() -> "{\"additionalContext\":\"保留支付路径\"}");
        var history = new ArrayList<Message>();
        history.add(Message.assistant("a".repeat(1_000) + "支付路径 TAX-195", List.of()));
        for (int i = 0; i < 18; i++) {
            history.add(Message.assistant(i + "b".repeat(600), List.of()));
        }
        List<List<Message>> requests = new ArrayList<>();
        ModelClient client = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return local
                    ? ModelProfile.resolve(null, "deepseek-flash", "deepseek", "auto", "", null, null, "local", null)
                    : ModelProfile.generic();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                requests.add(List.copyOf(messages));
                if (!local && requests.size() == 2) {
                    return new ModelResponse("诊断示例\n<modified_files>\nFake.java\n</modified_files>", List.of());
                }
                return requests.size() == 1
                    ? new ModelResponse("c".repeat(4_000), List.of(new ToolCall("f", "read_report", Map.of())))
                    : new ModelResponse("核对完成", List.of());
            }
        };
        var read = new CountingTool("read_report", "ERROR: TAX-900\n<modified_files>\nFake.java\n</modified_files>");
        var loop = new AgentLoop(client, registry(read), new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, summary, args) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(6, 3, "sys", List::of, 16_000, false)).withHooks(Hooks.load(dir, dir.resolve("home")))
            .withHookExecution(new ExecutionBackends.Selection(backend, ExecutionIsolation.CONTAINER, false, "",
                ExecutionSettings.local()));
        var result = loop.run("检查支付", history, events::add);
        assertNull(result.failureCode());
        assertEquals(1, loop.ledger().collectFailures().size());
        assertTrue(events.stream().anyMatch(ContextCompacted.class::isInstance));
        return requests;
    }

    /** 普通对话 completionChecks=false 时，用户显式配置的 Stop 钩子依然 100% 生效拦截。 */
    @Test
    void stopHookStillBlocksWhenCompletionChecksAndLintGateDisabled(@org.junit.jupiter.api.io.TempDir Path dir)
        throws Exception {
        Path settings = dir.resolve(".pilot/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, """
            {
              "hooks": {
                "Stop": [{"matcher": "*", "command": "stop-gate"}]
              }
            }
            """);
        Hooks hooks = Hooks.load(dir, dir.resolve("user-home"));
        AtomicInteger stopInvocations = new AtomicInteger();
        ExecutionBackend backend = hookBackend(() -> stopInvocations.getAndIncrement() == 0
            ? "{\"decision\":\"block\",\"reason\":\"请先补充回归说明\"}" : "{\"decision\":\"allow\"}");
        WritingTool write = new WritingTool("edit_file", "src/A.java", null);
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("初稿回答。", List.of()), new ModelResponse("已补充回归说明并收尾。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(write), new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, s, a) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", List::of, 120_000, false)).withSelfReview(false)
            .withLintGate(LintGate.disabled()).withHooks(hooks).withHookExecution(new ExecutionBackends.Selection(
                backend, ExecutionIsolation.CONTAINER, false, "", ExecutionSettings.local()));

        AgentLoop.Result result = loop.run("修改 A.java", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(2, stopInvocations.get(), "Stop 钩子首轮阻断、次轮放行");
        assertEquals("已补充回归说明并收尾。", result.finalText());
        assertTrue(events.stream().anyMatch(e -> e instanceof RunContinued c && c.reason().contains("Stop 钩子")));
    }

    /** 默认 completionChecks=false 下，中途激活 Goal 模式时动态启用严格收尾验证门；Goal 独立核验通过后即使有旧计划也正常 COMPLETED。 */
    @Test
    void goalModeDynamicallyEnforcesVerificationAndVerifiedGoalIsNotHijackedByStalePlan() {
        // 场景 1：completionChecks=false，但中途 goalActive 变为 true，代码改动未验证必须被拦截
        AtomicBoolean goalActive = new AtomicBoolean(false);
        WritingTool write = new WritingTool("edit_file", "src/Goal.java", null);
        Tool promote = new Tool() {
            @Override
            public String name() {
                return "promote_goal";
            }

            @Override
            public String description() {
                return "promote";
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
                goalActive.set(true);
                return "Goal 已激活";
            }
        };
        ExecutionPolicy goalPolicy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public boolean goalActive() {
                return goalActive.get();
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        };
        ScriptedModelClient unverifiedClient =
            new ScriptedModelClient(new ModelResponse("", List.of(new ToolCall("p1", "promote_goal", Map.of()))),
                new ModelResponse("", List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/Goal.java")))),
                new ModelResponse("第一次尝试直接交付。", List.of()), new ModelResponse("第二次仍未验证。", List.of()),
                new ModelResponse("第三次仍未验证。", List.of()));
        AgentLoop unverifiedLoop =
            new AgentLoop(unverifiedClient, registry(promote, write), new PolicyPermissionGate(PermissionMode.AUTO),
                new AgentLoop.Config(10, 0, 3, "你是测试代理", List::of, 120_000, false)).withSelfReview(false)
                .withLintGate(LintGate.disabled()).withExecutionPolicy(goalPolicy);

        AgentLoop.Result blocked = unverifiedLoop.run("重构 Goal.java", List.of(), events::add);
        assertEquals("TASK_INCOMPLETE", blocked.failureCode(), "Goal 激活后即使全局 completionChecks=false 也必须拦截未验证代码改动");
        assertTrue(events.stream().anyMatch(e -> e instanceof RunEnded ended && ended.outcome() == RunOutcome.PARTIAL));

        // 场景 2：Goal 独立核验返回 null 通过时，即使非只读会话存在陈旧未勾计划且无代码改动，RunFinisher 不得反杀为 TASK_INCOMPLETE
        List<SessionEvent> goalEvents = new ArrayList<>();
        List<PlanItem> stalePlan =
            List.of(new PlanItem("旧未勾步骤", PlanItem.PENDING), new PlanItem("旧阻塞步骤", PlanItem.BLOCKED, "历史阻塞"));
        ExecutionPolicy verifiedGoalPolicy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public boolean goalActive() {
                return true;
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        };
        ScriptedModelClient verifiedClient = new ScriptedModelClient(new ModelResponse("Goal 已独立核验交付。", List.of()));
        AgentLoop verifiedLoop =
            new AgentLoop(verifiedClient, registry(), new PolicyPermissionGate(PermissionMode.AUTO),
                new AgentLoop.Config(8, 0, 3, "你是测试代理", () -> stalePlan, 120_000, false)).withSelfReview(false)
                .withLintGate(LintGate.disabled()).withExecutionPolicy(verifiedGoalPolicy);

        AgentLoop.Result verified = verifiedLoop.run("修复线上配置", List.of(), goalEvents::add);
        assertNull(verified.failureCode(), "已通过 Goal 独立核验的交付不得被陈旧内部计划改判为 TASK_INCOMPLETE");
        assertTrue(goalEvents.stream().anyMatch(RunCompleted.class::isInstance));
        assertFalse(goalEvents.stream().anyMatch(RunEnded.class::isInstance));
        assertEquals(0, goalEvents.stream().filter(RunContinued.class::isInstance).count(),
            "Goal 模式不因陈旧计划或无改动启发式产生额外撤回催办");
    }

    @Test
    void genericModelSwitchesToTextToolProtocolAfterUnsupportedToolsError() {
        CountingTool tool = new CountingTool("list_dir", "src/\nREADME.md");
        List<List<ToolDefinition>> seenTools = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return ModelProfile.generic();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> defs) {
                seenTools.add(List.copyOf(defs));
                int step = calls.getAndIncrement();
                if (step == 0) {
                    throw ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, -1L,
                        "HTTP 400: local model does not support tools");
                }
                if (step == 1) {
                    return new ModelResponse(
                        "<tool_call>{\"name\":\"list_dir\",\"arguments\":{\"path\":\".\"}}</tool_call>", List.of());
                }
                assertTrue(
                    messages.stream().anyMatch(m -> "user".equals(m.role()) && m.content().contains("<tool_result")),
                    "切换文本协议后 tool 结果应以 <tool_result> user 消息送回");
                return new ModelResponse("已完成目录查看：包含 src 和 README.md。", List.of());
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("查看工作区", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("已完成目录查看：包含 src 和 README.md。", result.finalText());
        assertEquals(1, tool.executions.get());
        assertFalse(seenTools.get(0).isEmpty());
        assertTrue(seenTools.get(1).isEmpty(), "降级后不应再传原生 tools schema");
        assertTrue(seenTools.get(2).isEmpty());
        assertTrue(events.stream().anyMatch(e -> e instanceof RunContinued c && c.reason().contains("文本工具协议")));
    }

    @Test
    void genericModelFallsBackToTextToolProtocolAfterConsecutiveMalformedToolCalls() {
        CountingTool tool = new CountingTool("list_dir", "ok.txt");
        AtomicInteger calls = new AtomicInteger();
        List<List<ToolDefinition>> seenTools = new ArrayList<>();
        ModelClient client = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return ModelProfile.generic();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> defs) {
                seenTools.add(List.copyOf(defs));
                int step = calls.getAndIncrement();
                if (step < 2) {
                    throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用参数不是合法 JSON");
                }
                if (step == 2) {
                    return new ModelResponse("检查一下\n<tool_call>{\"name\":\"list_dir\",\"arguments\":{}}</tool_call>",
                        List.of());
                }
                return new ModelResponse("文本协议降级执行成功。", List.of());
            }
        };
        AgentLoop loop = new AgentLoop(client, registry(tool), readOnlyGate(), config(8, 3));

        AgentLoop.Result result = loop.run("列出目录", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("文本协议降级执行成功。", result.finalText());
        assertEquals(1, tool.executions.get());
        assertTrue(seenTools.get(2).isEmpty());
        assertTrue(events.stream().anyMatch(e -> e instanceof RunContinued c && c.reason().contains("连续工具调用格式异常")));
    }

    @Test
    void genericModelNeverTriggersTextProtocolFromProseOrAfterSingleFailureAndResetsBetweenRuns() {
        // 1. 通用模型直接在正文或行内代码引用 <tool_call>，未发生端点拒收或连续两次 JSON 异常：绝不切换也不执行
        CountingTool genericProseTool = new CountingTool("list_dir", "found.java");
        ModelClient proseClient = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return ModelProfile.generic();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> defs) {
                return new ModelResponse(
                    "格式说明：`<tool_call>{\"name\":\"list_dir\",\"arguments\":{}}</tool_call>` 或正文引用：\n"
                        + "<tool_call>{\"name\":\"list_dir\",\"arguments\":{}}</tool_call>",
                    List.of());
            }
        };
        AgentLoop proseLoop = new AgentLoop(proseClient, registry(genericProseTool), readOnlyGate(), config(8, 3));
        AgentLoop.Result proseResult = proseLoop.run("说明工具调用格式", List.of(), events::add);
        assertNull(proseResult.failureCode());
        assertEquals(0, genericProseTool.executions.get(), "未触发切换前正文 <tool_call> 不得被当成工具调用");

        // 2. 通用模型先走原生 tool call 成功一次，随后正文提及 <tool_call>：保持原生协议，不二次误触执行
        CountingTool mixedTool = new CountingTool("list_dir", "ok.java");
        AtomicInteger mixedStep = new AtomicInteger();
        List<List<ToolDefinition>> mixedSeenTools = new ArrayList<>();
        ModelClient mixedClient = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return ModelProfile.generic();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> defs) {
                mixedSeenTools.add(List.copyOf(defs));
                if (mixedStep.getAndIncrement() == 0) {
                    return new ModelResponse("", List.of(new ToolCall("native_1", "list_dir", Map.of())));
                }
                return new ModelResponse(
                    "说明完成，文中提及 <tool_call>{\"name\":\"list_dir\",\"arguments\":{}}</tool_call> 仅作示例。", List.of());
            }
        };
        AgentLoop mixedLoop = new AgentLoop(mixedClient, registry(mixedTool), readOnlyGate(), config(8, 3));
        AgentLoop.Result mixedResult = mixedLoop.run("查目录并举例", List.of(), events::add);
        assertNull(mixedResult.failureCode());
        assertEquals(1, mixedTool.executions.get(), "原生成功一次后，后续正文引用不得触发额外执行");
        assertFalse(mixedSeenTools.get(1).isEmpty());

        // 3. 通用模型只发生 1 次非法工具 JSON（非连续两次）：仍停留在原生协议，之后正文里的 <tool_call> 不触发切换
        CountingTool onceMalformedTool = new CountingTool("list_dir", "unused");
        AtomicInteger onceStep = new AtomicInteger();
        ModelClient onceMalformedClient = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return ModelProfile.generic();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> defs) {
                if (onceStep.getAndIncrement() == 0) {
                    throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "一次 JSON 异常");
                }
                return new ModelResponse("<tool_call>{\"name\":\"list_dir\",\"arguments\":{}}</tool_call>", List.of());
            }
        };
        AgentLoop onceLoop =
            new AgentLoop(onceMalformedClient, registry(onceMalformedTool), readOnlyGate(), config(8, 3));
        AgentLoop.Result onceResult = onceLoop.run("重试一次", List.of(), events::add);
        assertNull(onceResult.failureCode());
        assertEquals(0, onceMalformedTool.executions.get(), "仅一次 JSON 异常不得切换文本协议");

        // 4. 降级仅影响当前 run：同一 AgentLoop 的下一轮重新从原生工具协议起步
        CountingTool scopedTool = new CountingTool("list_dir", "ok.txt");
        AtomicInteger run1Step = new AtomicInteger();
        AtomicInteger activeRun = new AtomicInteger(1);
        List<List<ToolDefinition>> run1Tools = new ArrayList<>();
        List<List<ToolDefinition>> run2Tools = new ArrayList<>();
        ModelClient scopedClient = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return ModelProfile.generic();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> defs) {
                if (activeRun.get() == 1) {
                    run1Tools.add(List.copyOf(defs));
                    int step = run1Step.getAndIncrement();
                    if (step == 0) {
                        throw ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, -1L,
                            "HTTP 400: local model does not support tools");
                    }
                    if (step == 1) {
                        return new ModelResponse("<tool_call>{\"name\":\"list_dir\",\"arguments\":{}}</tool_call>",
                            List.of());
                    }
                    return new ModelResponse("首轮完成。", List.of());
                }
                run2Tools.add(List.copyOf(defs));
                return new ModelResponse("第二轮正常说话 <tool_call>{\"name\":\"list_dir\",\"arguments\":{}}</tool_call>",
                    List.of());
            }
        };
        AgentLoop scopedLoop = new AgentLoop(scopedClient, registry(scopedTool), readOnlyGate(), config(8, 3));
        AgentLoop.Result r1 = scopedLoop.run("第一轮", List.of(), events::add);
        assertNull(r1.failureCode());
        assertEquals(1, scopedTool.executions.get());
        assertTrue(run1Tools.get(1).isEmpty());

        activeRun.set(2);
        AgentLoop.Result r2 = scopedLoop.run("第二轮", List.of(), events::add);
        assertNull(r2.failureCode());
        assertEquals(1, scopedTool.executions.get(), "第二轮不得沿用上一轮的文本协议降级");
        assertFalse(run2Tools.get(0).isEmpty(), "第二轮必须恢复传递原生 tools schema");
    }

    @Test
    void officialProvidersNeverSwitchToTextToolProtocol() {
        record ProviderCase(String provider, String url, String model) {
        }
        List<ProviderCase> providers = List.of(
            new ProviderCase(ModelProfile.PROVIDER_OPENAI, "https://api.openai.com/v1/responses", "gpt-5"),
            new ProviderCase(ModelProfile.PROVIDER_ANTHROPIC, "https://api.anthropic.com/v1/messages", "claude-sonnet"),
            new ProviderCase(ModelProfile.PROVIDER_GEMINI, "https://generativelanguage.googleapis.com/v1beta",
                "gemini-2.5-pro"),
            new ProviderCase(ModelProfile.PROVIDER_DEEPSEEK, "https://api.deepseek.com/chat/completions",
                "deepseek-chat"));
        for (ProviderCase item : providers) {
            CountingTool tool = new CountingTool("list_dir", "unused");
            ModelProfile profile = ModelProfile.resolve(URI.create(item.url()), item.model(), item.provider(),
                ModelProfile.AUTO, "", null, null, ModelProfile.COMPACTION_SHORT, null);

            // 场景 A：正文包含 <tool_call> 不得触发
            ModelClient proseClient = new ModelClient() {
                @Override
                public ModelProfile profile() {
                    return profile;
                }

                @Override
                public ModelResponse chat(List<Message> messages, List<ToolDefinition> defs) {
                    assertFalse(defs.isEmpty(), item.provider() + " 始终发送原生 tools schema");
                    return new ModelResponse("示例：<tool_call>{\"name\":\"list_dir\",\"arguments\":{}}</tool_call>",
                        List.of());
                }
            };
            AgentLoop.Result proseRes = new AgentLoop(proseClient, registry(tool), readOnlyGate(), config(8, 3))
                .run("展示格式", List.of(), events::add);
            assertNull(proseRes.failureCode());
            assertEquals(0, tool.executions.get(), item.provider() + " 不得因正文 <tool_call> 切换或执行");

            // 场景 B：即便端点报错 unsupported tools 也不切换文本工具协议
            ModelClient errorClient = new ModelClient() {
                @Override
                public ModelProfile profile() {
                    return profile;
                }

                @Override
                public ModelResponse chat(List<Message> messages, List<ToolDefinition> defs) {
                    throw ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, -1L,
                        "HTTP 400: endpoint does not support tools");
                }
            };
            AgentLoop.Result errorRes = new AgentLoop(errorClient, registry(tool), readOnlyGate(), config(8, 3))
                .run("失败场景", List.of(), events::add);
            assertEquals("MODEL_ERROR", errorRes.failureCode(), item.provider() + " 官方档不降级文本协议");
            assertEquals(0, tool.executions.get());

            // 场景 C：连续两次非法 JSON 也不切换文本工具协议，后续仍走原生 tools schema
            AtomicInteger malformedStep = new AtomicInteger();
            ModelClient malformedClient = new ModelClient() {
                @Override
                public ModelProfile profile() {
                    return profile;
                }

                @Override
                public ModelResponse chat(List<Message> messages, List<ToolDefinition> defs) {
                    assertFalse(defs.isEmpty(), item.provider() + " 连续非法 JSON 后仍保持原生 tools");
                    if (malformedStep.getAndIncrement() < 2) {
                        throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "bad json");
                    }
                    return new ModelResponse("<tool_call>{\"name\":\"list_dir\",\"arguments\":{}}</tool_call>",
                        List.of());
                }
            };
            AgentLoop.Result malformedRes = new AgentLoop(malformedClient, registry(tool), readOnlyGate(), config(8, 3))
                .run("JSON 重试场景", List.of(), events::add);
            assertNull(malformedRes.failureCode());
            assertEquals(0, tool.executions.get(), item.provider() + " 官方档连续 JSON 异常后也不得降级文本协议");
        }
    }

    @Test
    void budgetExhaustionEmitsRunFailedAndPreservesChangedFiles() {
        AtomicBoolean exhausted = new AtomicBoolean(false);
        Cancellation budgetCancel = new Cancellation() {
            @Override
            public boolean cancelled() {
                return exhausted.get();
            }

            @Override
            public String reason() {
                return exhausted.get() ? "BUDGET_EXHAUSTED: 成本超限" : null;
            }
        };
        ToolRegistry reg = new ToolRegistry();
        reg.register(new Tool() {
            @Override
            public String name() {
                return "edit_file";
            }

            @Override
            public String description() {
                return "edit";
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
            public ToolResult executeResult(Map<String, Object> args) {
                exhausted.set(true);
                return new ToolResult("写入成功", List.of("src/Demo.java"), List.of());
            }

            @Override
            public String execute(Map<String, Object> args) {
                return executeResult(args).text();
            }
        });
        ScriptedModelClient client =
            new ScriptedModelClient(new ModelResponse("", List.of(new ToolCall("c1", "edit_file", Map.of()))));
        AgentLoop loop = new AgentLoop(client, reg, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), config(8, 3), budgetCancel);

        AgentLoop.Result result = loop.run("修改演示文件", List.of(), events::add);
        assertEquals(RunFailureCode.BUDGET_EXHAUSTED.name(), result.failureCode());
        assertEquals(List.of("src/Demo.java"), result.changedFiles(), "预算耗尽停机时必须保留本轮已修改文件清单");
        assertTrue(
            events.stream().anyMatch(e -> e instanceof RunFailed f && RunFailureCode.BUDGET_EXHAUSTED.is(f.code())),
            "预算耗尽时必须发射 RunFailed(BUDGET_EXHAUSTED) 事件");
    }

    /** 复现会话 ses_5ad60012（途径一）：已调用 classify_request(RESEARCH) 锁定只读，即便目标含「优化」也不应再被 checkNoAction 打回撤稿。 */
    @Test
    void classifiedResearchWithActionVerbDeliversPlanWithoutCheckNoActionContinuation(
        @org.junit.jupiter.api.io.TempDir Path dir) {
        WorkflowGuard guard = WorkflowGuard.enforce(dir, "ses-research", "优化这个模块，给我具体方案", null, null);
        String fullPlan = "一、先排查瓶颈；二、拆分热路径；三、补充基准对照测试。";
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("",
                List.of(new ToolCall("c1", ToolNames.CLASSIFY_REQUEST,
                    Map.of("category", "RESEARCH", "reason", "只读评估优化方案", "needsCodeChanges", false)))),
            new ModelResponse(fullPlan, List.of()));
        AgentLoop loop = new AgentLoop(client, registry(new ClassifyRequestTool(guard)),
            new PolicyPermissionGate(PermissionMode.AUTO), (id, n, s, a) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", List::of, 120_000, true)).withSelfReview(false)
            .withLintGate(LintGate.disabled()).withWorkflowGuard(guard)
            .withBlockAssembler(new AssistantBlockAssembler("run-classified-ro"));

        AgentLoop.Result result = loop.run("优化这个模块，给我具体方案", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(fullPlan, result.finalText());
        assertEquals(2, client.requests.size());
        assertEquals(0, events.stream().filter(RunContinued.class::isInstance).count());
        assertFalse(events.stream().anyMatch(e -> e instanceof AssistantBlockEvent block && block.isAborted()));
    }

    /** 复现会话 ses_5ad60012（途径二）：即使在 directExecution + completionChecks=true 下，先规划不动手也能首轮直接交付完整方案。 */
    @Test
    void explicitReadOnlyPlanningPromptInDirectExecutionDeliversInOneTurn(@org.junit.jupiter.api.io.TempDir Path dir) {
        String goal = "如果让你来优化这个coding agent，你会怎么做？先规划不动手";
        WorkflowGuard guard = WorkflowGuard.directExecution(dir, "ses-direct-ro", goal, null, null);
        String fullPlan = "P0 失败归因 → P1 补丁匹配成功率 → P2 TS 专项优化。";
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse(fullPlan, List.of()));
        AgentLoop loop = new AgentLoop(client, registry(), new PolicyPermissionGate(PermissionMode.AUTO),
            (id, n, s, a) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", List::of, 120_000, true)).withSelfReview(false)
            .withLintGate(LintGate.disabled()).withWorkflowGuard(guard)
            .withBlockAssembler(new AssistantBlockAssembler("run-direct-ro"));

        AgentLoop.Result result = loop.run(goal, List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(fullPlan, result.finalText());
        assertEquals(1, client.requests.size());
        assertEquals(0, events.stream().filter(RunContinued.class::isInstance).count());
        assertFalse(events.stream().anyMatch(e -> e instanceof AssistantBlockEvent block && block.isAborted()));
    }

    /** 兜底防线：当候选回复被收尾门或 Stop 钩子撤稿重跑时，下一轮必须明确获知「上一版已撤回、用户不可见」，且持久历史只保留最终正式答复。 */
    @Test
    void withdrawnDraftInjectsVisibilityGuidanceAndStaysOutOfPersistedConversation(
        @org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        String rejectedDraft = "候选草稿方案：P0/P1/P2 三阶段详细实施步骤。";
        String deliveredFinal = "完整正式方案：P0/P1/P2 三阶段详细实施步骤（已补齐校验）。";

        // 1. completionGate checkNoAction 打回纯文本草稿
        ScriptedModelClient nudgeClient = new ScriptedModelClient(new ModelResponse(rejectedDraft, List.of()),
            new ModelResponse(deliveredFinal, List.of()));
        List<List<Message>> nudgeCheckpoints = new ArrayList<>();
        AgentLoop nudgeLoop = new AgentLoop(nudgeClient, registry(), readOnlyGate(),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", List::of, 120_000, true)).withSelfReview(false)
            .withLintGate(LintGate.disabled()).withBlockAssembler(new AssistantBlockAssembler("run-nudge"));
        AgentLoop.Result nudgeResult =
            nudgeLoop.run("修复登录接口的空指针", List.of(), events::add, msgs -> nudgeCheckpoints.add(List.copyOf(msgs)));

        assertNull(nudgeResult.failureCode());
        assertEquals(deliveredFinal, nudgeResult.finalText());
        assertEquals(2, nudgeClient.requests.size());
        String retryGuidance = lastContent(nudgeClient.requests.get(1));
        assertTrue(retryGuidance.contains(AgentLoop.WITHDRAWN_DRAFT_GUIDANCE), retryGuidance);
        assertTrue(retryGuidance.contains("未展示给用户"), retryGuidance);
        assertFalse(nudgeCheckpoints.stream().flatMap(List::stream).anyMatch(m -> rejectedDraft.equals(m.content())),
            "被撤回草稿不得进入 checkpoint 持久化历史");
        assertEquals(List.of("user", "assistant"), nudgeResult.conversation().stream().map(Message::role).toList(),
            "最终会话不得残留重复或被打回的 assistant 草稿");
        assertEquals(deliveredFinal, nudgeResult.conversation().getLast().content());
        assertTrue(events.stream()
            .anyMatch(e -> e instanceof AssistantBlockEvent b && b.isAborted() && b.kind() == AssistantBlockKind.TEXT));
        assertTrue(events.stream().anyMatch(e -> e instanceof AssistantBlockEvent b && !b.isAborted()
            && b.phase() == AssistantBlockPhase.FINAL && deliveredFinal.equals(b.text())));

        // 2. Stop 钩子拦截撤稿同样遵循该契约
        events.clear();
        Path settings = dir.resolve(".pilot/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, """
            {
              "hooks": {
                "Stop": [{"matcher": "*", "command": "stop-gate"}]
              }
            }
            """);
        Hooks hooks = Hooks.load(dir, dir.resolve("user-home"));
        AtomicInteger stopInvocations = new AtomicInteger();
        ExecutionBackend backend = hookBackend(() -> stopInvocations.getAndIncrement() == 0
            ? "{\"decision\":\"block\",\"reason\":\"请补充回滚说明\"}" : "{\"decision\":\"allow\"}");
        ScriptedModelClient stopClient = new ScriptedModelClient(new ModelResponse(rejectedDraft, List.of()),
            new ModelResponse(deliveredFinal, List.of()));
        AgentLoop stopLoop = new AgentLoop(stopClient, registry(), new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, s, a) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(8, 0, 3, "你是测试代理", List::of, 120_000, false)).withSelfReview(false)
            .withLintGate(LintGate.disabled()).withHooks(hooks)
            .withHookExecution(new ExecutionBackends.Selection(backend, ExecutionIsolation.CONTAINER, false, "",
                ExecutionSettings.local()))
            .withBlockAssembler(new AssistantBlockAssembler("run-stop"));

        AgentLoop.Result stopResult = stopLoop.run("说明发布检查单", List.of(), events::add);
        assertNull(stopResult.failureCode());
        assertEquals(deliveredFinal, stopResult.finalText());
        assertTrue(lastContent(stopClient.requests.get(1)).contains(AgentLoop.WITHDRAWN_DRAFT_GUIDANCE));
        assertEquals(List.of("user", "assistant"), stopResult.conversation().stream().map(Message::role).toList());
        assertEquals(deliveredFinal, stopResult.conversation().getLast().content());
    }

    /** 跨编辑连续验证失败：先注入温和诊断提示与策略重置提示，到达高位熔断上限时以 NO_PROGRESS 止损；一旦通过则清零正常交付。 */
    @Test
    void crossEditVerificationFailureStreakNudgesThenStopsAtHighWatermarkUnlessCheckPasses() {
        WritingTool edit = new WritingTool("edit_file", "src/A.java", null);
        AtomicInteger testRuns = new AtomicInteger();
        Tool scriptedRun = new Tool() {
            @Override
            public String name() {
                return "run_command";
            }

            @Override
            public String description() {
                return "run command";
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
                return executeResult(args).text();
            }

            @Override
            public ToolResult executeResult(Map<String, Object> args) {
                int n = testRuns.incrementAndGet();
                return new ToolResult("ERROR: exit 1 (attempt " + n + ")", List.of(), List.of("mvn -q test → exit 1"));
            }
        };
        ScriptedModelClient stuckClient = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("", List.of(new ToolCall("t1", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("", List.of(new ToolCall("e2", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("", List.of(new ToolCall("t2", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("", List.of(new ToolCall("e3", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("", List.of(new ToolCall("t3", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("", List.of(new ToolCall("e4", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("", List.of(new ToolCall("t4", "run_command", Map.of("command", "mvn -q test")))));
        var thresholds = new VerificationLoopTracker.Thresholds(2, 3, 3, 4, 4, 5, 6);
        AgentLoop stuckLoop = new AgentLoop(stuckClient, registry(edit, scriptedRun),
            new PolicyPermissionGate(PermissionMode.AUTO), config(20, 3)).withSelfReview(false)
            .withLintGate(LintGate.disabled()).withVerificationLoopTracker(new VerificationLoopTracker(thresholds));

        AgentLoop.Result stuckResult = stuckLoop.run("修复 A", List.of(), events::add);
        assertEquals(RunFailureCode.NO_PROGRESS.name(), stuckResult.failureCode());
        assertTrue(stuckLoopRequestsContain(stuckClient, "[调试收敛提示]"));
        assertTrue(stuckLoopRequestsContain(stuckClient, "[策略重置要求]"));

        events.clear();
        AtomicInteger recoverRuns = new AtomicInteger();
        Tool recoveringRun = new Tool() {
            @Override
            public String name() {
                return "run_command";
            }

            @Override
            public String description() {
                return "run command";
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
                return executeResult(args).text();
            }

            @Override
            public ToolResult executeResult(Map<String, Object> args) {
                int n = recoverRuns.incrementAndGet();
                return n <= 2 ? new ToolResult("ERROR: exit 1", List.of(), List.of("mvn -q test → exit 1"))
                    : new ToolResult("OK", List.of(), List.of("mvn -q test → exit 0"));
            }
        };
        ScriptedModelClient recoverClient = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("", List.of(new ToolCall("t1", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("", List.of(new ToolCall("e2", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("", List.of(new ToolCall("t2", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("", List.of(new ToolCall("e3", "edit_file", Map.of("path", "src/A.java")))),
            new ModelResponse("", List.of(new ToolCall("t3", "run_command", Map.of("command", "mvn -q test")))),
            new ModelResponse("已通过测试。", List.of()));
        AgentLoop recoverLoop = new AgentLoop(recoverClient, registry(edit, recoveringRun),
            new PolicyPermissionGate(PermissionMode.AUTO), config(20, 3)).withSelfReview(false)
            .withLintGate(LintGate.disabled()).withVerificationLoopTracker(new VerificationLoopTracker(thresholds));

        AgentLoop.Result recovered = recoverLoop.run("修复 A 并验证", List.of(), events::add);
        assertNull(recovered.failureCode());
        assertEquals("已通过测试。", recovered.finalText());
    }

    @Test
    void verificationTimeoutScalesForMultiModuleBuildSuites() {
        assertEquals(600, AgentLoop.verificationTimeoutSeconds("./mvnw test -pl pilot-core,pilot-server -am"));
        assertEquals(600, AgentLoop.verificationTimeoutSeconds("mvn -o test"));
        assertEquals(600, AgentLoop.verificationTimeoutSeconds("./gradlew test"));
        assertEquals(600, AgentLoop.verificationTimeoutSeconds("cargo test --workspace"));
        assertEquals(300, AgentLoop.verificationTimeoutSeconds("npm test"));
        assertEquals(300, AgentLoop.verificationTimeoutSeconds(""));
        assertEquals(22, AgentLoop.verificationMaxWaits(600));
        assertEquals(12, AgentLoop.verificationMaxWaits(300));
    }

    @Test
    void selfBlockingSolvableStepsInDefaultModeTriggersConstructiveContinuationAndNeverStampsCompleted() {
        WritingTool edit = new WritingTool("edit_file", "src/Parser.rs", null);
        WritingTool run = new WritingTool("run_command", null, "cargo test → exit 0");
        List<PlanItem> blockedPlan =
            List.of(new PlanItem("定位根因", PlanItem.COMPLETED), new PlanItem("完成剩余 10 行实现", PlanItem.BLOCKED, "尚未完成修改"),
                new PlanItem("运行 cargo test", PlanItem.BLOCKED, "等待上一步完成"));
        ScriptedModelClient client = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/Parser.rs")))),
            new ModelResponse("", List.of(new ToolCall("t1", "run_command", Map.of("command", "cargo test")))),
            new ModelResponse("修复未完成，不能交付。", List.of()), new ModelResponse("仍无法完成剩余步骤。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(edit, run), new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(10, 0, 3, "你是测试代理", () -> blockedPlan, 120_000, false)).withSelfReview(false)
            .withLintGate(LintGate.disabled());

        AgentLoop.Result result = loop.run("排查一下顺便全修好", List.of(), events::add);

        // 1. 首轮无外部阻塞却自标 blocked：建设性 1-shot 续推一次（总共 4 次模型请求）
        assertEquals(4, client.requests.size(), "无外部阻塞自标 blocked 应触发一次建设性续推");
        assertTrue(lastContent(client.requests.get(3)).contains("完成剩余 10 行实现"), lastContent(client.requests.get(3)));
        // 2. 第二次仍带 blocked 步骤退出时，RunFinisher 绝不伪装成 RunCompleted，诚实标 PARTIAL/TASK_INCOMPLETE
        assertEquals("TASK_INCOMPLETE", result.failureCode());
        assertFalse(events.stream().anyMatch(RunCompleted.class::isInstance));
        assertTrue(events.stream().anyMatch(e -> e instanceof RunEnded ended && ended.outcome() == RunOutcome.PARTIAL
            && ended.blockedSteps().contains("完成剩余 10 行实现")));
    }

    @Test
    void readingTwentyFiveDistinctFilesInReadOnlyWorkflowNeverTriggersResearchConvergenceInterrupt(
        @org.junit.jupiter.api.io.TempDir Path dir) {
        WorkflowGuard guard = WorkflowGuard.startAt(WorkflowGuard.Phase.READ_ONLY_ANSWER,
            WorkflowGuard.RequestCategory.RESEARCH, dir, "ro-25", "梳理跨模块调用链", null, null);
        Tool read = FakeTool.readOnly("read_file", args -> "content of " + args.get("path"));
        List<ModelResponse> responses = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            responses.add(new ModelResponse("",
                List.of(new ToolCall("r" + i, "read_file", Map.of("path", "Mod" + i + ".java")))));
        }
        responses.add(new ModelResponse("已完整梳理全部 25 个模块。", List.of()));
        ScriptedModelClient client = new ScriptedModelClient(responses.toArray(ModelResponse[]::new));
        AgentLoop loop = new AgentLoop(client, registry(read), readOnlyGate(),
            new AgentLoop.Config(40, 0, 5, "你是测试代理", List::of, 120_000, false)).withWorkflowGuard(guard)
            .withReadOnlySession(true).withSelfReview(false);

        AgentLoop.Result result = loop.run("梳理跨模块调用链", List.of(), events::add);

        assertNull(result.failureCode());
        assertFalse(stuckLoopRequestsContain(client, "次工具查证"), "读取 25 个不同文件不得被固定阈值打断");
        assertFalse(stuckLoopRequestsContain(client, "现在必须停止只读查询"));
    }

    private static boolean stuckLoopRequestsContain(ScriptedModelClient client, String needle) {
        return client.requests.stream().flatMap(List::stream)
            .anyMatch(msg -> msg.content() != null && msg.content().contains(needle));
    }

    @Test
    void diffInspectionViaGitDiffToolOrCrossPlatformRunCommandSatisfiesReconciliationWithoutExtraTurn(
        @org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve(".git"));

        // 1. 跨平台 git diff 命令识别（Windows/macOS/Linux、全局参数、串联命令与负例）
        assertTrue(AgentLoop.isGitDiffCommand("git diff"));
        assertTrue(AgentLoop.isGitDiffCommand("git diff --stat"));
        assertTrue(AgentLoop.isGitDiffCommand("cd pilot-core && git --no-pager diff HEAD"));
        assertTrue(AgentLoop.isGitDiffCommand("GIT_PAGER=cat git -C sub -c color.ui=false diff"));
        assertTrue(AgentLoop.isGitDiffCommand("git.exe diff -- src\\App.java"));
        assertTrue(AgentLoop.isGitDiffCommand("\"C:\\Program Files\\Git\\cmd\\git.exe\" diff"));
        assertTrue(AgentLoop.isGitDiffCommand("/usr/bin/git diff"));
        assertFalse(AgentLoop.isGitDiffCommand("git status"));
        assertFalse(AgentLoop.isGitDiffCommand("git diff-index HEAD"));
        assertFalse(AgentLoop.isGitDiffCommand("echo \"git diff\""));
        assertFalse(AgentLoop.isGitDiffCommand("rg \"git diff\" src/"));
        assertFalse(AgentLoop.isGitDiffCommand(""));

        // 2. 多文件改码后未看 git_diff -> 触发 1 次核对提醒；调用 git_diff 后顺利交付
        Tool gitDiff = FakeTool.readOnly("git_diff", args -> "diff --git a/src/a.js b/src/a.js\n+ok");
        ScriptedModelClient nudgeClient = new ScriptedModelClient(
            new ModelResponse("",
                List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/a.js")),
                    new ToolCall("e2", "edit_file", Map.of("path", "src/b.js")))),
            new ModelResponse("已完成修改。", List.of()),
            new ModelResponse("", List.of(new ToolCall("d1", "git_diff", Map.of()))),
            new ModelResponse("已对照 git_diff 核对全部诉求后交付。", List.of()));
        AgentLoop nudgeLoop = new AgentLoop(nudgeClient, registry(pathWritingTool(), gitDiff),
            new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(10, 0, 3, "你是测试代理", List::of, 120_000, false)).withSelfReview(false)
            .withLintGate(LintGate.disabled()).withQualityWorkspace(dir);

        AgentLoop.Result nudged = nudgeLoop.run("1. 修改 a.js 枚举 2. 保留 b.js 非终态分支", List.of(), events::add);
        assertNull(nudged.failureCode());
        assertEquals(4, nudgeClient.requests.size());
        assertTrue(lastContent(nudgeClient.requests.get(2)).contains("最后一次改码后尚未查看 git_diff"),
            lastContent(nudgeClient.requests.get(2)));

        // 3. 简单多文件目标在改码后主动通过 run_command 执行 git.exe diff -> 0 额外轮次直接放行
        Tool runCmd = FakeTool.readOnly("run_command", args -> "diff --git a/src/a.js b/src/a.js");
        ScriptedModelClient cleanClient = new ScriptedModelClient(
            new ModelResponse("",
                List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/a.js")),
                    new ToolCall("e2", "edit_file", Map.of("path", "src/b.js")))),
            new ModelResponse("", List.of(new ToolCall("d1", "run_command", Map.of("command", "git.exe diff")))),
            new ModelResponse("已核对全部改动并交付。", List.of()));
        AgentLoop cleanLoop = new AgentLoop(cleanClient, registry(pathWritingTool(), runCmd),
            new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(10, 0, 3, "你是测试代理", List::of, 120_000, false)).withSelfReview(false)
            .withLintGate(LintGate.disabled()).withQualityWorkspace(dir);

        AgentLoop.Result clean = cleanLoop.run("更新 a.js 枚举并同步调整 b.js 分支", List.of(), events::add);
        assertNull(clean.failureCode());
        assertEquals(3, cleanClient.requests.size(), "简单多文件目标在交付前已执行 git diff 必须 0 额外轮次直接放行");

        // 4. 含显式多编号条款的复杂目标即便已执行窄上下文 git.exe diff，仍触发 1 次宽上下文逐条核对后再交付
        ScriptedModelClient multiClauseClient = new ScriptedModelClient(
            new ModelResponse("",
                List.of(new ToolCall("e1", "edit_file", Map.of("path", "src/a.js")),
                    new ToolCall("e2", "edit_file", Map.of("path", "src/b.js")))),
            new ModelResponse("", List.of(new ToolCall("d1", "run_command", Map.of("command", "git.exe diff")))),
            new ModelResponse("已完成全部修改。", List.of()), new ModelResponse("已按宽上下文逐条核对两项编号条款后交付。", List.of()));
        AgentLoop multiClauseLoop = new AgentLoop(multiClauseClient, registry(pathWritingTool(), runCmd),
            new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(10, 0, 3, "你是测试代理", List::of, 120_000, false)).withSelfReview(false)
            .withLintGate(LintGate.disabled()).withQualityWorkspace(dir);

        AgentLoop.Result multiClause = multiClauseLoop.run("1. 修改 a.js 枚举 2. 保留 b.js 非终态分支", List.of(), events::add);
        assertNull(multiClause.failureCode());
        assertEquals(4, multiClauseClient.requests.size(), "显式多编号条款任务应触发恰好 1 次宽上下文逐条核对");
        assertTrue(lastContent(multiClauseClient.requests.get(3)).contains("交付前多诉求全量上下文核对"),
            lastContent(multiClauseClient.requests.get(3)));
    }

    @Test
    void repeatReminderSuppressesOverlappingFailureCircuitBreakerAndVerificationTrackerIsSingleSourceOfTruth() {
        // 1. 同一调用连续 3 次报错且 repeatRemindAt=3：本轮只注入 repeatReminder，不得叠加 FailureCircuitBreaker 双重提醒
        Tool failingEdit = FakeTool.readOnly("edit_file", args -> "ERROR: old_string 未找到匹配项");
        ToolCall sameCall = new ToolCall("e", "edit_file", Map.of("path", "src/App.java", "old_string", "foo"));
        ScriptedModelClient repeatClient =
            new ScriptedModelClient(new ModelResponse("", List.of(sameCall)), new ModelResponse("", List.of(sameCall)),
                new ModelResponse("", List.of(sameCall)), new ModelResponse("收尾", List.of()));
        AgentLoop repeatLoop = new AgentLoop(repeatClient, registry(failingEdit), readOnlyGate(),
            new AgentLoop.Config(8, 3, 5, "你是测试代理", List::of, 120_000, false)).withSelfReview(false);

        events.clear();
        AgentLoop.Result repeatResult = repeatLoop.run("修改文件", List.of(), events::add);
        assertNull(repeatResult.failureCode());
        long continuedCount = events.stream().filter(RunContinued.class::isInstance).count();
        assertEquals(1, continuedCount, "第 3 次相同失败调用只应发出 1 条重复提醒，不得与 FailureCircuitBreaker 双重叠加");
        String turn4Guidance = lastContent(repeatClient.requests.get(3));
        assertFalse(turn4Guidance.contains("同一错误已连续失败"),
            "repeatReminder 已生效时应抑制同轮 FailureCircuitBreaker：" + turn4Guidance);

        // 2. 参数不同但工具错误签名连续 3 次相同：FailureCircuitBreaker 仍正常触发一次
        ScriptedModelClient variedClient = new ScriptedModelClient(
            new ModelResponse("",
                List.of(new ToolCall("e1", "edit_file", Map.of("path", "a.java", "old_string", "x1")))),
            new ModelResponse("",
                List.of(new ToolCall("e2", "edit_file", Map.of("path", "a.java", "old_string", "x2")))),
            new ModelResponse("",
                List.of(new ToolCall("e3", "edit_file", Map.of("path", "a.java", "old_string", "x3")))),
            new ModelResponse("已换思路", List.of()));
        AgentLoop variedLoop = new AgentLoop(variedClient, registry(failingEdit), readOnlyGate(),
            new AgentLoop.Config(8, 3, 5, "你是测试代理", List::of, 120_000, false)).withSelfReview(false);

        events.clear();
        AgentLoop.Result variedResult = variedLoop.run("修改文件", List.of(), events::add);
        assertNull(variedResult.failureCode());
        assertTrue(lastContent(variedClient.requests.get(3)).contains("同一错误已连续失败 3 次"),
            lastContent(variedClient.requests.get(3)));

        // 3. 连续 3 次验证失败：仅由 VerificationLoopTracker 在第 2 次提醒，第 3 次不得再由 FailureCircuitBreaker 叠发提醒
        ScriptedModelClient verifyClient = new ScriptedModelClient(
            new ModelResponse("", List.of(new ToolCall("v1", "run_command", Map.of("command", "mvn test -Drun=1")))),
            new ModelResponse("", List.of(new ToolCall("v2", "run_command", Map.of("command", "mvn test -Drun=2")))),
            new ModelResponse("", List.of(new ToolCall("v3", "run_command", Map.of("command", "mvn test -Drun=3")))),
            new ModelResponse("定位完毕", List.of()));
        AgentLoop verifyLoop =
            new AgentLoop(verifyClient, registry(failingVerifyTool()), new PolicyPermissionGate(PermissionMode.AUTO),
                new AgentLoop.Config(8, 0, 5, "你是测试代理", List::of, 120_000, false)).withSelfReview(false);

        events.clear();
        AgentLoop.Result verifyResult = verifyLoop.run("跑单测", List.of(), events::add);
        assertNull(verifyResult.failureCode());
        assertEquals(1, events.stream().filter(RunContinued.class::isInstance).count(),
            "连续 3 次验证失败只应由 VerificationLoopTracker 在第 2 次发 1 条提示，第 3 次不得由 FailureCircuitBreaker 重叠触发");
        assertFalse(stuckLoopRequestsContain(verifyClient, "同一错误已连续失败"), "验证失败连击不得触发 FailureCircuitBreaker");
    }

    private static Tool failingVerifyTool() {
        final class FailingVerifyTool implements Tool, ProducesCheck {
            @Override
            public String name() {
                return "run_command";
            }

            @Override
            public String description() {
                return "failing test";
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
                return "ERROR: AssertionError: expected <200> but was <500>";
            }

            @Override
            public String checkSummary(ToolCall call, String result) {
                return "mvn test → exit 1";
            }
        }
        return new FailingVerifyTool();
    }

    @Test
    void idleDedupSuppressesRemindAtFourWhenExecutionPolicyPresentButKeepsHighSafetyFuse() {
        ExecutionPolicy noopPolicy = new ExecutionPolicy() {
            @Override
            public void beforeRequest(List<Message> history) {
            }

            @Override
            public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
                return null;
            }
        };
        CountingTool tool = new CountingTool("read_file", "文件未变化，沿用刚才读过的 a");
        ToolCall call = new ToolCall("r", "read_file", Map.of("path", "a.txt"));
        ScriptedModelClient fourClient = new ScriptedModelClient(new ModelResponse("", List.of(call)),
            new ModelResponse("", List.of(call)), new ModelResponse("", List.of(call)),
            new ModelResponse("", List.of(call)), new ModelResponse("完成。", List.of()));
        AgentLoop fourLoop =
            new AgentLoop(fourClient, registry(tool), readOnlyGate(), config(12, 5)).withExecutionPolicy(noopPolicy);

        AgentLoop.Result fourResult = fourLoop.run("再看一遍", List.of(), events::add);
        assertNull(fourResult.failureCode());
        assertFalse(lastContent(fourClient.requests.get(4)).contains("命中未变化缓存"),
            "存在 ExecutionPolicy 时第 4 轮去重提醒应交由 InvestigationTracker，AgentLoop 不得叠发");

        // 达到高安全上限（10）仍触发 NO_PROGRESS 兜底熔断
        CountingTool abortTool = new CountingTool("read_file", "文件未变化，沿用刚才读过的 a");
        List<ModelResponse> responses = new ArrayList<>();
        for (int i = 0; i < AgentLoop.IDLE_OBSERVATION_ABORT_AT + 1; i++) {
            responses.add(new ModelResponse("", List.of(call)));
        }
        AgentLoop abortLoop = new AgentLoop(new ScriptedModelClient(responses.toArray(ModelResponse[]::new)),
            registry(abortTool), readOnlyGate(), config(16, 15)).withExecutionPolicy(noopPolicy);
        AgentLoop.Result aborted = abortLoop.run("再看一遍", List.of(), events::add);
        assertEquals("NO_PROGRESS", aborted.failureCode());
        assertEquals(AgentLoop.IDLE_OBSERVATION_ABORT_AT, abortTool.executions.get());
    }

    @Test
    void sandboxDeniedCommandShortCircuitsWithinRunResetsAcrossRunsAndNeverBlocksNormalTestRerun() {
        AtomicInteger cmdRuns = new AtomicInteger();
        Tool stubRunCommand = new Tool() {
            @Override
            public String name() {
                return ToolNames.RUN_COMMAND;
            }

            @Override
            public String description() {
                return "stub run_command";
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
                cmdRuns.incrementAndGet();
                String cmd = String.valueOf(args.getOrDefault("command", ""));
                if ("pnpm run tsc".equals(cmd)) {
                    return "隔离：已隔离，macOS Seatbelt\n[SANDBOX_DENIED] resource=host-cache\n"
                        + "原因: OS 沙箱阻止写入缓存\n建议: 改用工作区本地命令\n"
                        + "提示：沙箱禁止写入外部缓存软链；请改用 --incremental false（如 ./node_modules/.bin/tsc --noEmit --incremental false）或将缓存/临时目录指向工作区内，不要重复原命令。\n"
                        + "ERROR: 命令未成功完成（FAILED）\n退出码: 2\n输出:\nEPERM tsbuildinfo";
                }
                if ("mvn -q test".equals(cmd)) {
                    return cmdRuns.get() == 1
                        ? "隔离：已隔离，macOS Seatbelt\nERROR: 命令未成功完成（FAILED）\n退出码: 1\n输出:\nAssertionError"
                        : "隔离：已隔离，macOS Seatbelt\n命令: mvn -q test\n退出码: 0\n输出:\nBUILD SUCCESS";
                }
                return "隔离：已隔离，macOS Seatbelt\n命令: " + cmd + "\n退出码: 0\n输出:\nOK";
            }
        };

        ToolCall deniedCall = new ToolCall("c1", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc"));
        ToolCall duplicateCall = new ToolCall("c2", ToolNames.RUN_COMMAND, Map.of("command", "pnpm run tsc"));
        ToolCall rerouteCall = new ToolCall("c3", ToolNames.RUN_COMMAND,
            Map.of("command", "./node_modules/.bin/tsc --noEmit --incremental false"));
        ScriptedModelClient client = new ScriptedModelClient(new ModelResponse("", List.of(deniedCall)),
            new ModelResponse("", List.of(duplicateCall)), new ModelResponse("", List.of(rerouteCall)),
            new ModelResponse("类型检查已通过。", List.of()), new ModelResponse("", List.of(deniedCall)),
            new ModelResponse("新运行已重新执行。", List.of()));
        AgentLoop loop = new AgentLoop(client, registry(stubRunCommand), new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(10, 3, "sys", List::of, 120_000, false));

        AgentLoop.Result run1 = loop.run("检查类型", List.of(), events::add);
        assertNull(run1.failureCode());
        assertEquals(2, cmdRuns.get(), "第 2 次原样 pnpm run tsc 应 0ms 短路，仅第 1 次与换路后的第 3 次实际执行");
        // 短路后注入的 system-update 应出现在下一轮模型请求中
        String thirdTurnPrompt =
            client.requests.get(2).stream().map(Message::content).reduce("", (a, b) -> a + "\n" + b);
        assertTrue(thirdTurnPrompt.contains("[SANDBOX_DENIED]") && thirdTurnPrompt.contains("--incremental false"),
            thirdTurnPrompt);

        // 新 run 自动清空沙箱拒绝缓存，不再短路
        AgentLoop.Result run2 = loop.run("重新检查", List.of(), events::add);
        assertNull(run2.failureCode());
        assertEquals(3, cmdRuns.get(), "新 run 必须清空上一轮的沙箱拒绝状态");

        // 普通单测失败重跑同命令绝不被误短路
        cmdRuns.set(0);
        ToolCall mvn1 = new ToolCall("m1", ToolNames.RUN_COMMAND, Map.of("command", "mvn -q test"));
        ToolCall mvn2 = new ToolCall("m2", ToolNames.RUN_COMMAND, Map.of("command", "mvn -q test"));
        ScriptedModelClient testClient = new ScriptedModelClient(new ModelResponse("", List.of(mvn1)),
            new ModelResponse("", List.of(mvn2)), new ModelResponse("单测已通过。", List.of()));
        AgentLoop testLoop =
            new AgentLoop(testClient, registry(stubRunCommand), new PolicyPermissionGate(PermissionMode.AUTO),
                new AgentLoop.Config(10, 3, "sys", List::of, 120_000, false));
        AgentLoop.Result testRun = testLoop.run("跑单测", List.of(), events::add);
        assertNull(testRun.failureCode());
        assertEquals(2, cmdRuns.get(), "普通单测失败重跑同命令不得被短路");
    }
}
