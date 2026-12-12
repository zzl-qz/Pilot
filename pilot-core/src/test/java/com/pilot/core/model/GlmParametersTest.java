package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.test.SseFixtureServer;

import tools.jackson.databind.ObjectMapper;

class GlmParametersTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<Message> PROMPT = List.of(Message.user("读取示例"));
    private static final List<ToolDefinition> TOOLS =
        List.of(new ToolDefinition("read_file", "读取文件", Map.of("type", "object", "properties", Map.of())));

    @Test
    void streamingChatPreservesReasoningAndEnablesToolDeltasAtTheEffectiveEffort() throws Exception {
        try (var server = SseFixtureServer.start(); var http = HttpClient.newHttpClient()) {
            String model = "glm-5.4";
            var profile = ModelProfile.resolve(URI.create("https://api.z.ai/api/paas/v4"), model, "auto", "auto", "",
                null, null, null, null);
            var client =
                new OpenAiCompatibleModelClient(http, MAPPER, URI.create(server.url("/api/paas/v4/chat/completions")),
                    "fixture", model, Duration.ofSeconds(5)).withProfile(profile).withReasoningEffort("medium");
            server.enqueueSse(
                """
                    data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c","function":{"name":"read_file","arguments":"{\\"path\\":"}}]}}]}

                    data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"甲\\"}"}}]},"finish_reason":"tool_calls"}]}

                    data: [DONE]

                    """);
            var result = client.chat(PROMPT, TOOLS, ignored -> {
            });
            assertEquals("甲", result.toolCalls().getFirst().args().get("path"));
            var request = MAPPER.readTree(server.lastRequest().body());
            assertEquals("high", request.path("reasoning_effort").asString());
            assertEquals("enabled", request.at("/thinking/type").asString());
            assertFalse(request.at("/thinking/clear_thinking").asBoolean(true));
            assertTrue(request.path("tool_stream").asBoolean());
            assertEquals("auto", request.path("tool_choice").asString());
        }
    }

    @Test
    void chatReplaysUnmodifiedReasoningAcrossUserTurnsOnlyForTheSameEndpoint() throws Exception {
        try (var server = SseFixtureServer.start(); var http = HttpClient.newHttpClient()) {
            String model = "glm-4.7-flash";
            var profile = ModelProfile.resolve(URI.create("https://open.bigmodel.cn/api/coding/paas/v4"), model, "auto",
                "auto", "", null, null, null, null);
            var endpoint = URI.create(server.url("/api/coding/paas/v4/chat/completions"));
            var client = new OpenAiCompatibleModelClient(http, MAPPER, endpoint, "fixture", model).withProfile(profile);
            server.enqueueJson(200, """
                {"choices":[{"finish_reason":"stop","message":{"content":"ok","reasoning_content":"  sample\\n A  "}}]}
                """);
            var first = client.chat(PROMPT, List.of());
            var history = List.of(PROMPT.getFirst(),
                Message.assistant(first.content(), first.toolCalls(), first.reasoningContent()), Message.user("继续"));
            var same = MAPPER.valueToTree(client.requestBody(history, List.of(), false));
            assertEquals("  sample\n A  ", same.at("/messages/1/reasoning_content").asString());
            assertFalse(same.at("/thinking/clear_thinking").asBoolean(true));
            var other = new OpenAiCompatibleModelClient(http, MAPPER,
                URI.create(server.url("/api/paas/v4/chat/completions")), "fixture", model).withProfile(profile);
            var switched = MAPPER.valueToTree(other.requestBody(history, List.of(), false));
            assertFalse(switched.at("/messages/1").has("reasoning_content"));
            assertEquals("ok", switched.at("/messages/1/content").asString());
        }
    }

    @Test
    void forcedThinkingNeverSendsAnUnsupportedOffOrMediumLevel() {
        var requested = List.of("", "auto", "off", "none", "minimal", "low", "medium", "high", "xhigh", "max");
        var expected = List.of("max", "max", "low", "low", "low", "low", "high", "high", "max", "max");
        for (String model : List.of("GLM-5.4", "glm-5.3", "glm-5.3-flash", "glm-5.3-flashx", "glm-5.3-flashx-legal",
            "zai-org/GLM-5.3-Flash[1m]", "z-ai/glm-5.4-20261212")) {
            assertEquals(expected,
                requested.stream().map(value -> GlmParameters.effectiveEffort(model, value)).toList(), model);
            assertTrue(GlmParameters.preserved(model));
        }
    }

    @Test
    void supportedLevelsAreAcceptedInputsWithoutUnsupportedChoices() {
        assertEquals(List.of("low", "high", "max"), GlmParameters.supportedEfforts("GLM-5.4"));
        assertEquals(List.of("low", "high", "max"), GlmParameters.supportedEfforts("glm-5.3-flashx"));
        assertEquals(List.of("off", "high", "max"), GlmParameters.supportedEfforts("glm-5.2"));
        assertEquals(List.of("off", "high"), GlmParameters.supportedEfforts("glm-5.1-highspeed"));
        assertEquals(List.of("off", "high"), GlmParameters.supportedEfforts("glm-4.7"));
        assertEquals(List.of(), GlmParameters.supportedEfforts("glm-4-flash"));
    }

    @Test
    void glm52HasTwoEnabledLevelsAndCanSkipThinking() {
        var requested = List.of("", "auto", "off", "none", "minimal", "low", "medium", "high", "xhigh", "max");
        var expected = List.of("max", "max", "none", "none", "none", "high", "high", "high", "max", "max");
        assertEquals(expected,
            requested.stream().map(value -> GlmParameters.effectiveEffort("glm-5.2", value)).toList());
        for (String level : List.of("off", "none", "minimal")) {
            Map<String, Object> chat = new LinkedHashMap<>();
            GlmParameters.applyChat(chat, "glm-5.2", level, false, false);
            assertEquals(Map.of("thinking", Map.of("type", "disabled")), chat);
            Map<String, Object> messages = new LinkedHashMap<>();
            GlmParameters.applyMessages(messages, "glm-5.2", level, false);
            assertEquals(chat, messages);
        }
        Map<String, Object> messages = new LinkedHashMap<>();
        GlmParameters.applyMessages(messages, "GLM-5.2", " Low ", false);
        assertEquals(Map.of("thinking", Map.of("type", "enabled"), "output_config", Map.of("effort", "high")),
            messages);
    }

    @Test
    void olderThinkingModelsUseOnlyTheToggleAndPreserveFrom47Onwards() {
        for (String model : List.of("glm-4.7", "GLM-4.7-FlashX", "glm-4.7-flash", "glm-5", "GLM-5-260211",
            "glm-5-turbo", "glm-5V-turbo", "glm-5.1", "GLM-5.1-Highspeed")) {
            assertEquals("enabled", GlmParameters.effectiveEffort(model, null));
            assertEquals("none", GlmParameters.effectiveEffort(model, "off"));
            assertTrue(GlmParameters.preserved(model));
            Map<String, Object> chat = new LinkedHashMap<>();
            GlmParameters.applyChat(chat, model, "xhigh", true, false);
            assertEquals(Map.of("thinking", Map.of("type", "enabled", "clear_thinking", false)), chat, model);
            Map<String, Object> messages = new LinkedHashMap<>();
            GlmParameters.applyMessages(messages, model, "high", false);
            assertEquals(Map.of("thinking", Map.of("type", "enabled")), messages, model);
        }
    }

    @Test
    void toolDeltasRequireStreamFunctionAndSupportedGeneration() {
        for (String model : List.of("glm-4.5-air", "glm-4.6", "glm-4.7", "glm-5.2", "glm-5.3")) {
            for (boolean streaming : List.of(false, true)) {
                Map<String, Object> chat = new LinkedHashMap<>();
                chat.put("tools", List.of(Map.of("type", "function")));
                GlmParameters.applyChat(chat, model, "off", streaming, false);
                assertEquals(streaming && !model.equals("glm-4.5-air"), Boolean.TRUE.equals(chat.get("tool_stream")));
            }
        }
        for (String model : List.of("glm-4.5", "glm-4.6")) {
            Map<String, Object> chat = new LinkedHashMap<>();
            GlmParameters.applyChat(chat, model, "high", true, false);
            assertFalse(GlmParameters.preserved(model));
            assertEquals(Map.of("thinking", Map.of("type", "enabled")), chat);
        }
    }

    @Test
    void disablingToolsRemovesDefinitionsRatherThanLettingTheGatewayChooseAFunction() {
        for (boolean chat : List.of(false, true)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("max_tokens", 4096);
            body.put("tools", List.of(Map.of("type", "function")));
            body.put("tool_choice", chat ? "none" : Map.of("type", "none"));
            if (chat) {
                GlmParameters.applyChat(body, "glm-5.4", "off", true, true);
            } else {
                GlmParameters.applyMessages(body, "glm-5.4", "off", true);
            }
            assertEquals(4096, body.get("max_tokens"));
            assertFalse(
                body.containsKey("tools") || body.containsKey("tool_choice") || body.containsKey("tool_stream"));
            assertTrue(body.containsKey("thinking"));
        }
    }

    @Test
    void unknownAndLookalikeModelsDoNotInheritGlmOptions() {
        for (String model : List.of("", "unknown", "chatglm-5.4", "glm-4-flash", "glm-5.10", "glm-5.30",
            "glm-5.4/other")) {
            assertEquals("", GlmParameters.effectiveEffort(model, "high"));
            assertFalse(GlmParameters.preserved(model));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tools", List.of(Map.of("type", "function")));
            GlmParameters.applyChat(body, model, "high", true, false);
            GlmParameters.applyMessages(body, model, "high", false);
            assertEquals(Set.of("tools"), body.keySet(), model);
        }
    }

    @Test
    void codingMessagesUsesEnabledThinkingAndNativeEffortWithoutChatParameters() throws Exception {
        try (var server = SseFixtureServer.start(); var http = HttpClient.newHttpClient()) {
            String model = "glm-5.3-flash";
            var profile = ModelProfile.resolve(URI.create("https://open.bigmodel.cn/api/anthropic"), model, "auto",
                "auto", "", null, null, null, null);
            var client = new AnthropicMessagesModelClient(http, MAPPER, URI.create(server.url("/api/anthropic")),
                "fixture", model, Duration.ofSeconds(5), profile, Set.of());
            server.enqueueJson(200, """
                {"stop_reason":"end_turn","content":[{"type":"text","text":"ok"}]}
                """);
            ModelRequestScope.withReasoningEffort("off", () -> client.chat(PROMPT, TOOLS));
            assertEquals("/api/anthropic/v1/messages", server.lastRequest().path());
            var request = MAPPER.readTree(server.lastRequest().body());
            assertEquals("enabled", request.at("/thinking/type").asString());
            assertEquals("low", request.at("/output_config/effort").asString());
            assertFalse(request.has("reasoning_effort") || request.has("tool_stream"));
            assertFalse(request.path("thinking").has("budget_tokens"));
        }
    }
}
