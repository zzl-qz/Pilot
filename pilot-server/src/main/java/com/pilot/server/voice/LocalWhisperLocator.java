package com.pilot.server.voice;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.util.HostOs;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台本地 Whisper 可执行文件与模型探测器：覆盖 Windows、macOS、Linux 的常见安装目录与可执行后缀。
 */
@Slf4j
class LocalWhisperLocator {

    private static final List<String> PREFERRED_GGML_MODELS =
        List.of("ggml-small.bin", "ggml-base.bin", "ggml-medium.bin", "ggml-tiny.bin"); // 自动优先挑选的 GGML 模型顺序
    private static final Pattern SAFE_MODEL_NAME = Pattern.compile("[\\w.-]{1,120}"); // OpenAI Whisper 逻辑模型名白名单
    private static final Pattern PATH_SEPARATOR = Pattern.compile(Pattern.quote(File.pathSeparator)); // 环境变量 PATH 分隔符

    private final String configuredBinary; // 显式配置的 Whisper 可执行路径或命令名
    private final String configuredModelPath; // 显式配置的 GGML 模型路径或 OpenAI 模型名
    private final List<Path> searchDirs; // 可执行文件搜索目录列表
    private final List<Path> modelSearchDirs; // GGML 模型文件搜索目录列表

    LocalWhisperLocator(String configuredBinary, String configuredModelPath, List<Path> searchDirs,
        List<Path> modelSearchDirs) {
        this.configuredBinary = configuredBinary == null ? "" : configuredBinary.strip();
        this.configuredModelPath = configuredModelPath == null ? "" : configuredModelPath.strip();
        this.searchDirs = searchDirs == null ? defaultSearchDirs() : List.copyOf(searchDirs);
        this.modelSearchDirs = modelSearchDirs == null ? defaultModelSearchDirs() : List.copyOf(modelSearchDirs);
    }

    String configuredBinary() {
        return configuredBinary;
    }

    String configuredModelPath() {
        return configuredModelPath;
    }

    /** 探测可用的本地 Whisper 引擎与匹配模型；未找到可执行文件时返回 null */
    LocalWhisperTranscriber.ResolvedEngine resolveEngine() {
        Path binary = findBinary();
        if (binary == null) {
            return null;
        }
        LocalWhisperTranscriber.EngineKind kind = inferEngineKind(binary);
        String model =
            kind == LocalWhisperTranscriber.EngineKind.WHISPER_CPP ? resolveGgmlModel() : resolveOpenAiModel();
        return new LocalWhisperTranscriber.ResolvedEngine(kind, binary, model);
    }

    static List<Path> defaultSearchDirs() {
        Set<Path> dirs = new LinkedHashSet<>();
        addPathEntries(dirs, System.getenv("PATH"));
        if (HostOs.isWindows()) {
            addWindowsWhisperDirs(dirs);
        } else {
            dirs.add(Path.of("/opt/homebrew/bin"));
            dirs.add(Path.of("/usr/local/bin"));
            dirs.add(Path.of("/usr/bin"));
        }
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            dirs.add(Path.of(home, ".local", "bin"));
        }
        return List.copyOf(dirs);
    }

    static List<Path> defaultModelSearchDirs() {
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

    private Path findBinary() {
        if (!configuredBinary.isEmpty()) {
            if (configuredBinary.contains("/") || configuredBinary.contains("\\")) {
                Path direct = Path.of(configuredBinary).toAbsolutePath().normalize();
                return isUsableExecutable(direct) ? direct : null;
            }
            return findOnDirs(searchDirs, configuredBinary);
        }

        // 1. 优先探测 whisper.cpp 现代 CLI 名称
        for (String name : List.of("whisper-cli", "whisper-cpp")) {
            Path found = findOnDirs(searchDirs, name);
            if (found != null) {
                return found;
            }
        }

        // 2. 仅在 whisper.cpp 专用安装目录查找旧版 main，避免误命中通用同名命令
        Path whisperMain = findWhisperMainBinary();
        if (whisperMain != null) {
            return whisperMain;
        }

        // 3. 回退探测 OpenAI Whisper CLI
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

    private static void addPathEntries(Set<Path> dirs, String envPath) {
        if (envPath == null || envPath.isBlank()) return;
        for (String entry : PATH_SEPARATOR.split(envPath)) {
            if (!entry.isBlank()) dirs.add(Path.of(entry.strip()));
        }
    }

    private static Path findOnDirs(List<Path> dirs, String name) {
        List<String> candidates = executableVariants(name);
        for (Path dir : dirs) {
            if (dir == null || !Files.isDirectory(dir)) continue;
            Path found = findVariantInDir(dir, candidates);
            if (found != null) return found;
        }
        return null;
    }

    private static Path findVariantInDir(Path dir, List<String> candidates) {
        for (String candidate : candidates) {
            Path path = dir.resolve(candidate).toAbsolutePath().normalize();
            if (isUsableExecutable(path)) return path;
        }
        return null;
    }

    static List<String> executableVariants(String name) {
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

    static LocalWhisperTranscriber.EngineKind inferEngineKind(Path binary) {
        String name = binary.getFileName().toString().toLowerCase(Locale.ROOT);
        for (String suffix : List.of(".exe", ".cmd", ".bat", ".sh")) {
            if (name.endsWith(suffix)) {
                name = name.substring(0, name.length() - suffix.length());
                break;
            }
        }
        return "whisper".equals(name) ? LocalWhisperTranscriber.EngineKind.OPENAI_WHISPER
            : LocalWhisperTranscriber.EngineKind.WHISPER_CPP;
    }

    private String resolveGgmlModel() {
        if (!configuredModelPath.isEmpty()) {
            Path path = Path.of(configuredModelPath).toAbsolutePath().normalize();
            return Files.isRegularFile(path) ? path.toString() : "";
        }
        for (Path dir : modelSearchDirs) {
            if (dir == null || !Files.isDirectory(dir)) continue;
            String found = findGgmlModelInDir(dir);
            if (!found.isEmpty()) return found;
        }
        return "";
    }

    private static String findGgmlModelInDir(Path dir) {
        for (String preferred : PREFERRED_GGML_MODELS) {
            Path candidate = dir.resolve(preferred).toAbsolutePath().normalize();
            if (Files.isRegularFile(candidate)) return candidate.toString();
        }
        try (Stream<Path> entries = Files.list(dir)) {
            Path any = entries.filter(Files::isRegularFile).filter(p -> {
                String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return lower.startsWith("ggml-") && lower.endsWith(".bin");
            }).findFirst().orElse(null);
            return any == null ? "" : any.toAbsolutePath().normalize().toString();
        } catch (IOException e) {
            log.debug("扫描本地 Whisper 模型目录失败 {}: {}", dir, e.getMessage());
            return "";
        }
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
        return SAFE_MODEL_NAME.matcher(configuredModelPath).matches() ? configuredModelPath : "";
    }
}
