package com.pilot.server.voice;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台本地离线 Whisper 语音转写引擎（零 API Key）。
 *
 * <p>支持自动探测本机 {@code whisper-cli} / {@code whisper-cpp} / {@code main}（whisper.cpp）
 * 或 {@code whisper}（OpenAI Whisper CLI）以及 GGML 模型文件；严格通过参数数组启动子进程，
 * 绝不拼接 shell，保证超时强制终止、输出字节封顶与临时音频文件零残留。
 */
@Component
@Slf4j
public class LocalWhisperTranscriber {
    public static final int DEFAULT_TIMEOUT_SECONDS = 60;
    public static final int MAX_TIMEOUT_SECONDS = 180;
    static final int MAX_OUTPUT_BYTES = 256 * 1024;
    static final int MAX_STDERR_BYTES = 16 * 1024;
    private static final int MAX_TEXT_CHARS = 20_000;
    private static final Pattern CLI_METACHARS = Pattern.compile("[&|<>^%!;$`\"'()\\r\\n\\x00]+");
    private static final Pattern BATCH_UNSAFE_ARG = Pattern.compile("[&|<>^%!;\"\\r\\n\\x00]");
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of("webm", "mp4", "ogg", "wav");
    private static final List<String> PREFERRED_GGML_MODELS =
        List.of("ggml-small.bin", "ggml-base.bin", "ggml-medium.bin", "ggml-tiny.bin");
    private static final String SETUP_GUIDANCE =
        "本地离线语音指引：安装 whisper.cpp（macOS: brew install whisper-cpp；Linux/Windows: 下载 whisper-cli），"
            + "准备 GGML 模型（如 ggml-base.bin）并配置 pilot.voice.local.binary / pilot.voice.local.model-path；"
            + "或安装 OpenAI whisper CLI，也可在设置中配置云端语音 API Key。";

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

    record ResolvedEngine(EngineKind kind, Path binary, String model) {
    }

    record SearchEnvironment(Path tempBaseDir, List<Path> searchDirs, List<Path> modelSearchDirs) {
        static SearchEnvironment hostDefaults() {
            return new SearchEnvironment(null, defaultSearchDirs(), defaultModelSearchDirs());
        }

        static SearchEnvironment empty() {
            return new SearchEnvironment(null, List.of(), List.of());
        }
    }

