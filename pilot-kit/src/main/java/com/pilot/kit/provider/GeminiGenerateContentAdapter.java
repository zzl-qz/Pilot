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
import java.util.UUID;

import com.pilot.kit.wire.CanonicalJson;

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
        String jsonBody = encodeRequestJson(request);
        HttpRequest.Builder builder =
            HttpRequest.newBuilder(target).timeout(request.timeout()).header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("x-goog-api-key", apiKey.strip());
        }
        return builder.build();
    }

    /** 确定性序列化请求体 JSON：按键排序防止 Map 迭代序漂移击穿 Gemini 隐式前缀缓存。 */
    public String encodeRequestJson(WireRequest request) {
        return mapper.writeValueAsString(CanonicalJson.ordered(encodeBody(request)));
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

    public Map<String, Object> encodeBody(WireRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        List<Map<String, Object>> contents = new ArrayList<>();
        StringBuilder system = new StringBuilder();
        Map<String, String> toolNamesByCallId = new HashMap<>();
        List<Map<String, Object>> pendingToolResponses = new ArrayList<>();
        boolean inLeadingSystem = true;

        for (WireRequest.WireMessage msg : request.messages()) {
            String role = msg.role() == null ? "user" : msg.role();
            if ("system".equals(role)) {
                if (msg.content() != null && !msg.content().isBlank()) {
                    // 仅头部 system 进顶层 systemInstruction；运行中途遗留的 system 降级为尾部 user part，
                    // 防止任何动态引导改写顶层 systemInstruction 导致 Gemini 隐式前缀缓存全量失效。
                    if (inLeadingSystem) {
                        if (!system.isEmpty()) {
                            system.append("\n\n");
                        }
                        system.append(msg.content());
                    } else {
                        flushPendingToolResponses(contents, pendingToolResponses);
                        appendContent(contents, "user", List.of(Map.of("text", msg.content())));
                    }
                }
                continue;
            }
            inLeadingSystem = false;
            if ("tool".equals(role)) {
                String name = toolNamesByCallId.getOrDefault(msg.toolCallId(),
                    msg.toolCallId() == null || msg.toolCallId().isBlank() ? "tool" : msg.toolCallId());
                Map<String, Object> fnResp = new LinkedHashMap<>();
                fnResp.put("name", name);
                fnResp.put("response", Map.of("output", msg.content() == null ? "" : msg.content()));
                pendingToolResponses.add(Map.of("functionResponse", fnResp));
                continue;
            }
            flushPendingToolResponses(contents, pendingToolResponses);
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
                        Map<String, Object> part = new LinkedHashMap<>();
                        part.put("functionCall", callObj);
                        if (tc.thoughtSignature() != null && !tc.thoughtSignature().isBlank()) {
                            part.put("thoughtSignature", tc.thoughtSignature());
                        }
                        parts.add(part);
                    }
                }
                if (!parts.isEmpty()) {
                    appendContent(contents, "model", parts);
                }
            } else {
                List<Map<String, Object>> parts = new ArrayList<>();
                String text = msg.content() == null ? "" : msg.content();
                if (!text.isEmpty() || msg.attachments().isEmpty()) {
                    parts.add(Map.of("text", text));
                }
                for (WireRequest.WireAttachment att : msg.attachments()) {
                    if (att != null && !att.base64Data().isBlank()) {
                        String mime = att.mediaType().isBlank() ? "application/octet-stream" : att.mediaType();
                        parts.add(Map.of("inlineData", Map.of("mimeType", mime, "data", att.base64Data())));
                    }
                }
                appendContent(contents, "user", parts);
            }
        }
        flushPendingToolResponses(contents, pendingToolResponses);
        if (!system.isEmpty()) {
            payload.put("systemInstruction", Map.of("parts", List.of(Map.of("text", system.toString()))));
        }
        payload.put("contents", contents);
        Map<String, Object> generationConfig = buildGenerationConfig(request);
        if (!generationConfig.isEmpty()) {
            payload.put("generationConfig", generationConfig);
        }
        if (!request.tools().isEmpty()) {
            List<Map<String, Object>> decls = request.tools().stream()
                .map(t -> Map.<String, Object>of("name", t.name(), "description",
                    t.description() == null ? "" : t.description(), "parameters",
                    sanitizeSchema(
                        t.parameters() == null ? Map.of("type", "object", "properties", Map.of()) : t.parameters())))
                .toList();
            payload.put("tools", List.of(Map.of("functionDeclarations", decls)));
            if (Boolean.TRUE.equals(request.attributes().get("toolsDisabled"))) {
                payload.put("toolConfig", Map.of("functionCallingConfig", Map.of("mode", "NONE")));
            }
        }
        return payload;
    }

    private static void flushPendingToolResponses(List<Map<String, Object>> contents,
        List<Map<String, Object>> pendingToolResponses) {
        if (pendingToolResponses.isEmpty()) {
            return;
        }
        appendContent(contents, "user", List.copyOf(pendingToolResponses));
        pendingToolResponses.clear();
    }

    /** 合并连续同角色内容块，严格遵守 Gemini user/model 交替协议同时保持已有 parts 前缀字节不变。 */
    @SuppressWarnings("unchecked")
    private static void appendContent(List<Map<String, Object>> contents, String role,
        List<Map<String, Object>> parts) {
        if (parts.isEmpty()) {
            return;
        }
        if (!contents.isEmpty() && role.equals(contents.getLast().get("role"))) {
            Map<String, Object> previous = contents.removeLast();
            List<Map<String, Object>> merged = new ArrayList<>((List<Map<String, Object>>)previous.get("parts"));
            merged.addAll(parts);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("role", role);
            entry.put("parts", merged);
            contents.add(entry);
            return;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("role", role);
        entry.put("parts", new ArrayList<>(parts));
        contents.add(entry);
    }

    private static Map<String, Object> buildGenerationConfig(WireRequest request) {
        Map<String, Object> config = new LinkedHashMap<>();
        Object maxOut = request.attributes().get("maxOutputTokens");
        if (maxOut instanceof Number number && number.intValue() > 0) {
            config.put("maxOutputTokens", number.intValue());
        }
        Map<String, Object> thinking = buildThinkingConfig(request.model(), request.attributes());
        if (!thinking.isEmpty()) {
            config.put("thinkingConfig", thinking);
        }
        return config;
    }

    private static Map<String, Object> buildThinkingConfig(String model, Map<String, Object> attributes) {
        String mode = attributes.get("thinkingMode") == null ? ""
            : String.valueOf(attributes.get("thinkingMode")).strip().toLowerCase(Locale.ROOT);
        if ("off".equals(mode) || "none".equals(mode)) {
            return Map.of();
        }
        int budget = attributes.get("thinkingBudgetTokens") instanceof Number n ? n.intValue() : 0;
        boolean explicit = "enabled".equals(mode) || "adaptive".equals(mode);
        boolean autoModel = (mode.isEmpty() || "auto".equals(mode)) && supportsGeminiThinking(model);
        if (!explicit && !autoModel) {
            return Map.of();
        }
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("includeThoughts", true);
        if (budget > 0) {
            cfg.put("thinkingBudget", budget);
        }
        return cfg;
    }

    static boolean supportsGeminiThinking(String model) {
        if (model == null || model.isBlank()) {
            return false;
        }
        String lower = model.strip().toLowerCase(Locale.ROOT);
        if (lower.startsWith("models/")) {
            lower = lower.substring("models/".length());
        }
        return lower.startsWith("gemini-2.5") || lower.startsWith("gemini-3") || lower.startsWith("gemini-4")
            || lower.contains("thinking");
    }

    /** 剔除 Gemini FunctionDeclaration 不支持的 JSON Schema 字段，并将 nullable 联合类型折叠为标准结构。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> sanitizeSchema(Map<String, Object> schema) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : schema.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (Set.of("additionalProperties", "$schema", "default", "exclusiveMinimum", "exclusiveMaximum", "examples",
                "$defs", "definitions", "title").contains(key) || value == null) {
                continue;
            }
            if ("type".equals(key) && value instanceof List<?> list) {
                String primary = null;
                boolean nullable = false;
                for (Object item : list) {
                    String t = String.valueOf(item);
                    if ("null".equals(t)) {
                        nullable = true;
                    } else if (primary == null) {
                        primary = t;
                    }
                }
                if (primary != null) {
                    out.put("type", primary);
                }
                if (nullable) {
                    out.put("nullable", true);
                }
                continue;
            }
            if ("properties".equals(key) && value instanceof Map<?, ?> props) {
                Map<String, Object> cleanProps = new LinkedHashMap<>();
                for (Map.Entry<?, ?> prop : props.entrySet()) {
                    if (prop.getValue() instanceof Map<?, ?> nested) {
                        cleanProps.put(String.valueOf(prop.getKey()), sanitizeSchema((Map<String, Object>)nested));
                    }
                }
                out.put("properties", cleanProps);
                continue;
            }
            if ("items".equals(key) && value instanceof Map<?, ?> nested) {
                out.put("items", sanitizeSchema((Map<String, Object>)nested));
                continue;
            }
            out.put(key, value);
        }
        return out;
    }

    private final class StreamState implements StreamDecoder {
        private final WireResponse.DeltaSink sink;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final List<WireRequest.WireToolCall> calls = new ArrayList<>();
        private String finishReason = "";
        private boolean seenFinishReason;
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
                JsonNode cached = meta.path("cachedContentTokenCount");
                boolean observed = cached.isIntegralNumber() && cached.asLong() >= 0;
                usage = new WireResponse.WireUsage(meta.path("promptTokenCount").asLong(0),
                    meta.path("candidatesTokenCount").asLong(0), observed ? cached.asLong() : 0L,
                    meta.path("thoughtsTokenCount").asLong(0), true, observed);
            }
            for (JsonNode cand : root.path("candidates")) {
                String finish = cand.path("finishReason").asString("");
                if (!finish.isBlank()) {
                    finishReason = finish.toLowerCase(Locale.ROOT);
                    seenFinishReason = true;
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
                            callId = "gem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                        }
                        String thoughtSignature = part.path("thoughtSignature").asString("");
                        calls.add(new WireRequest.WireToolCall(callId, fc.path("name").asString(""),
                            args == null ? Map.of() : args, thoughtSignature));
                    }
                }
            }
        }

        @Override
        public WireResponse finish() {
            String reason = !calls.isEmpty() ? "tool_calls" : (seenFinishReason ? finishReason : "incomplete");
            return new WireResponse(text.toString(), calls, reasoning.toString(), reason, usage);
        }
    }
}
