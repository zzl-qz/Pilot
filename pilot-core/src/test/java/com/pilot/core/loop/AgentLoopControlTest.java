package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunSteered;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.ExecutionBackend;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.exec.ExecutionIsolation;
import com.pilot.core.exec.ExecutionRequest;
import com.pilot.core.exec.ExecutionResult;
import com.pilot.core.exec.ExecutionSettings;
import com.pilot.core.hook.Hooks;
import com.pilot.core.lint.LintGate;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.quality.AdversarialReasoningReviewer;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.ToolRegistry;

class AgentLoopControlTest {
    @Test
    void correctionDuringModelRequestSkipsObsoleteToolBatch() throws Exception {
        CountDownLatch called = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ConcurrentLinkedQueue<String> pending = new ConcurrentLinkedQueue<String>();
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger turns = new AtomicInteger();
        ArrayList<List<Message>> requests = new ArrayList<List<Message>>();
        ArrayList<SessionEvent> events = new ArrayList<SessionEvent>();
        ModelClient model = (messages, definitions) -> {
            requests.add(messages);
            if (turns.getAndIncrement() == 0) {
                called.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return new ModelResponse("旧方案", List.of(call("a"), call("b")));
            }
            return new ModelResponse("按纠正后的范围完成", List.of());
        };
        AgentLoop loop = loop(model, registry(() -> executions.incrementAndGet()), () -> false, pending::poll);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<AgentLoop.Result> future = executor.submit(() -> loop.run("原始目标", List.of(), events::add));
            assertTrue(called.await(5, TimeUnit.SECONDS));
            pending.add("只处理测试，不修改实现");
            release.countDown();
            AgentLoop.Result result = future.get(5, TimeUnit.SECONDS);
            assertNull(result.failureCode());
            assertEquals(0, executions.get());
            assertEquals(2, turns.get());
            assertEquals(List.of("a", "b"),
                requests.get(1).stream().filter(m -> m.role().equals("tool")).map(Message::toolCallId).toList());
            assertEquals("只处理测试，不修改实现", requests.get(1).getLast().content());
            assertFalse(events.stream().anyMatch(e -> e instanceof AssistantBlockEvent block
                && block.phase() == AssistantBlockPhase.FINAL && "旧方案".equals(block.text())));
            assertEquals(1, events.stream().filter(RunCompleted.class::isInstance).count());
        }
    }

    @Test
    void steeringBetweenToolsPreservesFirstResultAndSkipsRemainingCalls() {
        ConcurrentLinkedQueue<String> pending = new ConcurrentLinkedQueue<String>();
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger turns = new AtomicInteger();
        ArrayList<List<Message>> requests = new ArrayList<List<Message>>();
        ModelClient model = (messages, definitions) -> {
            requests.add(messages);
            return turns.getAndIncrement() == 0 ? new ModelResponse("", List.of(call("a"), call("b"), call("c")))
                : new ModelResponse("已重新规划", List.of());
        };
        AgentLoop loop = loop(model, registry(() -> {
            executions.incrementAndGet();
            pending.add("停止旧方案，只检查日志");
        }), () -> false, pending::poll);
        ArrayList<SessionEvent> events = new ArrayList<SessionEvent>();
        AgentLoop.Result result = loop.run("原目标", List.of(), events::add);
        assertNull(result.failureCode());
        assertEquals(1, executions.get());
        List<Message> outputs = requests.get(1).stream().filter(m -> m.role().equals("tool")).toList();
        assertEquals(List.of("a", "b", "c"), outputs.stream().map(Message::toolCallId).toList());
        assertEquals("executed", outputs.get(0).content());
        assertTrue(outputs.get(1).content().startsWith("SKIPPED:"));
        assertTrue(outputs.get(2).content().startsWith("SKIPPED:"));
        assertEquals(1, events.stream().filter(RunSteered.class::isInstance).count());
    }

    @Test
    void pauseAfterApprovalBeforeToolExecutionSkipsApprovedCallAndRemainingBatch() {
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger executions = new AtomicInteger();
        ArrayList<SessionEvent> events = new ArrayList<SessionEvent>();
        ModelClient model = (messages, definitions) -> new ModelResponse("", List.of(call("a"), call("b")));
        AgentLoop loop = new AgentLoop(model, registry(executions::incrementAndGet),
            (call, tool) -> PermissionResult.ask("需要确认"), approved(), config(), cancelled::get);
        AgentLoop.Result result = loop.run("完成目标", List.of(), event -> {
            events.add(event);
            if (event instanceof ApprovalResolved approval) {
                assertEquals(ApprovalDecision.APPROVED, approval.decision());
                // 审批已经完成，此时再撤销审批 Future 无效，必须由执行前检查阻止工具。
                cancelled.set(true);
            }
        });
        assertEquals("CANCELLED", result.failureCode());
        assertEquals(0, executions.get());
        List<Message> outputs = result.conversation().stream().filter(m -> m.role().equals("tool")).toList();
        assertEquals(List.of("a", "b"), outputs.stream().map(Message::toolCallId).toList());
        assertTrue(outputs.stream().allMatch(message -> message.content().startsWith("SKIPPED:")));
        assertTrue(events.stream().filter(ToolCompleted.class::isInstance).map(ToolCompleted.class::cast)
            .allMatch(event -> event.resultSummary().startsWith("SKIPPED:")));
        assertTrue(events.stream().noneMatch(RunCompleted.class::isInstance));
    }

    @Test
    void correctionAfterApprovalSkipsApprovedToolWithoutLosingCorrectionOrClaimingChecks() {
        ConcurrentLinkedQueue<String> pending = new ConcurrentLinkedQueue<String>();
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger turns = new AtomicInteger();
        ArrayList<List<Message>> requests = new ArrayList<List<Message>>();
        ArrayList<SessionEvent> events = new ArrayList<SessionEvent>();
        ModelClient model = (messages, definitions) -> {
            requests.add(messages);
            return turns.getAndIncrement() == 0 ? new ModelResponse("", List.of(call("a"), call("b")))
                : new ModelResponse("已采用纠正后的方向", List.of());
        };
        AgentLoop loop = new AgentLoop(model, registry(executions::incrementAndGet),
            (call, tool) -> PermissionResult.ask("需要确认"), approved(), config(), () -> false, pending::poll);
        AgentLoop.Result result = loop.run("原始目标", List.of(), event -> {
            events.add(event);
            if (event instanceof ApprovalResolved) {
                pending.add("不要修改文件，只解释方案");
            }
        });
        assertNull(result.failureCode());
        assertEquals(0, executions.get());
        assertEquals(2, requests.size());
        List<Message> revised = requests.get(1);
        assertEquals(List.of("system", "user", "assistant", "tool", "tool", "user"),
            revised.stream().map(Message::role).toList());
        assertEquals("不要修改文件，只解释方案", revised.getLast().content());
        assertTrue(revised.stream().filter(message -> message.role().equals("tool"))
            .allMatch(message -> message.content().startsWith("SKIPPED:")));
        assertEquals(1, events.stream().filter(RunSteered.class::isInstance).count());
        RunCompleted completed = events.stream().filter(RunCompleted.class::isInstance).map(RunCompleted.class::cast)
            .findFirst().orElseThrow();
        assertEquals(List.of(), completed.changedFiles());
        assertEquals(List.of(), completed.checks());
    }

    @Test
    void correctionAfterToolStartedAlsoGuardsToolsThatDoNotNeedApproval() {
        ConcurrentLinkedQueue<String> pending = new ConcurrentLinkedQueue<String>();
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger turns = new AtomicInteger();
        ModelClient model = (messages, definitions) -> turns.getAndIncrement() == 0
            ? new ModelResponse("", List.of(call("a"), call("b"))) : new ModelResponse("按新方向完成", List.of());
        AgentLoop.Result result = loop(model, registry(executions::incrementAndGet), () -> false, pending::poll)
            .run("原始目标", List.of(), event -> {
                if (event instanceof ToolStarted) {
                    pending.add("保留现有文件");
                }
            });
        assertNull(result.failureCode());
        assertEquals(0, executions.get());
        assertEquals(2, turns.get());
        assertEquals(List.of("原始目标", "保留现有文件"), result.conversation().stream()
            .filter(message -> message.role().equals("user")).map(Message::content).toList());
        assertEquals(List.of("a", "b"), result.conversation().stream().filter(message -> message.role().equals("tool"))
            .map(Message::toolCallId).toList());
    }

    @Test
    void pauseAfterFirstToolProducesProtocolCompleteHistoryForResume() {
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger executions = new AtomicInteger();
        ToolRegistry tool = registry(() -> {
            executions.incrementAndGet();
            cancelled.set(true);
        });
        ModelClient model = (messages, definitions) -> new ModelResponse("", List.of(call("a"), call("b")));
        AgentLoop loop = loop(model, tool, cancelled::get, () -> null);
        AgentLoop.Result paused = loop.run("完成原目标", List.of(), event -> {
        });
        assertEquals("CANCELLED", paused.failureCode());
        assertEquals(1, executions.get());
        assertEquals(List.of("a", "b"),
            paused.conversation().stream().filter(m -> m.role().equals("tool")).map(Message::toolCallId).toList());
        assertTrue(paused.conversation().getLast().content().startsWith("SKIPPED:"));
        ModelClient resumedModel = (messages, definitions) -> {
            assertEquals(paused.conversation(), messages.subList(1, messages.size()));
            return new ModelResponse("继续后完成", List.of());
        };
        AgentLoop.Result resumed =
            loop(resumedModel, tool, () -> false, () -> null).resume(paused.conversation(), event -> {
            }, messages -> {
            });
        assertNull(resumed.failureCode());
        assertEquals("继续后完成", resumed.finalText());
    }

    @Test
    void pauseAfterLastAllowedToolStepTakesPrecedenceOverStepLimit() {
        AtomicBoolean cancelled = new AtomicBoolean();
        ModelClient model = (messages, definitions) -> new ModelResponse("", List.of(call("a")));
        AgentLoop loop = new AgentLoop(model, registry(() -> cancelled.set(true)),
            new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            new AgentLoop.Config(1, 3, "system", List::of, 120_000, false), cancelled::get);
        assertEquals("CANCELLED", loop.run("目标", List.of(), event -> {
        }).failureCode());
    }

    @Test
    void pauseDuringFinalModelResponseCannotReportCompletion() {
        AtomicBoolean cancelled = new AtomicBoolean();
        ModelClient model = (messages, definitions) -> {
            cancelled.set(true);
            return new ModelResponse("已经完成", List.of());
        };
        ArrayList<SessionEvent> events = new ArrayList<SessionEvent>();
        AgentLoop.Result result = loop(model, registry(() -> {
        }), cancelled::get, () -> null).run("原目标", List.of(), events::add);
        assertEquals("CANCELLED", result.failureCode());
        assertTrue(events.stream().noneMatch(RunCompleted.class::isInstance));
    }

    @Test
    void completionClaimClosesLateSteeringRace() {
        ConcurrentLinkedQueue<String> pending = new ConcurrentLinkedQueue<String>();
        AtomicInteger claims = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        ArrayList<SessionEvent> events = new ArrayList<SessionEvent>();
        ModelClient model = (messages, definitions) -> {
            if (calls.getAndIncrement() > 0) {
                assertEquals("补充验收条件", messages.getLast().content());
            }
            return new ModelResponse("本轮结果", List.of());
        };
        AgentLoop loop = loop(model, registry(() -> {
        }), () -> false, pending::poll).withCompletionClaim(() -> {
            if (claims.getAndIncrement() == 0) {
                pending.add("补充验收条件");
                return false;
            }
            return true;
        });
        AgentLoop.Result result = loop.run("原目标", List.of(), events::add);
        assertNull(result.failureCode());
        assertEquals(2, calls.get());
        assertEquals(1, events.stream().filter(RunCompleted.class::isInstance).count());
        assertEquals(1, events.stream().filter(RunSteered.class::isInstance).count());
    }

    @Test
    void durableTaskContextIsRebuiltForEveryStepAndOnResume() {
        AtomicReference<String> context = new AtomicReference<>("原始目标：修复登录；约束：不改数据库");
        ArrayList<List<Message>> requests = new ArrayList<List<Message>>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = (messages, definitions) -> {
            requests.add(messages);
            return calls.getAndIncrement() == 0 ? new ModelResponse("", List.of(call("a")))
                : new ModelResponse("完成", List.of());
        };
        ToolRegistry tool = registry(() -> context.set("原始目标：修复登录；约束：不改数据库；验收：重连测试通过"));
        AgentLoop loop = loop(model, tool, () -> false, () -> null).withTaskContext(context::get);
        AgentLoop.Result result = loop.run("继续", List.of(), event -> {
        });
        assertTrue(requests.get(0).stream().anyMatch(m -> "user".equals(m.role()) && m.content().contains("不改数据库")));
        assertTrue(
            requests.get(1).stream().anyMatch(m -> "user".equals(m.role()) && m.content().contains("验收：重连测试通过")));
        assertFalse(result.conversation().stream().anyMatch(m -> m.role().equals("system")));
        loop(model, tool, () -> false, () -> null).withTaskContext(context::get).resume(result.conversation(),
            event -> {
            }, messages -> {
            });
        assertTrue(
            requests.getLast().stream().anyMatch(m -> "user".equals(m.role()) && m.content().contains("原始目标：修复登录")));
        assertTrue(
            requests.getLast().stream().anyMatch(m -> "user".equals(m.role()) && m.content().contains("验收：重连测试通过")));
    }

    @Test
    void resumeAfterPartialAssistantStopInjectsTransientContinuationGuidanceWithoutMutatingHistory() {
        List<Message> history =
            List.of(Message.user("完成重构并验证"), Message.assistant("## 状态：PARTIAL（未完成，达到预算上限）", List.of()));
        ArrayList<List<Message>> requests = new ArrayList<>();
        ModelClient model = (messages, definitions) -> {
            requests.add(messages);
            return new ModelResponse("已继续完成并验证", List.of());
        };
        AgentLoop.Result resumed = loop(model, registry(() -> {
        }), () -> false, () -> null).resume(history, event -> {
        }, saved -> {
        }, "完成重构并验证");
        assertNull(resumed.failureCode());
        assertEquals(1, requests.size());
        Message tail = requests.getFirst().getLast();
        assertTrue(tail.isEphemeralRuntimeContext(), "续跑指引应作为瞬态运行时上下文放在请求尾部");
        assertTrue(tail.content().contains("不要重复上一条未完成、PARTIAL"), tail.content());
        assertTrue(resumed.conversation().stream().noneMatch(Message::isEphemeralRuntimeContext), "瞬态续跑指引不得写入持久化对话历史");
    }

    @Test
    void threeStrikeCircuitBreakerInjectsTwoLineSystemUpdateOnRepeatedIdenticalErrors() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(FakeTool.readOnly("patch_tool", args -> "ERROR: hunk 匹配到多处（第 12、34 行），无法唯一定位"));
        AtomicInteger turns = new AtomicInteger();
        ArrayList<List<Message>> requests = new ArrayList<>();
        ModelClient model = (messages, definitions) -> {
            requests.add(messages);
            int turn = turns.incrementAndGet();
            if (turn <= 3) {
                // 参数每次微调绕过精确 RepeatState，但返回相同错误签名
                return new ModelResponse("", List.of(new ToolCall("c" + turn, "patch_tool", Map.of("attempt", turn))));
            }
            return new ModelResponse("已停止重复补丁并汇报阻塞点。", List.of());
        };
        AgentLoop loop = new AgentLoop(model, tools, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), new AgentLoop.Config(10, 0, 5, "system", List::of, 120_000, false));

        AgentLoop.Result result = loop.run("修改目标文件", List.of(), event -> {
        });
        assertNull(result.failureCode());
        assertEquals(4, requests.size());
        // 前两次失败不触发 3-strike，第 3 次失败后在第 4 轮请求注入精简 2 行 <system-update>
        assertFalse(requests.get(2).getLast().content().contains("<system-update>"));
        String fourthTail = requests.get(3).getLast().content();
        assertTrue(fourthTail.contains("<system-update>"), fourthTail);
        assertTrue(fourthTail.contains("连续失败 3 次"), fourthTail);
        String inner = fourthTail.substring(fourthTail.indexOf("<system-update>") + "<system-update>".length(),
            fourthTail.indexOf("</system-update>")).strip();
        assertEquals(2, inner.lines().count(), "熔断提示必须保持精简 2 行：\n" + inner);
    }

    @Test
    void userPromptSubmitHookBlockSkipsModelCallAndEmitsTerminalFailureEvent(@TempDir Path dir) throws Exception {
        Path settings = dir.resolve(".pilot/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, """
            {
              "hooks": {
                "UserPromptSubmit": [{"matcher": "*", "command": "prompt-gate"}]
              }
            }
            """);
        Hooks hooks = Hooks.load(dir, dir.resolve("user-home"));
        ExecutionBackend backend = hookBackend(() -> "{\"decision\":\"block\",\"reason\":\"敏感提示词已拦截\"}");
        AtomicInteger modelCalls = new AtomicInteger();
        ModelClient model = (messages, definitions) -> {
            modelCalls.incrementAndGet();
            return new ModelResponse("绝不应该调到这里", List.of());
        };
        ArrayList<SessionEvent> events = new ArrayList<>();
        AgentLoop loop = new AgentLoop(model, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO),
            approved(), config()).withSelfReview(false).withLintGate(LintGate.disabled()).withHooks(hooks)
            .withHookExecution(new ExecutionBackends.Selection(backend, ExecutionIsolation.CONTAINER, false, "",
                ExecutionSettings.local()));

        AgentLoop.Result result = loop.run("包含敏感内容的提示词", List.of(), events::add);

        assertEquals(0, modelCalls.get(), "UserPromptSubmit 钩子阻断时绝不能调用模型");
        assertEquals(RunFailureCode.HOOK_BLOCKED.name(), result.failureCode());
        List<RunFailed> failedEvents =
            events.stream().filter(RunFailed.class::isInstance).map(RunFailed.class::cast).toList();
        assertEquals(1, failedEvents.size(), "必须发出 RunFailed 终态事件");
        assertEquals(RunFailureCode.HOOK_BLOCKED.name(), failedEvents.getFirst().code());
        assertEquals(1, events.stream().filter(e -> e instanceof RunFailed || e instanceof RunEnded).count(),
            "阻断结束时应规范发出唯一终态事件");
        assertTrue(events.stream().noneMatch(RunCompleted.class::isInstance));
    }

    @Test
    void cancelDuringAsyncAdversarialReviewExcludesUnapprovedDraftFromConversationAndCheckpoint() {
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean reviewerInvoked = new AtomicBoolean();
        String unapprovedDraft = "未获批的初步结论：直接调大超时时间即可彻底解决线上偶发死锁问题。";
        ModelClient mainModel = (messages, definitions) -> new ModelResponse(unapprovedDraft, List.of());
        ModelClient reviewerModel = (messages, definitions) -> {
            reviewerInvoked.set(true);
            cancelled.set(true);
            try {
                new CountDownLatch(1).await(2, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return new ModelResponse("{\"verdict\":\"PASSED\"}", List.of());
        };
        ArrayList<SessionEvent> events = new ArrayList<>();
        ArrayList<List<Message>> checkpoints = new ArrayList<>();
        AgentLoop loop = new AgentLoop(mainModel, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), config(), cancelled::get).withBoostMode(true).withSelfReview(false)
            .withLintGate(LintGate.disabled())
            .withAdversarialReviewer(new AdversarialReasoningReviewer(reviewerModel, cancelled::get));

        AgentLoop.Result result = loop.run("排查线上支付服务偶发死锁根因", List.of(), events::add, checkpoints::add);

        assertTrue(reviewerInvoked.get(), "应当进入异步对抗审查");
        assertEquals(RunFailureCode.CANCELLED.name(), result.failureCode());
        assertTrue(result.conversation().stream().noneMatch(m -> m.content().contains(unapprovedDraft)),
            "异步对抗审查期间取消时，未获批草稿不得泄漏进 Result.conversation()");
        assertFalse(checkpoints.isEmpty());
        assertTrue(checkpoints.getLast().stream().noneMatch(m -> m.content().contains(unapprovedDraft)),
            "异步对抗审查期间取消时，未获批草稿不得泄漏进最后一次 checkpoint");
        assertTrue(events.stream().noneMatch(RunCompleted.class::isInstance));
    }

    @Test
    void repeatReminderDoesNotDropFailureCircuitBreakerStreak() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(FakeTool.readOnly("patch_tool", args -> "ERROR: hunk 匹配到多处（第 12、34 行），无法唯一定位"));
        AtomicInteger turns = new AtomicInteger();
        ArrayList<List<Message>> requests = new ArrayList<>();
        ArrayList<SessionEvent> events = new ArrayList<>();
        ModelClient model = (messages, definitions) -> {
            requests.add(messages);
            int turn = turns.incrementAndGet();
            if (turn <= 2) {
                // 前两次用完全相同的参数失败，第 2 次会触发 repeatReminded（repeatRemindAt=2）
                return new ModelResponse("", List.of(new ToolCall("c" + turn, "patch_tool", Map.of("attempt", 1))));
            }
            if (turn == 3) {
                // 第 3 次改个参数绕开重复调用检测，但仍是同一错误签名，应命中第 3 次连败熔断
                return new ModelResponse("", List.of(new ToolCall("c3", "patch_tool", Map.of("attempt", 2))));
            }
            return new ModelResponse("已停止重复补丁并切换排查思路。", List.of());
        };
        AgentLoop loop =
            new AgentLoop(model, tools, new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
                new AgentLoop.Config(10, 2, 5, "system", List::of, 120_000, false)).withSelfReview(false);

        AgentLoop.Result result = loop.run("修改目标文件", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals(4, requests.size());
        assertFalse(requests.get(2).getLast().content().contains("<system-update>"), "第 2 次失败仅触发重复调用提醒，尚未达到 3 次熔断阈值");
        String fourthTail = requests.get(3).getLast().content();
        assertTrue(fourthTail.contains("<system-update>"), fourthTail);
        assertTrue(fourthTail.contains("连续失败 3 次"),
            "即使第 2 次命中 repeatReminded，第 3 次同类失败仍应累计触发 3-strike 熔断：" + fourthTail);
        assertTrue(events.stream().anyMatch(e -> e instanceof RunContinued c && c.reason().contains("同一错误连续失败 3 次")));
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

    private static ToolCall call(String id) {
        return new ToolCall(id, "write", Map.of("path", id));
    }

    private static AgentLoop loop(ModelClient model, ToolRegistry tools, Cancellation cancelled,
        Supplier<String> pending) {
        return new AgentLoop(model, tools, new PolicyPermissionGate(PermissionMode.AUTO), ApprovalBroker.denyAll(),
            config(), cancelled, pending);
    }

    private static AgentLoop.Config config() {
        return new AgentLoop.Config(8, 3, "system", List::of, 120_000, false);
    }

    private static ApprovalBroker approved() {
        return (callId, toolName, argsSummary, structured) -> CompletableFuture.completedFuture(true);
    }

    private static ToolRegistry registry(Runnable action) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(FakeTool.writing("write", "path", "mvn test → exit 0", action, "executed"));
        return registry;
    }
}
