package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.model.diagnostics.ModelRequestScope;

import tools.jackson.databind.ObjectMapper;

class MeteredModelClientTest {

    @Test
    void nativeWebPolicyRechecksBothProtocolsAndKeepsLocalApprovalsAvailable() {
        var mapper = new ObjectMapper();
        var all = Set.of(NativeCapability.WEB_SEARCH, NativeCapability.WEB_FETCH);
        var policy = new AtomicReference<>(all);
        var prompt = List.of(Message.user("查找资料"));
        var local = List.of(new ToolDefinition("web_search", "local search", Map.of("type", "object")),
            new ToolDefinition("web_fetch", "local fetch", Map.of("type", "object")));
        try (var http = HttpClient.newHttpClient()) {
            URI endpoint = URI.create("https://fixture.invalid/v1");
            var responses = new OpenAiResponsesModelClient(http, mapper, endpoint, "fixture", "fixture",
                Duration.ofSeconds(1), ModelProfile.generic());
            var messages = new AnthropicMessagesModelClient(http, mapper, endpoint, "fixture", "fixture",
                Duration.ofSeconds(1), ModelProfile.generic(), all);
            ModelClient encoder = (input, tools) -> {
                var openai = mapper.valueToTree(responses.requestBody(input, tools)).path("tools");
                var anthropic = mapper.valueToTree(messages.requestBody(input, tools)).path("tools");
                return new ModelResponse(openai + "\n" + anthropic, List.of());
            };
            var client = new MeteredModelClient(encoder, "run", "main", List.of(), ignored -> {
            }).withNativeToolPolicy(policy::get);
            policy.set(Set.of());
            assertFalse(client.chat(prompt, List.of()).content().contains("web_"));
            var restricted = client.chat(prompt, local).content();
            assertTrue(restricted.lines().allMatch(s -> s.contains("local search") && s.contains("local fetch")));
            assertFalse(restricted.contains("web_search_20250305"));
            assertFalse(restricted.contains("web_fetch_20250910"));
            policy.set(Set.of(NativeCapability.WEB_FETCH));
            var partial = client.chat(prompt, local).content();
            assertTrue(partial.lines().allMatch(s -> s.contains("local search")));
            assertTrue(partial.contains("web_fetch_20250910"));
            policy.set(all);
            var unrestricted = client.chat(prompt, local).content();
            assertFalse(unrestricted.contains("local search"));
            assertTrue(unrestricted.contains("web_search_20250305"));
            assertTrue(unrestricted.contains("web_fetch_20250910"));
            assertTrue(unrestricted.contains("\"type\":\"web_search\""));
        }
    }

    @Test
    void restrictedChildAndNestedRequestsCannotReopenParentToolsOrLeakToTheNextSession() {
        var all = Set.of(NativeCapability.WEB_SEARCH, NativeCapability.WEB_FETCH);
        var observed = new AtomicReference<Set<NativeCapability>>();
        ModelClient endpoint = (input, tools) -> {
            observed.set(NativeCapability.permitted(all));
            return new ModelResponse("ok", List.of());
        };
        var child = new MeteredModelClient(endpoint, "child", "subagent", List.of(), ignored -> {
        });
        var prompt = List.of(Message.user("查找资料"));
        var search = List.of(new ToolDefinition("web_search", "local", Map.of("type", "object")));
        child.chat(prompt, List.of());
        assertTrue(observed.get().isEmpty());
        child.chat(prompt, search);
        assertEquals(Set.of(NativeCapability.WEB_SEARCH), observed.get());
        var parent = new ModelRequestScope.State("review", "parent", false, "one", "run", "high",
            NativeCapability.WEB_FETCH.toolName()::equals);
        ModelRequestScope.within(parent, () -> child.chat(prompt, search));
        assertTrue(observed.get().isEmpty());
        assertEquals(all, NativeCapability.permitted(all));
    }

    @Test
    void neverReplaysAfterDeliveringAnyContent() {
        AtomicInteger attempts = new AtomicInteger();
        ModelClient delegate = new ModelClient() {
            @Override
            public boolean disableRejectedCache(Throwable failure) {
                return true;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                throw new AssertionError();
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> text,
                Consumer<String> thinking) {
                attempts.incrementAndGet();
                text.accept("partial");
                throw new ModelClientException("HTTP 400 unsupported stream_options");
            }
        };
        var client = new MeteredModelClient(delegate, "session", "main", List.of(), report -> {
        });
        var content = new StringBuilder();
        Assertions.assertThrows(ModelClientException.class,
            () -> client.chat(List.of(Message.user("hi")), List.of(), content::append));
        assertEquals(1, attempts.get());
        assertEquals("partial", content.toString());
    }

    /** 400 缓存参数拒绝必须能穿透记账包装：由底层客户端决定去掉优化参数后自动重试一次。 */
    @Test
    void cacheRejectionDowngradeRetriesThroughTheMeteringWrapper() {
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger downgrades = new AtomicInteger();
        ModelClient delegate = new ModelClient() {
            @Override
            public Set<NativeCapability> nativeCapabilities() {
                return Set.of(NativeCapability.WEB_SEARCH);
            }

            @Override
            public boolean disableRejectedCache(Throwable failure) {
                downgrades.incrementAndGet();
                return true;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                if (attempts.incrementAndGet() == 1) {
                    throw ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, -1,
                        "HTTP 400：不支持的 prompt_cache_key");
                }
                return new ModelResponse("重试成功", List.of());
            }
        };
        AtomicInteger reports = new AtomicInteger();
        ModelClient metered = new MeteredModelClient(delegate, "session", "main", List.of(), report -> {
            reports.incrementAndGet();
        });

        assertEquals("重试成功", metered.chat(List.of(Message.user("hi")), List.of()).content());
        assertEquals(2, attempts.get(), "缓存参数被拒绝后应去掉优化参数重试一次");
        assertEquals(1, downgrades.get());
        assertEquals(2, reports.get(), "两次请求都要计入埋点");
    }

    /** 记账包装只负责统计，原生能力与两类降级必须透传到底层客户端。 */
    @Test
    void observeUsageDelegatesNativeCapabilitiesAndRejections() {
        AtomicInteger nativeDowngrades = new AtomicInteger();
        AtomicInteger cacheDowngrades = new AtomicInteger();
        ModelClient delegate = new ModelClient() {
            @Override
            public Set<NativeCapability> nativeCapabilities() {
                return Set.of(NativeCapability.WEB_SEARCH);
            }

            @Override
            public boolean disableRejectedNativeTools(Throwable failure) {
                nativeDowngrades.incrementAndGet();
                return true;
            }

            @Override
            public boolean disableRejectedCache(Throwable failure) {
                cacheDowngrades.incrementAndGet();
                return true;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return new ModelResponse("ok", List.of());
            }
        };
        ModelClient metered = MeteredModelClient.observeUsage(delegate, () -> {
        }, (elapsedMillis, usage) -> {
        });

        assertEquals(Set.of(NativeCapability.WEB_SEARCH), metered.nativeCapabilities());
        assertTrue(metered.disableRejectedNativeTools(new IllegalStateException("原生工具被拒绝")));
        assertTrue(metered.disableRejectedCache(new IllegalStateException("HTTP 400 缓存参数被拒绝")));
        assertEquals(1, nativeDowngrades.get());
        assertEquals(1, cacheDowngrades.get());
    }
}
