package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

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
}
