package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.WindowsJdkLoopbackSensitive;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestScope;

import tools.jackson.databind.json.JsonMapper;

class ModelCapacityTest {
    @Test
    void officialModelsUseTheirOwnWindowButKeepTheLocalOutputReserve() {
        for (String model : List.of("deepseek-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp",
            "deepseek-v4-pro")) {
            var capacity = ModelCapacity.forEndpoint("https://api.deepseek.com/v1/chat/completions", model, null, null);
            assertEquals(1_048_576, capacity.contextTokens(), model);
            assertEquals(ModelCapacity.configured().outputTokens(), capacity.outputTokens(), model);
            assertEquals(1_048_576 - capacity.outputTokens() - capacity.marginTokens(), capacity.inputBudget(), model);
        }
        for (String endpoint : List.of("https://api.z.ai/api/paas/v4", "https://open.bigmodel.cn/api/anthropic",
            "https://api.z.ai/api/coding/paas/v4/chat/completions")) {
            assertEquals(200_000, ModelCapacity.forEndpoint(endpoint, "glm-4.7", null, null).contextTokens());
            assertEquals(1_000_000, ModelCapacity.forEndpoint(endpoint, "glm-5.3", null, null).contextTokens());
            assertEquals(1_000_000, ModelCapacity.forEndpoint(endpoint, "glm-5.4", null, null).contextTokens());
        }
    }

    @Test
    void unverifiedNamesHostsAndPathsDoNotGrantTheOfficialWindow() {
        ModelCapacity defaults = ModelCapacity.of(null, null);
        for (String endpoint : List.of("https://api.deepseek.com.invalid/v1", "https://api.deepseek.com@relay.invalid",
            "https://relay.invalid/v1", "https://api.deepseek.com/custom", "https://api.deepseek.com:9443",
            "http://api.deepseek.com", "https://api.z.ai/api/paas/v4", "invalid address", "")) {
            assertEquals(defaults, ModelCapacity.forEndpoint(endpoint, "deepseek-flash", null, null), endpoint);
        }
        assertEquals(defaults,
            ModelCapacity.forEndpoint("https://api.deepseek.com", "deepseek-flash-beta", null, null));
        assertEquals(defaults, ModelCapacity.forEndpoint("https://api.z.ai/api/paas/v4", "glm-5.40", null, null));
        assertEquals(defaults,
            ModelCapacity.forEndpoint("https://api.z.ai.invalid/api/paas/v4", "glm-5.4", null, null));
    }

    @Test
    void smallerWindowsAndExplicitLimitsStillApplyAndCannotExceedTheEndpoint() {
        String endpoint = "https://api.deepseek.com/anthropic/v1/messages";
        var small = ModelCapacity.forEndpoint(endpoint, "deepseek-flash", 32_000L, 4_000);
        assertEquals(32_000, small.contextTokens());
        assertEquals(4_000, small.outputTokens());
        assertEquals(20_000, small.inputBudget());
        var large = ModelCapacity.forEndpoint(endpoint, "deepseek-flash", 4_000_000L, 900_000);
        assertEquals(1_048_576, large.contextTokens());
        assertEquals(393_216, large.outputTokens());
        var glm = ModelCapacity.forEndpoint("https://api.z.ai/api/v1/responses", "glm-5.4", null, 900_000);
        assertEquals(128_000, glm.outputTokens());
        assertEquals(2_000_000,
            ModelCapacity.forEndpoint("https://relay.invalid", "glm-5.4", 2_000_000L, 2000).contextTokens());
    }

    @Test
    void processWindowAndInputLimitOverridePublishedDefaults() {
        String beforeContext = System.getProperty("pilot.model.context-tokens");
        String beforeInput = System.getProperty("pilot.model.input-tokens");
        try {
            System.setProperty("pilot.model.context-tokens", "64000");
            System.setProperty("pilot.model.input-tokens", "28000");
            var capacity = ModelCapacity.forEndpoint("https://api.deepseek.com", "deepseek-flash", null, null);
            assertEquals(64_000, capacity.contextTokens());
            assertEquals(28_000, capacity.inputBudget());
        } finally {
            if (beforeContext == null) {
                System.clearProperty("pilot.model.context-tokens");
            } else {
                System.setProperty("pilot.model.context-tokens", beforeContext);
            }
            if (beforeInput == null) {
                System.clearProperty("pilot.model.input-tokens");
            } else {
                System.setProperty("pilot.model.input-tokens", beforeInput);
            }
        }
    }

