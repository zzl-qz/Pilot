package com.pilot.core.model;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import com.pilot.core.http.BoundedHttp;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.model.diagnostics.ModelRequestDumper;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.provider.SseReader;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 模型 HTTP 请求构造、错误摘要、内容片段和原生协议的公共原语。 */
final class ModelHttp {
    private static final Pattern REJECTED_CACHE_400 = Pattern.compile(
        "(?s).*(unknown|unsupported|unrecognized|unexpected|not allowed|not permitted|extra inputs|invalid|不支持).*");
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
        ModelRequestDumper.recordIfEnabled(endpoint, mapper, ordered);
        return HttpRequest.newBuilder(endpoint).header("Content-Type", "application/json").timeout(timeout)
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(ordered), StandardCharsets.UTF_8));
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
        return wrapIo(e, "模型请求失败：" + e.getMessage());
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
        try {
            JsonNode parsed = mapper.readTree(raw);
            Checks.isTrue(parsed != null && parsed.isObject(),
                () -> new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                    "工具调用参数必须为 JSON 对象：" + snippet(raw)));
            return toObjectMap(mapper, parsed);
        } catch (ModelClientException e) {
            throw e;
        } catch (RuntimeException primaryFailure) {
            String repaired = repairToolJson(raw);
            if (repaired != null) {
                try {
                    JsonNode parsed = mapper.readTree(repaired);
                    if (parsed != null && parsed.isObject()) {
                        return toObjectMap(mapper, parsed);
                    }
                } catch (RuntimeException ignored) {
                }
            }
            throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL, "工具调用参数不是合法 JSON：" + snippet(raw),
                primaryFailure);
        }
    }

    /** 宽容清理本地/小模型常见格式瑕疵：外层 Markdown 代码块、对象/数组尾逗号及闭合括号后的多余说明文本。 */
    static String repairToolJson(String raw) {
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
        String extracted = extractBalancedJsonObject(text);
        if (extracted == null) {
            return null;
        }
        return stripTrailingCommas(extracted);
    }

    private static String extractBalancedJsonObject(String text) {
        int start = text.indexOf('{');
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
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
                    return text.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static String stripTrailingCommas(String json) {
        StringBuilder out = new StringBuilder(json.length());
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                out.append(c);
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
                out.append(c);
                continue;
            }
            if (c == ',') {
                int j = i + 1;
                while (j < json.length() && Character.isWhitespace(json.charAt(j))) {
                    j++;
                }
                if (j < json.length() && (json.charAt(j) == '}' || json.charAt(j) == ']')) {
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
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
    private static final int[] IMAGE_SCALE_DIMENSIONS = {2048, 1536, 1024, 768};
    private static final float[] IMAGE_JPEG_QUALITIES = {0.82f, 0.72f, 0.60f, 0.50f};

    /** 图片文件丢失时降级为文字占位；超大图片自动缩放压缩为 JPEG，避免整段历史发不出去。 */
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
            if (bytes.length <= softLimitBytes) {
                return new ImagePart(image.mimeType(), Base64.getEncoder().encodeToString(bytes));
            }
            byte[] compressed = compressLargeImage(bytes, softLimitBytes);
            if (compressed != null && compressed.length <= hardLimitBytes) {
                return new ImagePart("image/jpeg", Base64.getEncoder().encodeToString(compressed));
            }
            if (bytes.length <= hardLimitBytes) {
                return new ImagePart(image.mimeType(), Base64.getEncoder().encodeToString(bytes));
            }
            return new TextPart("[图片超过单图大小上限且无法自动压缩：" + image.name() + "]");
        } catch (IOException e) {
            throw new ModelClientException(ModelFailureKind.PERMANENT, "读取图片附件失败：" + image.name(), e);
        }
    }

    private static byte[] compressLargeImage(byte[] rawBytes, int targetBytes) {
        try {
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(rawBytes));
            if (source == null || source.getWidth() <= 0 || source.getHeight() <= 0) {
                return null;
            }
            byte[] best = null;
            for (int i = 0; i < IMAGE_SCALE_DIMENSIONS.length; i++) {
                int maxDim = IMAGE_SCALE_DIMENSIONS[i];
                BufferedImage scaled = scaleToRgb(source, maxDim);
                byte[] jpeg = encodeJpeg(scaled, IMAGE_JPEG_QUALITIES[i]);
                if (jpeg != null) {
                    if (best == null || jpeg.length < best.length) {
                        best = jpeg;
                    }
                    if (jpeg.length <= targetBytes) {
                        return jpeg;
                    }
                }
            }
            return best;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static BufferedImage scaleToRgb(BufferedImage source, int maxDimension) {
        int width = source.getWidth();
        int height = source.getHeight();
        double ratio = Math.min(1.0, (double)maxDimension / Math.max(width, height));
        int targetWidth = Math.max(1, (int)Math.round(width * ratio));
        int targetHeight = Math.max(1, (int)Math.round(height * ratio));
        BufferedImage rgb = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, targetWidth, targetHeight);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        } finally {
            g.dispose();
        }
        return rgb;
    }

    private static byte[] encodeJpeg(BufferedImage image, float quality) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            return null;
        }
        ImageWriter writer = writers.next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream stream = new MemoryCacheImageOutputStream(out)) {
            writer.setOutput(stream);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
            }
            writer.write(null, new IIOImage(image, null, null), param);
            stream.flush();
            return out.toByteArray();
        } finally {
            writer.dispose();
        }
    }

    /** 服务端 Retry-After 提示上限（2 分钟），防止异常网关返回超大值卡死重试。 */
    static final long MAX_RETRY_AFTER_MS = 120_000L;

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
        Optional<String> millis = headers.firstValue("retry-after-ms");
        if (millis.isPresent()) {
            long parsed = parseNonNegativeMillis(millis.get(), 1.0);
            if (parsed >= 0) {
                return Math.min(MAX_RETRY_AFTER_MS, parsed);
            }
        }
        Optional<String> retryAfter = headers.firstValue("retry-after");
        if (retryAfter.isPresent()) {
            long parsed = parseRetryAfterValue(retryAfter.get(), clock);
            if (parsed >= 0) {
                return Math.min(MAX_RETRY_AFTER_MS, parsed);
            }
        }
        Optional<String> resetAfter = headers.firstValue("x-ratelimit-reset-after");
        if (resetAfter.isPresent()) {
            long parsed = parseDurationMillis(resetAfter.get());
            if (parsed >= 0) {
                return Math.min(MAX_RETRY_AFTER_MS, parsed);
            }
        }
        long openAiReset = parsePairedRateLimitHeaders(headers,
            List.of(new String[] {"x-ratelimit-remaining-requests", "x-ratelimit-reset-requests"},
                new String[] {"x-ratelimit-remaining-tokens", "x-ratelimit-reset-tokens"}),
            ModelHttp::parseDurationMillis);
        if (openAiReset >= 0) {
            return Math.min(MAX_RETRY_AFTER_MS, openAiReset);
        }
        long anthropicReset = parsePairedRateLimitHeaders(headers, List.of(
            new String[] {"anthropic-ratelimit-requests-remaining", "anthropic-ratelimit-requests-reset"},
            new String[] {"anthropic-ratelimit-tokens-remaining", "anthropic-ratelimit-tokens-reset"},
            new String[] {"anthropic-ratelimit-input-tokens-remaining", "anthropic-ratelimit-input-tokens-reset"},
            new String[] {"anthropic-ratelimit-output-tokens-remaining", "anthropic-ratelimit-output-tokens-reset"}),
            raw -> parseIsoInstantDelayMs(raw, clock));
        if (anthropicReset >= 0) {
            return Math.min(MAX_RETRY_AFTER_MS, anthropicReset);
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
            } else {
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
