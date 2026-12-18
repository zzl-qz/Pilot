package com.pilot.core.model;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 模型 HTTP 请求构造、错误摘要、内容片段和原生协议的公共原语。 */
final class ModelHttp {
    private static final Pattern REJECTED_CACHE_400 = Pattern.compile(
        "(?s).*(unknown|unsupported|unrecognized|unexpected|not allowed|not permitted|extra inputs|invalid|不支持).*");
    private static final Pattern PARAMETER = Pattern.compile("[\"']param(?:eter)?[\"']\\s*:\\s*[\"']([^\"']+)[\"']");
    private static final Pattern UNSUPPORTED = Pattern.compile(
        "(?:unknown|unsupported|unrecogni[sz]ed|unexpected) (?:request )?(?:keyword )?(?:field|parameter|argument)"
            + "(?: supplied)?\\s*:?\\s*[\"'\\x60]([\\w.\\[\\]-]+)[\"'\\x60]"
            + "|unknown (?:field|parameter|argument)|unsupported(?![ _]value)|unrecogni[sz]ed|unexpected (?:field|keyword|argument|parameter)|"
            + "not (?:supported|allowed|permitted)|does not support|extra inputs|extra_forbidden|不支持|未知参数");
    private static final Pattern DURATION_PART = Pattern.compile("(\\d+(?:\\.\\d+)?)(ms|s|m|h)");

    sealed interface ContentPart permits TextPart, ImagePart {}

    record TextPart(String text) implements ContentPart {
    }

    record ImagePart(String mimeType, String base64) implements ContentPart {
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
        Checks.isNotNull(endpoint, () -> new IllegalArgumentException("model endpoint must not be null"));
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

