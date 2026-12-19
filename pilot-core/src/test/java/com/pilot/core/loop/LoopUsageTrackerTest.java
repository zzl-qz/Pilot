package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ConnectException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.lint.LintGate;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolRegistry;

class LoopUsageTrackerTest {
    private final List<SessionEvent> events = new ArrayList<>();
    private final List<ModelUsage> observed = new ArrayList<>();
    private final ModelCapacity capacity = new ModelCapacity(200_000, 180_000, 8_000, 1_000, 1_000);

    private LoopUsageTracker tracker() {
        return new LoopUsageTracker(events::add, observed::add, () -> capacity);
    }

    private RunUsageUpdated lastEvent() {
        return (RunUsageUpdated)events.getLast();
    }

    @Test
    void startPublishesAnInexactEstimate() {
        tracker().start(List.of(Message.user("hello")), 100_000);

        RunUsageUpdated event = lastEvent();
        assertEquals(1, event.modelRequests());
        assertTrue(event.inputTokens() > 0);
        assertFalse(event.exact());
    }

    @Test
    void finishUsesReportedUsageAndCountsCachedInput() {
        LoopUsageTracker tracker = tracker();
        tracker.start(List.of(Message.user("hi")), 100_000);

        ModelUsage usage = new ModelUsage(100, 20, 0, 40, 0, true);
        tracker.finish(new ModelResponse("ok", List.of(), usage, ModelResponse.FinishReason.STOP, ""));

        RunUsageUpdated event = lastEvent();
        assertEquals(100, event.inputTokens());
        assertEquals(20, event.outputTokens());
        assertEquals(40, event.cachedInputTokens());
        assertTrue(event.exact());
        assertEquals(List.of(usage), observed);
    }

    @Test
    void abortRollsBackPendingEstimateWithoutPhantomTokensOrCorruptingExact() {
        LoopUsageTracker tracker = tracker();
        tracker.start(List.of(Message.user("hi")), 100_000);
        assertEquals(1, lastEvent().modelRequests());
        assertTrue(lastEvent().inputTokens() > 0);

        tracker.abort();

        RunUsageUpdated afterAbort = lastEvent();
        assertEquals(0, afterAbort.modelRequests());
        assertEquals(0, afterAbort.inputTokens());
        assertEquals(0, afterAbort.outputTokens());
        assertEquals(0, afterAbort.cachedInputTokens());
        assertFalse(afterAbort.exact());

        // 幂等 abort 不应重复发事件或把计数减为负数
        int countBefore = events.size();
        tracker.abort();
        assertEquals(countBefore, events.size());
    }

    @Test
    void failedTransportRetriesAddZeroPhantomTokensAndPreserveExactCacheHitRatio() {
        LoopUsageTracker tracker = tracker();
        List<Message> turn1 = List.of(Message.user("inspect auth filter"));

        // 首轮因 ConnectException / EOF 连续失败 2 次，均在收到计费响应前 abort
        tracker.start(turn1, 100_000);
        tracker.abort();
        tracker.start(turn1, 100_000);
        tracker.abort();

        // 第 3 次重试成功，服务端返回精确 usage（缓存命中率 85%）
        tracker.start(turn1, 100_000);
        tracker.finish(new ModelResponse("ok", List.of(), new ModelUsage(10_000, 200, 0, 8_500, 0, true),
            ModelResponse.FinishReason.STOP, ""));

        RunUsageUpdated afterTurn1 = lastEvent();
        assertEquals(1, afterTurn1.modelRequests());
        assertEquals(10_000, afterTurn1.inputTokens());
        assertEquals(200, afterTurn1.outputTokens());
        assertEquals(8_500, afterTurn1.cachedInputTokens());
        assertTrue(afterTurn1.exact());

        // 第 2 轮中途流断（EOF）abort 后，累计用量、exact 和缓存命中率都保持精确
        List<Message> turn2 =
            List.of(Message.user("inspect auth filter"), Message.assistant("ok", List.of()), Message.user("fix it"));
        tracker.start(turn2, 100_000);
        tracker.abort();

        RunUsageUpdated afterMidAbort = lastEvent();
        assertEquals(1, afterMidAbort.modelRequests());
        assertEquals(10_000, afterMidAbort.inputTokens());
        assertEquals(8_500, afterMidAbort.cachedInputTokens());
        assertTrue(afterMidAbort.exact());

        // 第 2 轮重试成功
        tracker.start(turn2, 100_000);
        tracker.finish(new ModelResponse("done", List.of(), new ModelUsage(12_000, 300, 0, 10_200, 0, true),
            ModelResponse.FinishReason.STOP, ""));

        RunUsageUpdated finalUsage = lastEvent();
        assertEquals(2, finalUsage.modelRequests());
        assertEquals(22_000, finalUsage.inputTokens());
        assertEquals(500, finalUsage.outputTokens());
        assertEquals(18_700, finalUsage.cachedInputTokens());
        assertTrue(finalUsage.exact());
        assertEquals(0.85, (double)finalUsage.cachedInputTokens() / finalUsage.inputTokens(), 1e-9);
    }

    @Test
    void agentLoopTransportRetriesViaLoopModelCallerReportZeroPhantomTokens() {
        AtomicInteger attempts = new AtomicInteger();
        ModelClient flaky = (messages, tools) -> {
            int attempt = attempts.incrementAndGet();
            if (attempt == 1) {
                throw new ModelClientException(ModelFailureKind.NETWORK, "connect failed",
                    new ConnectException("Connection refused"));
            }
            if (attempt == 2) {
                throw new ModelClientException(ModelFailureKind.NETWORK, "unexpected EOF from upstream");
            }
            return new ModelResponse("完成回答。", List.of(), new ModelUsage(20_000, 150, 0, 17_400, 0, true),
                ModelResponse.FinishReason.STOP, "");
        };
        AgentLoop loop = new AgentLoop(flaky, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            ApprovalBroker.denyAll(), AgentLoop.Config.defaults(), Cancellation.none(), () -> null,
            (call, result, latencyMs) -> {
            }, millis -> {
            }).withSelfReview(false).withLintGate(LintGate.disabled());

        List<SessionEvent> loopEvents = new ArrayList<>();
        AgentLoop.Result result = loop.run("总结当前状态", List.of(), loopEvents::add);

        assertEquals(null, result.failureCode());
        assertEquals(3, attempts.get());
        RunUsageUpdated finalUsage = loopEvents.stream().filter(RunUsageUpdated.class::isInstance)
            .map(RunUsageUpdated.class::cast).reduce((a, b) -> b).orElseThrow();
        assertEquals(1, finalUsage.modelRequests(), "2 次失败重连不应计入最终 modelRequests");
        assertEquals(20_000, finalUsage.inputTokens(), "失败重连不得向 run.usage 虚增估算 inputTokens");
        assertEquals(150, finalUsage.outputTokens());
        assertEquals(17_400, finalUsage.cachedInputTokens());
        assertTrue(finalUsage.exact(), "失败重连后最终成功响应应保持 exact=true");
        assertEquals(0.87, (double)finalUsage.cachedInputTokens() / finalUsage.inputTokens(), 1e-9);
    }
}
