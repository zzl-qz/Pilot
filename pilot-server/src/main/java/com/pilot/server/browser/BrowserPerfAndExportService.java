package com.pilot.server.browser;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.tool.runtime.ToolArtifacts;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/** 浏览器性能审计代理与过程录像视频转码导出服务（MP4 / WebM）。 */
@Service
@Slf4j
public class BrowserPerfAndExportService {
    private static final Set<String> NETWORK_PRESETS = Set.of("none", "fast-3g", "slow-3g", "offline");
    private static final Set<String> VIDEO_FORMATS = Set.of("mp4", "webm");
    private static final Pattern SAFE_EXPORT_NAME =
        Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,120}\\.(mp4|webm|heapsnapshot|json)$");
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration TRANSCODE_TIMEOUT = Duration.ofSeconds(90);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final BrowserControlService browserControl;
    private final BrowserEvidenceService evidence;
    private final Path exportsRoot;
    private final ObjectMapper mapper;
    private final FfmpegRunner ffmpegRunner;

    @Autowired
    public BrowserPerfAndExportService(BrowserControlService browserControl, BrowserEvidenceService evidence,
        PilotDataDir dataDir, ObjectMapper mapper) {
        this(browserControl, evidence, dataDir.file("browser-evidence", "exports"), mapper,
            systemFfmpeg(ffmpegBinaryName()));
    }

    BrowserPerfAndExportService(BrowserControlService browserControl, BrowserEvidenceService evidence, Path exportsRoot,
        ObjectMapper mapper, FfmpegRunner ffmpegRunner) {
        this.browserControl = browserControl;
        this.evidence = evidence;
        this.exportsRoot = exportsRoot.toAbsolutePath().normalize();
        this.mapper = mapper;
        this.ffmpegRunner = ffmpegRunner;
    }

    public Map<String, Object> perfAudit(String sessionId, String browserSessionId, boolean trace,
        Integer traceDurationMs) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("evidenceDir", sessionExportDir(sessionId, true).toString());
        if (trace) {
            args.put("trace", true);
        }
        if (traceDurationMs != null && traceDurationMs > 0) {
            args.put("traceDurationMs", Math.min(5000, traceDurationMs));
        }
        Map<String, Object> res = invokeSidecarJson(sessionId, browserSessionId, "perf_audit", args);
        if (res.get("trace") instanceof Map<?, ?> map && map.get("filename") instanceof String name
            && isSafeExportFilename(name)) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(String.valueOf(k), v));
            copy.put("downloadUrl", sessionPath(sessionId, "exports", name));
            res.put("trace", copy);
        }
        return res;
    }

    public Map<String, Object> lighthouseAudit(String sessionId, String browserSessionId, boolean forceBuiltin) {
        return invokeSidecarJson(sessionId, browserSessionId, "lighthouse_audit",
            forceBuiltin ? Map.of("forceBuiltin", true) : Map.of());
    }

    public Map<String, Object> heapSnapshot(String sessionId, String browserSessionId, Long maxBytes) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("evidenceDir", sessionExportDir(sessionId, true).toString());
        if (maxBytes != null && maxBytes > 0L) {
            args.put("maxBytes", maxBytes);
        }
        Map<String, Object> res = invokeSidecarJson(sessionId, browserSessionId, "heap_snapshot", args);
        if (res.get("filename") instanceof String name && isSafeExportFilename(name)) {
            res.put("downloadUrl", sessionPath(sessionId, "exports", name));
        }
        return res;
    }

    public Map<String, Object> emulateThrottle(String sessionId, String browserSessionId, Double cpuRate,
        String networkPreset) {
        String preset =
            networkPreset == null || networkPreset.isBlank() ? "none" : networkPreset.strip().toLowerCase(Locale.ROOT);
        if (!NETWORK_PRESETS.contains(preset)) {
            return Map.of("ok", false, "error", "不支持的网络节流预设：" + preset + "（可选 none、fast-3g、slow-3g、offline）");
        }
        double clampedCpu = cpuRate == null || !Double.isFinite(cpuRate) ? 1.0
            : Math.max(1.0, Math.min(20.0, Math.round(cpuRate * 10.0) / 10.0));
        return invokeSidecarJson(sessionId, browserSessionId, "emulate_throttle",
            Map.of("cpuRate", clampedCpu, "networkPreset", preset));
    }

    public Map<String, Object> exportRecording(String sessionId, String recordingId, String rawFormat) {
        String format = rawFormat == null || rawFormat.isBlank() ? "mp4" : rawFormat.strip().toLowerCase(Locale.ROOT);
        if (!VIDEO_FORMATS.contains(format)) {
            return Map.of("ok", false, "error", "仅支持导出 mp4 或 webm 视频格式");
        }
        String effectiveId = resolveRecordingId(sessionId, recordingId);
        Optional<Path> replayPath =
            effectiveId.isEmpty() ? Optional.empty() : evidence.resolveRecording(sessionId, effectiveId);
        if (replayPath.isEmpty()) {
            return Map.of("ok", false, "format", format, "error", "找不到对应的过程录像文件，请先完成一次浏览器录屏。");
        }
        String replayUrl = sessionPath(sessionId, "evidence", effectiveId) + "/recording";
        if (!ffmpegRunner.isAvailable()) {
            return Map.of("ok", false, "format", format, "fallbackReason",
                "本机未检测到 ffmpeg，无法转码为视频；已保留逐帧 .replay.json 录像供回放。", "installHint", ffmpegInstallHint(), "replayUrl",
                replayUrl);
        }
        return transcodeReplay(sessionId, effectiveId, replayPath.get(), format, replayUrl);
    }

    public boolean isSafeExportFilename(String filename) {
        return filename != null && !filename.contains("..") && SAFE_EXPORT_NAME.matcher(filename).matches();
    }

    public Optional<Path> resolveExportFile(String sessionId, String filename) {
        if (sessionId == null || sessionId.isBlank() || !isSafeExportFilename(filename)) {
            return Optional.empty();
        }
        Path dir = sessionExportDir(sessionId, false);
        Path file = dir.resolve(filename).toAbsolutePath().normalize();
        if (!file.startsWith(dir) || Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        return Optional.of(file);
    }

    private Map<String, Object> transcodeReplay(String sessionId, String effectiveId, Path replayFile, String format,
        String replayUrl) {
        Path tempDir = null;
        Path outFile = null;
        try {
            ReplayData replay = parseReplayFrames(replayFile);
            if (replay.frames().isEmpty()) {
                return Map.of("ok", false, "format", format, "error", "录像中不包含可导出的页面画面帧。", "replayUrl", replayUrl);
            }
            tempDir = Files.createTempDirectory("pilot-video-export-");
            Path concatList = writeConcatFrames(tempDir, replay.frames());
            Path sessionDir = sessionExportDir(sessionId, true);
            String filename = "rec-" + sanitizeSegment(effectiveId) + "-" + System.currentTimeMillis() + "." + format;
            outFile = sessionDir.resolve(filename).toAbsolutePath().normalize();
            Checks.isTrue(outFile.startsWith(sessionDir), () -> new IllegalArgumentException("非法导出路径"));
            String error = ffmpegRunner.transcode(concatList, outFile, format, replay.width(), replay.height());
            if (error != null || !Files.isRegularFile(outFile) || Files.size(outFile) == 0L) {
                Files.deleteIfExists(outFile);
                return Map.of("ok", false, "format", format, "error", "视频转码失败：" + (error == null ? "空输出" : error),
                    "replayUrl", replayUrl);
            }
            return Map.of("ok", true, "format", format, "filename", filename, "path", outFile.toString(), "downloadUrl",
                sessionPath(sessionId, "exports", filename), "sizeBytes", Files.size(outFile), "frameCount",
                replay.frames().size());
        } catch (IOException | RuntimeException e) {
            if (outFile != null) {
                FileTrees.deleteBestEffort(outFile);
            }
            log.warn("导出录像失败 session={} recording={}: {}", sessionId, effectiveId, e.getMessage());
            return Map.of("ok", false, "format", format, "error", "导出录像失败：" + e.getMessage(), "replayUrl", replayUrl);
        } finally {
            if (tempDir != null) {
                FileTrees.deleteBestEffort(tempDir);
            }
        }
    }

    ReplayData parseReplayFrames(Path replayFile) throws IOException {
        JsonNode root = mapper.readTree(replayFile.toFile());
        List<ExtractedFrame> raw = new ArrayList<>();
        int width = root.path("viewport").path("width").asInt(0);
        int height = root.path("viewport").path("height").asInt(0);
        Path parentDir = replayFile.toAbsolutePath().normalize().getParent();
        Path artifactsRoot = ToolArtifacts.directory("browser").toAbsolutePath().normalize();
        for (JsonNode frame : root.path("frames")) {
            ExtractedFrame parsed =
                frame != null && frame.isObject() ? parseFrame(frame, parentDir, artifactsRoot) : null;
            if (parsed != null) {
                width = width <= 0 ? frame.path("w").asInt(0) : width;
                height = height <= 0 ? frame.path("h").asInt(0) : height;
                raw.add(parsed);
            }
        }
        int firstReal = 0;
        for (int i = 0; i < raw.size(); i++) {
            if (!raw.get(i).url().isBlank() && !"about:blank".equals(raw.get(i).url())) {
                firstReal = i;
                break;
            }
        }
        return new ReplayData(List.copyOf(raw.subList(firstReal, raw.size())), width, height);
    }

    private ExtractedFrame parseFrame(JsonNode frame, Path parentDir, Path artifactsRoot) {
        long offsetMs = frame.has("offsetMs") ? frame.path("offsetMs").asLong(0L) : frame.path("ts").asLong(0L);
        String url = frame.path("url").asString("");
        String data = frame.path("data").asString("").strip();
        if (!data.isBlank()) {
            String ext = "jpg";
            if (data.startsWith("data:") && data.indexOf(',') > 0) {
                int comma = data.indexOf(',');
                ext = data.substring(0, comma).toLowerCase(Locale.ROOT).contains("image/png") ? "png" : "jpg";
                data = data.substring(comma + 1);
            }
            try {
                byte[] bytes = Base64.getDecoder().decode(data);
                if (bytes.length >= 2 && bytes[0] == (byte)0x89 && bytes[1] == 0x50) {
                    ext = "png";
                }
                return bytes.length == 0 ? null : new ExtractedFrame(offsetMs, url, ext, bytes);
            } catch (IllegalArgumentException e) {
                log.debug("忽略非法 Base64 录像帧: {}", e.getMessage());
                return null;
            }
        }
        String rawPath = frame.path("path").asString("");
        if (rawPath.isBlank()) {
            return null;
        }
        Path file = Path.of(rawPath).toAbsolutePath().normalize();
        boolean allowed = (parentDir != null && file.startsWith(parentDir)) || file.startsWith(artifactsRoot);
        if (!allowed || Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            String ext = file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".png") ? "png" : "jpg";
            return bytes.length == 0 ? null : new ExtractedFrame(offsetMs, url, ext, bytes);
        } catch (IOException e) {
            log.debug("读取录像引用帧失败 {}: {}", file, e.getMessage());
            return null;
        }
    }

    private Path writeConcatFrames(Path tempDir, List<ExtractedFrame> frames) throws IOException {
        StringBuilder concat = new StringBuilder("ffconcat version 1.0\n");
        String lastFile = "";
        for (int i = 0; i < frames.size(); i++) {
            ExtractedFrame cur = frames.get(i);
            String name = String.format(Locale.ROOT, "frame-%05d.%s", i, cur.ext());
            Files.write(tempDir.resolve(name), cur.bytes());
            long ms =
                i + 1 < frames.size() ? Math.clamp(frames.get(i + 1).offsetMs() - cur.offsetMs(), 40L, 2000L) : 500L;
            concat.append("file '").append(name).append("'\nduration ")
                .append(String.format(Locale.ROOT, "%.3f\n", ms / 1000.0));
            lastFile = name;
        }
        if (!lastFile.isEmpty()) {
            concat.append("file '").append(lastFile).append("'\n");
        }
        Path listFile = tempDir.resolve("list.txt");
        FileTrees.writeAtomic(listFile, concat.toString());
        return listFile;
    }

    private String resolveRecordingId(String sessionId, String recordingId) {
        if (evidence == null || sessionId == null || sessionId.isBlank() || recordingId == null
            || recordingId.isBlank()) {
            return "";
        }
        String id = recordingId.strip();
        if (evidence.resolveRecording(sessionId, id).isPresent()) {
            return id;
        }
        if (!"latest".equalsIgnoreCase(id)) {
            return "";
        }
        for (BrowserEvidenceRecord item : evidence.list(sessionId, "",
            BrowserEvidenceService.MAX_RECORDS_PER_SESSION)) {
            if (!item.recordingPath().isBlank() && evidence.resolveRecording(sessionId, item.id()).isPresent()) {
                return item.id();
            }
        }
        return "";
    }

    private Map<String, Object> invokeSidecarJson(String sessionId, String browserSessionId, String op,
        Map<String, Object> args) {
        Map<String, Object> raw = browserControl.userAction(sessionId, browserSessionId, op, args);
        if (raw == null) {
            return Map.of("ok", false, "error", "浏览器未返回响应");
        }
        if (!Boolean.TRUE.equals(raw.get("ok"))) {
            return raw;
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("ok", true);
        if (raw.get("text") instanceof String text && !text.isBlank()) {
            int brace = text.indexOf('{');
            try {
                if (brace >= 0) {
                    Map<String, Object> parsed = mapper.readValue(text.substring(brace), MAP_TYPE);
                    if (parsed != null) {
                        merged.putAll(parsed);
                    }
                } else {
                    merged.put("text", text);
                }
            } catch (RuntimeException e) {
                log.debug("解析 sidecar {} JSON 失败: {}", op, e.getMessage());
                merged.put("text", text);
            }
        }
        for (String key : List.of("url", "title", "browserSessionId", "consoleErrors", "failedRequests")) {
            if (!merged.containsKey(key) && raw.containsKey(key)) {
                merged.put(key, raw.get(key));
            }
        }
        return merged;
    }

    private Path sessionExportDir(String sessionId, boolean create) {
        Path dir = exportsRoot.resolve(sanitizeSegment(sessionId)).toAbsolutePath().normalize();
        Checks.isTrue(dir.startsWith(exportsRoot), () -> new IllegalArgumentException("非法会话编号: " + sessionId));
        if (create) {
            try {
                return Files.createDirectories(dir);
            } catch (IOException e) {
                throw new IllegalStateException("无法创建浏览器导出目录: " + dir, e);
            }
        }
        return dir;
    }

    private static String sanitizeSegment(String value) {
        String cleaned = value == null ? "" : value.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.isBlank() || ".".equals(cleaned) || "..".equals(cleaned) ? "default" : cleaned;
    }

    private static String sessionPath(String sessionId, String kind, String tail) {
        String sid = URLEncoder.encode(sessionId == null ? "" : sessionId, StandardCharsets.UTF_8).replace("+", "%20");
        String leaf = URLEncoder.encode(tail == null ? "" : tail, StandardCharsets.UTF_8).replace("+", "%20");
        return "/api/sessions/" + sid + "/browser/" + kind + "/" + leaf;
    }

    static String ffmpegBinaryName() {
        return HostOs.isWindows() ? "ffmpeg.exe" : "ffmpeg";
    }

    static String ffmpegInstallHint() {
        if (HostOs.isMac()) {
            return "macOS 可运行: brew install ffmpeg";
        }
        return HostOs.isWindows() ? "Windows 可运行: winget install Gyan.FFmpeg 或 choco install ffmpeg"
            : "Linux 可运行: sudo apt install ffmpeg 或 sudo dnf install ffmpeg";
    }

    static FfmpegRunner systemFfmpeg(String binary) {
        return new FfmpegRunner() {
            @Override
            public boolean isAvailable() {
                try {
                    return ProcessSupport.captureUtf8(new ProcessBuilder(binary, "-version"), PROBE_TIMEOUT, 4096)
                        .exitCode() == 0;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                } catch (Exception e) {
                    log.debug("探测 ffmpeg 不可用 ({}): {}", binary, e.getMessage());
                    return false;
                }
            }

            @Override
            public String transcode(Path concatList, Path outputFile, String format, int width, int height) {
                int w = Math.max(2, (width / 2) * 2);
                int h = Math.max(2, (height / 2) * 2);
                String vf = width > 0 && height > 0
                    ? String.format(Locale.ROOT,
                        "scale=%d:%d:force_original_aspect_ratio=decrease,pad=%d:%d:(ow-iw)/2:(oh-ih)/2", w, h, w, h)
                    : "scale=trunc(iw/2)*2:trunc(ih/2)*2";
                List<String> cmd = new ArrayList<>(
                    List.of(binary, "-y", "-f", "concat", "-safe", "0", "-i", concatList.toString(), "-vf", vf));
                cmd.addAll("webm".equals(format) ? List.of("-c:v", "libvpx", "-b:v", "1M")
                    : List.of("-c:v", "libx264", "-pix_fmt", "yuv420p", "-movflags", "+faststart"));
                cmd.add(outputFile.toString());
                try {
                    ProcessSupport.CapturedOutput out = ProcessSupport.captureUtf8(
                        new ProcessBuilder(cmd).directory(concatList.getParent().toFile()), TRANSCODE_TIMEOUT, 8192);
                    if (out.exitCode() == 0) {
                        return null;
                    }
                    String[] lines = (out.output() == null ? "" : out.output().strip()).split("\\R");
                    String tail = lines.length == 0 || lines[lines.length - 1].isBlank() ? "退出码 " + out.exitCode()
                        : lines[lines.length - 1].strip();
                    return tail.length() > 200 ? tail.substring(0, 200) : tail;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "视频转码被中断";
                } catch (Exception e) {
                    return e.getMessage() == null ? "执行 ffmpeg 超时或异常" : e.getMessage();
                }
            }
        };
    }

    record ExtractedFrame(long offsetMs, String url, String ext, byte[] bytes) {
    }

    record ReplayData(List<ExtractedFrame> frames, int width, int height) {
    }

    interface FfmpegRunner {
        boolean isAvailable();

        /** 返回 {@code null} 表示成功，否则返回错误原因。 */
        String transcode(Path concatList, Path outputFile, String format, int width, int height);
    }
}
