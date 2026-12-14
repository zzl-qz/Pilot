package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.WindowsJdkLoopbackSensitive;
import com.pilot.core.loop.ContextCompactor;
import com.pilot.core.message.Message;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.test.SseFixtureServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 一段真实的消息与工具结果链跨端点续跑。只在回环服务上回放模型回复。 */
@WindowsJdkLoopbackSensitive
class ProviderSwitchReplayTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String GOAL = "核对构建记录，保留失败编号 T-704。";
    private static final String CORRECTION = "更正，只汇报 lint 失败，禁止提交。";
    private static final String CHAT_CALL = """
        {"choices":[{"finish_reason":"tool_calls","message":{"content":"","reasoning_content":"private-%1$s",
        "tool_calls":[{"id":"%1$s","type":"function","function":{"name":"read_file",
        "arguments":"{\\"path\\":\\"%1$s.txt\\"}"}}]}}]}
        """;
    private static final String RESPONSES_CALL =
        """
            {"status":"completed","output":[{"type":"reasoning","id":"rs_1","encrypted_content":"cipher-gpt",
            "summary":[{"type":"summary_text","text":"private-gpt"}]},
            {"type":"function_call","id":"fc_1","call_id":"gpt","name":"read_file","arguments":"{\\"path\\":\\"gpt.txt\\"}"}]}
            """;
    private static final String MESSAGES_CALL = """
        {"stop_reason":"tool_use","content":[
        {"type":"thinking","thinking":"private-messages","signature":"signature-glm"},
        {"type":"tool_use","name":"read_file","id":"messages","input":{"path":"messages.txt"}}]}
        """;
    private static final String CHAT_OK = """
        {"choices":[{"finish_reason":"stop","message":{"content":"完成"}}]}
        """;
    private static final String RESPONSES_OK = """
        {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"已检查记录。"}]}]}
        """;
    private static final String MESSAGES_OK = """
        {"stop_reason":"end_turn","content":[{"type":"text","text":"完成"}]}
        """;

    @TempDir
    Path workspace;
    private final List<Message> history = new ArrayList<>(List.of(Message.system("检查构建"), Message.user(GOAL)));
    private ReadFileTool reader;
    private List<ToolDefinition> tools;

    @Test
    void switchesProtocolsAndCredentialsThenResumesAfterPersistenceAndCompaction() throws Exception {
        reader = new ReadFileTool(new PathValidator(workspace));
        tools = List.of(new ToolDefinition(reader.name(), reader.description(), reader.parameters()));
        try (var server = SseFixtureServer.start(); var http = HttpClient.newHttpClient()) {
            var chat = URI.create(server.url("/v1/chat/completions"));
            var responses = URI.create(server.url("/v1/responses"));
            var flash = ModelProfile.resolve(chat, "deepseek-flash", "deepseek", "auto", "", null, null, null, null);
            var glm = ModelProfile.resolve(chat, "glm-5.4", "glm", "auto", "", null, null, null, null);
            var ds =
                new OpenAiCompatibleModelClient(http, JSON, chat, "ds-key", flash.model(), TIMEOUT).withProfile(flash);
            var relay = new OpenAiResponsesModelClient(http, JSON, responses, "relay-key", "gpt-5.4", TIMEOUT,
                ModelProfile.generic(), Set.of());
            var glmChat =
                new OpenAiCompatibleModelClient(http, JSON, chat, "glm-key", glm.model(), TIMEOUT).withProfile(glm);
            var glmMessages = new AnthropicMessagesModelClient(http, JSON, URI.create(server.url("/v1/messages")),
                "glm-key", glm.model(), TIMEOUT, glm, Set.of());

            read(server, ds, "ds", CHAT_CALL.formatted("ds"));
            history.add(Message.user(CORRECTION));
            var firstRelay = read(server, relay, "gpt", RESPONSES_CALL);
            assertEquals(List.of("ds", "ds"), firstRelay.path("input").findValuesAsString("call_id"));
            assertTrue(firstRelay.toString().contains("evidence-ds"));
            var resumed = probe(server, relay, RESPONSES_OK, "cipher-gpt", "private-gpt");
            assertEquals(List.of("ds", "ds", "gpt", "gpt"), resumed.path("input").findValuesAsString("call_id"));
            var rotated = new OpenAiResponsesModelClient(http, JSON, responses, "rotated", "gpt-5.4", TIMEOUT,
                ModelProfile.generic(), Set.of());
            var changed = probe(server, rotated, RESPONSES_OK);
            assertFalse(changed.toString().contains("fc_1"));
            assertEquals(List.of("ds", "ds", "gpt", "gpt"), changed.path("input").findValuesAsString("call_id"));

            assertChatPairs(read(server, glmChat, "glm", CHAT_CALL.formatted("glm")), "ds", "gpt");
            probe(server, glmChat, CHAT_OK, "private-glm");
            var switched = read(server, glmMessages, "messages", MESSAGES_CALL);
            var order = List.of("ds", "gpt", "glm");
            assertEquals(order, switched.path("messages").findValuesAsString("id"));
            assertEquals(order, switched.path("messages").findValuesAsString("tool_use_id"));
            probe(server, glmMessages, MESSAGES_OK, "private-messages", "signature-glm");

            var rotatedDs =
                new OpenAiCompatibleModelClient(http, JSON, chat, "rotated", flash.model(), TIMEOUT).withProfile(flash);
            assertChatPairs(probe(server, rotatedDs, CHAT_OK), "ds", "gpt", "glm", "messages");
            // 回到 deepseek 时，当前用户轮之前的旧助手轮次没有可回放的推理，按新策略直接丢弃（含旧的 private-ds）
            var returned = read(server, ds, "final", CHAT_CALL.formatted("final"));
            assertChatPairs(returned, "ds", "gpt", "glm", "messages");
            compactAndResume(server, relay, ds, glmMessages);
        }
    }

    private void compactAndResume(SseFixtureServer server, ModelClient relay, ModelClient ds, ModelClient glmMessages) {
        server.enqueueJson(200, RESPONSES_OK);
        var outcome = new ContextCompactor(relay, 2).withTools(() -> tools).compact(history, 7_000);
        assertTrue(outcome.compacted());
        assertTrue(outcome.charactersAfter() < 7_000);
        assertPrivateData(server.lastRequest().body());
        restore();
        assertTrue(history.get(1).content().contains(GOAL));
        assertTrue(history.get(1).content().contains(CORRECTION));
        assertFalse(JSON.writeValueAsString(history).contains("cipher-gpt"));
        // 压缩后的历史里是别的来源的推理：本次请求降级关闭思考并保留工具链，不把别家推理原文发出去
        var after = probe(server, ds, CHAT_OK);
        assertEquals("disabled", after.path("thinking").path("type").asString(), "跨来源历史没有 reasoning 时应降级关闭思考");
        assertChatPairs(after, "glm", "messages", "final");
        var messages = probe(server, glmMessages, MESSAGES_OK, "private-messages", "signature-glm");
        assertEquals(List.of("glm", "messages", "final"), messages.path("messages").findValuesAsString("tool_use_id"));
    }

    private JsonNode read(SseFixtureServer server, ModelClient client, String id, String reply, String... allowed)
        throws Exception {
        String data = "evidence-" + id + "\n";
        if (id.equals("ds") || id.equals("gpt")) {
            data += "build log content\n".repeat(500);
        }
        Files.writeString(workspace.resolve(id + ".txt"), data);
        server.enqueueJson(200, reply);
        ModelResponse response = client.chat(history, tools);
        String body = server.lastRequest().body();
        assertPrivateData(body, allowed);
        assertEquals(1, response.toolCalls().size());
        var call = response.toolCalls().getFirst();
        assertEquals(reader.name(), call.name());
        assertEquals(id, call.callId());
        assertEquals("private-" + id, ReasoningEnvelope.displayText(response.reasoningContent()));
        String result = reader.execute(call.args());
        assertTrue(result.contains("evidence-" + id));
        history.add(Message.assistant(response.content(), response.toolCalls(), response.reasoningContent()));
        history.add(Message.tool(call.callId(), result));
        restore();
        return JSON.readTree(body);
    }

    private void restore() {
        String stored = JSON.writeValueAsString(history);
        assertFalse(stored.contains("ds-key") || stored.contains("glm-key") || stored.contains("relay-key"));
        history.clear();
        history.addAll(List.of(JSON.readValue(stored, Message[].class)));
        RequestBudget.validateProtocol(history);
    }

    /** 从同一个存档探测旁路凭证和同源续轮，探测回复不改变原对话。 */
    private JsonNode probe(SseFixtureServer server, ModelClient client, String reply, String... allowed) {
        server.enqueueJson(200, reply);
        client.chat(history, tools);
        String body = server.lastRequest().body();
        assertPrivateData(body, allowed);
        assertTrue(body.contains(GOAL));
        assertTrue(body.contains(CORRECTION));
        return JSON.readTree(body);
    }

    private static void assertPrivateData(String body, String... allowed) {
        var expected = Set.of(allowed);
        for (String marker : List.of("private-ds", "private-gpt", "cipher-gpt", "private-glm", "private-messages",
            "signature-glm", "private-final")) {
            assertEquals(expected.contains(marker), body.contains(marker), marker);
        }
        assertFalse(body.contains("[pilot:source]"));
    }

    private static void assertChatPairs(JsonNode body, String... ids) {
        JsonNode messages = body.path("messages");
        assertEquals(List.of(ids), messages.findValuesAsString("tool_call_id"));
        int next = 0;
        for (int i = 0; i < messages.size(); i++) {
            JsonNode item = messages.get(i);
            if (item.has("tool_calls")) {
                String id = ids[next++];
                assertEquals(id, item.at("/tool_calls/0/id").asString());
                assertEquals(id, messages.get(i + 1).path("tool_call_id").asString());
                assertTrue(messages.get(i + 1).path("content").asString().contains("evidence-" + id));
            }
        }
        assertEquals(ids.length, next);
    }
}
