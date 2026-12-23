package com.pilot.server.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.pilot.core.event.RunContinued;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.RetryBudget;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.server.store.SettingsStore;

import tools.jackson.databind.json.JsonMapper;

class ModelFailoverTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static SettingsStore memoryStore() {
        Map<String, String> data = new HashMap<>();
        return new SettingsStore() {
            @Override
            public Optional<String> find(String key) {
                return Optional.ofNullable(data.get(key));
            }

            @Override
            public void save(String key, String value) {
                data.put(key, value);
            }

            @Override
            public void saveAll(Map<String, String> values) {
                data.putAll(values);
            }
        };
    }

    @Test
    void agentLoopFailsOverToBackupProfileOnRateLimitWithoutChangingGlobalActive() {
        SettingsStore store = memoryStore();
        ModelSettings settings = new ModelSettings(
            new ModelProperties("sk-primary", "https://free.example/v1", "free-cloud", List.of()), store);
        ModelProfileStore profiles = new ModelProfileStore(store, settings, MAPPER);
        var created = profiles.create(new ModelProfileStore.SaveRequest("本地 Ollama", "http://127.0.0.1:11434/v1",
            "qwen2.5-coder:14b", "", true, false, null, null, "", false));
        String backupId = created.profiles().getFirst().id();
        profiles.setFallback(backupId);

        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger backupCalls = new AtomicInteger();
        ModelClientProvider provider = new ModelClientProvider(settings, snap -> new ModelClient() {
            @Override
            public ModelProfile profile() {
                return ModelProfile.generic();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                if ("free-cloud".equals(snap.model())) {
                    primaryCalls.incrementAndGet();
                    throw ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, 0L, "HTTP 429 rate limit");
                }
                backupCalls.incrementAndGet();
                return new ModelResponse("本地备用模型已完成回答", List.of(), ModelUsage.unknown(),
                    ModelResponse.FinishReason.STOP);
            }
        }).withFallback(profiles::fallbackTarget);

        List<SessionEvent> events = new ArrayList<>();
        AgentLoop loop = new AgentLoop(provider.forRun(), new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.READ_ONLY), new AgentLoop.Config(4, 3, "system", List::of))
            .withRetryBudget(new RetryBudget(new RetryBudget.Settings(5, 60_000, 1, 1, 0)));
        AgentLoop.Result result = loop.run("帮我看下", List.of(), events::add);

        assertNull(result.failureCode());
        assertEquals("本地备用模型已完成回答", result.finalText());
        assertEquals(2, primaryCalls.get(), "主模型先重试一次后仍失败即切备用");
        assertEquals(1, backupCalls.get());
        assertTrue(events.stream().anyMatch(e -> e instanceof RunContinued c && c.reason().contains("本地 Ollama")
            && c.reason().contains("qwen2.5-coder:14b")));
        assertEquals("free-cloud", settings.snapshot().model(), "单次运行故障转移不得改写全局主配置");
    }

    @Test
    void immediateFailoverOnQuotaExhaustedAndSkipOnBadRequest400() {
        SettingsStore store = memoryStore();
        ModelSettings settings = new ModelSettings(
            new ModelProperties("sk-primary", "https://free.example/v1", "free-cloud", List.of()), store);
        ModelProfileStore profiles = new ModelProfileStore(store, settings, MAPPER);
        String backupId = profiles.create(new ModelProfileStore.SaveRequest("本地兜底", "http://127.0.0.1:11434/v1",
            "qwen2.5-coder", "", true, false, null, null, "", false)).profiles().getFirst().id();
        profiles.setFallback(backupId);

        ModelClientProvider provider = new ModelClientProvider(settings, snap -> new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                if ("free-cloud".equals(snap.model())) {
                    throw ModelClientException.httpError(ModelFailureKind.PERMANENT, 402, -1L,
                        "insufficient_quota: credit balance is too low");
                }
                return new ModelResponse("quota-fallback-ok", List.of(), ModelUsage.unknown(),
                    ModelResponse.FinishReason.STOP);
            }
        }).withFallback(profiles::fallbackTarget);

        AgentLoop loop = new AgentLoop(provider.forRun(), new ToolRegistry(),
            new PolicyPermissionGate(PermissionMode.READ_ONLY), new AgentLoop.Config(4, 3, "system", List::of))
            .withRetryBudget(new RetryBudget(new RetryBudget.Settings(5, 60_000, 1, 1, 0)));
        AgentLoop.Result result = loop.run("hello", List.of(), ignored -> {
        });
        assertNull(result.failureCode());
        assertEquals("quota-fallback-ok", result.finalText());

        // 400 请求格式错误不应盲目切备用
        ModelClient badRequestRun = provider.forRun();
        assertEquals("", badRequestRun.failover(
            ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, -1L, "HTTP 400 invalid_request")));
        assertTrue(
            ModelClientProvider.isFailoverEligible(
                ModelClientException.httpError(ModelFailureKind.PERMANENT, 404, -1L, "HTTP 404 model_not_found")),
            "主模型下线返回 404 时应允许切换备用预设");
        assertFalse(ModelClientProvider.isFailoverEligible(
            new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "context_length_exceeded")));
        assertFalse(ModelClientProvider.isFailoverEligible(
            ModelClientException.httpError(ModelFailureKind.INVALID_IMAGE, 400, -1L, "invalid image")));
        assertFalse(ModelClientProvider
            .isFailoverEligible(new ModelClientException(ModelFailureKind.INTERRUPTED, "cancelled")));
    }

    @Test
    void failoverUsesBackupProfileCapacityInsteadOfPrimaryGlobalCapacity() {
        SettingsStore store = memoryStore();
        ModelSettings settings = new ModelSettings(
            new ModelProperties("sk-primary", "https://free.example/v1", "big-primary", List.of()), store);
        settings.updateWindow(200_000L, 16_000);
        try {
            ModelProfileStore profiles = new ModelProfileStore(store, settings, MAPPER);
            String backupId = profiles.create(new ModelProfileStore.SaveRequest("小窗备模", "http://127.0.0.1:11434/v1",
                "small-backup", "", true, false, 32_000L, 4_000, "", false)).profiles().getFirst().id();
            profiles.setFallback(backupId);

            ModelClientProvider provider = new ModelClientProvider(settings, snap -> new ModelClient() {
                @Override
                public ModelCapacity capacity() {
                    return snap.capacity();
                }

                @Override
                public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                    return new ModelResponse("ok", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
                }
            }).withFallback(profiles::fallbackTarget);

            ModelClient runClient = provider.forRun();
            assertEquals(16_000, runClient.capacity().outputTokens());
            assertFalse(runClient
                .failover(ModelClientException.httpError(ModelFailureKind.PERMANENT, 404, -1L, "model not found"))
                .isBlank());
            assertEquals(32_000L, runClient.capacity().contextTokens());
            assertEquals(4_000, runClient.capacity().outputTokens());
            assertEquals(16_000, settings.snapshot().capacity().outputTokens(), "故障转移后全局主模型容量保持不变");
        } finally {
            ModelCapacity.activate(null);
        }
    }

    @Test
    void recoversBackToPrimaryAfterTransientCooldownAndSupportsChildFailoverWithoutCopyingPrimaryWindow() {
        SettingsStore store = memoryStore();
        ModelSettings settings = new ModelSettings(
            new ModelProperties("sk-primary", "https://free.example/v1", "primary-big", List.of()), store);
        settings.updateWindow(200_000L, 32_000);
        try {
            ModelProfileStore profiles = new ModelProfileStore(store, settings, MAPPER);
            String backupId = profiles.create(new ModelProfileStore.SaveRequest("备用", "http://127.0.0.1:11434/v1",
                "backup-model", "", true, false, 32_000L, 4_000, "", false)).profiles().getFirst().id();
            profiles.setFallback(backupId);

            AtomicLong nowMs = new AtomicLong(1_000L);
            Clock fakeClock = new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return Instant.ofEpochMilli(nowMs.get());
                }
            };
            AtomicBoolean primaryHealthy = new AtomicBoolean(false);
            ModelClientProvider provider = new ModelClientProvider(settings, snap -> new ModelClient() {
                @Override
                public ModelCapacity capacity() {
                    return snap.capacity();
                }

                @Override
                public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                    if ("backup-model".equals(snap.model())) {
                        return new ModelResponse("from-backup", List.of(), ModelUsage.unknown(),
                            ModelResponse.FinishReason.STOP);
                    }
                    if (!primaryHealthy.get()) {
                        throw ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, 0L, "rate_limit");
                    }
                    return new ModelResponse("from-" + snap.model(), List.of(), ModelUsage.unknown(),
                        ModelResponse.FinishReason.STOP);
                }
            }).withFallback(profiles::fallbackTarget).withFailbackPolicy(fakeClock, Duration.ofSeconds(30));

            ModelClient runClient = provider.forRun();
            assertFalse(runClient
                .failover(ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, 0L, "rate_limit")).isBlank());
            assertEquals("from-backup", runClient.chat(List.of(Message.user("1")), List.of()).content());

            // 冷却期未到继续走备用
            primaryHealthy.set(true);
            nowMs.addAndGet(10_000L);
            assertEquals("from-backup", runClient.chat(List.of(Message.user("2")), List.of()).content());

            // 冷却期满后自动探测并切回主模型
            nowMs.addAndGet(25_000L);
            assertEquals("from-primary-big", runClient.chat(List.of(Message.user("3")), List.of()).content());

            // 子模型路由不盲目拷贝主模型的 200K/32K 显式窗口覆盖，且支持故障转移
            ModelClient childRun = provider.forRunModel("deepseek-chat");
            assertEquals(ModelCapacity.configured().outputTokens(), childRun.capacity().outputTokens(),
                "异构子模型不应直接套用主模型的 32K 输出覆盖");
            assertFalse(
                childRun.failover(ModelClientException.httpError(ModelFailureKind.TRANSIENT, 503, 0L, "unavailable"))
                    .isBlank());
            assertEquals("from-backup", childRun.chat(List.of(Message.user("4")), List.of()).content());
        } finally {
            ModelCapacity.activate(null);
        }
    }

    @Test
    void multiLevelFallbackChainStepsThroughBackupsAndAllowsSocketTimeoutFailover() {
        SettingsStore store = memoryStore();
        ModelSettings settings = new ModelSettings(
            new ModelProperties("sk-primary", "https://primary.example/v1", "primary-model", List.of()), store);
        var backup1 = new ModelProfileStore.FallbackTarget("b1", "备用一号",
            new ModelSettings.Snapshot("https://b1.example/v1", "backup-1", "k1", null, null, ""));
        var backup2 = new ModelProfileStore.FallbackTarget("b2", "备用二号",
            new ModelSettings.Snapshot("https://b2.example/v1", "backup-2", "k2", null, null, ""));

        ModelClientProvider provider = new ModelClientProvider(settings, snap -> new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return new ModelResponse("served-by-" + snap.model(), List.of(), ModelUsage.unknown(),
                    ModelResponse.FinishReason.STOP);
            }
        }).withFallbackChain(ignored -> List.of(backup1, backup2));

        ModelClient runClient = provider.forRun();
        // SocketTimeoutException 映射为 NETWORK，必须允许自动 failover
        ModelClientException socketTimeout = new ModelClientException(ModelFailureKind.NETWORK, "socket timeout",
            new SocketTimeoutException("Read timed out"));
        assertTrue(ModelClientProvider.isFailoverEligible(socketTimeout));
        assertEquals("备用一号（backup-1）", runClient.failover(socketTimeout));
        assertEquals("served-by-backup-1", runClient.chat(List.of(Message.user("1")), List.of()).content());

        // 第一级备用也失败时继续切到第二级备用
        assertEquals("备用二号（backup-2）",
            runClient.failover(ModelClientException.httpError(ModelFailureKind.TRANSIENT, 503, -1L, "overloaded")));
        assertEquals("served-by-backup-2", runClient.chat(List.of(Message.user("2")), List.of()).content());

        // 备用链耗尽后返回空字符串且不循环
        assertEquals("",
            runClient.failover(ModelClientException.httpError(ModelFailureKind.TRANSIENT, 503, -1L, "overloaded")));
    }

    @Test
    void failbackProbeDoesNotReplayBackupAfterPartialStreamDeltaEmitted() {
        SettingsStore store = memoryStore();
        ModelSettings settings = new ModelSettings(
            new ModelProperties("sk-primary", "https://primary.example/v1", "primary-stream", List.of()), store);
        var backup = new ModelProfileStore.FallbackTarget("b1", "备用流",
            new ModelSettings.Snapshot("https://b1.example/v1", "backup-stream", "k1", null, null, ""));

        AtomicLong nowMs = new AtomicLong(1_000L);
        Clock fakeClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(nowMs.get());
            }
        };
        AtomicInteger backupCalls = new AtomicInteger();
        ModelClientProvider provider = new ModelClientProvider(settings, snap -> new ModelClient() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return chat(messages, tools, null, null);
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text,
                Consumer<String> reasoning) {
                if ("backup-stream".equals(snap.model())) {
                    backupCalls.incrementAndGet();
                    return new ModelResponse("from-backup", List.of(), ModelUsage.unknown(),
                        ModelResponse.FinishReason.STOP);
                }
                if (text != null) {
                    text.accept("partial-delta");
                }
                throw ModelClientException.httpError(ModelFailureKind.TRANSIENT, 503, 0L, "mid-stream drop");
            }
        }).withFallbackChain(ignored -> List.of(backup)).withFailbackPolicy(fakeClock, Duration.ofSeconds(10));

        ModelClient runClient = provider.forRun();
        assertEquals("备用流（backup-stream）",
            runClient.failover(ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, 0L, "rate_limit")));
        nowMs.addAndGet(15_000L);

        StringBuilder received = new StringBuilder();
        assertThrows(ModelClientException.class,
            () -> runClient.chat(List.of(Message.user("hi")), List.of(), received::append));
        assertEquals("partial-delta", received.toString());
        assertEquals(0, backupCalls.get(), "主模型已流出局部增量后绝不切备用重放");
    }
}