    private final boolean enabled;
    private final String configuredBinary;
    private final String configuredModelPath;
    private final Duration timeout;
    private final String language;
    private final Path tempBaseDir;
    private final List<Path> searchDirs;
    private final List<Path> modelSearchDirs;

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
        this.configuredBinary = configuredBinary == null ? "" : configuredBinary.strip();
        this.configuredModelPath = configuredModelPath == null ? "" : configuredModelPath.strip();
        this.timeout = clampTimeout(timeout);
        this.language = normalizeLanguage(language);
        this.tempBaseDir = resolved.tempBaseDir();
        this.searchDirs = resolved.searchDirs() == null ? defaultSearchDirs() : List.copyOf(resolved.searchDirs());
        this.modelSearchDirs =
            resolved.modelSearchDirs() == null ? defaultModelSearchDirs() : List.copyOf(resolved.modelSearchDirs());
    }

    public static LocalWhisperTranscriber disabled() {
        return new LocalWhisperTranscriber(false, "", "", Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS), "auto",
            SearchEnvironment.empty());
    }

    public Availability availability() {
        if (!enabled) {
            return Availability.unavailable("本地离线 Whisper 已禁用（pilot.voice.local.enabled=false）");
        }
        ResolvedEngine resolved = resolveEngine();
        if (resolved == null) {
            if (!configuredBinary.isEmpty()) {
                return Availability.unavailable("配置的本地 Whisper 可执行文件不存在或不可执行：" + configuredBinary);
            }
            return Availability.unavailable("未检测到本地 Whisper 可执行文件（whisper-cli / whisper-cpp / whisper）");
        }
        if (resolved.kind() == EngineKind.WHISPER_CPP && resolved.model().isEmpty()) {
            String detail = configuredModelPath.isEmpty() ? "未找到本地 GGML 模型文件（请配置 pilot.voice.local.model-path）"
                : "配置的 GGML 模型文件不存在：" + configuredModelPath;
            return Availability.unavailable("已检测到 " + resolved.binary().getFileName() + "，但" + detail);
        }
        if (resolved.kind() == EngineKind.OPENAI_WHISPER && resolved.model().isEmpty()) {
            return Availability.unavailable("配置的 Whisper 模型无效或不存在：" + configuredModelPath);
        }
        return Availability.ready(resolved.kind(), resolved.binary(), resolved.model());
    }

    /**
     * 使用本地离线 Whisper 转写音频字节；严格参数数组调用并在 {@code finally} 中彻底清理临时目录。
     */
    public String transcribe(byte[] audio, String extension, String contextPrompt) {
        Checks.isTrue(audio != null && audio.length > 0, () -> new IllegalArgumentException("录音为空，请重新录音"));
        String ext = extension == null ? "" : extension.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(ALLOWED_EXTENSIONS.contains(ext),
            () -> new IllegalArgumentException("不支持的录音格式，请使用 WebM、MP4、Ogg 或 WAV"));

        Availability status = availability();
        if (!status.available()) {
            throw new VoiceService.VoiceException(status.reason() + "。" + status.guidance());
        }
        ResolvedEngine engine = resolveEngine();
        if (engine == null) {
            throw new VoiceService.VoiceException("本地 Whisper 不可用。" + SETUP_GUIDANCE);
        }

        Path workDir = createWorkDir();
        try {
            Path audioFile = workDir.resolve("recording." + ext);
            Files.write(audioFile, audio);
            Path outputPrefix = workDir.resolve("transcript");
            List<String> command = buildCommand(engine, audioFile, outputPrefix, workDir, contextPrompt);
            ExecutionOutput exec = executeBounded(command, workDir);
            if (exec.timedOut()) {
                throw new VoiceService.VoiceException("本地语音转写超时（超过 " + formatTimeout(timeout) + "），已终止进程");
            }
            if (exec.exitCode() != 0) {
                String detail = sanitizeErrorDetail(exec.stderr());
                throw new VoiceService.VoiceException(
                    "本地语音转写失败（退出码 " + exec.exitCode() + "）" + (detail.isEmpty() ? "" : "：" + detail));
            }
            Path expectedTxt = engine.kind() == EngineKind.WHISPER_CPP ? workDir.resolve("transcript.txt")
                : workDir.resolve("recording.txt");
            String text = extractText(expectedTxt, exec);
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
        String safePrompt = sanitizeCliPrompt(contextPrompt);
        List<String> argv = new ArrayList<>();
        if (engine.kind() == EngineKind.WHISPER_CPP) {
            argv.addAll(List.of(engine.binary().toString(), "-m", engine.model(), "-f", audioFile.toString(), "-nt",
                "-otxt", "-of", outputPrefix.toString(), "-l", language));
            if (!safePrompt.isEmpty()) {
                argv.addAll(List.of("--prompt", safePrompt));
            }
        } else {
            argv.addAll(List.of(engine.binary().toString(), audioFile.toString(), "--model", engine.model(),
                "--output_format", "txt", "--output_dir", workDir.toString(), "--fp16", "False"));
            if (!"auto".equalsIgnoreCase(language)) {
                argv.addAll(List.of("--language", language));
            }
            if (!safePrompt.isEmpty()) {
                argv.addAll(List.of("--initial_prompt", safePrompt));
            }
        }
        return List.copyOf(argv);
    }

    private ExecutionOutput executeBounded(List<String> argv, Path workDir) throws IOException {
        validateBatchArguments(argv);
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(workDir.toFile());
        Process process = builder.start();
        try {
            process.getOutputStream().close();
        } catch (IOException e) {
            log.debug("关闭本地 Whisper 子进程标准输入失败（已忽略）: {}", e.getMessage());
        }
        AtomicReference<BoundedBytes> stdoutRef = new AtomicReference<>(new BoundedBytes(new byte[0], false));
        AtomicReference<BoundedBytes> stderrRef = new AtomicReference<>(new BoundedBytes(new byte[0], false));
        Thread outThread =
            Thread.startVirtualThread(() -> stdoutRef.set(readBounded(process.getInputStream(), MAX_OUTPUT_BYTES)));
        Thread errThread =
            Thread.startVirtualThread(() -> stderrRef.set(readBounded(process.getErrorStream(), MAX_STDERR_BYTES)));

        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            terminateProcessTree(process);
            Thread.currentThread().interrupt();
            throw new VoiceService.VoiceException("本地语音转写已取消");
        }
        if (!finished) {
            terminateProcessTree(process);
            joinQuietly(outThread);
            joinQuietly(errThread);
            return new ExecutionOutput(-1, true, stdoutRef.get(), stderrRef.get());
        }
        joinQuietly(outThread);
        joinQuietly(errThread);
        return new ExecutionOutput(process.exitValue(), false, stdoutRef.get(), stderrRef.get());
    }

    /** 先递归终止子进程树再终止主进程，避免 Windows wrapper / 子进程残留锁住临时目录。 */
    private static void terminateProcessTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException e) {
            log.debug("清理本地 Whisper 子进程树异常（继续终止主进程）: {}", e.getMessage());
        }
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 防御 Windows BatBadBut（CVE-2024-24576）：调用 .cmd/.bat 时拒绝任何含 cmd.exe 元字符的参数。 */
    static void validateBatchArguments(List<String> argv) {
        if (argv == null || argv.isEmpty()) {
            return;
        }
        String exe = argv.getFirst().toLowerCase(Locale.ROOT);
        if (!exe.endsWith(".cmd") && !exe.endsWith(".bat")) {
            return;
        }
        for (int i = 1; i < argv.size(); i++) {
            String arg = argv.get(i);
            Checks.isTrue(arg == null || !BATCH_UNSAFE_ARG.matcher(arg).find(),
                () -> new VoiceService.VoiceException("本地 Whisper 批处理参数包含不安全的命令行元字符，已拒绝执行"));
        }
    }

    private static String extractText(Path expectedTxt, ExecutionOutput exec) throws IOException {
        if (Files.isRegularFile(expectedTxt)) {
            long size = Files.size(expectedTxt);
            Checks.isTrue(size <= MAX_OUTPUT_BYTES, () -> new VoiceService.VoiceException("本地语音转写输出过大，请缩短录音后重试"));
            String fromFile = Files.readString(expectedTxt, StandardCharsets.UTF_8).strip();
            if (!fromFile.isEmpty()) {
                return fromFile;
            }
        }
        Checks.isTrue(!exec.stdout().truncated(), () -> new VoiceService.VoiceException("本地语音转写输出过大，请缩短录音后重试"));
        return new String(exec.stdout().bytes(), StandardCharsets.UTF_8).strip();
    }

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

    private ResolvedEngine resolveEngine() {
        Path binary = findBinary();
        if (binary == null) {
            return null;
        }
        EngineKind kind = inferEngineKind(binary);
        String model = kind == EngineKind.WHISPER_CPP ? resolveGgmlModel() : resolveOpenAiModel();
        return new ResolvedEngine(kind, binary, model);
    }

    private Path findBinary() {
        if (!configuredBinary.isEmpty()) {
            if (configuredBinary.contains("/") || configuredBinary.contains("\\")) {
                Path direct = Path.of(configuredBinary).toAbsolutePath().normalize();
                return isUsableExecutable(direct) ? direct : null;
            }
            return findOnDirs(searchDirs, configuredBinary);
        }
        for (String name : List.of("whisper-cli", "whisper-cpp")) {
            Path found = findOnDirs(searchDirs, name);
            if (found != null) {
                return found;
            }
        }
        Path whisperMain = findWhisperMainBinary();
        if (whisperMain != null) {
            return whisperMain;
        }
        return findOnDirs(searchDirs, "whisper");
    }

    private Path findWhisperMainBinary() {
        List<Path> dedicated = new ArrayList<>();
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            dedicated.add(Path.of(home, ".pilot", "whisper"));
        }
        if (HostOs.isWindows()) {
            addWindowsWhisperDirs(dedicated);
        } else {
            dedicated.add(Path.of("/opt/homebrew/opt/whisper-cpp/bin"));
            dedicated.add(Path.of("/usr/local/opt/whisper-cpp/bin"));
        }
        return findOnDirs(dedicated, "main");
    }

    private static void addWindowsWhisperDirs(Collection<Path> target) {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            target.add(Path.of(localAppData, "Programs", "whisper.cpp"));
        }
        String programFiles = System.getenv("ProgramFiles");
        if (programFiles != null && !programFiles.isBlank()) {
            target.add(Path.of(programFiles, "whisper.cpp"));
        }
    }

    private static Path findOnDirs(List<Path> dirs, String name) {
        List<String> candidates = executableVariants(name);
        for (Path dir : dirs) {
            if (dir == null || !Files.isDirectory(dir)) {
                continue;
            }
            for (String candidate : candidates) {
                Path path = dir.resolve(candidate).toAbsolutePath().normalize();
                if (isUsableExecutable(path)) {
                    return path;
                }
            }
        }
        return null;
    }

    private static List<String> executableVariants(String name) {
        if (!HostOs.isWindows()) {
            return List.of(name);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".exe") || lower.endsWith(".cmd") || lower.endsWith(".bat")) {
            return List.of(name);
        }
        return List.of(name + ".exe", name + ".cmd", name + ".bat", name);
    }

    private static boolean isUsableExecutable(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return false;
        }
        return HostOs.isWindows() || Files.isExecutable(path);
    }

    private static EngineKind inferEngineKind(Path binary) {
        String name = binary.getFileName().toString().toLowerCase(Locale.ROOT);
        for (String suffix : List.of(".exe", ".cmd", ".bat", ".sh")) {
            if (name.endsWith(suffix)) {
                name = name.substring(0, name.length() - suffix.length());
                break;
            }
        }
        return "whisper".equals(name) ? EngineKind.OPENAI_WHISPER : EngineKind.WHISPER_CPP;
    }

    private String resolveGgmlModel() {
        if (!configuredModelPath.isEmpty()) {
            Path path = Path.of(configuredModelPath).toAbsolutePath().normalize();
            return Files.isRegularFile(path) ? path.toString() : "";
        }
        for (Path dir : modelSearchDirs) {
            if (dir == null || !Files.isDirectory(dir)) {
                continue;
            }
            for (String preferred : PREFERRED_GGML_MODELS) {
                Path candidate = dir.resolve(preferred).toAbsolutePath().normalize();
                if (Files.isRegularFile(candidate)) {
                    return candidate.toString();
                }
            }
            try (Stream<Path> entries = Files.list(dir)) {
                Path any = entries.filter(Files::isRegularFile).filter(p -> {
                    String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
                    return lower.startsWith("ggml-") && lower.endsWith(".bin");
                }).findFirst().orElse(null);
                if (any != null) {
                    return any.toAbsolutePath().normalize().toString();
                }
            } catch (IOException e) {
                log.debug("扫描本地 Whisper 模型目录失败 {}: {}", dir, e.getMessage());
            }
        }
        return "";
    }

    private String resolveOpenAiModel() {
        if (configuredModelPath.isEmpty()) {
            return "base";
        }
        if (configuredModelPath.contains("/") || configuredModelPath.contains("\\")
            || configuredModelPath.toLowerCase(Locale.ROOT).endsWith(".pt")) {
            Path path = Path.of(configuredModelPath).toAbsolutePath().normalize();
            return Files.isRegularFile(path) ? path.toString() : "";
        }
        return configuredModelPath.matches("[\\w.-]{1,120}") ? configuredModelPath : "";
    }

    private static List<Path> defaultSearchDirs() {
        Set<Path> dirs = new LinkedHashSet<>();
        String envPath = System.getenv("PATH");
        if (envPath != null && !envPath.isBlank()) {
            for (String entry : envPath.split(Pattern.quote(File.pathSeparator))) {
                if (!entry.isBlank()) {
                    dirs.add(Path.of(entry.strip()));
                }
            }
        }
        String home = System.getProperty("user.home", "");
        if (HostOs.isWindows()) {
            addWindowsWhisperDirs(dirs);
        } else {
            dirs.add(Path.of("/opt/homebrew/bin"));
            dirs.add(Path.of("/usr/local/bin"));
            dirs.add(Path.of("/usr/bin"));
        }
        if (!home.isBlank()) {
            dirs.add(Path.of(home, ".local", "bin"));
        }
        return List.copyOf(dirs);
    }

    private static List<Path> defaultModelSearchDirs() {
        Set<Path> dirs = new LinkedHashSet<>();
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            dirs.add(Path.of(home, ".pilot", "models", "whisper"));
            dirs.add(Path.of(home, ".cache", "whisper"));
        }
        if (!HostOs.isWindows()) {
            dirs.add(Path.of("/opt/homebrew/share/whisper-cpp"));
            dirs.add(Path.of("/usr/local/share/whisper-cpp"));
        }
        return List.copyOf(dirs);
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

    private static String normalizeLanguage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "auto";
        }
        String value = raw.strip();
        return value.matches("[A-Za-z-]{2,16}") ? value : "auto";
    }

    static String sanitizeCliPrompt(String rawPrompt) {
        String safe = VoiceContextBuilder.sanitizePrompt(rawPrompt);
        if (safe.isEmpty()) {
            return "";
        }
        // 剥离所有 POSIX shell 与 Windows cmd.exe 元字符，彻底阻断 .cmd/.bat（BatBadBut）与参数注入
        safe = CLI_METACHARS.matcher(safe).replaceAll(" ").replaceAll("\\s+", " ").strip();
        if (safe.isEmpty()) {
            return "";
        }
        // 避免提示词以 '-' 开头被某些 CLI 误解析为命令行参数选项
        return safe.startsWith("-") ? "Context: " + safe : safe;
    }

    private static BoundedBytes readBounded(InputStream in, int maxBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
        byte[] buf = new byte[4096];
        AtomicBoolean truncated = new AtomicBoolean(false);
        try (InputStream stream = in) {
            int read;
            while ((read = stream.read(buf)) != -1) {
                int remaining = maxBytes - out.size();
                if (remaining > 0) {
                    int take = Math.min(read, remaining);
                    out.write(buf, 0, take);
                    if (take < read) {
                        truncated.set(true);
                    }
                } else {
                    truncated.set(true);
                }
            }
        } catch (IOException e) {
            log.debug("读取本地 Whisper 子进程输出流结束: {}", e.getMessage());
        }
        return new BoundedBytes(out.toByteArray(), truncated.get());
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(2_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String sanitizeErrorDetail(BoundedBytes stderr) {
        String text = new String(stderr.bytes(), StandardCharsets.UTF_8).strip().replaceAll("\\s+", " ");
        return text.length() > 160 ? text.substring(0, 160) + "…" : text;
    }

    private static String formatTimeout(Duration d) {
        long sec = d.toSeconds();
        return sec > 0 ? sec + " 秒" : d.toMillis() + " 毫秒";
    }

    private record BoundedBytes(byte[] bytes, boolean truncated) {
    }

    private record ExecutionOutput(int exitCode, boolean timedOut, BoundedBytes stdout, BoundedBytes stderr) {
    }
}
