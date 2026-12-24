package com.pilot.server.voice;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.ApiStatus;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.store.SettingsStore;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * 语音转写编排服务：管理语音配置持久化、本地离线 Whisper 与云端回退路由。
 * 仅在用户完成录音后上传，密钥留在服务端，音频不落盘、不写日志；HTTP 上传细节委托给 {@link VoiceCloudClient}。
 */
@Service
@Slf4j
public class VoiceService {

    private static final Pattern MODEL_NAME_PATTERN = Pattern.compile("[\\w./:@-]{1,200}"); // 语音模型名称字符白名单
    private static final Pattern TRAILING_SLASHES = Pattern.compile("/+$"); // 端点末尾冗余斜杠
    private static final Pattern CHAT_ENDPOINT_SUFFIX =
        Pattern.compile("/(?:chat/completions|responses)$"); // 聊天接口路径后缀

    private final ModelSettings models; // 聊天模型配置（语音端点留空时沿用其端点与密钥）
    private final SettingsStore store; // 持久化设置存储
    private final String defaultModel; // 默认语音转写模型名
    private final String defaultMode; // 默认语音识别模式
    private final VoiceLimits limits; // 录音大小与时长限额
    private final LocalWhisperTranscriber localTranscriber; // 本机离线 Whisper 引擎
    private final VoiceCloudClient cloudClient; // 远端/本机 HTTP 转写客户端

    public VoiceService(ModelSettings models, SettingsStore store, ObjectMapper mapper, VoiceLimits limits,
        String defaultModel) {
        this(models, store, mapper, limits, defaultModel, "auto", LocalWhisperTranscriber.disabled());
    }

