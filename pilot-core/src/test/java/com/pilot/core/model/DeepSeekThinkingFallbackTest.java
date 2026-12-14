package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;

import tools.jackson.databind.json.JsonMapper;

/** 切换模型后历史里没有 reasoning_content 时，DeepSeek 请求应降级关闭思考而不是 400。 */
class DeepSeekThinkingFallbackTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void disablesThinkingWhenOldAssistantMessagesHaveNoReasoning() {
        Map<String,
            Object> body = deepSeek().requestBody(
                List.of(Message.system("sys"), Message.user("go"), Message.assistant("done", List.of(), "")), List.of(),
                false);

        assertNotNull(body.get("thinking"));
        assertEquals("disabled", ((Map<?, ?>)body.get("thinking")).get("type"));
        assertFalse(body.containsKey("reasoning_effort"));
        assertFalse(JSON.writeValueAsString(body.get("messages")).contains("reasoning_content"));
    }

    @Test
    void keepsThinkingWhenAssistantMessagesCarryReasoning() {
        Map<String,
            Object> body = deepSeek().requestBody(
                List.of(Message.system("sys"), Message.user("go"), Message.assistant("done", List.of(), "reasoned")),
                List.of(), false);

        assertEquals("enabled", ((Map<?, ?>)body.get("thinking")).get("type"));
        assertTrue(JSON.writeValueAsString(body.get("messages")).contains("reasoning_content"));
    }

    @Test
    void dropsUnreplayableOldAssistantTurnsBeforeTheLatestUser() {
        Map<String, Object> body = deepSeek().requestBody(List.of(Message.system("sys"), Message.user("old"),
            Message.assistant("old answer", List.of(), ""), Message.user("new")), List.of(), false);

        assertEquals("enabled", ((Map<?, ?>)body.get("thinking")).get("type"));
        String messages = JSON.writeValueAsString(body.get("messages"));
        assertFalse(messages.contains("old answer"), messages);
        assertTrue(messages.contains("new"), messages);
    }

    private static OpenAiCompatibleModelClient deepSeek() {
        URI endpoint = URI.create("https://api.deepseek.com/v1/chat/completions");
        ModelProfile profile =
            ModelProfile.resolve(endpoint, "deepseek-flash", "deepseek", "auto", "", null, null, null, null);
        return new OpenAiCompatibleModelClient(HttpClient.newHttpClient(), JSON, endpoint, "test-key", "deepseek-flash",
            Duration.ofSeconds(5)).withProfile(profile);
    }
}
