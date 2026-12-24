package com.pilot.server.voice;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台本地离线 Whisper 语音转写引擎（零 API Key）。
 * 负责可用性诊断、临时工作目录生命周期与结果校验；可执行/模型探测委托给 {@link LocalWhisperLocator}，
 * 命令参数构建与有界子进程执行委托给 {@link LocalWhisperRunner}。
 */
@Component
@Slf4j
public class LocalWhisperTranscriber {

    public static final int DEFAULT_TIMEOUT_SECONDS = 60; // 默认单次离线转写超时（秒）
    public static final int MAX_TIMEOUT_SECONDS = 180; // 单次离线转写超时上限（秒）
    static final int MAX_OUTPUT_BYTES = LocalWhisperRunner.MAX_OUTPUT_BYTES; // 转写输出字节上限
    static final int MAX_STDERR_BYTES = LocalWhisperRunner.MAX_STDERR_BYTES; // 错误输出字节上限

    private static final int MAX_TEXT_CHARS = 20_000; // 转写文本最大字符数
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of("webm", "mp4", "ogg", "wav"); // 允许的音频扩展名
    private static final Pattern LANGUAGE_CODE = Pattern.compile("[A-Za-z-]{2,16}"); // 合法语言代码格式
    private static final String SETUP_GUIDANCE =
        "本地离线语音指引：安装 whisper.cpp（macOS: brew install whisper-cpp；Linux/Windows: 下载 whisper-cli），"
            + "准备 GGML 模型（如 ggml-base.bin）并配置 pilot.voice.local.binary / pilot.voice.local.model-path；"
            + "或安装 OpenAI whisper CLI，也可在设置中配置云端语音 API Key。"; // 未就绪时的跨平台配置指引

    private final boolean enabled; // 是否启用本地离线转写
    private final Duration timeout; // 单次转写执行超时
    private final String language; // 转写语言代码或 auto
    private final Path tempBaseDir; // 临时工作目录根路径（为空时使用系统临时目录）
    private final LocalWhisperLocator locator; // 跨平台可执行文件与模型探测器
    private final LocalWhisperRunner runner; // 子进程参数构建与有界执行器

    public enum EngineKind {
        WHISPER_CPP("whisper.cpp"), OPENAI_WHISPER("openai-whisper");

        private final String label;

        EngineKind(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public record Availability(boolean available, String engine, String binaryPath, String modelPath, String reason,
        String guidance) {
        static Availability ready(EngineKind kind, Path binary, String model) {
            return new Availability(true, kind.label(), binary.toString(), model == null ? "" : model, "", "");
        }

        static Availability unavailable(String reason) {
            return new Availability(false, "", "", "", reason, SETUP_GUIDANCE);
        }
    }

    @Getter
    static class ResolvedEngine {
        private final EngineKind kind; // 引擎类型
        private final Path binary; // 可执行文件路径
        private final String model; // GGML 文件路径或 OpenAI 模型名

        ResolvedEngine(EngineKind kind, Path binary, String model) {
            this.kind = kind;
            this.binary = binary;
            this.model = model;
        }
    }

    @Getter
    static class SearchEnvironment {
        private final Path tempBaseDir; // 临时工作目录根路径
        private final List<Path> searchDirs; // 可执行文件搜索目录
        private final List<Path> modelSearchDirs; // 模型文件搜索目录

        SearchEnvironment(Path tempBaseDir, List<Path> searchDirs, List<Path> modelSearchDirs) {
            this.tempBaseDir = tempBaseDir;
            this.searchDirs = searchDirs;
            this.modelSearchDirs = modelSearchDirs;
        }

        static SearchEnvironment hostDefaults() {
            return new SearchEnvironment(null, LocalWhisperLocator.defaultSearchDirs(),
                LocalWhisperLocator.defaultModelSearchDirs());
        }

        static SearchEnvironment empty() {
            return new SearchEnvironment(null, List.of(), List.of());
        }
    }

    @Autowired
    public LocalWhisperTranscriber(@Value("${pilot.voice.local.enabled:true}") boolean enabled,
        @Value("${pilot.voice.local.binary:}") String configuredBinary,
        @Value("${pilot.voice.local.model-path:}") String configuredModelPath,
        @Value("${pilot.voice.local.timeout-seconds:" + DEFAULT_TIMEOUT_SECONDS + "}") int timeoutSeconds,
        @Value("${pilot.voice.local.language:auto}") String language) {
        this(enabled, configuredBinary, configuredModelPath, clampTimeoutSeconds(timeoutSeconds), language,
            SearchEnvironment.hostDefaults());
    }

    LocalWhisperTranscriber(boolean enabled, String configuredBinary, String configuredModelPath, Duration timeout,
        String language, SearchEnvironment env) {
        SearchEnvironment resolved = env == null ? SearchEnvironment.hostDefaults() : env;
        this.enabled = enabled;
        this.timeout = clampTimeout(timeout);
        this.language = normalizeLanguage(language);
        this.tempBaseDir = resolved.getTempBaseDir();
        this.locator = new LocalWhisperLocator(configuredBinary, configuredModelPath, resolved.getSearchDirs(),
            resolved.getModelSearchDirs());
        this.runner = new LocalWhisperRunner();
    }

    public static LocalWhisperTranscriber disabled() {
        return new LocalWhisperTranscriber(false, "", "", Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS), "auto",
            SearchEnvironment.empty());
    }

