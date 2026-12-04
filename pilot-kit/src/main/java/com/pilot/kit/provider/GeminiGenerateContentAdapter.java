package com.pilot.kit.provider;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Google Gemini GenerateContent / StreamGenerateContent 协议适配器（P3）。
 * 完整支持系统指令、思考块、多轮函数调用（{@code functionCall}/{@code functionResponse}）与流式用量回报。
 */
public final class GeminiGenerateContentAdapter implements WireAdapter {
    public static final String PROTOCOL_ID = "gemini-generate-content";
    private static final Set<WireFeature> FEATURES =
        Set.of(WireFeature.EXTENDED_THINKING, WireFeature.STREAM_USAGE, WireFeature.TOOL_CALLS);

    private final ObjectMapper mapper;
    private final String normalizedBase;
    private final String apiKey;

    public GeminiGenerateContentAdapter(ObjectMapper mapper, URI baseUri, String apiKey) {
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.normalizedBase = normalizeBase(Objects.requireNonNull(baseUri, "baseUri must not be null"));
        this.apiKey = apiKey;
    }

    @Override
    public String id() {
        return PROTOCOL_ID;
    }

    @Override
    public Set<WireFeature> features() {
        return FEATURES;
    }

    @Override
    public HttpRequest buildRequest(WireRequest request, boolean stream) {
        String action = stream ? ":streamGenerateContent?alt=sse" : ":generateContent";
        String model = request.model() == null ? "" : request.model().strip();
        if (model.startsWith("models/")) {
            model = model.substring("models/".length());
        }
        URI target = URI.create(normalizedBase + "/models/" + model + action);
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
        JsonNode parsed = mapper.readTree(rawJson);
        if (parsed.isArray()) {
            for (JsonNode chunk : parsed) {
                state.consumeNode(chunk);
            }
        } else {
            state.consumeNode(parsed);
        }
        return state.finish();
    }

    @Override
    public StreamDecoder openStream(WireRequest request, WireResponse.DeltaSink sink) {
        return new StreamState(sink);
    }

    @Override
    public WireHttpException translateHttpError(int statusCode, HttpHeaders headers, String rawBody) {
        long retryAfterMs = WireAdapter.parseRetryAfterMs(headers);
        String detail = extractErrorMessage(rawBody);
        return new WireHttpException(statusCode, retryAfterMs,
            id() + " 返回 HTTP " + statusCode + (detail.isBlank() ? "" : "：" + detail));
    }

    private String extractErrorMessage(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return "";
        }
        try {
            JsonNode root = mapper.readTree(rawBody);
            String msg = root.path("error").path("message").asString("");
            if (!msg.isBlank()) {
                return msg.strip();
            }
        } catch (RuntimeException ignored) {
            // 非 JSON 错误体直接回退原文摘要
        }
        return rawBody.strip();
    }

    /** 兼容根路径（.../v1beta）以及粘贴完整模型路径（.../v1beta/models/xxx:generateContent）。 */
    static String normalizeBase(URI baseUri) {
        String raw = baseUri.toString();
        int query = raw.indexOf('?');
        if (query >= 0) {
            raw = raw.substring(0, query);
        }
        raw = raw.replaceAll("/+$", "");
        int modelsIdx = raw.indexOf("/models/");
        if (modelsIdx >= 0) {
            raw = raw.substring(0, modelsIdx);
        }
        return raw;
    }

    private Map<String, Object> encodeBody(WireRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        List<Map<String, Object>> contents = new ArrayList<>();
        StringBuilder system = new StringBuilder();
        Map<String, String> toolNamesByCallId = new HashMap<>();
        List<Map<String, Object>> pendingToolResponses = new ArrayList<>();

        for (WireRequest.WireMessage msg : request.messages()) {
            String role = msg.role() == null ? "user" : msg.role();
            if ("system".equals(role)) {
                if (msg.content() != null && !msg.content().isBlank()) {
                    if (!system.isEmpty()) {
                        system.append("\n\n");
                    }
                    system.append(msg.content());
                }
                continue;
            }
            if ("tool".equals(role)) {
                String name = toolNamesByCallId.getOrDefault(msg.toolCallId(),
                    msg.toolCallId() == null || msg.toolCallId().isBlank() ? "tool" : msg.toolCallId());
                Map<String, Object> fnResp = new LinkedHashMap<>();
                fnResp.put("name", name);
                fnResp.put("response", Map.of("output", msg.content() == null ? "" : msg.content()));
                pendingToolResponses.add(Map.of("functionResponse", fnResp));
                continue;
            }
            if (!pendingToolResponses.isEmpty()) {
                contents.add(Map.of("role", "user", "parts", List.copyOf(pendingToolResponses)));
                pendingToolResponses.clear();
            }
            if ("assistant".equals(role)) {
                List<Map<String, Object>> parts = new ArrayList<>();
                if (msg.content() != null && !msg.content().isEmpty()) {
                    parts.add(Map.of("text", msg.content()));
                }
                if (msg.toolCalls() != null) {
                    for (WireRequest.WireToolCall tc : msg.toolCalls()) {
                        if (tc.callId() != null && !tc.callId().isBlank()) {
                            toolNamesByCallId.put(tc.callId(), tc.name());
                        }
                        Map<String, Object> callObj = new LinkedHashMap<>();
                        callObj.put("name", tc.name());
                        callObj.put("args", tc.args() == null ? Map.of() : tc.args());
                        parts.add(Map.of("functionCall", callObj));
                    }
                }
                if (!parts.isEmpty()) {
                    contents.add(Map.of("role", "model", "parts", parts));
                }
            } else {
                String text = msg.content() == null ? "" : msg.content();
                contents.add(Map.of("role", "user", "parts", List.of(Map.of("text", text))));
            }
        }
        if (!pendingToolResponses.isEmpty()) {
            contents.add(Map.of("role", "user", "parts", List.copyOf(pendingToolResponses)));
        }
        if (!system.isEmpty()) {
            payload.put("systemInstruction", Map.of("parts", List.of(Map.of("text", system.toString()))));
        }
        payload.put("contents", contents);
        if (!request.tools().isEmpty()) {
            List<Map<String, Object>> decls = request.tools().stream()
                .map(t -> Map.<String, Object>of("name", t.name(), "description",
                    t.description() == null ? "" : t.description(), "parameters",
                    t.parameters() == null ? Map.of("type", "object", "properties", Map.of()) : t.parameters()))
                .toList();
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
            if (root == null || !root.isObject()) {
                return;
            }
            JsonNode meta = root.get("usageMetadata");
            if (meta != null && meta.isObject()) {
                usage = new WireResponse.WireUsage(meta.path("promptTokenCount").asLong(0),
                    meta.path("candidatesTokenCount").asLong(0), meta.path("cachedContentTokenCount").asLong(0), true);
            }
            for (JsonNode cand : root.path("candidates")) {
                String finish = cand.path("finishReason").asString("");
                if (!finish.isBlank()) {
                    finishReason = finish.toLowerCase(Locale.ROOT);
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
                        String callId = fc.path("id").asString("");
                        if (callId.isBlank()) {
                            callId = "gem_" + (calls.size() + 1);
                        }
                        calls.add(new WireRequest.WireToolCall(callId, fc.path("name").asString(""),
                            args == null ? Map.of() : args));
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
