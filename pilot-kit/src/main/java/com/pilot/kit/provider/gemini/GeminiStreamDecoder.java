package com.pilot.kit.provider.gemini;

import com.pilot.kit.provider.SseReader;
import com.pilot.kit.provider.WireAdapter;
import com.pilot.kit.provider.WireDeltaSink;
import com.pilot.kit.provider.model.WireResponse;
import com.pilot.kit.provider.model.WireToolCall;
import com.pilot.kit.provider.model.WireUsage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Gemini GenerateContent / SSE 响应流解码器
 */
class GeminiStreamDecoder implements WireAdapter.StreamDecoder {

    private final ObjectMapper mapper;
    private final WireDeltaSink sink;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder reasoning = new StringBuilder();
    private final List<WireToolCall> toolCalls = new ArrayList<>();

    private String finishReason = "";
    private boolean seenFinishReason;
    private WireUsage usage = WireUsage.EMPTY;

    GeminiStreamDecoder(ObjectMapper mapper, WireDeltaSink sink) {
        this.mapper = mapper;
        this.sink = sink == null ? WireDeltaSink.NOOP : sink;
    }

    @Override
    public void onFrame(SseReader.Frame frame) {
        String data = frame.getData() == null ? "" : frame.getData().strip();
        if (data.isEmpty() || "[DONE]".equals(data)) {
            return;
        }
        consumeNode(mapper.readTree(data));
    }

    /**
     * 消费单条 Gemini JSON 响应对象（同时复用于流式帧与非流式完整响应）
     */
    void consumeNode(JsonNode root) {
        if (root == null || !root.isObject()) {
            return;
        }

        parseUsageMetadata(root.get("usageMetadata"));

        for (JsonNode candidate : root.path("candidates")) {
            String finish = candidate.path("finishReason").asString("");
            if (!finish.isBlank()) {
                finishReason = finish.toLowerCase(Locale.ROOT);
                seenFinishReason = true;
            }
            for (JsonNode part : candidate.path("content").path("parts")) {
                consumePart(part);
            }
        }
    }

    private void parseUsageMetadata(JsonNode meta) {
        if (meta == null || !meta.isObject()) {
            return;
        }
        JsonNode cached = meta.path("cachedContentTokenCount");
        boolean cacheObserved = cached.isIntegralNumber() && cached.asLong() >= 0;
        this.usage = new WireUsage(
                meta.path("promptTokenCount").asLong(0),
                meta.path("candidatesTokenCount").asLong(0),
                cacheObserved ? cached.asLong() : 0L,
                meta.path("thoughtsTokenCount").asLong(0),
                true,
                cacheObserved);
    }

    private void consumePart(JsonNode part) {
        if (part.path("thought").asBoolean(false) && part.has("text")) {
            String piece = part.path("text").asString("");
            reasoning.append(piece);
            sink.emitReasoning(piece);
            return;
        }

        if (part.has("text")) {
            String piece = part.path("text").asString("");
            text.append(piece);
            sink.emitText(piece);
            return;
        }

        if (part.has("functionCall")) {
            toolCalls.add(parseFunctionCall(part));
        }
    }

    private WireToolCall parseFunctionCall(JsonNode part) {
        JsonNode fnCall = part.get("functionCall");
        Map<String, Object> args = mapper.convertValue(fnCall.path("args"),
                mapper.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));

        String callId = fnCall.path("id").asString("");
        if (callId.isBlank()) {
            callId = "gem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }

        String thoughtSignature = part.path("thoughtSignature").asString("");
        return new WireToolCall(callId, fnCall.path("name").asString(""),
                args == null ? Map.of() : args, thoughtSignature);
    }

    @Override
    public WireResponse finish() {
        String finalReason = !toolCalls.isEmpty()
                ? "tool_calls"
                : (seenFinishReason ? finishReason : "incomplete");
        return new WireResponse(text.toString(), toolCalls, reasoning.toString(), finalReason, usage);
    }
}