    /** 仅当密钥非空白时附加 Bearer 认证头，避免 Ollama / LM Studio 等免密钥本机服务收到空 Bearer 后返回 401。 */
    static HttpRequest.Builder withBearerAuth(HttpRequest.Builder builder, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey.strip());
        }
        return builder;
    }

    /** 仅当请求头值非空白时附加该头，兼容免密钥本地网关。 */
    static HttpRequest.Builder withHeaderIfPresent(HttpRequest.Builder builder, String name, String value) {
        if (value != null && !value.isBlank()) {
            builder.header(name, value.strip());
        }
        return builder;
    }

    static JsonNode parseJson(ObjectMapper mapper, String body) {
        try {
            return mapper.readTree(body);
        } catch (RuntimeException e) {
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
        boolean limitHit =
            e instanceof BoundedHttp.ResponseLimitException || e instanceof SseReader.LimitExceededException;
        boolean interrupted = Thread.currentThread().isInterrupted() || e instanceof InterruptedIOException;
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
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        return toObjectMap(mapper, parseToolObject(mapper, raw));
    }

    /** 工具参数只能有一个完整对象。重复字段与拼接对象会让不同解析器选中不同的操作目标。 */
    static JsonNode parseToolObject(ObjectMapper mapper, String raw) {
        var reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).with(JsonReadFeature.ALLOW_TRAILING_COMMA);
        try {
            JsonNode parsed = reader.readTree(raw);
            Checks.isTrue(parsed != null && parsed.isObject(),
                () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                    "工具调用参数必须为 JSON 对象：" + snippet(raw)));
            return parsed;
        } catch (ModelClientException e) {
            throw e;
        } catch (RuntimeException primaryFailure) {
            String repaired = repairToolJson(raw);
            if (repaired != null && !repaired.equals(raw)) {
                try {
                    JsonNode parsed = reader.readTree(repaired);
                    if (parsed != null && parsed.isObject()) {
                        return parsed;
                    }
                } catch (RuntimeException ignored) {
                }
            }
            throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用参数不是合法 JSON：" + snippet(raw),
                primaryFailure);
        }
    }

    /** 宽容清理外层 Markdown 代码块及闭合括号后的多余说明文本。 */
    private static String repairToolJson(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.strip();
        if (text.startsWith("```")) {
            int nl = text.indexOf('\n');
            if (nl > 0) {
                text = text.substring(nl + 1).strip();
                if (text.endsWith("```")) {
                    text = text.substring(0, text.length() - 3).strip();
                }
            }
        }
        return extractBalancedJsonObject(text);
    }

    private static String extractBalancedJsonObject(String text) {
        if (!text.startsWith("{")) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    String tail = text.substring(i + 1).stripLeading();
                    if (tail.contains("{") || tail.contains("}") || tail.contains("[") || tail.contains("]")
                        || tail.startsWith(",") || tail.startsWith("\"")) {
                        return null;
                    }
                    return text.substring(0, i + 1);
                }
            }
        }
        return null;
    }

    static Map<String, Object> parseToolArgs(ObjectMapper mapper, JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (node.isObject()) {
            return toObjectMap(mapper, node);
        }
        return parseToolArgs(mapper, node.isString() ? node.asString() : node.toString());
    }

    /** 完整对象偶尔会原样重发，不能合并字符串内部恰巧重复的普通分片。 */
    static void appendToolArguments(StringBuilder arguments, String piece) {
        if (!arguments.isEmpty() && piece.contentEquals(arguments) && piece.stripLeading().startsWith("{")
            && piece.stripTrailing().endsWith("}")) {
            return;
        }
        arguments.append(piece);
    }

    /** 原生协议的调用 ID 关联唯一结果。相同事件只收一次，冲突事件整批交回模型纠正。 */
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
     * 将含图片附件的消息拆分为协议无关的文本/图片片段；不含图片附件时返回空列表，
     * 调用方直接按纯文本发送，避免给不支持多模态的兼容端点发送数组。
     */
    static List<ContentPart> contentParts(Message message) {
        List<Attachment> images = message.attachments().stream().filter(Attachment::image).toList();
        if (images.isEmpty()) {
            return List.of();
        }
        ArrayList<ContentPart> parts = new ArrayList<>();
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
     * 单图内联原始字节软上限（约 3.5 MiB -> Base64 约 4.67 MiB），避免高分辨率截图触发 Anthropic 5 MiB 400 硬拒。
     */
    static final int MAX_INLINE_IMAGE_BYTES = 3_500_000;
    static final int HARD_MAX_IMAGE_BYTES = 5 * 1024 * 1024;
    static final int MAX_INLINE_IMAGE_DIMENSION = ImageFiles.DEFAULT_MAX_DIMENSION;

    /** 图片文件丢失或损坏无法解码时降级为文字占位；真实 MIME 自动纠偏、超限图片缩放转码为 JPEG，避免整段历史发不出去。 */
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
            ImageFiles.Normalization norm =
                ImageFiles.normalize(bytes, MAX_INLINE_IMAGE_DIMENSION, softLimitBytes, hardLimitBytes);
            if (norm.ok()) {
                return new ImagePart(norm.mimeType(), Base64.getEncoder().encodeToString(norm.bytes()));
            }
            return new TextPart("[图片超过单图大小上限且无法自动压缩：" + image.name() + "]");
        } catch (IOException e) {
            throw new ModelClientException(ModelFailureKind.PERMANENT, "读取图片附件失败：" + image.name(), e);
        }
    }

    /**
     * 从响应头解析服务端退避提示（支持 retry-after-ms、Retry-After 秒数/HTTP 日期、
     * x-ratelimit-reset-after、OpenAI x-ratelimit-reset-* 时长、Anthropic anthropic-ratelimit-*-reset）。
     */
    static long retryAfterMs(HttpHeaders headers) {
        return retryAfterMs(headers, Instant.now());
    }

    static long retryAfterMs(HttpHeaders headers, Instant now) {
        if (headers == null) {
            return -1L;
        }
        Instant clock = now == null ? Instant.now() : now;
        // 不在传输层截短服务端的冷却下限。预算不足时由重试策略停止或切换端点。
        long millis = headers.firstValue("retry-after-ms").map(value -> parseNonNegativeMillis(value, 1.0)).orElse(-1L);
        long retryAfter =
            headers.firstValue("retry-after").map(value -> parseRetryAfterValue(value, clock)).orElse(-1L);
        if (millis >= 0 || retryAfter >= 0) {
            return Math.max(millis, retryAfter);
        }
        Optional<String> resetAfter = headers.firstValue("x-ratelimit-reset-after");
        if (resetAfter.isPresent()) {
            long parsed = parseDurationMillis(resetAfter.get());
            if (parsed >= 0) {
                return parsed;
            }
        }
        long openAiReset = parsePairedRateLimitHeaders(headers,
            List.of(new String[] {"x-ratelimit-remaining-requests", "x-ratelimit-reset-requests"},
                new String[] {"x-ratelimit-remaining-tokens", "x-ratelimit-reset-tokens"}),
            ModelHttp::parseDurationMillis);
        if (openAiReset >= 0) {
            return openAiReset;
        }
        long anthropicReset = parsePairedRateLimitHeaders(headers, List.of(
            new String[] {"anthropic-ratelimit-requests-remaining", "anthropic-ratelimit-requests-reset"},
            new String[] {"anthropic-ratelimit-tokens-remaining", "anthropic-ratelimit-tokens-reset"},
            new String[] {"anthropic-ratelimit-input-tokens-remaining", "anthropic-ratelimit-input-tokens-reset"},
            new String[] {"anthropic-ratelimit-output-tokens-remaining", "anthropic-ratelimit-output-tokens-reset"}),
            raw -> parseIsoInstantDelayMs(raw, clock));
        if (anthropicReset >= 0) {
            return anthropicReset;
        }
        return -1L;
    }

    private static long parsePairedRateLimitHeaders(HttpHeaders headers, List<String[]> pairs,
        ToLongFunction<String> parser) {
        long exhaustedDelay = -1L;
        long fallbackDelay = -1L;
        for (String[] pair : pairs) {
            Optional<String> reset = headers.firstValue(pair[1]);
            if (reset.isEmpty()) {
                continue;
            }
            long delay = parser.applyAsLong(reset.get());
            if (delay < 0) {
                continue;
            }
            Optional<String> remaining = headers.firstValue(pair[0]);
            if (remaining.isPresent() && "0".equals(remaining.get().strip())) {
                exhaustedDelay = Math.max(exhaustedDelay, delay);
            } else if (remaining.isEmpty()) {
                fallbackDelay = Math.max(fallbackDelay, delay);
            }
        }
        return exhaustedDelay >= 0 ? exhaustedDelay : fallbackDelay;
    }

    static long parseDurationMillis(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1L;
        }
        long numericSeconds = parseNonNegativeMillis(raw, 1_000.0);
        if (numericSeconds >= 0) {
            return numericSeconds;
        }
        String text = raw.strip().toLowerCase(Locale.ROOT);
        Matcher matcher = DURATION_PART.matcher(text);
        int cursor = 0;
        double totalMs = 0.0;
        boolean matched = false;
        while (matcher.find()) {
            if (matcher.start() != cursor) {
                return -1L;
            }
            matched = true;
            cursor = matcher.end();
            double value;
            try {
                value = Double.parseDouble(matcher.group(1));
            } catch (NumberFormatException ignored) {
                return -1L;
            }
            if (Double.isNaN(value) || Double.isInfinite(value) || value < 0) {
                return -1L;
            }
            double unitMs = switch (matcher.group(2)) {
                case "ms" -> 1.0;
                case "s" -> 1_000.0;
                case "m" -> 60_000.0;
                case "h" -> 3_600_000.0;
                default -> 0.0;
            };
            totalMs += value * unitMs;
        }
        if (!matched || cursor != text.length()) {
            return -1L;
        }
        return (long)Math.ceil(totalMs);
    }

    private static long parseIsoInstantDelayMs(String raw, Instant now) {
        if (raw == null || raw.isBlank()) {
            return -1L;
        }
        String text = raw.strip();
        try {
            Instant target = Instant.parse(text);
            return Math.max(0L, Duration.between(now, target).toMillis());
        } catch (DateTimeParseException ignored) {
            try {
                Instant target = OffsetDateTime.parse(text).toInstant();
                return Math.max(0L, Duration.between(now, target).toMillis());
            } catch (DateTimeParseException ignoredAgain) {
                return -1L;
            }
        }
    }

    private static long parseRetryAfterValue(String raw, Instant now) {
        long seconds = parseNonNegativeMillis(raw, 1_000.0);
        if (seconds >= 0) {
            return seconds;
        }
        try {
            Instant target = ZonedDateTime.parse(raw.strip(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0L, Duration.between(now == null ? Instant.now() : now, target).toMillis());
        } catch (DateTimeParseException ignored) {
            return -1L;
        }
    }

    private static long parseNonNegativeMillis(String raw, double multiplier) {
        if (raw == null || raw.isBlank()) {
            return -1L;
        }
        try {
            double value = Double.parseDouble(raw.strip());
            if (Double.isNaN(value) || Double.isInfinite(value) || value < 0) {
                return -1L;
            }
            return (long)Math.ceil(value * multiplier);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    static String snippet(String body) {
        return Texts.oneLine(SecretScrubber.scrub(body), 300);
    }
}