    /** 探测当前宿主机的本地 Whisper 就绪状态，并返回可操作指引 */
    public Availability availability() {
        if (!enabled) {
            return Availability.unavailable("本地离线 Whisper 已禁用（pilot.voice.local.enabled=false）");
        }
        ResolvedEngine resolved = locator.resolveEngine();
        // 用户指定的程序找不到时回显原路径，没指定时再提示可以安装哪些命令。
        if (resolved == null) {
            if (!locator.configuredBinary().isEmpty()) {
                return Availability.unavailable("配置的本地 Whisper 可执行文件不存在或不可执行：" + locator.configuredBinary());
            }
            return Availability.unavailable("未检测到本地 Whisper 可执行文件（whisper-cli / whisper-cpp / whisper）");
        }
        // 找到程序还不够，whisper.cpp 必须配套本机的模型文件。
        if (resolved.getKind() == EngineKind.WHISPER_CPP && resolved.getModel().isEmpty()) {
            String detail = locator.configuredModelPath().isEmpty()
                ? "未找到本地 GGML 模型文件（请配置 pilot.voice.local.model-path）"
                : "配置的 GGML 模型文件不存在：" + locator.configuredModelPath();
            return Availability.unavailable("已检测到 " + resolved.getBinary().getFileName() + "，但" + detail);
        }
        if (resolved.getKind() == EngineKind.OPENAI_WHISPER && resolved.getModel().isEmpty()) {
            return Availability.unavailable("配置的 Whisper 模型无效或不存在：" + locator.configuredModelPath());
        }
        return Availability.ready(resolved.getKind(), resolved.getBinary(), resolved.getModel());
    }

