package com.pilot.core.model;

import com.pilot.core.http.BoundedHttp;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.diagnostics.ModelRequestDumper;
import com.pilot.core.util.ImageFiles;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.provider.SseReader;
import com.pilot.kit.util.Checks;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型 HTTP 请求构造、错误摘要、多模态内容片段与原生协议工具调用的公共原语
 */
final class ModelHttp {

    static final int MAX_INLINE_IMAGE_BYTES = 3_500_000; // 单图原始字节软上限（约 3.5 MiB -> Base64 约 4.67 MiB）
    static final int HARD_MAX_IMAGE_BYTES = 5 * 1024 * 1024; // 单图硬上限（5 MiB，防 Anthropic 400 硬拒）
    static final int MAX_INLINE_IMAGE_DIMENSION = ImageFiles.DEFAULT_MAX_DIMENSION; // 单图最大边长上限

    private static final Pattern REJECTED_CACHE_400 = Pattern.compile(
            "(?s).*(unknown|unsupported|unrecognized|unexpected|not allowed|not permitted|extra inputs|invalid|不支持).*");
    private static final Pattern PARAMETER = Pattern.compile("[\"']param(?:eter)?[\"']\\s*:\\s*[\"']([^\"']+)[\"']");
    private static final Pattern UNSUPPORTED = Pattern.compile(
            "(?:unknown|unsupported|unrecogni[sz]ed|unexpected) (?:request )?(?:keyword )?(?:field|parameter|argument)"
                    + "(?: supplied)?\\s*:?\\s*[\"'\\x60]([\\w.\\[\\]-]+)[\"'\\x60]"
                    + "|unknown (?:field|parameter|argument)|unsupported(?![ _]value)|unrecogni[sz]ed|unexpected (?:field|keyword|argument|parameter)|"
                    + "not (?:supported|allowed|permitted)|does not support|extra inputs|extra_forbidden|不支持|未知参数");

    sealed interface ContentPart permits TextPart, ImagePart {
    }

    @Getter
    @EqualsAndHashCode
    static final class TextPart implements ContentPart {
        private final String text; // 文本内容片段

        TextPart(String text) {
            this.text = text;
        }

        String text() {
            return text;
        }
    }

    @Getter
    @EqualsAndHashCode
    static final class ImagePart implements ContentPart {
        private final String mimeType; // 图片 MIME 类型
        private final String base64; // Base64 编码内容

        ImagePart(String mimeType, String base64) {
            this.mimeType = mimeType;
            this.base64 = base64;
        }

        String mimeType() {
            return mimeType;
        }

        String base64() {
            return base64;
        }

        String dataUrl() {
            return "data:" + mimeType + ";base64," + base64;
        }
    }

    private ModelHttp() {
    }

    static String[] splitQuery(URI endpoint) {
        String raw = endpoint.toString();
        int queryIndex = raw.indexOf('?');
        return queryIndex >= 0 ? new String[] {raw.substring(0, queryIndex), raw.substring(queryIndex)}
                : new String[] {raw, ""};
    }

    static URI nativeEndpoint(URI endpoint, String suffix, boolean preserveExplicitPath) {
        Checks.isNotNull(endpoint, "模型端点地址不能为空");
        String[] split = splitQuery(endpoint);
        String base = split[0];
        String query = split[1];
        if (preserveExplicitPath && base.endsWith(suffix)) {
            return endpoint;
        }
        String chatPath = "/chat/completions";
        if (base.endsWith(chatPath)) {
            base = base.substring(0, base.length() - chatPath.length());
        } else if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (!preserveExplicitPath && base.endsWith(suffix)) {
            return URI.create(base + query);
        }
        return URI.create(base + (base.endsWith("/v1") ? "" : "/v1") + suffix + query);
    }