    @Autowired
    public VoiceService(ModelSettings models, SettingsStore store, ObjectMapper mapper, VoiceLimits limits,
        @Value("${pilot.voice.model:gpt-4o-mini-transcribe}") String defaultModel,
        @Value("${pilot.voice.mode:auto}") String defaultMode, LocalWhisperTranscriber localTranscriber) {
        this.models = Checks.isNotNull(models, "models 不能为空");
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.limits = Checks.isNotNull(limits, "limits 不能为空");
        this.defaultModel = Checks.isNotNull(defaultModel, "defaultModel 不能为空");
        this.defaultMode = normalizeDefaultMode(defaultMode);
        this.localTranscriber = localTranscriber == null ? LocalWhisperTranscriber.disabled() : localTranscriber;
        this.cloudClient = new VoiceCloudClient(Checks.isNotNull(mapper, "mapper 不能为空"));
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

    @Getter
    static class TranscriptionResult {
        private final String text; // 经术语纠偏后的最终文本
        private final String rawText; // 转写引擎返回的原始文本
        private final boolean contextApplied; // 是否携带上下文提示词

        TranscriptionResult(String text, String rawText, boolean contextApplied) {
            this.text = text;
            this.rawText = rawText;
            this.contextApplied = contextApplied;
        }
    }

    /** 同时返回用户填写的地址和实际使用的地址，密钥只说明有没有设置。 */
    public synchronized Settings settings() {
        String configured = configuredEndpoint();
        String effective = effectiveEndpoint(configured);
        LocalWhisperTranscriber.Availability local = localTranscriber.availability();
        return new Settings(configured, model(), !key().isBlank(), effective, mode(), isLoopbackEndpoint(effective),
            local.available(), local.engine(), local.guidance());
    }

    /** 先检查各项设置再一次保存，表单没传的字段沿用原值。 */
    public synchronized Settings update(Update update) {
        Checks.isNotNull(update, "语音配置不能为空");
        String endpoint = update.endpoint() == null ? configuredEndpoint() : update.endpoint().strip();
        // 允许留空以沿用聊天服务的地址，填了就要能转换成有效的转写地址。
        if (!endpoint.isBlank()) {
            transcriptionEndpoint(endpoint);
        }
        String model = update.model() == null || update.model().isBlank() ? model() : update.model().strip();
        Checks.isTrue(MODEL_NAME_PATTERN.matcher(model).matches(), "语音模型名称格式不正确");
        String mode = normalizeMode(update.mode() == null || update.mode().isBlank() ? mode() : update.mode());
        // 页面可能留空密钥输入框，只有明确要求清除时才删掉旧值。
        String key = Boolean.TRUE.equals(update.clearApiKey()) ? ""
            : update.apiKey() == null || update.apiKey().isBlank() ? key() : update.apiKey().strip();
        store.saveAll(
            Map.of("voice.endpoint", endpoint, "voice.model", model, "voice.api-key", key, "voice.mode", mode));
        return settings();
    }

    /** 只把明确写出的本机回环地址视为可以免密钥尝试的服务。 */
    public static boolean isLoopbackEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return false;
        }
        try {
            // 只看解析出来的主机名，避免路径里出现 localhost 就把远程服务当成本机。
            String host = URI.create(endpoint.strip()).getHost();
            if (host == null) {
                return false;
            }
            // IPv6 的回环地址兼容带方括号和不带方括号的写法。
            String lower = host.toLowerCase(Locale.ROOT);
            return "localhost".equals(lower) || "127.0.0.1".equals(lower) || "::1".equals(lower)
                || "[::1]".equals(lower);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 同一提供商内解析转写路径，不把聊天凭据转发到另一家服务；兼容本地 whisper.cpp 的 /inference 路由 */
    public static URI transcriptionEndpoint(String value) {
        URI uri;
        try {
            uri = URI.create(Checks.isNotNull(value, "语音端点不能为空"));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("语音端点不是有效 URL");
        }
        // 后面要替换接口路径，地址里不能夹带账号密码、查询参数或片段。
        Checks.isTrue(
            uri.getHost() != null
                && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                && uri.getUserInfo() == null && uri.getRawQuery() == null && uri.getFragment() == null,
            "语音端点应为不含凭据、查询参数的 HTTP/HTTPS 地址");
        String rawPath = uri.getRawPath();
        String path = rawPath == null ? "" : TRAILING_SLASHES.matcher(rawPath).replaceAll("");
        // 已经填了转写接口或推理接口时直接沿用，避免再追加一遍路径。
        if (path.endsWith("/audio/transcriptions") || path.endsWith("/inference")) {
            return URI.create(uri.getScheme() + "://" + uri.getRawAuthority() + path);
        }
        // 复用聊天地址时只换掉接口后缀，保留网关自定义的路径前缀。
        path = CHAT_ENDPOINT_SUFFIX.matcher(path).replaceFirst("");
        if (path.isEmpty()) path = "/v1";
        return URI.create(uri.getScheme() + "://" + uri.getRawAuthority() + path + "/audio/transcriptions");
    }

    public String transcribe(byte[] audio, String contentType) {
        return transcribe(audio, contentType, null, List.of());
    }

    public String transcribe(byte[] audio, String contentType, String contextPrompt, List<String> terms) {
        return transcribeDetailed(audio, contentType, contextPrompt, terms).getText();
    }

    /** 根据用户选择的识别方式处理录音，只有允许自动选择时才尝试其他服务。 */
    TranscriptionResult transcribeDetailed(byte[] audio, String contentType, String contextPrompt, List<String> terms) {
        // 1. 校验录音体积与音频格式，并清理上下文提示词
        Checks.isTrue(audio != null && audio.length > 0, "录音为空，请重新录音");
        Checks.isTrue(!limits.exceedsUploadLimit(audio.length), limits.uploadLimitMessage());
        String mime = extractMimeType(contentType);
        String extension = resolveAudioExtension(mime);
        String safePrompt = VoiceContextBuilder.sanitizePrompt(contextPrompt);
        String activeMode = mode();

        // 2. 显式模式直接路由到对应通道，不做跨通道回退
        if ("local".equals(activeMode)) {
            return transcribeViaLocal(audio, extension, safePrompt, terms);
        }
        if ("cloud".equals(activeMode) || "server".equals(activeMode)) {
            return transcribeViaCloud(audio, mime, extension, safePrompt, terms);
        }

        // 3. auto（或回落后端的 browser 模式）：优先本地离线 Whisper，失败或未就绪时平滑回退云端
        LocalWhisperTranscriber.Availability localStatus = localTranscriber.availability();
        if (localStatus.available()) return transcribeLocalWithCloudFallback(audio, mime, extension, safePrompt, terms);

        VoiceCloudClient.Target cloudTarget = resolveCloudTargetOrNull();
        if (canUseCloudEndpoint(cloudTarget)) return transcribeViaCloud(audio, mime, extension, safePrompt, terms);
        throw new VoiceException("未配置云端语音 API Key，且" + localStatus.reason() + "。" + localStatus.guidance());
    }

    /** 本机转写报错后先看备用服务是否可用，没法切换时保留最初的错误。 */
    private TranscriptionResult transcribeLocalWithCloudFallback(byte[] audio, String mime, String extension,
        String safePrompt, List<String> terms) {
        try {
            return transcribeViaLocal(audio, extension, safePrompt, terms);
        } catch (VoiceException localFailure) {
            VoiceCloudClient.Target cloudFallback = resolveCloudTargetOrNull();
            if (!canUseCloudEndpoint(cloudFallback)) throw localFailure;
            log.warn("本地离线 Whisper 转写失败，平滑回退云端转写端点 {}：{}", cloudFallback.getEndpoint(),
                localFailure.getMessage());
            return transcribeViaCloud(audio, mime, extension, safePrompt, terms);
        }
    }

    private TranscriptionResult transcribeViaLocal(byte[] audio, String extension, String safePrompt,
        List<String> terms) {
        String rawText = localTranscriber.transcribe(audio, extension, safePrompt);
        String corrected = VoiceContextBuilder.applyGlossaryCorrection(rawText, terms);
        return new TranscriptionResult(corrected, rawText, !safePrompt.isBlank());
    }

    private TranscriptionResult transcribeViaCloud(byte[] audio, String mime, String extension, String safePrompt,
        List<String> terms) {
        VoiceCloudClient.Target target = resolveCloudTarget();
        String rawText = cloudClient.transcribe(target, audio, mime, extension, safePrompt);
        String corrected = VoiceContextBuilder.applyGlossaryCorrection(rawText, terms);
        return new TranscriptionResult(corrected, rawText, !safePrompt.isBlank());
    }

    /** 留空时沿用聊天端点，把 /chat/completions 换成 /audio/transcriptions */
    private String effectiveEndpoint(String configured) {
        try {
            var chat = models.snapshot();
            return transcriptionEndpoint(configured.isBlank() ? chat.endpoint() : configured).toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** 没有设置独立语音地址时才沿用聊天服务的地址和凭据。 */
    private synchronized VoiceCloudClient.Target resolveCloudTarget() {
        var chat = models.snapshot();
        String configured = configuredEndpoint();
        URI endpoint = transcriptionEndpoint(configured.isBlank() ? chat.endpoint() : configured);
        // 独立语音服务必须填写自己的 Key，不默认复制聊天服务密钥
        String apiKey = key().isBlank() && configured.isBlank() ? chat.apiKey() : key();
        return new VoiceCloudClient.Target(endpoint, apiKey, model());
    }

    /** 只在判断能否切换到云端时忽略配置错误，避免盖过本机转写的失败原因。 */
    private VoiceCloudClient.Target resolveCloudTargetOrNull() {
        try {
            return resolveCloudTarget();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 远程转写服务需要密钥，本机运行的兼容服务可以免密钥试用。 */
    private static boolean canUseCloudEndpoint(VoiceCloudClient.Target target) {
        if (target == null || target.getEndpoint() == null) {
            return false;
        }
        return (target.getApiKey() != null && !target.getApiKey().isBlank())
            || isLoopbackEndpoint(target.getEndpoint().toString());
    }

    private String configuredEndpoint() {
        return store.find("voice.endpoint").orElse("");
    }

    private String model() {
        return store.find("voice.model").orElse(defaultModel);
    }

    private String key() {
        return store.find("voice.api-key").orElse("");
    }

    /** 存储里留下了不支持的识别方式时，改用启动配置里的默认方式。 */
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
        Checks.isTrue(isSupportedMode(value), "语音识别方式只支持 auto / local / cloud / browser / server：" + raw);
        return value;
    }

    /** 浏览器可能在录音格式后附上编码参数，选文件扩展名时只用分号前的部分。 */
    private static String extractMimeType(String contentType) {
        if (contentType == null) {
            return "";
        }
        int semicolon = contentType.indexOf(';');
        String base = semicolon >= 0 ? contentType.substring(0, semicolon) : contentType;
        return base.strip().toLowerCase(Locale.ROOT);
    }

    /** 统一浏览器上报的格式别名，遇到不支持的录音不要靠改扩展名强行转写。 */
    private static String resolveAudioExtension(String mime) {
        return switch (mime) {
            case "audio/webm" -> "webm";
            case "audio/mp4", "audio/x-m4a" -> "mp4";
            case "audio/ogg" -> "ogg";
            case "audio/wav", "audio/x-wav" -> "wav";
            default -> throw new IllegalArgumentException("不支持的录音格式，请使用 WebM、MP4、Ogg 或 WAV");
        };
    }

    @ApiStatus(value = 502, fallback = "语音转写服务调用失败")
    public static class VoiceException extends RuntimeException {
        public VoiceException(String message) {
            super(message);
        }
    }
}
