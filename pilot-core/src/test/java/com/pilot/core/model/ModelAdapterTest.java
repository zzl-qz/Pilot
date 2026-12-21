package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.pilot.core.message.Message;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.test.SseFixtureServer;

import tools.jackson.databind.ObjectMapper;

class ModelAdapterTest {
    private static final String CHAT = "chat-completions";

    @Test
    void selectableProvidersAreFixedAndResolveWithoutAnEndpoint() {
        Map<String, String> options = ModelAdapter.providerOptions();
        assertEquals(Set.of("auto", "openai", "deepseek", "glm", "anthropic", "anthropic-compatible", "gemini",
            "generic", "qwen", "kimi", "openrouter", "groq", "mistral", "minimax", "xai"), options.keySet());
        assertThrows(UnsupportedOperationException.class, () -> options.put("new", "Other"));
        options.forEach((key, label) -> {
            assertFalse(label.isBlank());
            ModelProfile profile = ModelProfile.resolve(null, "alias", key, "auto", "", null, null, null, null);
            assertEquals(key.equals("auto") ? "generic" : key, profile.provider());
        });
    }

    @ParameterizedTest
    @CsvSource({"api.openai.com,openai", "api.anthropic.com,anthropic", "generativelanguage.googleapis.com,gemini",
        "api.deepseek.com,deepseek", "open.bigmodel.cn,glm", "api.z.ai,glm", "DASHSCOPE.aliyuncs.com,qwen",
        "dashscope-intl.aliyuncs.com,qwen", "dashscope-us.aliyuncs.com,qwen", "api.moonshot.cn,kimi",
        "api.moonshot.ai,kimi", "openrouter.ai,openrouter", "api.groq.com,groq", "api.mistral.ai,mistral",
        "api.minimax.io,minimax", "api.minimax.cn,minimax", "api.x.ai,xai"})
    void detectsOnlyExactOfficialHosts(String host, String provider) {
        URI uri = URI.create("https://" + host + ":8443/v1");
        assertEquals(provider, ModelAdapter.detectProvider(uri));
        assertEquals("generic", ModelAdapter.detectProvider(URI.create("https://" + host + ".example.org")));
        assertEquals("generic", ModelAdapter.detectProvider(URI.create("https://127.0.0.1/" + host)));
        assertEquals("generic",
            ModelProfile.resolve(uri, "alias", "generic", null, "", null, null, null, null).provider());
    }

    @ParameterizedTest
    @CsvSource({"dashscope.aliyuncs.com,/compatible-mode/v1", "api.groq.com,/openai/v1", "openrouter.ai,/api/v1"})
    void routesSpecialBasesWithoutRewritingCustomGateways(String host, String prefix) {
        String base = "https://" + host + ":8443";
        assertEquals(URI.create(base + prefix + "/chat/completions?tenant=a%2Fb"),
            ModelAdapter.chatEndpoint(URI.create(base + "/?tenant=a%2Fb")));
        for (String address : List.of(base + "/custom/chat", base + "/v1/responses", base + "/v1/messages",
            base + prefix + "/chat/completions", "https://relay.invalid/" + host + "/v1")) {
            assertEquals(URI.create(address), ModelAdapter.chatEndpoint(URI.create(address)));
        }
    }

    @ParameterizedTest
    @CsvSource({"qwen,qwen4-max,medium,high", "qwen,qwen3.6-flash,high,xhigh", "qwen,qwen3.8-max,max,xhigh",
        "kimi,kimi-k3,off,low", "kimi,kimi-k3.1-pro,max,max", "minimax,MiniMax-M4,off,low",
        "minimax,MiniMax-M3.1-Flash,max,max", "groq,openai/gpt-oss-120b,max,high", "groq,qwen/qwen3.8-27b,off,off",
        "groq,meta-models/muse-spark-open,max,xhigh", "mistral,mistral-small-2603,off,off",
        "mistral,mistral-medium-3-5,medium,high", "mistral,mistral-large-4-0,off,low", "xai,grok-4.3,max,medium",
        "xai,grok-4.5,xhigh,high", "xai,grok-4.7,max,xhigh"})
    void displayedEffortMatchesEachWireLevel(String provider, String model, String requested, String level) {
        var adapter = new ModelAdapter(provider, model, CHAT, requested);
        assertEquals(level, adapter.effectiveEffort());
        assertTrue(adapter.supportedEfforts().contains(level));
        Map<String, Object> payload = new LinkedHashMap<>();
        adapter.applyChat(payload, true, false);
        assertEquals("off".equals(level) ? "none" : level, payload.get("reasoning_effort"));
    }

