package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ConversationProtocolSanitizer.ProviderKind;
import com.pilot.core.tool.ToolResults;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 跨模型切换时 tool_call_id 归一化、中断调用修复、孤儿结果清理与 Gemini 签名重映射契约测试。 */
class ConversationProtocolSanitizerTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void preservesValidIdsByteForByteAcrossNormalSingleProviderTurns() {
        List<Message> valid = List.of(Message.system("sys"), Message.user("read"),
            Message.assistant("", List.of(new ToolCall("call_abc_123-XYZ", "read_file", Map.of("path", "a.txt")))),
            Message.tool("call_abc_123-XYZ", "content"));

        for (ProviderKind kind : ProviderKind.values()) {
            List<Message> out = ConversationProtocolSanitizer.sanitize(valid, kind);
            assertSame(valid, out, "合法 ID 必须原样保留以维护 KV 缓存：" + kind);
        }
    }

    @Test
    void normalizesPipeCompoundAndOverlongIdsAcrossProviderSwitches() {
        String longId = "call_" + "a".repeat(65);
        String compoundId = "call_resp_42|fc_item_99";
        String dottedId = "mcp.server:read/v1";
        String spacedId = "bad id\t1";

        List<Message> transcript = List.of(Message.user("go"),
            Message.assistant("",
                List.of(new ToolCall(longId, "read_file", Map.of()), new ToolCall(compoundId, "list_dir", Map.of()),
                    new ToolCall(dottedId, "search_text", Map.of()), new ToolCall(spacedId, "glob_files", Map.of()))),
            Message.tool(longId, "r1"), Message.tool(compoundId, "r2"), Message.tool(dottedId, "r3"),
            Message.tool(spacedId, "r4"));

        List<Message> anthropic = ConversationProtocolSanitizer.sanitize(transcript, ProviderKind.ANTHROPIC);
        assertEquals(6, anthropic.size());
        List<ToolCall> antCalls = anthropic.get(1).toolCalls();
        assertEquals("call_resp_42", antCalls.get(1).callId());
        assertEquals("mcp_server_read_v1", antCalls.get(2).callId());
        assertEquals("bad_id_1", antCalls.get(3).callId());
        for (int i = 0; i < antCalls.size(); i++) {
            String id = antCalls.get(i).callId();
            assertTrue(id.matches("^[a-zA-Z0-9_-]{1,64}$"), "Anthropic ID 不合法: " + id);
            assertEquals(id, anthropic.get(2 + i).toolCallId());
        }
        assertEquals(anthropic, ConversationProtocolSanitizer.sanitize(transcript, ProviderKind.ANTHROPIC),
            "相同输入必须产生确定性一致结果");

        List<Message> openAiChat = ConversationProtocolSanitizer.sanitize(transcript, ProviderKind.OPENAI_CHAT);
        List<ToolCall> chatCalls = openAiChat.get(1).toolCalls();
        assertEquals("call_resp_42", chatCalls.get(1).callId());
        assertEquals(dottedId, chatCalls.get(2).callId(), "OpenAI Chat 允许点号/冒号且 <= 40 字符应原样保留");
        assertTrue(chatCalls.get(0).callId().length() <= 40);
        assertTrue(chatCalls.get(3).callId().length() <= 40);
        assertFalse(chatCalls.get(3).callId().contains(" "));
        assertFalse(chatCalls.get(3).callId().contains("\t"));
        for (int i = 0; i < chatCalls.size(); i++) {
            assertEquals(chatCalls.get(i).callId(), openAiChat.get(2 + i).toolCallId());
        }
    }

    @Test
    void preservesAnthropicFiftyCharValidIdWhileCappingOnOpenAiChatAndDisambiguatingCollisions() {
        String fiftyCharValid = "toolu_" + "x".repeat(44);
        String pipeOne = "call_shared|fc_1";
        String pipeTwo = "call_shared|fc_2";
        String dotId = "call.1";
        String colonId = "call:1";

        List<Message> history = List.of(
            Message.assistant("",
                List.of(new ToolCall(fiftyCharValid, "t1", Map.of()), new ToolCall(pipeOne, "t2", Map.of()),
                    new ToolCall(pipeTwo, "t3", Map.of()), new ToolCall(dotId, "t4", Map.of()),
                    new ToolCall(colonId, "t5", Map.of()))),
            Message.tool(fiftyCharValid, "1"), Message.tool(pipeOne, "2"), Message.tool(pipeTwo, "3"),
            Message.tool(dotId, "4"), Message.tool(colonId, "5"));

        List<Message> anth = ConversationProtocolSanitizer.sanitize(history, ProviderKind.ANTHROPIC);
        assertEquals(fiftyCharValid, anth.get(0).toolCalls().get(0).callId());
        assertEquals("call_shared", anth.get(0).toolCalls().get(1).callId());
        assertNotEquals("call_shared", anth.get(0).toolCalls().get(2).callId());
        assertEquals("call_1", anth.get(0).toolCalls().get(3).callId());
        assertNotEquals("call_1", anth.get(0).toolCalls().get(4).callId());
        for (int i = 0; i < 5; i++) {
            assertEquals(anth.get(0).toolCalls().get(i).callId(), anth.get(1 + i).toolCallId());
        }

        List<Message> chat = ConversationProtocolSanitizer.sanitize(history, ProviderKind.OPENAI_CHAT);
        assertEquals(40, chat.get(0).toolCalls().get(0).callId().length());
        assertEquals("call_shared", chat.get(0).toolCalls().get(1).callId());
        assertNotEquals("call_shared", chat.get(0).toolCalls().get(2).callId());
        assertTrue(chat.get(0).toolCalls().get(2).callId().length() <= 40);
    }

    @Test
    void remapsGeminiThoughtSignatureKeysWhenToolCallIdsAreNormalized() {
        String rawId = "call_gemini_long_" + "z".repeat(40) + "|fc_77";
        String storedReasoning = ReasoningEnvelope.encodeGeminiThought(MAPPER, "推理过程", Map.of(rawId, "sig-opaque-77"));
        List<Message> history = List.of(Message.user("分析"),
            Message.assistant("", List.of(new ToolCall(rawId, "read_file", Map.of("path", "A.java"))), storedReasoning),
            Message.tool(rawId, "class A {}"));

        List<Message> sanitized = ConversationProtocolSanitizer.sanitize(history, ProviderKind.GEMINI);
        String newId = sanitized.get(1).toolCalls().getFirst().callId();
        assertTrue(newId.length() <= 40);
        assertFalse(newId.contains("|"));
        assertEquals(newId, sanitized.get(2).toolCallId());

        Map<String, String> remappedSigs =
            ReasoningEnvelope.decodeGeminiSignatures(MAPPER, sanitized.get(1).reasoningContent());
        assertEquals(Map.of(newId, "sig-opaque-77"), remappedSigs);
        assertEquals("推理过程", ReasoningEnvelope.displayText(sanitized.get(1).reasoningContent()));
    }

    @Test
    void repairsAbortedPartialAndMissingToolCallsAndDropsStrayOrphans() {
        List<Message> broken = List.of(Message.user("u1"), Message.tool("stray_leading", "orphan-0"),
            Message.assistant("先跑两个",
                List.of(new ToolCall("c1", "read_file", Map.of()), new ToolCall("c2", "list_dir", Map.of()))),
            Message.tool("c1", "ok-1"), Message.tool("c1", "dup-1"), Message.tool("stray_wrong_id", "orphan-1"),
            Message.user("用户取消并改问"), Message.tool("c2", "late-after-cancel"),
            Message.assistant("", List.of(new ToolCall("c3", "read_file", Map.of()))));

        List<Message> repaired = ConversationProtocolSanitizer.sanitize(broken, ProviderKind.ANTHROPIC);
        assertEquals(7, repaired.size());
        assertEquals("user", repaired.get(0).role());
        assertEquals("assistant", repaired.get(1).role());
        assertEquals("tool", repaired.get(2).role());
        assertEquals("c1", repaired.get(2).toolCallId());
        assertEquals("ok-1", repaired.get(2).content());

        assertEquals("tool", repaired.get(3).role());
        assertEquals("c2", repaired.get(3).toolCallId());
        assertTrue(repaired.get(3).content().contains("[工具执行被中断，未产生结果]"));
        assertTrue(ToolResults.isError(repaired.get(3).content()));

        assertEquals("user", repaired.get(4).role());
        assertEquals("用户取消并改问", repaired.get(4).content());

        assertEquals("assistant", repaired.get(5).role());
        assertEquals("tool", repaired.get(6).role());
        assertEquals("c3", repaired.get(6).toolCallId());
        assertTrue(repaired.get(6).content().contains("[工具执行被中断，未产生结果]"));
        assertTrue(ToolResults.isError(repaired.get(6).content()));
    }

    @Test
    void modelClientsSanitizeCrossProviderIdsInSerializedRequests() {
        String compound = "call_resp_88|fc_88";
        String overlong = "toolu_" + "k".repeat(45);
        List<Message> crossProvider = List.of(Message.user("go"),
            Message.assistant("",
                List.of(new ToolCall(compound, "read_file", Map.of()), new ToolCall(overlong, "list_dir", Map.of()))),
            Message.tool(compound, "res1"), Message.tool(overlong, "ERROR: failed"));

        List<ToolDefinition> tools = List.of(new ToolDefinition("read_file", "Read", Map.of("type", "object")),
            new ToolDefinition("list_dir", "List", Map.of("type", "object")));

        AnthropicMessagesModelClient anthropicClient = new AnthropicMessagesModelClient(HttpClient.newHttpClient(),
            MAPPER, URI.create("https://api.anthropic.com/v1/messages"), "k", "claude-sonnet-4-6",
            Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
        JsonNode antReq = MAPPER.valueToTree(anthropicClient.requestBody(crossProvider, tools, false));
        String antId0 = antReq.path("messages").get(1).path("content").get(0).path("id").asString();
        String antId1 = antReq.path("messages").get(1).path("content").get(1).path("id").asString();
        assertEquals("call_resp_88", antId0);
        assertEquals(overlong, antId1);
        assertEquals(antId0, antReq.path("messages").get(2).path("content").get(0).path("tool_use_id").asString());
        assertEquals(antId1, antReq.path("messages").get(2).path("content").get(1).path("tool_use_id").asString());
        assertTrue(antReq.path("messages").get(2).path("content").get(1).path("is_error").asBoolean());

        OpenAiCompatibleModelClient gatewayClient = new OpenAiCompatibleModelClient(HttpClient.newHttpClient(), MAPPER,
            URI.create("https://openrouter.ai/api/v1/chat/completions"), "k", "openai/gpt-4o");
        JsonNode chatReq = MAPPER.valueToTree(gatewayClient.requestBody(crossProvider, tools, false));
        String chatId0 = chatReq.path("messages").get(1).path("tool_calls").get(0).path("id").asString();
        String chatId1 = chatReq.path("messages").get(1).path("tool_calls").get(1).path("id").asString();
        assertEquals("call_resp_88", chatId0);
        assertTrue(chatId1.length() <= 40);
        assertEquals(chatId0, chatReq.path("messages").get(2).path("tool_call_id").asString());
        assertEquals(chatId1, chatReq.path("messages").get(3).path("tool_call_id").asString());

        OpenAiCompatibleModelClient officialChatClient = new OpenAiCompatibleModelClient(HttpClient.newHttpClient(),
            MAPPER, URI.create("https://api.openai.com/v1/chat/completions"), "k", "gpt-4o");
        JsonNode officialReq = MAPPER.valueToTree(officialChatClient.requestBody(crossProvider, tools, false));
        assertEquals(chatId0, officialReq.path("messages").get(1).path("tool_calls").get(0).path("id").asString());
        assertEquals(chatId1, officialReq.path("messages").get(1).path("tool_calls").get(1).path("id").asString());

        OpenAiResponsesModelClient responsesClient = new OpenAiResponsesModelClient(HttpClient.newHttpClient(), MAPPER,
            URI.create("https://api.openai.com/v1/responses"), "k", "gpt-5.1", Duration.ofSeconds(5),
            ModelProfile.generic());
        JsonNode respReq = MAPPER.valueToTree(responsesClient.requestBody(crossProvider, tools, false));
        String respId0 = respReq.path("input").get(1).path("call_id").asString();
        String respId1 = respReq.path("input").get(2).path("call_id").asString();
        assertEquals("call_resp_88", respId0);
        assertTrue(respId1.length() <= 40);
        assertEquals(respId0, respReq.path("input").get(3).path("call_id").asString());
        assertEquals(respId1, respReq.path("input").get(4).path("call_id").asString());
    }
}
