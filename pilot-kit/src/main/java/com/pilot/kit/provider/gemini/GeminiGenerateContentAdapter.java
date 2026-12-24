package com.pilot.kit.provider.gemini;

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
 * Google Gemini 的 GenerateContent / StreamGenerateContent 协议对接类：
 * 负责拼装请求 URL 与请求头、按键排序输出 JSON，以及把单包/数组/SSE 响应解回通用结构
 */
public class GeminiGenerateContentAdapter implements WireAdapter {

    public static final String PROTOCOL_ID = "gemini-generate-content"; // 协议标识，用于日志和错误文案

    // 声明 Gemini 原生支持思考过程、流式用量回报和工具调用
    private static final Set<WireFeature> FEATURES = Set.of(
            WireFeature.EXTENDED_THINKING,
            WireFeature.STREAM_USAGE,
            WireFeature.TOOL_CALLS);

    private final ObjectMapper mapper; // JSON 编解码器
    private final String normalizedBase; // 归一化后的根路径（如 https://.../v1beta）
    private final String apiKey; // 可选 API Key，通过请求头 x-goog-api-key 发送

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

    /**
     * 拼装发往 Gemini 的 HTTP POST 请求；流式模式走 :streamGenerateContent?alt=sse
     */
    @Override
    public HttpRequest buildRequest(WireRequest request, boolean stream) {
        // 兼容调用方已经写了 models/ 前缀的模型名，避免拼出 /models/models/xxx
        String action = stream ? ":streamGenerateContent?alt=sse" : ":generateContent";
        String model = request.getModel() == null ? "" : request.getModel().strip();
        if (model.startsWith("models/")) model = model.substring("models/".length());

        // 组装目标地址和按键排序后的请求体 JSON
        URI target = URI.create(normalizedBase + "/models/" + model + action);
        String jsonBody = encodeRequestJson(request);

        // API Key 走 x-goog-api-key 请求头而不是挂在 URL 里，避免写进代理或访问日志
        HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                .timeout(request.getTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (apiKey != null && !apiKey.isBlank()) builder.header("x-goog-api-key", apiKey.strip());
        return builder.build();
    }

    /**
     * 按键排序序列化请求体 JSON，防止 Map 迭代顺序抖动把 Gemini 隐式前缀缓存打穿
     */
    public String encodeRequestJson(WireRequest request) {
        return mapper.writeValueAsString(CanonicalJson.ordered(encodeBody(request)));
    }

    /**
     * 把通用请求转换成 Gemini 请求体 Map 结构
     */
    public Map<String, Object> encodeBody(WireRequest request) {
        return GeminiRequestEncoder.encodeBody(request);
    }

    /**
     * 解析非流式（或流式降级）返回的整包 JSON：兼容单个响应对象和分片 JSON 数组两种形态
     */
    @Override
    public WireResponse parseJson(String rawJson, WireRequest request) {
        // 复用流式解码器来统一提取正文、思考文本、工具调用和 Token 用量
        GeminiStreamDecoder decoder = new GeminiStreamDecoder(mapper, WireDeltaSink.NOOP);
        JsonNode parsed = mapper.readTree(rawJson);
        if (!parsed.isArray()) {
            decoder.consumeNode(parsed);
            return decoder.finish();
        }

        // 部分代理或接口会把多块结果包成一个 JSON 数组返回，按顺序喂给同一个解码器汇总即可
        for (JsonNode chunk : parsed) {
            decoder.consumeNode(chunk);
        }
        return decoder.finish();
    }

    @Override
    public StreamDecoder openStream(WireRequest request, WireDeltaSink sink) {
        return new GeminiStreamDecoder(mapper, sink);
    }

    /**
     * 把 Gemini 的非 2xx 响应转成带状态码和退避时间的异常，优先提取 error.message
     */
    @Override
    public WireHttpException translateHttpError(int statusCode, HttpHeaders headers, String rawBody) {
        long retryAfterMs = WireAdapter.parseRetryAfterMs(headers);
        String detail = extractErrorMessage(rawBody);
        String suffix = detail.isBlank() ? "" : "：" + detail;
        return new WireHttpException(statusCode, retryAfterMs, id() + " 返回 HTTP " + statusCode + suffix);
    }

    /**
     * 从错误响应体里抠出 Gemini 标准的 error.message；不是合法 JSON 时原样返回正文
     */
    private String extractErrorMessage(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) return "";
        try {
            JsonNode root = mapper.readTree(rawBody);
            String msg = root.path("error").path("message").asString("");
            if (!msg.isBlank()) return msg.strip();
        } catch (RuntimeException ignored) {
            // 网关或代理返回的非 JSON 错误页直接回退原文摘要
        }
        return rawBody.strip();
    }

    /**
     * 规范化基础地址：既支持只填根路径（.../v1beta），也容忍用户把整条模型路径（.../v1beta/models/xxx:generateContent）直接贴进来
     */
    static String normalizeBase(URI baseUri) {
        // 先去掉查询串和末尾多余斜杠
        String raw = baseUri.toString();
        int queryIdx = raw.indexOf('?');
        if (queryIdx >= 0) raw = raw.substring(0, queryIdx);
        raw = raw.replaceAll("/+$", "");

        // 如果连 /models/... 都贴进来了，截到 /models/ 之前还原成根路径
        int modelsIdx = raw.indexOf("/models/");
        if (modelsIdx >= 0) raw = raw.substring(0, modelsIdx);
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
