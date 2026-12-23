package com.pilot.server.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import com.pilot.core.model.NativeCapability;
import com.pilot.server.store.InMemorySettingsStore;

import tools.jackson.databind.json.JsonMapper;

/** 协议名已经存进用户设置和能力缓存，值不能变；各协议对应的接口路径与结构化探测逻辑也固定。 */
class ModelProtocolsTest {
    private static final JsonMapper JSON = new JsonMapper();

    @Test
    void namesStayStable() {
        assertEquals("anthropic-messages", ModelProtocols.ANTHROPIC_MESSAGES);
        assertEquals("openai-responses", ModelProtocols.OPENAI_RESPONSES);
        assertEquals("chat-completions", ModelProtocols.CHAT_COMPLETIONS);
        assertEquals("gemini-generate-content", ModelProtocols.GEMINI_GENERATE_CONTENT);
        assertEquals("auto", ModelProtocols.AUTO);
        assertEquals("local", ModelProtocols.LOCAL);
        assertEquals("models", ModelProtocols.MODELS);
    }

    @Test
    void eachProtocolMapsToItsEndpointPath() {
        String base = "https://llm.example.com/v1/chat/completions";
        assertEquals("https://llm.example.com/v1/messages",
            ModelCapabilityDiscovery.endpoint(base, ModelProtocols.ANTHROPIC_MESSAGES).toString());
        assertEquals("https://llm.example.com/v1/responses",
            ModelCapabilityDiscovery.endpoint(base, ModelProtocols.OPENAI_RESPONSES).toString());
        assertEquals("https://llm.example.com/v1/chat/completions",
            ModelCapabilityDiscovery.endpoint(base, ModelProtocols.CHAT_COMPLETIONS).toString());
        assertEquals("https://llm.example.com/v1/models",
            ModelCapabilityDiscovery.endpoint(base, ModelProtocols.MODELS).toString());
        assertEquals("https://relay.test/anthropic/v1/messages",
            ModelCapabilityDiscovery.endpoint("https://relay.test/anthropic", ModelProtocols.ANTHROPIC_MESSAGES)
                .toString());
        assertEquals("https://relay.test/v1/responses",
            ModelCapabilityDiscovery.endpoint("https://relay.test", ModelProtocols.OPENAI_RESPONSES).toString());
        assertEquals("https://relay.test/responses?tenant=a",
            ModelCapabilityDiscovery.endpoint("https://relay.test/chat/completions?tenant=a",
                ModelProtocols.OPENAI_RESPONSES).toString());
    }

    @Test
    void executedVerifiesStructuredToolResultsAcrossProtocols() throws Exception {
        assertTrue(ModelCapabilityDiscovery.executed(
            JSON.readTree("{\"status\":\"completed\",\"output\":[{\"type\":\"web_search_call\",\"status\":\"completed\"}]}"),
            ModelProtocols.OPENAI_RESPONSES, NativeCapability.WEB_SEARCH));
        assertFalse(ModelCapabilityDiscovery.executed(
            JSON.readTree("{\"status\":\"failed\",\"output\":[{\"type\":\"web_search_call\",\"status\":\"completed\"}]}"),
            ModelProtocols.OPENAI_RESPONSES, NativeCapability.WEB_SEARCH));
        assertTrue(ModelCapabilityDiscovery.executed(
            JSON.readTree("{\"content\":[{\"type\":\"server_tool_use\",\"id\":\"u1\",\"name\":\"web_fetch\"},"
                + "{\"type\":\"web_fetch_tool_result\",\"tool_use_id\":\"u1\",\"content\":{\"type\":\"web_fetch_result\"}}]}"),
            ModelProtocols.ANTHROPIC_MESSAGES, NativeCapability.WEB_FETCH));
        assertFalse(ModelCapabilityDiscovery.executed(
            JSON.readTree("{\"content\":[{\"type\":\"web_search_tool_result\",\"tool_use_id\":\"missing\",\"content\":[]}]}"),
            ModelProtocols.ANTHROPIC_MESSAGES, NativeCapability.WEB_SEARCH));
    }

    @Test
    @SuppressWarnings("unchecked")
    void discoveryAndProberVerifyPersistAndRejectWithoutLoopbackSocket() throws Exception {
        HttpClient stubHttp = mock(HttpClient.class);
        when(stubHttp.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(inv -> {
            HttpRequest req = inv.getArgument(0);
            HttpResponse<byte[]> resp = mock(HttpResponse.class);
            String path = req.uri().getPath();
            if (path.endsWith("/models")) {
                when(resp.statusCode()).thenReturn(200);
                when(resp.body()).thenReturn("{\"data\":[]}".getBytes(StandardCharsets.UTF_8));
            } else {
                when(resp.statusCode()).thenReturn(200);
                when(resp.body()).thenReturn(
                    "{\"status\":\"completed\",\"output\":[{\"type\":\"web_search_call\",\"status\":\"completed\"}],\"usage\":{\"input_tokens\":7,\"output_tokens\":2}}"
                        .getBytes(StandardCharsets.UTF_8));
            }
            return CompletableFuture.completedFuture(resp);
        });

        InMemorySettingsStore store = new InMemorySettingsStore();
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);
        ModelSettings.Snapshot target = new ModelSettings.Snapshot("https://relay.example/v1", "test-model", "sk-test");
        try (ModelCapabilityDiscovery discovery =
            new ModelCapabilityDiscovery(store, JSON, stubHttp, clock, Duration.ofSeconds(1))) {
            ModelCapabilityDiscovery.Report report = discovery.inspect(target, ModelProtocols.AUTO);
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (ModelCapabilityDiscovery.Report.CHECKING.equals(report.state()) && System.nanoTime() < deadline) {
                Thread.sleep(5);
                report = discovery.inspect(target, ModelProtocols.AUTO);
            }
            assertEquals(ModelCapabilityDiscovery.Report.VERIFIED, report.state());
            assertEquals(ModelProtocols.OPENAI_RESPONSES, report.protocol());
            assertEquals(Set.of(NativeCapability.WEB_SEARCH), report.capabilities());
            assertEquals(1, report.probeRequests());
            assertEquals(7, report.inputTokens());
            assertEquals(2, report.outputTokens());

            // 持久化缓存可被新实例直接恢复且不泄露明文密钥
            String persisted = store.find("model.capability-cache.v1").orElseThrow();
            assertFalse(persisted.contains("sk-test"));
            try (ModelCapabilityDiscovery restored =
                new ModelCapabilityDiscovery(store, JSON, stubHttp, clock, Duration.ofSeconds(1))) {
                assertEquals(ModelCapabilityDiscovery.Report.VERIFIED,
                    restored.cached(target, ModelProtocols.AUTO).state());
            }

            // 运行时拒绝立即切换为 unsupported
            discovery.reject(target, ModelProtocols.AUTO, ModelProtocols.OPENAI_RESPONSES);
            assertEquals(ModelCapabilityDiscovery.Report.UNSUPPORTED,
                discovery.cached(target, ModelProtocols.AUTO).state());

            // 关闭探测后返回 disabled
            discovery.setEnabled(false);
            assertEquals("disabled", discovery.inspect(target, ModelProtocols.AUTO).state());
        }
    }
}
