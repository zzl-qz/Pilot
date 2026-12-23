package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.ProviderStreamSupport;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.tool.ToolRegistry;

class LoopModelCallerResilienceTest {

    @Test
    void timeoutRetryAppliesSingleAdaptiveRelaxationCappedAtTotalTimeout() {
        List<Double> observedScales = new ArrayList<>();
        List<Duration> observedFirstEvent = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            int attempt = calls.incrementAndGet();
            observedScales.add(ModelRequestScope.currentTimeoutScale());
            var resolved = ProviderStreamSupport.resolveStreamTimeouts("gpt-6-sol", "", false, Duration.ofSeconds(500),
                Duration.ofSeconds(150), null, null);
            observedFirstEvent.add(resolved.firstEventTimeout());
            if (attempt <= 2) {
                throw new ModelClientException(ModelFailureKind.NETWORK, "HTTP SSE 流式响应空闲超时",
                    new HttpTimeoutException("idle timeout"));
            }
            return new ModelResponse("ok", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
        };

        AgentLoop loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(4, 3, "system", List::of))
            .withRetryBudget(new RetryBudget(new RetryBudget.Settings(5, 60_000, 1, 1, 0)));
        List<SessionEvent> events = new ArrayList<>();
        AgentLoop.Result result = loop.run("test", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("ok", result.finalText());
        assertEquals(List.of(1.0, 1.5, 1.5), observedScales, "首次超时后仅单次放宽 1.5x");
        assertEquals(Duration.ofSeconds(360), observedFirstEvent.get(0));
        assertEquals(Duration.ofSeconds(500), observedFirstEvent.get(1), "放宽后必须封顶至 totalTimeout");
        assertTrue(observedFirstEvent.get(2).equals(Duration.ofSeconds(500)));
    }

    @Test
    void malformedToolCallGuidanceIncludesToolNameAndTruncatedParseErrorSummary() {
        List<List<Message>> capturedRequests = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        String longDetail = "工具调用 edit_file 参数不是合法 JSON（Unexpected character 'x' at pos 42）：" + "a".repeat(260);
        ModelClient client = (messages, tools) -> {
            capturedRequests.add(List.copyOf(messages));
            if (calls.incrementAndGet() == 1) {
                throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, longDetail);
            }
            return new ModelResponse("fixed", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
        };

        AgentLoop loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(4, 3, "system", List::of));
        AgentLoop.Result result = loop.run("hello", List.of(), ignored -> {
        });