    /** 使用本地离线 Whisper 转写音频字节，确保临时目录在 finally 中彻底清理 */
    public String transcribe(byte[] audio, String extension, String contextPrompt) {
        Checks.isTrue(audio != null && audio.length > 0, "录音为空，请重新录音");
        String ext = extension == null ? "" : extension.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(ALLOWED_EXTENSIONS.contains(ext), "不支持的录音格式，请使用 WebM、MP4、Ogg 或 WAV");

        // 1. 确认本地引擎与模型已就绪
        Availability status = availability();
        if (!status.available()) {
            throw new VoiceService.VoiceException(status.reason() + "。" + status.guidance());
        }
        ResolvedEngine engine = locator.resolveEngine();
        if (engine == null) {
            throw new VoiceService.VoiceException("本地 Whisper 不可用。" + SETUP_GUIDANCE);
        }

        // 2. 写入隔离临时目录并执行有界子进程，结束后无论成败都清理临时文件
        Path workDir = createWorkDir();
        try {
            Path audioFile = workDir.resolve("recording." + ext);
            Files.write(audioFile, audio);
            Path outputPrefix = workDir.resolve("transcript");
            List<String> command = buildCommand(engine, audioFile, outputPrefix, workDir, contextPrompt);
            LocalWhisperRunner.ExecutionOutput exec = runner.executeBounded(command, workDir, timeout);
            if (exec.isTimedOut()) {
                throw new VoiceService.VoiceException("本地语音转写超时（超过 " + formatTimeout(timeout) + "），已终止进程");
            }
            if (exec.getExitCode() != 0) {
                String detail = LocalWhisperRunner.sanitizeErrorDetail(exec.getStderr());
                throw new VoiceService.VoiceException(
                    "本地语音转写失败（退出码 " + exec.getExitCode() + "）" + (detail.isEmpty() ? "" : "：" + detail));
            }

            // 3. 提取转写文本并校验非空与长度预算
            Path expectedTxt = engine.getKind() == EngineKind.WHISPER_CPP ? workDir.resolve("transcript.txt")
                : workDir.resolve("recording.txt");
            String text = runner.extractText(expectedTxt, exec);
            Checks.isTrue(!text.isEmpty(), () -> new VoiceService.VoiceException("本地语音转写未识别到文字，请重试或重新录音"));
            Checks.isTrue(text.length() <= MAX_TEXT_CHARS, () -> new VoiceService.VoiceException("转写文字过长，请缩短录音后重试"));
            return text;
        } catch (VoiceService.VoiceException e) {
            throw e;
        } catch (IOException e) {
            throw new VoiceService.VoiceException("本地语音转写执行失败：" + e.getMessage());
        } finally {
            FileTrees.deleteBestEffort(workDir, (path, err) -> log.warn("清理本地语音临时文件失败: {}", path, err));
        }
    }

    List<String> buildCommand(ResolvedEngine engine, Path audioFile, Path outputPrefix, Path workDir,
        String contextPrompt) {
        return runner.buildCommand(engine, audioFile, outputPrefix, workDir, language, contextPrompt);
    }

    static void validateBatchArguments(List<String> argv) {
        LocalWhisperRunner.validateBatchArguments(argv);
    }

    static String sanitizeCliPrompt(String rawPrompt) {
        return LocalWhisperRunner.sanitizeCliPrompt(rawPrompt);
    }

    /** 每次录音单独建目录，两个请求同时转写也不会覆盖对方的音频或结果。 */
    private Path createWorkDir() {
        try {
            if (tempBaseDir != null) {
                Files.createDirectories(tempBaseDir);
                return Files.createTempDirectory(tempBaseDir, "pilot-voice-");
            }
            return Files.createTempDirectory("pilot-voice-");
        } catch (IOException e) {
            throw new VoiceService.VoiceException("无法创建本地语音临时目录：" + e.getMessage());
        }
    }

    private static Duration clampTimeoutSeconds(int seconds) {
        int effective = seconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : Math.min(seconds, MAX_TIMEOUT_SECONDS);
        return Duration.ofSeconds(effective);
    }

    private static Duration clampTimeout(Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            return Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS);
        }
        Duration max = Duration.ofSeconds(MAX_TIMEOUT_SECONDS);
        return timeout.compareTo(max) > 0 ? max : timeout;
    }

    /** 语言设置缺失或格式不对时交给引擎自行识别。 */
    private static String normalizeLanguage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "auto";
        }
        String value = raw.strip();
        return LANGUAGE_CODE.matcher(value).matches() ? value : "auto";
    }

    private static String formatTimeout(Duration d) {
        long sec = d.toSeconds();
        return sec > 0 ? sec + " 秒" : d.toMillis() + " 毫秒";
    }
}