    @Test
    void reservesOutputAndMarginAndCountsImagesAndSchemas() {
        var capacity = new ModelCapacity(20000, 18000, 4000, 2000, 8192);
        assertEquals(14000, capacity.inputBudget());
        var images = List.of(new Attachment("a.png", "image/png", "/unused/a.png"),
            new Attachment("b.png", "image/png", "/unused/b.png"));
        assertFalse(RequestBudget.assess(List.of(Message.user("inspect", images)), List.of(), capacity).fits());
        assertFalse(RequestBudget.assess(List.of(Message.user("hi")),
            List.of(new ToolDefinition("large", "中文".repeat(8000), Map.of())), capacity).fits());
        assertThrows(IllegalArgumentException.class, () -> new ModelCapacity(100, 100, 80, 20, 1));
    }

    @Test
    void validatesCompleteToolBatchesAndRejectsOrphansBeforeSending() {
        var a = new ToolCall("a", "read", Map.of());
        var b = new ToolCall("b", "read", Map.of());
        RequestBudget.validateProtocol(
            List.of(Message.assistant("", List.of(a, b)), Message.tool("b", "B"), Message.tool("a", "A")));
        assertThrows(IllegalArgumentException.class,
            () -> RequestBudget.validateProtocol(List.of(Message.tool("a", "A"))));
        assertThrows(IllegalArgumentException.class, () -> RequestBudget
            .validateProtocol(List.of(Message.assistant("", List.of(a, b)), Message.tool("a", "A"))));
        assertThrows(IllegalArgumentException.class,
            () -> RequestBudget.validateProtocol(List.of(Message.assistant("", List.of(a, a)))));
        var broken = new ArrayList<Message>();
        broken.add(Message.assistant("", List.of(a, b)));
        broken.add(Message.tool("a", "A"));
        broken.add(Message.user("继续"));
        RequestBudget.closeDanglingToolCalls(broken);
        RequestBudget.validateProtocol(broken);
        assertEquals("tool", broken.get(2).role());
        assertEquals("b", broken.get(2).toolCallId());
    }

    /** 兼容网关把输出上限误解成「要写满」时，能整条参数关掉并对照验证。 */
    @Test
    @WindowsJdkLoopbackSensitive
    void canDisableChatOutputLimitForUncooperativeGateways() {
        String previous = System.getProperty("pilot.model.chat-send-output-limit");
        System.setProperty("pilot.model.chat-send-output-limit", "false");
        try {
            var raw = new OpenAiCompatibleModelClient(HttpClient.newHttpClient(), new JsonMapper(),
                URI.create("https://api.openai.com"), "unused", "alias");
            Map<String, Object> body = raw.requestBody(List.of(Message.user("hi")), List.of(), false);
            assertFalse(body.containsKey("max_completion_tokens"));
            assertFalse(body.containsKey("max_tokens"));
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.model.chat-send-output-limit");
            } else {
                System.setProperty("pilot.model.chat-send-output-limit", previous);
            }
        }
    }

    @Test
    @WindowsJdkLoopbackSensitive
    void chatWireSetsOutputLimitAndRejectsOversizeInEveryPurpose() {
        var raw = new OpenAiCompatibleModelClient(HttpClient.newHttpClient(), new JsonMapper(),
            URI.create("https://api.openai.com"), "unused", "alias");
        assertEquals(ModelCapacity.configured().outputTokens(),
            raw.requestBody(List.of(Message.user("hi")), List.of(), false).get("max_completion_tokens"));
        var tooLarge = List.of(Message.user("中".repeat(150000)));
        for (String purpose : List.of("main", "compaction", "review", "finalization", "subagent")) {
            var failure = assertThrows(IllegalArgumentException.class, () -> ModelRequestScope.within(purpose,
                "session", false, () -> raw.requestBody(tooLarge, List.of(), false)));
            assertTrue(failure.getMessage().contains("CONTEXT_TOO_LARGE"));
        }
    }
}
