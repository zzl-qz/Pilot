package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.pilot.core.WindowsJdkLoopbackSensitive;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.test.SseFixtureServer;

import tools.jackson.databind.json.JsonMapper;

class DeepSeekParametersTest {
    private static final String FLASH = "deepseek-flash";
    private static final ModelProfile PROFILE =
        ModelProfile.resolve(null, FLASH, "deepseek", "auto", "", null, null, null, null);
    private static final JsonMapper JSON = new JsonMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final List<Message> PROMPT = List.of(Message.user("检查构建"));
    private static final List<ToolDefinition> TOOLS =
        List.of(new ToolDefinition("inspect", "检查日志", Map.of("type", "object", "properties", Map.of())));
    private static final String CHAT_OK = """
        {"choices":[{"finish_reason":"stop","message":{"content":"ok"}}]}
        """;
    private static final String MESSAGES_OK = """
        {"stop_reason":"end_turn","content":[{"type":"text","text":"ok"}]}
        """;

    @Test
    void automaticEffortAndReplayRequireAKnownModel() {
        assertTrue(DeepSeekParameters.preserved(" DEEPSEEK-FLASH "));
        assertFalse(DeepSeekParameters.preserved("deepseek-flash-private"));
        assertFalse(DeepSeekParameters.preserved(null));
        assertEquals("", DeepSeekParameters.effectiveEffort("deepseek-reasoner", null));
        assertEquals("high", DeepSeekParameters.effectiveEffort(FLASH, null));
        assertEquals("max", DeepSeekParameters.effectiveEffort(FLASH, " ultra "));
    }

    @Test
    void rejectsForcedThinkingToolCallsWithoutRelaxingTheToolOrTheBan() {
        var chat = new LinkedHashMap<String, Object>();
        chat.put("tools", TOOLS);
        chat.put("tool_choice", "required");
        assertThrows(IllegalArgumentException.class,
            () -> DeepSeekParameters.applyChat(chat, FLASH, "high", true, false));
        DeepSeekParameters.applyChat(chat, FLASH, "high", true, true);
        assertEquals("none", chat.get("tool_choice"));

        var messages = new LinkedHashMap<String, Object>();
        var forced = Map.of("type", "tool", "name", "inspect");
        messages.put("tools", TOOLS);
        messages.put("tool_choice", forced);
        assertThrows(IllegalArgumentException.class,
            () -> DeepSeekParameters.applyMessages(messages, FLASH, "max", false));
        DeepSeekParameters.applyMessages(messages, FLASH, "off", false);
        assertEquals(forced, messages.get("tool_choice"));
        DeepSeekParameters.applyMessages(messages, "private-alias", "auto", true);
        assertEquals(Map.of("type", "none"), messages.get("tool_choice"));
    }

    @Test
    void sendsOnlySamplingOptionsSupportedByTheModelAndItsMode() {
        var options = Map.<String, Object>of("temperature", 0.4, "frequency_penalty", 0.5, "presence_penalty", 0.5,
            "top_p", 0.97, "stream_options", Map.of("include_usage", true), "max_tokens", 4096);
        var pro = new LinkedHashMap<>(options);
        DeepSeekParameters.applyChat(pro, "deepseek-v4-pro", "high", false, false);
        assertEquals(Map.of("thinking", Map.of("type", "enabled"), "reasoning_effort", "high", "max_tokens", 4096),
            pro);
        var flash = new LinkedHashMap<>(options);
        DeepSeekParameters.applyChat(flash, FLASH, "max", true, false);
        assertEquals(0.97, flash.get("top_p"));
        assertEquals(Map.of("include_usage", true), flash.get("stream_options"));
        assertFalse(flash.containsKey("temperature"));
        var off = new LinkedHashMap<String, Object>();
        off.put("temperature", 0.4);
        off.put("top_p", 0.97);
        off.put("top_k", 3);
        DeepSeekParameters.applyMessages(off, FLASH, "none", false);
        assertEquals(Map.of("temperature", 0.4, "thinking", Map.of("type", "disabled")), off);
    }

    @ParameterizedTest
    @CsvSource({"deepseek-flash, '', high", "deepseek-v4-flash, auto, high",
        "deepseek-v4-flash-vision-exp, minimal, low", "deepseek-v4-pro, low, low", "deepseek-flash, medium, high",
        "deepseek-v4-pro, high, high", "deepseek-flash, xhigh, high", "deepseek-v4-pro, MAX, max",
        "deepseek-flash, off, off", "deepseek-v4-pro, none, off", "private-alias, max, max"})
    void bothProtocolsMapTheSameUserSettingToTheRealEffort(String model, String requested, String expected) {
        var chatBody = new LinkedHashMap<String, Object>();
        var nativeBody = new LinkedHashMap<String, Object>();
        DeepSeekParameters.applyChat(chatBody, model, requested, false, false);
        DeepSeekParameters.applyMessages(nativeBody, model, requested, false);
        assertEquals(expected, DeepSeekParameters.effectiveEffort(model, requested));
        boolean off = expected.equals("off");
        for (var body : List.of(chatBody, nativeBody)) {
            assertEquals(Map.of("type", off ? "disabled" : "enabled"), body.get("thinking"));
        }
        assertEquals(off ? null : expected, chatBody.get("reasoning_effort"));
        assertEquals(off ? null : Map.of("effort", expected), nativeBody.get("output_config"));
    }

