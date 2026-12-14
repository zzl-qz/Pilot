package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;

import tools.jackson.databind.json.JsonMapper;

class ReasoningEnvelopeTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final URI ENDPOINT = URI.create("https://relay.invalid/v1/messages?tenant=private");
    private static final String SOURCE = ReasoningEnvelope.source(ENDPOINT, "messages", "anthropic", "model", "key");

    @Test
    void sourceBindingHidesRoutingAndCredentialsAndOldSummariesRemainReadable() {
        String legacy = ReasoningEnvelope.encodeOpenAiReasoningItems(JSON, List
            .of(Map.of("type", "reasoning", "summary", List.of(Map.of("text", "摘要")), "encrypted_content", "secret")));
        String stored = ReasoningEnvelope.bind(legacy, SOURCE);
        assertEquals("摘要", ReasoningEnvelope.displayText(legacy));
        assertEquals("摘要", ReasoningEnvelope.displayText(stored));
        assertFalse(stored.contains("private"));
        assertFalse(stored.contains("key"));
        assertTrue(ReasoningEnvelope.bound(stored));
        assertEquals(legacy, ReasoningEnvelope.forSource(stored, SOURCE));
        assertEquals("", ReasoningEnvelope.forSource(legacy, SOURCE));
        assertEquals("", ReasoningEnvelope.forSource(stored,
            ReasoningEnvelope.source(ENDPOINT, "responses", "anthropic", "model", "key")));
        assertEquals("", ReasoningEnvelope.forSource(stored,
            ReasoningEnvelope.source(ENDPOINT, "messages", "other", "model", "key")));
        assertEquals("", ReasoningEnvelope.displayText(stored.substring(0, 25)));
        assertEquals("", ReasoningEnvelope.displayText(stored.substring(0, stored.length() - 1)));
    }

    @Test
    void replaysSignedAndRedactedBlocksInOrderWithoutRestoringTrimmedData() {
        List<ToolCall> calls = List.of(new ToolCall("c", "read_file", Map.of("path", "A")));
        String stored = ReasoningEnvelope.encodeAnthropicOutput(JSON,
            List.of(Map.of("type", "thinking", "thinking", "分析", "signature", "sig"),
                Map.of("type", "text", "text", "开头"), Map.of("type", "tool_use", "id", "c"),
                Map.of("type", "redacted_thinking", "data", "sealed"), Map.of("type", "text", "text", "尾部")),
            "开头尾部", calls, SOURCE);
        assertEquals("分析", ReasoningEnvelope.displayText(stored));
        Message msg = Message.assistant("开头尾部", calls, stored);
        var blocks = ReasoningEnvelope.decodeAnthropicOutput(JSON, msg, SOURCE, false);
        assertEquals(List.of("thinking", "text", "tool_use", "redacted_thinking", "text"),
            blocks.stream().map(b -> b.get("type")).toList());
        assertEquals("开头", blocks.get(1).get("text"));
        assertEquals("sig", blocks.getFirst().get("signature"));
        assertEquals("sealed", blocks.get(3).get("data"));
        assertEquals(Map.of("path", "A"), blocks.get(2).get("input"));
        assertTrue(ReasoningEnvelope.decodeAnthropicOutput(JSON, Message.assistant("开头", calls, stored), SOURCE, false)
            .isEmpty());
        assertTrue(ReasoningEnvelope
            .decodeAnthropicOutput(JSON, Message.assistant("开头尾部", List.of(), stored), SOURCE, false).isEmpty());
        assertTrue(ReasoningEnvelope.decodeAnthropicOutput(JSON, msg, "foreign", true).isEmpty());
    }

    @Test
    void unsignedThinkingRequiresExplicitPermissionAndLegacyDecoderStaysSignedOnly() {
        var unsigned = Map.<String, Object>of("type", "thinking", "thinking", "思考");
        String stored = ReasoningEnvelope.encodeAnthropicOutput(JSON,
            List.of(unsigned, Map.of("type", "text", "text", "结束")), "结束", List.of(), SOURCE);
        Message msg = Message.assistant("结束", List.of(), stored);
        assertEquals("思考", ReasoningEnvelope.displayText(stored));
        assertEquals(unsigned, ReasoningEnvelope.decodeAnthropicOutput(JSON, msg, SOURCE, true).getFirst());
        assertFalse(ReasoningEnvelope.decodeAnthropicOutput(JSON, msg, SOURCE, false).toString().contains("思考"));
        assertTrue(ReasoningEnvelope
            .decodeAnthropicBlocks(JSON, ReasoningEnvelope.encodeAnthropicBlocks(JSON, List.of(unsigned))).isEmpty());
    }

    @Test
    void emptyAttributionPreservesSameSourceWithoutLeakingDisplayText() {
        String emptyBound = ReasoningEnvelope.bindAttribution("", SOURCE);
        assertTrue(ReasoningEnvelope.bound(emptyBound));
        assertTrue(ReasoningEnvelope.sameSource(emptyBound, SOURCE));
        assertFalse(ReasoningEnvelope.sameSource(emptyBound,
            ReasoningEnvelope.source(ENDPOINT, "chat-completions", "deepseek", "other", "key")));
        assertFalse(ReasoningEnvelope.sameSource("", SOURCE));
        assertFalse(ReasoningEnvelope.sameSource("plain", SOURCE));
        assertEquals("", ReasoningEnvelope.forSource(emptyBound, SOURCE));
        assertEquals("", ReasoningEnvelope.displayText(emptyBound));
    }
}
