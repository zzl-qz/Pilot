package com.pilot.kit.provider.gemini;

import com.pilot.kit.provider.SseReader;
import com.pilot.kit.provider.WireAdapter;
import com.pilot.kit.provider.WireDeltaSink;
import com.pilot.kit.provider.model.WireFeature;
import com.pilot.kit.provider.model.WireRequest;
import com.pilot.kit.provider.model.WireResponse;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.CanonicalJson;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

/**
 * Google Gemini GenerateContent / StreamGenerateContent 协议适配器
 */
public class GeminiGenerateContentAdapter implements WireAdapter {

    public static final String PROTOCOL_ID = "gemini-generate-content";

    private static final Set<WireFeature> FEATURES = Set.of(
            WireFeature.EXTENDED_THINKING,
            WireFeature.STREAM_USAGE,
            WireFeature.TOOL_CALLS);

    private final ObjectMapper mapper;
    private final String normalizedBase; // 归一化后的根路径（如 https://.../v1beta）
    private final String apiKey;

    public GeminiGenerateContentAdapter(ObjectMapper mapper, URI baseUri, String apiKey) {
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        URI validBaseUri = Checks.isNotNull(baseUri, "baseUri 不能为空");
        this.normalizedBase = normalizeBase(validBaseUri);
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
        String model = request.getModel() == null ? "" : request.getModel().strip();
        if (model.startsWith("models/")) {
            model = model.substring("models/".length());
        }

        URI target = URI.create(normalizedBase + "/models/" + model + action);
        String jsonBody = encodeRequestJson(request);

        HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                .timeout(request.getTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("x-goog-api-key", apiKey.strip());
        }
        return builder.build();
    }

    /**
     * 确定性序列化请求体 JSON（按键排序防止 Map 迭代序漂移击穿 Gemini 隐式前缀缓存）
     */
    public String encodeRequestJson(WireRequest request) {
        return mapper.writeValueAsString(CanonicalJson.ordered(encodeBody(request)));
    }

    public Map<String, Object> encodeBody(WireRequest request) {
        return GeminiRequestEncoder.encodeBody(request);
    }

    @Override
    public WireResponse parseJson(String rawJson, WireRequest request) {
        GeminiStreamDecoder decoder = new GeminiStreamDecoder(mapper, WireDeltaSink.NOOP);
        JsonNode parsed = mapper.readTree(rawJson);
        if (parsed.isArray()) {
            for (JsonNode chunk : parsed) {
                decoder.consumeNode(chunk);
            }
        } else {
            decoder.consumeNode(parsed);
        }
        return decoder.finish();
    }

    @Override
    public StreamDecoder openStream(WireRequest request, WireDeltaSink sink) {
        return new GeminiStreamDecoder(mapper, sink);
    }

    @Override
    public WireHttpException translateHttpError(int statusCode, HttpHeaders headers, String rawBody) {
        long retryAfterMs = WireAdapter.parseRetryAfterMs(headers);
        String detail = extractErrorMessage(rawBody);
        String suffix = detail.isBlank() ? "" : "：" + detail;
        return new WireHttpException(statusCode, retryAfterMs, id() + " 返回 HTTP " + statusCode + suffix);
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

    /**
     * 兼容根路径（.../v1beta）以及粘贴完整模型路径（.../v1beta/models/xxx:generateContent）
     */
    static String normalizeBase(URI baseUri) {
        String raw = baseUri.toString();
        int queryIdx = raw.indexOf('?');
        if (queryIdx >= 0) {
            raw = raw.substring(0, queryIdx);
        }
        raw = raw.replaceAll("/+$", "");

        int modelsIdx = raw.indexOf("/models/");
        if (modelsIdx >= 0) {
            raw = raw.substring(0, modelsIdx);
        }
        return raw;
    }

    static boolean isGemini3OrLater(String model) {
        return GeminiRequestEncoder.isGemini3OrLater(model);
    }

    static boolean supportsGeminiThinking(String model) {
        return GeminiRequestEncoder.supportsGeminiThinking(model);
    }

    static Map<String, Object> sanitizeSchema(Map<String, Object> schema) {
        return GeminiSchemaSanitizer.sanitize(schema);
    }
}