    static HttpRequest.Builder jsonPost(URI endpoint, Duration timeout, ObjectMapper mapper, Map<String, Object> body) {
        Object ordered = CanonicalJson.ordered(body);
        Object guarded = OutboundDlpGate.guard(endpoint, ordered);
        ModelRequestDumper.recordIfEnabled(endpoint, mapper, guarded);
        return HttpRequest.newBuilder(endpoint).header("Content-Type", "application/json").timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(guarded), StandardCharsets.UTF_8));
    }

    /**
     * 仅当密钥非空白时附加 Bearer 认证头，避免免密钥本机服务收到空 Bearer 返回 401
     */
    static HttpRequest.Builder withBearerAuth(HttpRequest.Builder builder, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey.strip());
        }
        return builder;
    }

    /**
     * 仅当请求头值非空白时附加该头，兼容免密钥本地网关
     */
    static HttpRequest.Builder withHeaderIfPresent(HttpRequest.Builder builder, String name, String value) {
        if (value != null && !value.isBlank()) {
            builder.header(name, value.strip());
        }
        return builder;
    }

    static boolean looksLikeHtml(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        String lower = body.stripLeading().toLowerCase(Locale.ROOT);
        return lower.startsWith("<!doctype html") || lower.startsWith("<html") || lower.startsWith("<head")
                || lower.startsWith("<body") || lower.startsWith("<title");
    }

    static JsonNode parseJson(ObjectMapper mapper, String body) {
        try {
            return mapper.readTree(body);
        } catch (RuntimeException e) {
            if (looksLikeHtml(body)) {
                throw new ModelClientException(ModelFailureKind.TRANSIENT, "模型端点返回了 HTML 代理错误页：" + snippet(body), e);
            }
            String trimmed = body == null ? "" : body.stripLeading();
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                throw new ModelClientException(ModelFailureKind.INCOMPLETE, "模型响应 JSON 截断或不完整：" + snippet(body), e);
            }
            throw new ModelClientException(ModelFailureKind.PERMANENT, "模型响应不是合法 JSON：" + snippet(body), e);
        }
    }

    static ModelClientException wrapInterrupted(InterruptedException e) {
        Thread.currentThread().interrupt();
        return new ModelClientException(ModelFailureKind.INTERRUPTED, "模型请求被中断", e);
    }

    static ModelClientException wrapIo(IOException e) {
        return wrapIo(e, "模型请求失败：" + ioDetail(e));
    }

    static String ioDetail(IOException e) {
        if (e == null) {
            return "未知网络错误";
        }
        Throwable cause = e.getCause();
        return e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage()
                : cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()
                ? cause.getClass().getSimpleName() + ": " + cause.getMessage() : e.getClass().getSimpleName();
    }

    static ModelClientException wrapIo(IOException e, String message) {
        boolean limitHit = e instanceof BoundedHttp.ResponseLimitException
                || e instanceof SseReader.LimitExceededException;
        boolean interrupted = Thread.currentThread().isInterrupted()
                || (e instanceof InterruptedIOException && !(e instanceof SocketTimeoutException));
        ModelFailureKind kind = interrupted ? ModelFailureKind.INTERRUPTED
                : limitHit ? ModelFailureKind.PERMANENT : ModelFailureKind.NETWORK;
        return new ModelClientException(kind, message, e);
    }

    static void throwNativeHttpError(int statusCode, HttpHeaders headers, String rawBody) {
        String fullBody = rawBody == null ? "" : rawBody;
        String detail = snippet(fullBody);
        Checks.isTrue(!NativeToolRejectedException.rejected(statusCode, fullBody),
                () -> new NativeToolRejectedException("服务端未接受原生工具或协议", statusCode == 404 || statusCode == 405));
        throw ModelClientException.httpError(ModelFailureSignals.statusKind(statusCode, fullBody), statusCode,
                retryAfterMs(headers), "模型接口返回 HTTP " + statusCode + "：" + detail);
    }

    static BoundedHttp.TextResponse sendNative(HttpClient httpClient, HttpRequest request, Duration idleTimeout) {
        BoundedHttp.TextResponse response;
        try {
            response = BoundedHttp.text(httpClient, request, idleTimeout, BoundedHttp.JSON_BYTES);
        } catch (InterruptedException e) {
            throw wrapInterrupted(e);
        } catch (IOException e) {
            throw wrapIo(e);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throwNativeHttpError(response.statusCode(), response.headers(), response.body());
        }
        return response;
    }

    static boolean rejectsParameter(Throwable failure, String field) {
        if (!(failure instanceof ModelClientException error) || error.getMessage() == null) {
            return false;
        }
        String message = error.getMessage().toLowerCase(Locale.ROOT);
        int code = error.statusCode();
        if (code != 400 && code != 422 && !(code == 0 && message.matches("(?s)^http (400|422)\\b.*"))) {
            return false;
        }
        Matcher unsupported = UNSUPPORTED.matcher(message);
        if (!unsupported.find() || message.contains("unsupported_value") || message.contains("unsupported value")) {
            return false;
        }
        Matcher param = PARAMETER.matcher(message);
        if (param.find()) {
            return field.equals(param.group(1));
        }
        if (unsupported.group(1) != null) {
            return field.equals(unsupported.group(1));
        }
        return Pattern.compile("(?<![\\w.-])" + Pattern.quote(field) + "(?![\\w-]|\\.\\w|\\[)").matcher(message).find();
    }

    static boolean isRejectedCache400(Throwable failure) {
        if (!(failure instanceof ModelClientException mce) || mce.getMessage() == null) {
            return false;
        }
        String message = mce.getMessage().toLowerCase(Locale.ROOT);
        return (mce.statusCode() == 400 || message.contains("http 400"))
                && REJECTED_CACHE_400.matcher(message).matches();
    }

    static String promptCacheKey(String cacheGroup) {
        return "pilot-" + MeteredModelClient.hash(cacheGroup).substring(0, 32);
    }

    static Map<String, Object> parseToolArgs(ObjectMapper mapper, String raw) {
        return parseToolArgs(mapper, raw, "");
    }

    static Map<String, Object> parseToolArgs(ObjectMapper mapper, String raw, String toolName) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        return toObjectMap(mapper, parseToolObject(mapper, raw, toolName));
    }

    /**
     * 工具参数只能有一个完整 JSON 对象，避免重复字段或拼接对象造成歧义
     */
    static JsonNode parseToolObject(ObjectMapper mapper, String raw) {
        return parseToolObject(mapper, raw, "");
    }

    static JsonNode parseToolObject(ObjectMapper mapper, String raw, String toolName) {
        return ToolJsonRepair.parseToolObject(mapper, raw, toolName);
    }

    static Map<String, Object> parseToolArgs(ObjectMapper mapper, JsonNode node) {
        return parseToolArgs(mapper, node, "");
    }

    static Map<String, Object> parseToolArgs(ObjectMapper mapper, JsonNode node, String toolName) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (node.isObject()) {
            return toObjectMap(mapper, node);
        }
        return parseToolArgs(mapper, node.isString() ? node.asString() : node.toString(), toolName);
    }

    /**
     * 完整对象偶尔会原样重发，跳过整段重复分片而不吞掉字符串内部恰巧重复的片段
     */
    static void appendToolArguments(StringBuilder arguments, String piece) {
        if (!arguments.isEmpty() && piece.contentEquals(arguments) && piece.stripLeading().startsWith("{")
                && piece.stripTrailing().endsWith("}")) {
            return;
        }
        arguments.append(piece);
    }

    /**
     * 原生协议调用 ID 关联唯一结果：完全一致的重复事件去重，冲突事件直接交回模型纠正
     */
    static void addNativeToolCall(List<ToolCall> calls, ToolCall call) {
        for (ToolCall previous : calls) {
            if (!previous.callId().equals(call.callId())) {
                continue;
            }
            if (previous.equals(call)) {
                return;
            }
            throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "同一工具调用 ID 收到了相互冲突的参数");
        }
        calls.add(call);
    }

    static Map<String, Object> toObjectMap(ObjectMapper mapper, JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        return mapper.convertValue(node,
                mapper.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));
    }

    static void emit(Consumer<String> sink, String delta) {
        if (sink != null && delta != null && !delta.isEmpty()) {
            sink.accept(delta);
        }
    }

    static String text(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return "";
        }
        return node.isString() ? node.asString() : node.toString();
    }

    /**
     * 将含图片附件的消息拆分为协议无关的文本/图片片段；无图片时返回空列表以便调用方直接发纯文本
     */
    static List<ContentPart> contentParts(Message message) {
        List<Attachment> images = message.attachments().stream().filter(Attachment::image).toList();
        if (images.isEmpty()) {
            return List.of();
        }
        List<ContentPart> parts = new ArrayList<>();
        List<Integer> positions = message.imagePositions();
        if (positions.isEmpty()) {
            if (!message.content().isBlank()) {
                parts.add(new TextPart(message.content()));
            }
            for (Attachment image : images) {
                parts.add(imagePart(image));
            }
            return List.copyOf(parts);
        }

        int cursor = 0;
        for (int i = 0; i < images.size(); i++) {
            int position = Math.max(cursor, Math.min(message.content().length(), positions.get(i)));
            if (position > cursor) {
                parts.add(new TextPart(message.content().substring(cursor, position)));
            }
            parts.add(imagePart(images.get(i)));
            cursor = position;
        }
        if (cursor < message.content().length()) {
            parts.add(new TextPart(message.content().substring(cursor)));
        }
        return List.copyOf(parts);
    }

    /**
     * 读取并规范化图片附件：缺失或损坏时降级为文本占位，超限或非标准格式时缩放转码为 JPEG
     */
    static ContentPart imagePart(Attachment image) {
        return imagePart(image, MAX_INLINE_IMAGE_BYTES, HARD_MAX_IMAGE_BYTES);
    }

    static ContentPart imagePart(Attachment image, int softLimitBytes, int hardLimitBytes) {
        Path path = Path.of(image.path());
        if (!Files.isRegularFile(path)) {
            return new TextPart("[图片已不存在：" + image.name() + "]");
        }
        try {
            byte[] bytes = Files.readAllBytes(path);
            ImageFiles.Inspection info = ImageFiles.inspect(bytes);
            if (!info.valid()) {
                return new TextPart("[图片数据损坏或无法解码，已跳过：" + image.name() + "（" + info.reason() + "）]");
            }
            boolean oversizedDim = Math.max(info.width(), info.height()) > MAX_INLINE_IMAGE_DIMENSION;
            if (!info.needsTranscode() && !oversizedDim && bytes.length <= softLimitBytes) {
                return new ImagePart(info.detectedMime(), Base64.getEncoder().encodeToString(bytes));
            }
            ImageFiles.Normalization norm = ImageFiles.normalize(bytes, MAX_INLINE_IMAGE_DIMENSION, softLimitBytes,
                    hardLimitBytes);
            if (norm.ok()) {
                return new ImagePart(norm.mimeType(), Base64.getEncoder().encodeToString(norm.bytes()));
            }
            return new TextPart("[图片超过单图大小上限且无法自动压缩：" + image.name() + "]");
        } catch (IOException e) {
            throw new ModelClientException(ModelFailureKind.PERMANENT, "读取图片附件失败：" + image.name(), e);
        }
    }

    static long retryAfterMs(HttpHeaders headers) {
        return ModelHttpRetryHeaders.retryAfterMs(headers, Instant.now());
    }

    static long retryAfterMs(HttpHeaders headers, Instant now) {
        return ModelHttpRetryHeaders.retryAfterMs(headers, now);
    }

    static long parseDurationMillis(String raw) {
        return ModelHttpRetryHeaders.parseDurationMillis(raw);
    }

    static String snippet(String body) {
        return Texts.oneLine(SecretScrubber.scrub(body), 300);
    }
}