    @Test
    @WindowsJdkLoopbackSensitive
    void unverifiedAliasesAndGenericRelaysDoNotOptIntoDeepSeekDefaults() {
        URI endpoint = URI.create("https://relay.invalid");
        try (var http = HttpClient.newHttpClient()) {
            for (String alias : List.of("deepseek-chat", "deepseek-reasoner", "deepseek-flash-custom", FLASH)) {
                var profile = ModelProfile.resolve(endpoint, alias, alias.equals(FLASH) ? "auto" : "deepseek", "auto",
                    "", null, null, null, null);
                var chat = new OpenAiCompatibleModelClient(http, JSON, endpoint, "fixture", alias).withProfile(profile);
                var messages = new AnthropicMessagesModelClient(http, JSON, endpoint, "fixture", alias, TIMEOUT,
                    profile, Set.of());
                for (var body : List.of(chat.requestBody(PROMPT, TOOLS, false), messages.requestBody(PROMPT, TOOLS))) {
                    assertFalse(body.containsKey("thinking"), alias);
                    assertFalse(body.containsKey("reasoning_effort"), alias);
                    assertFalse(body.containsKey("output_config"), alias);
                }
            }
        }
    }

    @Test
    @WindowsJdkLoopbackSensitive
    void chatPreservesConfiguredMaxAndAllowsAnExplicitOffForOneCall() throws Exception {
        try (var server = SseFixtureServer.start(); var http = HttpClient.newHttpClient()) {
            var client = new OpenAiCompatibleModelClient(http, JSON, URI.create(server.url("/v1/chat/completions")),
                "fixture", FLASH, TIMEOUT).withProfile(PROFILE).withReasoningEffort("max");
            server.enqueueJson(200, CHAT_OK).enqueueJson(200, CHAT_OK);
            ModelRequestScope.withReasoningEffort("off", () -> client.chat(PROMPT, List.of()));
            client.chat(PROMPT, TOOLS);

            var body = JSON.readTree(server.lastRequest().body());
            assertEquals("max", body.path("reasoning_effort").asString());
            assertEquals("enabled", body.at("/thinking/type").asString());
            assertFalse(body.has("output_config"));
            assertFalse(body.has("stream_options"));
            var off = JSON.readTree(server.requests().getFirst().body());
            assertEquals("disabled", off.at("/thinking/type").asString());
            assertFalse(off.has("reasoning_effort"));
            assertFalse(off.has("tool_choice"));
        }
    }

    @Test
    @WindowsJdkLoopbackSensitive
    void messagesUsesDeepSeekEffortWithoutClaudeBudgetAndPreservesToolBan() throws Exception {
        try (var server = SseFixtureServer.start(); var http = HttpClient.newHttpClient()) {
            var client = new AnthropicMessagesModelClient(http, JSON, URI.create(server.url("/v1/messages")), "fixture",
                FLASH, TIMEOUT, PROFILE, Set.of()).withCapacity(ModelCapacity.of(32000L, 512));
            server.enqueueJson(200, MESSAGES_OK).enqueueJson(200, MESSAGES_OK);
            ModelRequestScope.within("summary", "", true,
                () -> ModelRequestScope.withReasoningEffort("minimal", () -> client.chat(PROMPT, TOOLS)));
            var body = JSON.readTree(server.lastRequest().body());
            assertEquals("low", body.at("/output_config/effort").asString());
            assertEquals("enabled", body.at("/thinking/type").asString());
            assertFalse(body.path("thinking").has("budget_tokens"));
            assertFalse(body.has("reasoning_effort"));
            assertEquals(512, body.path("max_tokens").asInt());
            assertEquals("none", body.at("/tool_choice/type").asString());
            assertFalse(body.at("/tools/0").has("type"));

            ModelRequestScope.withReasoningEffort("none", () -> client.chat(PROMPT, TOOLS));
            var off = JSON.readTree(server.lastRequest().body());
            assertEquals("disabled", off.at("/thinking/type").asString());
            assertFalse(off.has("output_config"));
        }
    }