    @Test
    void qwenSwitchPreservesOnlyEligibleToolHistory() {
        var qwen = new ModelAdapter("qwen", "qwen3.6-plus", CHAT, "high");
        var body = new LinkedHashMap<String, Object>();
        body.put("tools", List.of(Map.of("type", "function")));
        qwen.applyChat(body, true, false);
        assertEquals(List.of("off", "high"), qwen.supportedEfforts());
        assertEquals(true, body.get("enable_thinking"));
        assertEquals(true, body.get("tool_stream"));
        assertEquals(true, body.get("preserve_thinking"));
        assertFalse(body.containsKey("reasoning_effort"));
        assertTrue(qwen.preservesThinking(true));
        assertFalse(qwen.preservesThinking(false));
        var off = new ModelAdapter("qwen", "qwen3.6-plus", CHAT, "off");
        body.clear();
        off.applyChat(body, false, true);
        assertEquals(Map.of("enable_thinking", false), body);
        assertFalse(off.preservesThinking(true));
        assertFalse(new ModelAdapter("qwen", "qwen3.5-plus", CHAT, "high").preservesThinking(true));
    }

    @Test
    void qwenFlashToolRequestReplaysOnlyTheMatchingSourceAndDowngradesOnlyTheRejectedField() {
        URI base = URI.create("https://dashscope.aliyuncs.com");
        URI endpoint = URI.create("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions");
        String model = "qwen3.6-flash";
        var mapper = new ObjectMapper();
        var source = ReasoningEnvelope.source(endpoint, CHAT, "qwen", model, "fixture");
        var history = List.of(Message.user("上一轮"),
            Message.assistant("已读取", List.of(), ReasoningEnvelope.bind("  sample\n A  ", source)), Message.user("继续"));
        var definitions = List.of(new ToolDefinition("read_file", "读取文件", Map.of("type", "object")));
        try (var http = HttpClient.newHttpClient()) {
            var first =
                new OpenAiCompatibleModelClient(http, mapper, base, "fixture", model).withReasoningEffort("max");
            var body = first.requestBody(history, definitions, true);
            assertEquals("  sample\n A  ", mapper.valueToTree(body).at("/messages/1/reasoning_content").asString());
            assertEquals("xhigh", body.get("reasoning_effort"));
            assertEquals(true, body.get("tool_stream"));
            assertEquals(true, body.get("preserve_thinking"));
            assertTrue(first.disableRejectedCache(ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, -1,
                "Unsupported parameter: preserve_thinking")));
            var retry = first.requestBody(history, definitions, true);
            assertFalse(retry.containsKey("preserve_thinking"));
            assertEquals(true, retry.get("tool_stream"));
            assertEquals("xhigh", retry.get("reasoning_effort"));
            var second = new OpenAiCompatibleModelClient(http, mapper, base, "other", model);
            var other = second.requestBody(history, definitions, true);
            assertEquals(true, other.get("preserve_thinking"));
            assertFalse(mapper.valueToTree(other).at("/messages/1").has("reasoning_content"));
        }
    }

    @Test
    void replayAndSwitchesFollowTheChosenModelAndProtocol() {
        var kimi = new ModelAdapter("kimi", "kimi-k3", CHAT, "high");
        assertTrue(kimi.preservesThinking(false));
        var body = new LinkedHashMap<String, Object>();
        kimi.applyChat(body, true, false);
        assertEquals(Map.of("reasoning_effort", "high"), body);
        body.clear();
        var minimax = new ModelAdapter("minimax", "MiniMax-M3", CHAT, "high");
        minimax.applyChat(body, true, false);
        assertEquals(Map.of("type", "adaptive"), body.get("thinking"));
        assertEquals(true, body.get("reasoning_split"));
        assertTrue(minimax.preservesThinking(true));
        assertFalse(minimax.preservesThinking(false));
        body.clear();
        var messages = new ModelAdapter("kimi", "kimi-k3", "anthropic-messages", "high");
        messages.applyMessages(body, false);
        assertFalse(messages.preservesThinking(true));
        assertFalse(messages.providerThinking());
        assertTrue(body.isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"openai,gpt-5.4,xhigh,false", "glm,glm-5.4,max,true", "deepseek,deepseek-flash,max,true"})
    void explicitProviderOnRelayKeepsTheCustomChatPath(String provider, String model, String effort, boolean thinking)
        throws Exception {
        try (var relay = SseFixtureServer.start(); var http = HttpClient.newHttpClient()) {
            URI endpoint = URI.create(relay.url("/team/llm/chat/completions?tenant=demo"));
            var profile = ModelProfile.resolve(endpoint, model, provider, "auto", "", null, null, null, null);
            var mapper = new ObjectMapper();
            var client = new OpenAiCompatibleModelClient(http, mapper, endpoint, "fixture", model).withProfile(profile)
                .withReasoningEffort("max");
            relay.enqueueJson(200, """
                {"choices":[{"finish_reason":"stop","message":{"content":"ok"}}]}
                """);
            assertEquals("ok", client.chat(List.of(Message.user("读取示例")), List.of()).content());
            assertEquals(1, relay.requests().size());
            assertEquals("/team/llm/chat/completions?tenant=demo", relay.lastRequest().path());
            var body = mapper.readTree(relay.lastRequest().body());
            assertEquals(model, body.path("model").asString());
            assertEquals(effort, body.path("reasoning_effort").asString());
            assertEquals(thinking, body.has("thinking"));
            assertTrue(body.has("messages"));
            assertFalse(body.has("input"));
        }
    }

    @ParameterizedTest
    @CsvSource({"openai,gpt-5.4,anthropic-messages", "qwen,qwen3.6-flash,anthropic-messages",
        "kimi,kimi-k3,anthropic-messages", "openrouter,openai/gpt-5.4,anthropic-messages",
        "deepseek,deepseek-flash,gemini-generate-content", "glm,glm-5.4,gemini-generate-content",
        "openai,gpt-5.4,gemini-generate-content", "minimax,MiniMax-M4,gemini-generate-content"})
    void manualProtocolsDoNotAdvertiseUnsupportedChatSettings(String provider, String model, String protocol) {
        var adapter = new ModelAdapter(provider, model, protocol, "max");
        assertEquals(List.of(), adapter.supportedEfforts());
        assertEquals("auto", adapter.effectiveEffort());
    }

    @ParameterizedTest
    @CsvSource({"anthropic,claude-opus-4-6", "anthropic-compatible,custom", "generic,anthropic/claude-sonnet-4-6"})
    void messagesOnlyOffersTheEffortsAcceptedByItsAdaptiveConfig(String provider, String model) {
        var adapter = new ModelAdapter(provider, model, "anthropic-messages", "high");
        assertEquals(List.of("off", "low", "medium", "high", "max"), adapter.supportedEfforts());
        assertEquals("high", adapter.effectiveEffort());
        assertEquals("auto", new ModelAdapter(provider, model, "anthropic-messages", "minimal").effectiveEffort());
    }

    @Test
    void geminiGenerateContentExposesThinkingEffortsForGemini3AndGemini25() {
        var gemini3 = new ModelAdapter("gemini", "gemini-3-pro", "gemini-generate-content", "max");
        assertEquals(List.of("off", "minimal", "low", "medium", "high"), gemini3.supportedEfforts());
        assertEquals("high", gemini3.effectiveEffort());
        assertEquals("minimal",
            new ModelAdapter("gemini", "google/gemini-3-flash", "gemini-generate-content", "minimal")
                .effectiveEffort());

        var gemini25 = new ModelAdapter("gemini", "gemini-2.5-pro", "gemini-generate-content", "minimal");
        assertEquals(List.of("off", "low", "medium", "high"), gemini25.supportedEfforts());
        assertEquals("low", gemini25.effectiveEffort());
        assertEquals("off",
            new ModelAdapter("gemini", "gemini-2.5-pro", "gemini-generate-content", "off").effectiveEffort());
    }

    @Test
    void relayNamesAndUnknownModelGenerationsDoNotEnableVendorExtensions() {
        var profile = ModelProfile.resolve(URI.create("http://localhost:8888"), "kimi-k3", "auto", null, "", null, null,
            null, null);
        var generic = ModelAdapter.forRequest(profile, profile.model(), CHAT, "");
        var body = new LinkedHashMap<String, Object>();
        generic.applyChat(body, true, false);
        assertTrue(body.isEmpty());
        assertFalse(generic.preservesThinking(true));
        assertNull(generic.supportedEfforts());
        for (String provider : List.of("qwen", "kimi", "minimax", "mistral", "groq", "xai")) {
            var unknown = new ModelAdapter(provider, "qwen3.60-plus", CHAT, "max");
            assertEquals("auto", unknown.effectiveEffort());
            assertEquals(List.of(), unknown.supportedEfforts());
            unknown.applyChat(body, true, false);
            assertTrue(body.isEmpty());
            assertFalse(unknown.preservesThinking(true));
        }
    }

    @Test
    void nestedOpenRouterRejectionIsLocalAndDoesNotChangeOtherRequests() {
        var profile = ModelProfile.resolve(null, "openai/gpt-5.4", "openrouter", null, "", null, null, null, null);
        var adapter = ModelRequestScope.withReasoningEffort("off",
            () -> ModelAdapter.forRequest(profile, profile.model(), CHAT, "high"));
        var body = new LinkedHashMap<String, Object>();
        adapter.applyChat(body, true, false);
        assertEquals(Map.of("reasoning", Map.of("effort", "none")), body);
        var local = new ModelParameterState();
        local.project(body, false, false);
        assertTrue(local.rejectSent(ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, -1,
            "Unsupported parameter: reasoning.effort")));
        local.project(body, false, false);
        assertTrue(body.isEmpty());
        ModelAdapter.forRequest(profile, profile.model(), CHAT, "high").applyChat(body, true, false);
        new ModelParameterState().project(body, false, false);
        assertEquals(Map.of("reasoning", Map.of("effort", "high")), body);
    }
}
