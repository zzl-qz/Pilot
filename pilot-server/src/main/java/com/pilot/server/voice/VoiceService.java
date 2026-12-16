package com.pilot.server.voice;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.ApiStatus;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.store.SettingsStore;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/** 只在用户完成录音后上传；密钥留在服务端，音频不持久保存、不写日志。支持本地离线 Whisper 引擎与云端回退。 */
@Service
@Slf4j
public class VoiceService {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /** 上传音频并等转写结果的上限。 */
    private static final Duration TRANSCRIBE_TIMEOUT = Duration.ofSeconds(60);
    private final ModelSettings models;
    private final SettingsStore store;
    private final ObjectMapper mapper;
    private final HttpClient client;
    private final String defaultModel;
    private final String defaultMode;
    private final VoiceLimits limits;
    private final LocalWhisperTranscriber localTranscriber;

    public VoiceService(ModelSettings models, SettingsStore store, ObjectMapper mapper, VoiceLimits limits,
        String defaultModel) {
        this(models, store, mapper, limits, defaultModel, "auto", LocalWhisperTranscriber.disabled());
    }

    @Autowired
    public VoiceService(ModelSettings models, SettingsStore store, ObjectMapper mapper, VoiceLimits limits,
        @Value("${pilot.voice.model:gpt-4o-mini-transcribe}") String defaultModel,
        @Value("${pilot.voice.mode:auto}") String defaultMode, LocalWhisperTranscriber localTranscriber) {
        this.models = models;
        this.store = store;
        this.mapper = mapper;
        this.defaultModel = defaultModel;
        this.defaultMode = normalizeDefaultMode(defaultMode);
        this.limits = limits;
        this.localTranscriber = localTranscriber == null ? LocalWhisperTranscriber.disabled() : localTranscriber;
        client =
            HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    VoiceLimits limits() {
        return limits;
    }

    /**
     * @param effectiveEndpoint     实际会请求的转写地址，界面直接显示，避免「配了却不知道打到哪」
     * @param mode                  识别方式：{@code auto}（默认，本地优先并平滑回退云端）/ {@code local}（仅本地离线）/
     *                              {@code cloud} / {@code server}（仅 HTTP 转写接口）/ {@code browser}（浏览器原生免密钥）
     * @param localEndpoint         当前转写端点是否指向本机回环（如本地 whisper.cpp / faster-whisper，无需 API Key）
     * @param localWhisperAvailable 本机离线 Whisper CLI 与模型是否已就绪（零 API Key）
     * @param localWhisperEngine    已就绪的本地引擎名称（如 {@code whisper.cpp} / {@code openai-whisper}）
     * @param localWhisperGuidance  未就绪时的跨平台安装与配置指引
     */
    public record Settings(String endpoint, String model, boolean apiKeySet, String effectiveEndpoint, String mode,
        boolean localEndpoint, boolean localWhisperAvailable, String localWhisperEngine, String localWhisperGuidance) {
        public Settings(String endpoint, String model, boolean apiKeySet, String effectiveEndpoint) {
            this(endpoint, model, apiKeySet, effectiveEndpoint, "auto", isLoopbackEndpoint(effectiveEndpoint), false,
                "", "");
        }

        public Settings(String endpoint, String model, boolean apiKeySet, String effectiveEndpoint, String mode,
            boolean localEndpoint) {
            this(endpoint, model, apiKeySet, effectiveEndpoint, mode, localEndpoint, false, "", "");
        }
    }

    public record Update(String endpoint, String model, String apiKey, Boolean clearApiKey, String mode) {
        public Update(String endpoint, String model, String apiKey, Boolean clearApiKey) {
            this(endpoint, model, apiKey, clearApiKey, null);
        }
    }

    public synchronized Settings settings() {
        String configured = store.find("voice.endpoint").orElse("");
        String effective = effectiveEndpoint(configured);
        LocalWhisperTranscriber.Availability local = localTranscriber.availability();
        return new Settings(configured, model(), !key().isBlank(), effective, mode(), isLoopbackEndpoint(effective),
            local.available(), local.engine(), local.guidance());
    }

    /** 留空时沿用聊天端点，把 /chat/completions 换成 /audio/transcriptions。 */
    private String effectiveEndpoint(String configured) {
        try {
            var chat = models.snapshot();
            return transcriptionEndpoint(configured.isBlank() ? chat.endpoint() : configured).toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    public synchronized Settings update(Update update) {
        Checks.isNotNull(update, () -> new IllegalArgumentException("语音配置不能为空"));
        String endpoint = update.endpoint() == null ? settings().endpoint() : update.endpoint().strip();
        if (!endpoint.isBlank()) {
            transcriptionEndpoint(endpoint);
        }
        String model = update.model() == null || update.model().isBlank() ? model() : update.model().strip();
        Checks.isTrue(model.matches("[\\w./:@-]{1,200}"), () -> new IllegalArgumentException("语音模型名称格式不正确"));
        String mode = normalizeMode(update.mode() == null || update.mode().isBlank() ? mode() : update.mode());
        String key = Boolean.TRUE.equals(update.clearApiKey()) ? ""
            : update.apiKey() == null || update.apiKey().isBlank() ? key() : update.apiKey().strip();
        store.saveAll(
            Map.of("voice.endpoint", endpoint, "voice.model", model, "voice.api-key", key, "voice.mode", mode));
        return settings();
    }

    private String model() {
        return store.find("voice.model").orElse(defaultModel);
    }

    private String key() {
        return store.find("voice.api-key").orElse("");
    }

    private String mode() {
        String raw = store.find("voice.mode").orElse(defaultMode).strip().toLowerCase(Locale.ROOT);
        return isSupportedMode(raw) ? raw : defaultMode;
    }

    private static String normalizeDefaultMode(String raw) {
        String value = raw == null ? "auto" : raw.strip().toLowerCase(Locale.ROOT);
        return isSupportedMode(value) ? value : "auto";
    }

    private static boolean isSupportedMode(String value) {
        return "auto".equals(value) || "local".equals(value) || "cloud".equals(value) || "browser".equals(value)
            || "server".equals(value);
    }

    private static String normalizeMode(String raw) {
        String value = raw == null ? "auto" : raw.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(isSupportedMode(value),
            () -> new IllegalArgumentException("语音识别方式只支持 auto / local / cloud / browser / server：" + raw));
        return value;
    }

    public static boolean isLoopbackEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return false;
        }
        try {
            String host = URI.create(endpoint.strip()).getHost();
            if (host == null) {
                return false;
            }
            String lower = host.toLowerCase(Locale.ROOT);
            return "localhost".equals(lower) || "127.0.0.1".equals(lower) || "::1".equals(lower)
                || "[::1]".equals(lower);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 同一提供商内解析，不把聊天模型的凭据转发到另一家服务；兼容本地 whisper.cpp 的 /inference 路由。 */
    public static URI transcriptionEndpoint(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("语音端点不是有效 URL");
        }
        Checks.isTrue(
            uri.getHost() != null
                && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                && uri.getUserInfo() == null && uri.getRawQuery() == null && uri.getFragment() == null,
            () -> new IllegalArgumentException("语音端点应为不含凭据、查询参数的 HTTP/HTTPS 地址"));
        String path = uri.getRawPath().replaceAll("/+$", "");
        if (!path.endsWith("/audio/transcriptions") && !path.endsWith("/inference")) {
            path = path.replaceFirst("/(chat/completions|responses)$", "");
            if (path.isEmpty()) {
                path = "/v1";
            }
            path += "/audio/transcriptions";
        }
        return URI.create(uri.getScheme() + "://" + uri.getRawAuthority() + path);
    }

    record TranscriptionResult(String text, String rawText, boolean contextApplied) {
    }

    public String transcribe(byte[] audio, String contentType) {
        return transcribe(audio, contentType, null, List.of());
    }

    public String transcribe(byte[] audio, String contentType, String contextPrompt, List<String> terms) {
        return transcribeDetailed(audio, contentType, contextPrompt, terms).text();
    }

    TranscriptionResult transcribeDetailed(byte[] audio, String contentType, String contextPrompt, List<String> terms) {
        Checks.isTrue(audio != null && audio.length > 0, () -> new IllegalArgumentException("录音为空，请重新录音"));
        Checks.isTrue(!limits.exceedsUploadLimit(audio.length),
            () -> new IllegalArgumentException(limits.uploadLimitMessage()));
        String mime = contentType == null ? "" : contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        String extension = resolveAudioExtension(mime);
        String safePrompt = VoiceContextBuilder.sanitizePrompt(contextPrompt);
        String activeMode = mode();

        if ("local".equals(activeMode)) {
            return transcribeViaLocal(audio, extension, safePrompt, terms);
        }
        if ("cloud".equals(activeMode) || "server".equals(activeMode)) {
            return transcribeViaCloud(audio, mime, extension, safePrompt, terms);
        }

        // auto（或回落后端的 browser 模式）：优先本地离线 Whisper（零 API Key），不可用或失败时按配置平滑回退云端。
        LocalWhisperTranscriber.Availability localStatus = localTranscriber.availability();
        if (localStatus.available()) {
            try {
                return transcribeViaLocal(audio, extension, safePrompt, terms);
            } catch (VoiceException localFailure) {
                ProviderConfig cloudFallback = resolveCloudConfigOrNull();
                if (canUseCloudEndpoint(cloudFallback)) {
                    log.warn("本地离线 Whisper 转写失败，平滑回退云端转写端点 {}：{}", cloudFallback.endpoint(), localFailure.getMessage());
                    return transcribeViaCloud(audio, mime, extension, safePrompt, terms);
                }
                throw localFailure;
            }
        }

        ProviderConfig cloudConfig = resolveCloudConfigOrNull();
        if (canUseCloudEndpoint(cloudConfig)) {
            return transcribeViaCloud(audio, mime, extension, safePrompt, terms);
        }
        throw new VoiceException("未配置云端语音 API Key，且" + localStatus.reason() + "。" + localStatus.guidance());
    }

    private TranscriptionResult transcribeViaLocal(byte[] audio, String extension, String safePrompt,
        List<String> terms) {
        String rawText = localTranscriber.transcribe(audio, extension, safePrompt);
        String corrected = VoiceContextBuilder.applyGlossaryCorrection(rawText, terms);
        return new TranscriptionResult(corrected, rawText, !safePrompt.isBlank());
    }

    private TranscriptionResult transcribeViaCloud(byte[] audio, String mime, String extension, String safePrompt,
        List<String> terms) {
        ProviderConfig config = resolveProviderConfig();
        String boundary = "pilot-voice-" + UUID.randomUUID();
        try {
            byte[] payload = buildMultipartBody(boundary, config.model(), safePrompt, extension, mime, audio);
            var request = HttpRequest.newBuilder(config.endpoint()).timeout(TRANSCRIBE_TIMEOUT).header("Content-Type",
                "multipart/form-data; boundary=" + boundary);
            if (config.apiKey() != null && !config.apiKey().isBlank()) {
                request.header("Authorization", "Bearer " + config.apiKey());
            }
            var response = client.send(request.POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build(),
                HttpResponse.BodyHandlers.ofInputStream());
            byte[] result;
            try (var input = response.body()) {
                result = input.readNBytes(256 * 1024 + 1);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw upstreamFailure(response.statusCode(), config, result);
            }
            String rawText = parseTranscriptionText(result);
            String corrected = VoiceContextBuilder.applyGlossaryCorrection(rawText, terms);
            return new TranscriptionResult(corrected, rawText, !safePrompt.isBlank());
        } catch (HttpTimeoutException e) {
            throw new VoiceException("语音转写超时，请重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VoiceException("语音转写已取消");
        } catch (IOException e) {
            throw new VoiceException("无法连接语音服务，请检查端点或网络后重试");
        }
    }

    private ProviderConfig resolveCloudConfigOrNull() {
        try {
            return resolveProviderConfig();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean canUseCloudEndpoint(ProviderConfig config) {
        if (config == null || config.endpoint() == null) {
            return false;
        }
        return (config.apiKey() != null && !config.apiKey().isBlank())
            || isLoopbackEndpoint(config.endpoint().toString());
    }

    private static String resolveAudioExtension(String mime) {
        return switch (mime) {
            case "audio/webm" -> "webm";
            case "audio/mp4", "audio/x-m4a" -> "mp4";
            case "audio/ogg" -> "ogg";
            case "audio/wav", "audio/x-wav" -> "wav";
            default -> throw new IllegalArgumentException("不支持的录音格式，请使用 WebM、MP4、Ogg 或 WAV");
        };
    }

    private synchronized ProviderConfig resolveProviderConfig() {
        var chat = models.snapshot();
        String configured = settings().endpoint();
        URI endpoint = transcriptionEndpoint(configured.isBlank() ? chat.endpoint() : configured);
        // 独立服务必须填写自己的 Key；不默认复制聊天服务的密钥。
        String apiKey = key().isBlank() && configured.isBlank() ? chat.apiKey() : key();
        return new ProviderConfig(endpoint, apiKey, model());
    }

    private static byte[] buildMultipartBody(String boundary, String model, String prompt, String extension,
        String mime, byte[] audio) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream(audio.length + prompt.length() + 1024);
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n" + model + "\r\n")
            .getBytes(StandardCharsets.UTF_8));
        if (!prompt.isBlank()) {
            body.write(
                ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"prompt\"\r\n\r\n" + prompt + "\r\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"recording."
            + extension + "\"\r\nContent-Type: " + mime + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(audio);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return body.toByteArray();
    }

    private VoiceException upstreamFailure(int statusCode, ProviderConfig config, byte[] result) {
        // 中转站的 503 通常是「没有该模型的渠道」，把上游原因带出来才排查得动。
        String upstream = upstreamError(result);
        log.warn("语音转写失败：HTTP {}，端点 {}，模型 {}{}", statusCode, config.endpoint(), config.model(),
            upstream.isBlank() ? "" : "，上游：" + upstream);
        return new VoiceException(withUpstream(switch (statusCode) {
            case 401, 403 -> "语音服务鉴权失败，请检查设置中的语音 API Key";
            case 404, 405 -> "当前服务不支持语音转写，请在设置 → 模型 → 语音输入中配置支持转写的端点和模型";
            // 中转/兼容网关常常没有 /audio/transcriptions 这条路由，或该模型没有可用渠道。
            case 500, 502, 503, 504 -> "语音服务不可用（HTTP " + statusCode + "）。端点可能不提供转写能力，请在设置 → 模型 → 语音输入中配置独立的转写端点与模型";
            case 429 -> "语音服务请求过多或额度不足，请稍后重试";
            default -> "语音服务未能完成转写（HTTP " + statusCode + "），请检查语音模型配置后重试";
        }, upstream));
    }

    private String parseTranscriptionText(byte[] result) {
        Checks.isTrue(result.length <= 256 * 1024, () -> new VoiceException("语音服务返回内容过大，请缩短录音后重试"));
        String text;
        try {
            text = mapper.readTree(result).path("text").asText("").strip();
        } catch (RuntimeException e) {
            throw new VoiceException("语音服务返回格式不正确，请检查转写端点");
        }
        Checks.isTrue(!text.isEmpty(), () -> new VoiceException("没有识别到文字，请重试或重新录音"));
        Checks.isTrue(text.length() <= 20000, () -> new VoiceException("转写文字过长，请缩短录音后重试"));
        return text;
    }

    private record ProviderConfig(URI endpoint, String apiKey, String model) {
    }

    /** 上游报错原因：OpenAI 风格 {@code {"error":{"message":…}}} 和 one-api/new-api 的 {@code {"message":…}} 都覆盖。 */
    private String upstreamError(byte[] body) {
        if (body.length == 0) {
            return "";
        }
        try {
            var node = mapper.readTree(body);
            String text = node.path("error").path("message").asText("");
            if (text.isBlank()) {
                text = node.path("message").asText("");
            }
            text = text.strip().replaceAll("\\s+", " ");
            return text.length() > 120 ? text.substring(0, 120) + "…" : text;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String withUpstream(String message, String upstream) {
        return upstream.isBlank() ? message : message + "（上游： " + upstream + "）";
    }

    @ApiStatus(value = 502, fallback = "语音转写服务调用失败")
    public static class VoiceException extends RuntimeException {
        public VoiceException(String message) {
            super(message);
        }
    }
}