        assertNull(result.failureCode());
        assertEquals("fixed", result.finalText());
        assertEquals(2, capturedRequests.size());
        String retryGuidance = capturedRequests.get(1).stream().map(Message::content)
            .filter(c -> c != null && c.contains("错误摘要：")).findFirst().orElse("");
        assertTrue(retryGuidance.contains("edit_file"), retryGuidance);
        assertTrue(retryGuidance.contains("Unexpected character"), retryGuidance);
        int summaryIdx = retryGuidance.indexOf("错误摘要：");
        String summaryPart = retryGuidance.substring(summaryIdx + "错误摘要：".length());
        assertTrue(summaryPart.length() <= 210, "错误摘要应受截断上限约束：" + summaryPart.length());
    }

    @Test
    void contextOverflowRecoveryClearsRuntimeGuidanceAndPhaseHintBeforeRetry() {
        List<List<Message>> capturedRequests = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            capturedRequests.add(List.copyOf(messages));
            if (calls.incrementAndGet() == 1) {
                throw new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "HTTP 400：context_length_exceeded");
            }
            return new ModelResponse("ok", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
        };
        ToolRegistry tools = new ToolRegistry();
        ToolExecutor executor =
            new ToolExecutor(tools, new PolicyPermissionGate(PermissionMode.READ_ONLY), ApprovalBroker.denyAll());
        AgentLoop.Config config = new AgentLoop.Config(4, 3, "sys", List::of, 100_000, false);
        String[] phaseHintHolder = {"[阶段提示] 冗长的阶段说明".repeat(30)};
        LoopContextFitter fitter =
            new LoopContextFitter(client, tools, config, executor, null, new LoopContextFitter.Callbacks(() -> null,
                () -> null, (msgs, guidance) -> buildRequestWithGuidance(msgs, guidance, phaseHintHolder[0])));
        LoopModelCaller caller = new LoopModelCaller(client, tools, fitter, stubHost(phaseHintHolder), millis -> {
        });

        List<Message> messages = new ArrayList<>(List.of(Message.system("sys"), Message.user("继续")));
        fitter.seedObserved(messages, false);
        RuntimeGuidance guidance = new RuntimeGuidance();
        String bloatedGuidance = "[臃肿运行时提示]" + "重复提醒".repeat(120);
        guidance.add(bloatedGuidance);

        LoopModelCaller.ModelTurn turn = caller.call(messages, ignored -> {
        }, new LoopUsageTracker(ignored -> {
        }, ignored -> {
        }, client::capacity), guidance);

        assertNull(turn.stop());
        assertEquals("ok", turn.response().content());
        assertEquals(2, capturedRequests.size());
        assertTrue(capturedRequests.get(0).stream().anyMatch(m -> m.content().contains("[臃肿运行时提示]")),
            "首次请求应包含 runtimeGuidance");
        assertTrue(capturedRequests.get(0).stream().anyMatch(m -> m.content().contains("[阶段提示]")), "首次请求应包含 phaseHint");
        assertFalse(capturedRequests.get(1).stream().anyMatch(m -> m.content().contains("[臃肿运行时提示]")),
            "超窗自救重试不得把已清掉的 runtimeGuidance 重新合回");
        assertFalse(capturedRequests.get(1).stream().anyMatch(m -> m.content().contains("[阶段提示]")),
            "超窗自救重试不得保留 phaseHint");
    }

    @Test
    void contextOverflowStopsImmediatelyAfterDroppingGuidanceIfStillOverflowingWithoutShrinkableHistory() {
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = (messages, tools) -> {
            calls.incrementAndGet();
            throw new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "HTTP 400：context_length_exceeded");
        };
        ToolRegistry tools = new ToolRegistry();
        ToolExecutor executor =
            new ToolExecutor(tools, new PolicyPermissionGate(PermissionMode.READ_ONLY), ApprovalBroker.denyAll());
        AgentLoop.Config config = new AgentLoop.Config(4, 3, "sys", List::of, 100_000, false);
        String[] phaseHintHolder = {null};
        LoopContextFitter fitter =
            new LoopContextFitter(client, tools, config, executor, null, new LoopContextFitter.Callbacks(() -> null,
                () -> null, (msgs, guidance) -> buildRequestWithGuidance(msgs, guidance, phaseHintHolder[0])));
        LoopModelCaller caller = new LoopModelCaller(client, tools, fitter, stubHost(phaseHintHolder), millis -> {
        });

        List<Message> messages = new ArrayList<>(List.of(Message.system("sys"), Message.user("继续")));
        fitter.seedObserved(messages, false);
        RuntimeGuidance guidance = new RuntimeGuidance();
        guidance.add("[大段提示]" + "提示".repeat(200));

        LoopModelCaller.ModelTurn turn = caller.call(messages, ignored -> {
        }, new LoopUsageTracker(ignored -> {
        }, ignored -> {
        }, client::capacity), guidance);

        assertEquals(RunFailureCode.CONTEXT_TOO_LARGE.name(), turn.stop().failureCode());
        assertEquals(2, calls.get(), "第一次扔掉 guidance 后允许重试一次；第二次既无 guidance 又缩不动历史时必须立刻停止");
    }

    private static List<Message> buildRequestWithGuidance(List<Message> messages, String guidance, String phaseHint) {
        List<Message> request = new ArrayList<>(messages);
        String combined = RuntimeGuidance.merge(phaseHint, guidance);
        if (combined != null && !combined.isBlank()) {
            request.add(Message.ephemeralRuntime(combined));
        }
        return request;
    }

    private static LoopModelCaller.Host stubHost(String[] phaseHintHolder) {
        PlanGate planGate = new PlanGate();
        AssistantBlockAssembler assembler = new AssistantBlockAssembler("run-test");
        return new LoopModelCaller.Host() {
            @Override
            public boolean cancelled() {
                return false;
            }

            @Override
            public AgentLoop.Result stopForCancellation(List<Message> messages, Consumer<SessionEvent> events) {
                return new AgentLoop.Result("cancelled", RunFailureCode.CANCELLED.name(), List.copyOf(messages));
            }

            @Override
            public boolean applySteering(List<Message> messages, Consumer<SessionEvent> events, Message input) {
                return false;
            }

            @Override
            public Message pollPendingInput() {
                return null;
            }

            @Override
            public ExecutionPolicy executionPolicy() {
                return null;
            }

            @Override
            public List<PlanItem> planSnapshot() {
                return List.of();
            }

            @Override
            public PlanGate planGate() {
                return planGate;
            }

            @Override
            public void refreshTaskContext(List<Message> messages) {
            }

            @Override
            public List<Message> requestMessages(List<Message> messages, String guidance) {
                return buildRequestWithGuidance(messages, guidance, phaseHintHolder[0]);
            }

            @Override
            public boolean hasPhaseHint() {
                return phaseHintHolder[0] != null && !phaseHintHolder[0].isBlank();
            }

            @Override
            public void clearPhaseHint() {
                phaseHintHolder[0] = null;
            }

            @Override
            public void consumePhaseHintTurn() {
            }

            @Override
            public AssistantBlockAssembler blockAssembler() {
                return assembler;
            }

            @Override
            public List<Message> conversation(List<Message> messages) {
                return List.copyOf(messages);
            }
        };
    }
}
