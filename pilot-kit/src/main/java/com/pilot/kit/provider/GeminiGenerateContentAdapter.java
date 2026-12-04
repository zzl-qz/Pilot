package com.pilot.kit.provider;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 第 4 家厂商协议适配器示例（Google Gemini generateContent / streamGenerateContent SSE，P3 边际成本验证 ≤150 行）。
 */
public final class GeminiGenerateContentAdapter implements WireAdapter {
    private static final Set<WireFeature> FEATURES =
        Set.of(WireFeature.EXTENDED_THINKING, WireFeature.STREAM_USAGE, WireFeature.TOOL_CALLS);

    private final ObjectMapper mapper;
    private final URI baseUri;
    private final String apiKey;

    public GeminiGenerateContentAdapter(ObjectMapper mapper, URI baseUri, String apiKey) {
        this.mapper = mapper;
        this.baseUri = baseUri;
        this.apiKey = apiKey;
    }

    @Override
    public String id() {
        return "gemini-generate-content";
    }

    @Override
    public Set<WireFeature> features() {
        return FEATURES;
    }

    @Override
    public HttpRequest buildRequest(WireRequest request, boolean stream) {
        String action = stream ? ":streamGenerateContent?alt=sse" : ":generateContent";
        String base = baseUri.toString().replaceAll("/+$", "");
        URI target = URI.create(base + "/models/" + request.model() + action);
        Map<String, Object> body = encodeBody(request);
        HttpRequest.Builder builder =
            HttpRequest.newBuilder(target).timeout(request.timeout()).header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8));
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("x-goog-api-key", apiKey.strip());
        }
        return builder.build();
    }

    @Override
    public WireResponse parseJson(String rawJson, WireRequest request) {
        StreamState state = new StreamState(WireResponse.DeltaSink.NOOP);
        state.consumeNode(mapper.readTree(rawJson));
        return state.finish();
    }

    @Override
    public StreamDecoder openStream(WireRequest request, WireResponse.DeltaSink sink) {
        return new StreamState(sink);
    }

    private Map<String, Object> encodeBody(WireRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        List<Map<String, Object>> contents = new ArrayList<>();
        StringBuilder system = new StringBuilder();
        for (WireRequest.WireMessage msg : request.messages()) {
            if ("system".equals(msg.role())) {
                if (!system.isEmpty()) {
                    system.append("\n\n");
                }
                system.append(msg.content());
            } else {
                String role = "assistant".equals(msg.role()) ? "model" : "user";
                contents.add(Map.of("role", role, "parts", List.of(Map.of("text", msg.content()))));
            }
        }
        if (!system.isEmpty()) {
            payload.put("systemInstruction", Map.of("parts", List.of(Map.of("text", system.toString()))));
        }
        payload.put("contents", contents);
        if (!request.tools().isEmpty()) {
            List<Map<String, Object>> decls = request.tools().stream().map(t -> Map.<String, Object>of("name", t.name(),
                "description", t.description(), "parameters", t.parameters())).toList();
            payload.put("tools", List.of(Map.of("functionDeclarations", decls)));
        }
        return payload;
    }

    private final class StreamState implements StreamDecoder {
        private final WireResponse.DeltaSink sink;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final List<WireRequest.WireToolCall> calls = new ArrayList<>();
        private String finishReason = "stop";
        private WireResponse.WireUsage usage = WireResponse.WireUsage.EMPTY;

        private StreamState(WireResponse.DeltaSink sink) {
            this.sink = sink;
        }

        @Override
        public void onFrame(SseReader.Frame frame) {
            String data = frame.data() == null ? "" : frame.data().strip();
            if (!data.isEmpty() && !"[DONE]".equals(data)) {
                consumeNode(mapper.readTree(data));
            }
        }

        private void consumeNode(JsonNode root) {
            JsonNode meta = root.get("usageMetadata");
            if (meta != null && meta.isObject()) {
                usage = new WireResponse.WireUsage(meta.path("promptTokenCount").asLong(0),
                    meta.path("candidatesTokenCount").asLong(0), meta.path("cachedContentTokenCount").asLong(0), true);
            }
            for (JsonNode cand : root.path("candidates")) {
                String finish = cand.path("finishReason").asString("");
                if (!finish.isBlank()) {
                    finishReason = finish.toLowerCase();
                }
                for (JsonNode part : cand.path("content").path("parts")) {
                    if (part.path("thought").asBoolean(false) && part.has("text")) {
                        String piece = part.path("text").asString("");
                        reasoning.append(piece);
                        sink.emitReasoning(piece);
                    } else if (part.has("text")) {
                        String piece = part.path("text").asString("");
                        text.append(piece);
                        sink.emitText(piece);
                    } else if (part.has("functionCall")) {
                        JsonNode fc = part.get("functionCall");
                        Map<String, Object> args = mapper.convertValue(fc.path("args"),
                            mapper.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));
                        calls.add(new WireRequest.WireToolCall("gem_" + (calls.size() + 1),
                            fc.path("name").asString(""), args == null ? Map.of() : args));
                    }
                }
            }
        }

        @Override
        public WireResponse finish() {
            String reason = !calls.isEmpty() ? "tool_calls" : finishReason;
            return new WireResponse(text.toString(), calls, reasoning.toString(), reason, usage);
        }
    }
}
