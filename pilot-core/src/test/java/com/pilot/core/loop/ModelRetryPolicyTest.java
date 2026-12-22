package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.RunSteered;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelFailureSignals;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolRegistry;

class ModelRetryPolicyTest {
    @Test
    void recognizesWrappedHttpRateLimitsWithoutParsingArbitraryDigitStrings() {
        RuntimeException wrapped = new RuntimeException("调用失败", new ModelClientException("HTTP/1.1 429"));
        assertEquals(ModelFailureKind.TRANSIENT, ModelRetryPolicy.classify(wrapped));
        assertEquals(RetryBudget.Tier.RATE_LIMIT, ModelRetryPolicy.tierOf(wrapped));
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 429000000000000001")));
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 999")));
    }

    @ParameterizedTest
    @CsvSource({"glm, 1302, 2", "glm, 1305, 2", "glm, 1113, 1", "glm, 1309, 1", "glm, 1310, 1", "glm, 1311, 1",
        "glm, 1319, 1", "generic, 1309, 2", "deepseek, 1311, 2"})
    void glmSubscriptionFailuresStopOnlyForConfirmedGlmRoutes(String provider, String code, int attempts) {
        AtomicInteger calls = new AtomicInteger();
        ModelClient client = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return ModelProfile.resolve(null, "alias", provider, "auto", "", null, null, null, null);
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                if (calls.incrementAndGet() == 1) {
                    throw ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, -1L,
                        "模型接口返回 HTTP 429：{\"error\":{\"message\":\"请求受限\",\"code\":\"" + code + "\"}}");
                }
                return new ModelResponse("完成", List.of());
            }
        };
        AgentLoop loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            ApprovalBroker.denyAll(), new AgentLoop.Config(8, 3, "代理"), Cancellation.none(), () -> null,
            (call, result, latency) -> {
            }, millis -> {
            });
        var result = loop.run("你好", List.of(), event -> {
        });
        assertEquals(attempts, calls.get());
        assertEquals(attempts == 1 ? "MODEL_ERROR" : null, result.failureCode());
    }

    @ParameterizedTest
    @CsvSource({"429, 9000", "503, -1"})
    void acceptsSteeringDuringBackoffAndNeverBypassesServerCooldown(int status, long cooldown) {
        AtomicInteger calls = new AtomicInteger();
        AtomicLong waited = new AtomicLong();
        AtomicLong appliedAt = new AtomicLong(-1);
        AtomicReference<String> pending = new AtomicReference<>();
        ModelClient client = (messages, tools) -> {
            if (calls.incrementAndGet() == 1) {
                throw ModelClientException.httpError(ModelFailureKind.TRANSIENT, status, cooldown, "请稍后");
            }
            assertEquals(1, messages.stream().filter(m -> "只读分析".equals(m.content())).count());
            return new ModelResponse("完成", List.of());
        };
        AgentLoop loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            ApprovalBroker.denyAll(), new AgentLoop.Config(8, 3, "代理"), Cancellation.none(),
            () -> pending.getAndSet(null), (call, result, latency) -> {
            }, millis -> {
                if (waited.getAndAdd(millis) == 0) {
                    pending.set("只读分析");
                }
            });
        loop.run("执行", List.of(), event -> {
            if (event instanceof RunSteered) {
                appliedAt.set(waited.get());
            }
        });
        assertEquals(2, calls.get());
        assertTrue(appliedAt.get() > 0 && appliedAt.get() <= 250, "纠偏生效耗时 " + appliedAt.get());
        assertTrue(cooldown > 0 ? waited.get() >= cooldown : waited.get() <= 250);
    }

    @Test
    void backsOffExponentiallyUpToACap() {
        // 退避基准 1 秒，逐次翻倍，封顶 30 秒；抖动由 RetryBudget 负责
        assertEquals(1_000L, ModelRetryPolicy.delayMs(1));
        assertEquals(2_000L, ModelRetryPolicy.delayMs(2));
        assertEquals(4_000L, ModelRetryPolicy.delayMs(3));
        assertEquals(16_000L, ModelRetryPolicy.delayMs(5));
        assertEquals(30_000L, ModelRetryPolicy.delayMs(20));
        assertEquals(1_000L, ModelRetryPolicy.delayMs(0));
    }

    @Test
    void retriesRateLimitsTimeoutsAndServerErrors() {
        assertTrue(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 429 Too Many Requests")));
        assertTrue(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 500 boom")));
        assertTrue(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 503 unavailable")));
        assertTrue(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 408 timeout")));
        assertTrue(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 502")));
    }

    @Test
    void doesNotRetryClientErrors() {
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 400 bad request")));
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 401 unauthorized")));
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 403 forbidden")));
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 404 not found")));
    }

    @Test
    void neverRetriesUserCancellation() {
        // 取消是线程中断引起的，重试会让「停止」再等一轮
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("模型请求被中断")));
    }

    @Test
    void retriesUnknownFailuresThatWrapIoErrors() {
        assertTrue(ModelRetryPolicy.isTransient(new UncheckedIOException(new IOException("connection reset"))));
        assertTrue(ModelRetryPolicy
            .isTransient(new RuntimeException("包装过的错误", new UncheckedIOException(new IOException("socket closed")))));
    }

    @Test
    void treatsExplicitModelRequestFailureAsTransient() {
        assertTrue(ModelRetryPolicy.isTransient(new ModelClientException("模型请求失败：连接超时")));
    }

    @Test
    void givesUpOnPlainRuntimeErrors() {
        assertFalse(ModelRetryPolicy.isTransient(new IllegalStateException("解析响应失败")));
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException()));
    }

    @Test
    void classifiesStructuredKindsWithoutReadingMessageText() {
        assertEquals(ModelFailureKind.NETWORK,
            ModelRetryPolicy.classify(new ModelClientException(ModelFailureKind.NETWORK, "任意文本")));
        assertEquals(ModelFailureKind.TRANSIENT,
            ModelRetryPolicy.classify(new ModelClientException(ModelFailureKind.TRANSIENT, "任意文本")));
        assertEquals(ModelFailureKind.PERMANENT,
            ModelRetryPolicy.classify(new ModelClientException(ModelFailureKind.PERMANENT, "HTTP 429")));
        assertEquals(ModelFailureKind.INTERRUPTED,
            ModelRetryPolicy.classify(new ModelClientException(ModelFailureKind.INTERRUPTED, "任意文本")));
        // 被包装一层也要认出结构化分类
        assertEquals(ModelFailureKind.PERMANENT, ModelRetryPolicy
            .classify(new RuntimeException("外层包装", new ModelClientException(ModelFailureKind.PERMANENT, "模型不支持该参数"))));
    }

    @Test
    void classifiesNetworkFailuresFromIoChain() {
        // 没有状态码的连接问题（断网、连接重置）归网络类，可以一直重连
        assertEquals(ModelFailureKind.NETWORK, ModelRetryPolicy.classify(
            new ModelClientException("流式模型请求失败（10 ms）：connection reset", new IOException("connection reset"))));
        assertEquals(ModelFailureKind.NETWORK,
            ModelRetryPolicy.classify(new UncheckedIOException(new IOException("socket closed"))));
    }

    @Test
    void doesNotRetryWhenThereIsNoMoneyOrQuota() {
        // 余额/额度问题重试多少次都一样
        assertFalse(ModelRetryPolicy
            .isTransient(new RuntimeException("模型接口返回 HTTP 429：{\"error\":{\"code\":\"insufficient_quota\"}}")));
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 402 Payment Required")));
        assertFalse(ModelRetryPolicy
            .isTransient(new RuntimeException("HTTP 400：Your credit balance is too low to access the API")));
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 429：账户余额不足")));
        // 普通限流仍然可重试
        assertTrue(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 429 Too Many Requests")));
    }

    @Test
    void resolvesBackoffTierAndRetryAfterFromStructuredAndTextErrors() {
        ModelClientException rateLimit =
            ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, 8_500L, "HTTP 429");
        assertEquals(RetryBudget.Tier.RATE_LIMIT, ModelRetryPolicy.tierOf(rateLimit));
        assertEquals(8_500L, ModelRetryPolicy.retryAfterMs(new RuntimeException("wrapped", rateLimit)));

        ModelClientException server503 =
            ModelClientException.httpError(ModelFailureKind.TRANSIENT, 503, 5_000L, "HTTP 503");
        assertEquals(RetryBudget.Tier.SERVER_ERROR, ModelRetryPolicy.tierOf(server503));
        assertEquals(5_000L, ModelRetryPolicy.retryAfterMs(server503));

        assertEquals(RetryBudget.Tier.RATE_LIMIT, ModelRetryPolicy.tierOf(new RuntimeException("HTTP 429 rate limit")));
        assertEquals(RetryBudget.Tier.SERVER_ERROR,
            ModelRetryPolicy.tierOf(new RuntimeException("HTTP 502 bad gateway")));
        assertEquals(RetryBudget.Tier.NETWORK,
            ModelRetryPolicy.tierOf(new UncheckedIOException(new IOException("connection reset"))));
        assertEquals(-1L, ModelRetryPolicy.retryAfterMs(new RuntimeException("no hint")));
    }

    @Test
    void retriesTransientUpstreamRelayBlipsWhileFailingFastOnRealAuthErrors() {
        assertTrue(ModelRetryPolicy
            .isTransient(new RuntimeException("HTTP 403 Upstream access forbidden, please contact administrator")));
        assertTrue(ModelFailureSignals.transientStreamError("", "error",
            "Upstream access forbidden, please contact administrator", false));
        assertTrue(ModelFailureSignals.transientStreamError("", "", "Upstream service temporarily unavailable", false));
        assertTrue(ModelFailureSignals.transientStreamError("unknown", "", "transient blip", true));

        // 真实客户端鉴权与额度错误仍必须立即失败（不重试）
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 401 invalid_api_key")));
        assertFalse(ModelRetryPolicy.isTransient(new RuntimeException("HTTP 403 Forbidden: invalid api key")));
        assertFalse(ModelFailureSignals.transientStreamError("invalid_api_key", "authentication_error",
            "Incorrect API key provided", true));
        assertFalse(ModelFailureSignals.transientStreamError("insufficient_quota", "",
            "You exceeded your current quota", true));
    }

    @Test
    void breaksAfterThreeConnectionErrorsRecognizesRelayDropsAndParsesTextRetryAfter() {
        assertEquals(3, ModelRetryPolicy.CONNECTION_BREAKER_FAILURES);
        for (String drop : List.of("handshake timeout", "unexpected EOF", "connection reset by peer",
            "Connection refused", "Broken pipe", "socket closed", "prematurely closed", "HTTP/2 GOAWAY",
            "connect timed out")) {
            assertTrue(ModelRetryPolicy.connectionLost(drop), "应识别连接级中断: " + drop);
        }
        assertFalse(ModelRetryPolicy.connectionLost("HTTP 504 Gateway Timeout"));
        assertEquals(120_000L,
            ModelRetryPolicy.retryAfterMs(new RuntimeException("HTTP 504 Gateway Timeout; Retry-After: 120")));
        assertEquals(45_000L, ModelRetryPolicy.retryAfterMs(new RuntimeException("upstream busy retry-after=45")));
    }
}