    @Test
    @WindowsJdkLoopbackSensitive
    void streamedChatReplaysAllThinkingBeforeTheFirstRequestWithTools() throws Exception {
        try (var server = SseFixtureServer.start(); var http = HttpClient.newHttpClient()) {
            var client = new OpenAiCompatibleModelClient(http, JSON, URI.create(server.url("/v1/chat/completions")),
                "fixture", FLASH, TIMEOUT).withProfile(PROFILE);
            var history = List.of(Message.user("检查"),
                Message.assistant("", List.of(new ToolCall("c1", "inspect", Map.of())), " 先看日志\n"),
                Message.tool("c1", "ok"), Message.assistant("已检查", List.of(), "总结\n原文"), Message.user("再检查一次"));
            server.enqueueSse(
                """
                    data: {"choices":[{"delta":{"content":"ok"}}]}

                    data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":12,"completion_tokens":2}}

                    data: [DONE]

                    """);
            var answer = ModelRequestScope.withReasoningEffort("max", () -> client.chat(history, TOOLS, text -> {
            }));
            assertEquals("ok", answer.content());
            assertEquals(1, server.requests().size());
            var body = JSON.readTree(server.lastRequest().body());
            assertEquals(" 先看日志\n", body.at("/messages/1/reasoning_content").asString());
            assertEquals("总结\n原文", body.at("/messages/3/reasoning_content").asString());
            assertEquals(JSON.valueToTree(""), body.at("/messages/1/content"));
            assertEquals("c1", body.at("/messages/1/tool_calls/0/id").asString());
            assertEquals("c1", body.at("/messages/2/tool_call_id").asString());
            assertEquals("max", body.path("reasoning_effort").asString());
            assertTrue(body.at("/stream_options/include_usage").asBoolean());
            assertFalse(body.has("tool_stream"));
            assertFalse(body.at("/tools/0/function").has("strict"));
        }
    }

    @Test
    @WindowsJdkLoopbackSensitive
    void messagesCanRoundTripUnsignedThinkingAcrossToolResultsAndUserTurns() throws Exception {
        try (var server = SseFixtureServer.start(); var http = HttpClient.newHttpClient()) {
            var client = new AnthropicMessagesModelClient(http, JSON, URI.create(server.url("/v1/messages")), "fixture",
                FLASH, TIMEOUT, PROFILE, Set.of());
            server.enqueueJson(200, """
                {"stop_reason":"tool_use","content":[{"type":"thinking","thinking":"检查日志"},
                 {"type":"tool_use","id":"c1","name":"inspect","input":{}}]}
                """).enqueueJson(200, MESSAGES_OK);
            var answer = client.chat(PROMPT, TOOLS);
            assertEquals("检查日志", ReasoningEnvelope.displayText(answer.reasoningContent()));
            client.chat(List.of(PROMPT.getFirst(), Message.assistant("", answer.toolCalls(), answer.reasoningContent()),
                Message.tool("c1", "结果"), Message.user("继续")), TOOLS);
            var body = JSON.readTree(server.lastRequest().body());
            var first = body.at("/messages/1/content/0");
            assertEquals("thinking", first.path("type").asString());
            assertEquals("检查日志", first.path("thinking").asString());
            assertFalse(first.has("signature"));
            assertEquals("c1", body.at("/messages/1/content/1/id").asString());
            assertEquals("c1", body.at("/messages/2/content/0/tool_use_id").asString());
        }
    }

    @Test
    @WindowsJdkLoopbackSensitive
    void sameSourceEmptyAdaptiveThinkingKeepsThinkingEnabledOnSubsequentTurns() throws Exception {
        try (var server = SseFixtureServer.start(); var http = HttpClient.newHttpClient()) {
            var endpoint = URI.create(server.url("/v1/chat/completions"));
            var client =
                new OpenAiCompatibleModelClient(http, JSON, endpoint, "fixture", FLASH, TIMEOUT).withProfile(PROFILE);
            server
                .enqueueSse(
                    """
                        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"inspect","arguments":"{}"}}]}}]}

                        data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}

                        data: [DONE]

                        """)
                .enqueueJson(200, CHAT_OK);
            var turn1 = client.chat(PROMPT, TOOLS, text -> {
            });
            assertEquals("", ReasoningEnvelope.displayText(turn1.reasoningContent()));
            assertTrue(ReasoningEnvelope.bound(turn1.reasoningContent()));

            var turn2History = List.of(PROMPT.getFirst(),
                Message.assistant(turn1.content(), turn1.toolCalls(), turn1.reasoningContent()),
                Message.tool("c1", "ok"));
            client.chat(turn2History, TOOLS);
            var turn2Body = JSON.readTree(server.lastRequest().body());
            assertEquals("enabled", turn2Body.at("/thinking/type").asString());
            assertEquals("high", turn2Body.path("reasoning_effort").asString());
            assertTrue(turn2Body.at("/messages/1").has("reasoning_content"));
            assertEquals("", turn2Body.at("/messages/1/reasoning_content").asString());
            assertFalse(server.lastRequest().body().contains("[pilot:source]"));

            // 异源客户端或未绑定来源的空推理助手消息仍触发安全降级，避免 DeepSeek 400。
            var rotated =
                new OpenAiCompatibleModelClient(http, JSON, endpoint, "other-key", FLASH, TIMEOUT).withProfile(PROFILE);
            server.enqueueJson(200, CHAT_OK);
            rotated.chat(turn2History, TOOLS);
            var fallbackBody = JSON.readTree(server.lastRequest().body());
            assertEquals("disabled", fallbackBody.at("/thinking/type").asString());
            assertFalse(fallbackBody.has("reasoning_effort"));
            assertFalse(fallbackBody.at("/messages/1").has("reasoning_content"));
        }
    }
}
