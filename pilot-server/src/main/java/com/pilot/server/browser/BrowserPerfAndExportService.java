package com.pilot.server.browser;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器性能审计代理与过程录像视频转码导出服务（CWV / Trace / Lighthouse / 堆快照 / 节流 / MP4 / WebM）。
 */
@Service
@Slf4j
public class BrowserPerfAndExportService {

    private static final Set<String> NETWORK_PRESETS = Set.of("none", "fast-3g", "slow-3g", "offline"); // 合法网络节流档位
    private static final Set<String> VIDEO_FORMATS = Set.of("mp4", "webm"); // 支持的视频导出格式
    private static final Pattern SAFE_EXPORT_NAME =
        Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,120}\\.(mp4|webm|heapsnapshot|json)$"); // 安全导出文件名
    private static final Pattern UNSAFE_SEGMENT = Pattern.compile("[^A-Za-z0-9._-]"); // 路径段非法字符
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {}; // JSON 对象泛型

    private final BrowserControlService browserControl; // 浏览器控制与 sidecar 调度入口
    private final BrowserEvidenceService evidence; // 会话证据与录像文件查询服务
    private final Path exportsRoot; // 导出文件根目录
    private final ObjectMapper mapper; // JSON 编解码器
    private final FfmpegRunner ffmpegRunner; // 视频转码执行器

    @Autowired
    public BrowserPerfAndExportService(BrowserControlService browserControl, BrowserEvidenceService evidence,
        PilotDataDir dataDir, ObjectMapper mapper) {
        this(browserControl, evidence,
            Checks.isNotNull(dataDir, "PilotDataDir 不能为空").file("browser-evidence", "exports"), mapper,
            BrowserPerfVideoExporter.systemFfmpeg(BrowserPerfVideoExporter.ffmpegBinaryName()));
    }

    BrowserPerfAndExportService(BrowserControlService browserControl, BrowserEvidenceService evidence, Path exportsRoot,
        ObjectMapper mapper, FfmpegRunner ffmpegRunner) {
        this.browserControl = Checks.isNotNull(browserControl, "BrowserControlService 不能为空");
        this.evidence = evidence;
        this.exportsRoot = Checks.isNotNull(exportsRoot, "导出根目录不能为空").toAbsolutePath().normalize();
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.ffmpegRunner = Checks.isNotNull(ffmpegRunner, "FfmpegRunner 不能为空");
    }

    /** 执行页面性能审计，可选附带 CDP Trace 采集与下载地址拼接 */
    public Map<String, Object> perfAudit(String sessionId, String browserSessionId, boolean trace,
        Integer traceDurationMs) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("evidenceDir", sessionExportDir(sessionId, true).toString());
        if (trace) {
            args.put("trace", true);
        }
        // 把单次跟踪时间限制在 5 秒内，免得一次检查留下过大的文件。
        if (traceDurationMs != null && traceDurationMs > 0) {
            args.put("traceDurationMs", Math.min(5000, traceDurationMs));
        }
        Map<String, Object> res = invokeSidecarJson(sessionId, browserSessionId, "perf_audit", args);
        // 有些检查只返回指标，拿到合法文件名才给页面补下载地址。
        if (!(res.get("trace") instanceof Map<?, ?> map) || !(map.get("filename") instanceof String name)
            || !isSafeExportFilename(name)) {
            return res;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((k, v) -> copy.put(String.valueOf(k), v));
        copy.put("downloadUrl", sessionPath(sessionId, "exports", name));
        res.put("trace", copy);
        return res;
    }

    /** 执行 Lighthouse 或内置 CDP 审计 */
    public Map<String, Object> lighthouseAudit(String sessionId, String browserSessionId, boolean forceBuiltin) {
        return invokeSidecarJson(sessionId, browserSessionId, "lighthouse_audit",
            forceBuiltin ? Map.of("forceBuiltin", true) : Map.of());
    }

    /** 采集 V8 堆快照并补齐受控下载路径 */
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

    /** 下发 CPU 与网络节流模拟配置 */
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

    /** 将指定过程录像（支持 latest）转码导出为 MP4 或 WebM 视频；缺少 ffmpeg 时优雅降级 */
    public Map<String, Object> exportRecording(String sessionId, String recordingId, String rawFormat) {
        String format = rawFormat == null || rawFormat.isBlank() ? "mp4" : rawFormat.strip().toLowerCase(Locale.ROOT);
        if (!VIDEO_FORMATS.contains(format)) {
            return Map.of("ok", false, "error", "仅支持导出 mp4 或 webm 视频格式");
        }
        // 先把 latest 换成具体录像编号，再查本会话能读的文件。
        String effectiveId = resolveRecordingId(sessionId, recordingId);
        Optional<Path> replayPath =
            effectiveId.isEmpty() ? Optional.empty() : evidence.resolveRecording(sessionId, effectiveId);
        if (replayPath.isEmpty()) {
            return Map.of("ok", false, "format", format, "error", "找不到对应的过程录像文件，请先完成一次浏览器录屏。");
        }
        String replayUrl = sessionPath(sessionId, "evidence", effectiveId) + "/recording";
        // 转不了视频也能看原始回放，把可用链接一起返回。
        if (!ffmpegRunner.isAvailable()) {
            return Map.of("ok", false, "format", format, "fallbackReason",
                "本机未检测到 ffmpeg，无法转码为视频；已保留逐帧 .replay.json 录像供回放。", "installHint", ffmpegInstallHint(), "replayUrl",
                replayUrl);
        }
        return transcodeReplay(sessionId, effectiveId, replayPath.get(), format, replayUrl);
    }

    /** 校验导出文件名是否安全，禁止路径穿越与未允许的扩展名 */
    public boolean isSafeExportFilename(String filename) {
        return filename != null && !filename.contains("..") && SAFE_EXPORT_NAME.matcher(filename).matches();
    }

    /** 定位受控导出目录下的具体文件，拒绝符号链接与目录逃逸 */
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

    ReplayData parseReplayFrames(Path replayFile) throws IOException {
        return BrowserPerfVideoExporter.parseReplayFrames(mapper, replayFile);
    }

    static String ffmpegBinaryName() {
        return BrowserPerfVideoExporter.ffmpegBinaryName();
    }

    static String ffmpegInstallHint() {
        return BrowserPerfVideoExporter.ffmpegInstallHint();
    }

    static FfmpegRunner systemFfmpeg(String binary) {
        return BrowserPerfVideoExporter.systemFfmpeg(binary);
    }

    /** 按录像里的时间间隔拼出视频，失败时仍保留原始回放。 */
    private Map<String, Object> transcodeReplay(String sessionId, String effectiveId, Path replayFile, String format,
        String replayUrl) {
        Path tempDir = null;
        Path outFile = null;
        try {
            ReplayData replay = parseReplayFrames(replayFile);
            if (replay.getFrames().isEmpty()) {
                return Map.of("ok", false, "format", format, "error", "录像中不包含可导出的页面画面帧。", "replayUrl", replayUrl);
            }
            // 逐帧图片只在转码过程中用，和最终给用户下载的视频分开放。
            tempDir = Files.createTempDirectory("pilot-video-export-");
            Path concatList = BrowserPerfVideoExporter.writeConcatFrames(tempDir, replay.getFrames());
            Path sessionDir = sessionExportDir(sessionId, true);
            String filename = "rec-" + sanitizeSegment(effectiveId) + "-" + System.currentTimeMillis() + "." + format;
            outFile = sessionDir.resolve(filename).toAbsolutePath().normalize();
            Checks.isTrue(outFile.startsWith(sessionDir), "非法导出路径");

            String error =
                ffmpegRunner.transcode(concatList, outFile, format, replay.getWidth(), replay.getHeight());
            // 命令成功退出也可能只留下空文件，确认有内容才给下载地址。
            if (error != null || !Files.isRegularFile(outFile) || Files.size(outFile) == 0L) {
                Files.deleteIfExists(outFile);
                return Map.of("ok", false, "format", format, "error", "视频转码失败：" + (error == null ? "空输出" : error),
                    "replayUrl", replayUrl);
            }
            return Map.of("ok", true, "format", format, "filename", filename, "path", outFile.toString(), "downloadUrl",
                sessionPath(sessionId, "exports", filename), "sizeBytes", Files.size(outFile), "frameCount",
                replay.getFrames().size());
        } catch (IOException | RuntimeException e) {
            if (outFile != null) {
                FileTrees.deleteBestEffort(outFile);
            }
            log.warn("导出录像失败 session={} recording={}: {}", sessionId, effectiveId, e.getMessage());
            return Map.of("ok", false, "format", format, "error", "导出录像失败：" + e.getMessage(), "replayUrl", replayUrl);
        } finally {
            // 不管转码有没有成功，都清掉临时图片和播放清单。
            if (tempDir != null) {
                FileTrees.deleteBestEffort(tempDir);
            }
        }
    }

    /** 只有明确要求 latest 才去找最近的录像，指定编号找不到不能悄悄换一份。 */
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
        // 记录按时间倒序排列，跳过只有记录但文件已经清掉的项。
        for (BrowserEvidenceRecord item : evidence.list(sessionId, "",
            BrowserEvidenceService.MAX_RECORDS_PER_SESSION)) {
            if (!item.recordingPath().isBlank() && evidence.resolveRecording(sessionId, item.id()).isPresent()) {
                return item.id();
            }
        }
        return "";
    }

    /** 把浏览器的文本回复拆成页面可直接使用的字段。 */
    private Map<String, Object> invokeSidecarJson(String sessionId, String browserSessionId, String op,
        Map<String, Object> args) {
        Map<String, Object> raw = browserControl.userAction(sessionId, browserSessionId, op, args);
        if (raw == null) {
            return Map.of("ok", false, "error", "浏览器未返回响应");
        }
        if (!Boolean.TRUE.equals(raw.get("ok"))) {
            return raw;
        }
        // 先保留操作本身给出的数据，再从外层回复补上缺失的页面信息。
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("ok", true);
        mergeSidecarTextJson(op, raw.get("text"), merged);
        for (String key : List.of("url", "title", "browserSessionId", "consoleErrors", "failedRequests")) {
            if (!merged.containsKey(key) && raw.containsKey(key)) merged.put(key, raw.get(key));
        }
        return merged;
    }

    /** 有些回复在 JSON 前还写了一行说明，解析不了就原样交给页面。 */
    private void mergeSidecarTextJson(String op, Object rawText, Map<String, Object> merged) {
        if (!(rawText instanceof String text) || text.isBlank()) return;
        // 从第一个左花括号开始尝试，纯文本不用交给 JSON 解析器。
        int brace = text.indexOf('{');
        if (brace < 0) {
            merged.put("text", text);
            return;
        }
        try {
            Map<String, Object> parsed = mapper.readValue(text.substring(brace), MAP_TYPE);
            if (parsed != null) merged.putAll(parsed);
        } catch (RuntimeException e) {
            log.debug("解析 sidecar {} JSON 失败: {}", op, e.getMessage());
            merged.put("text", text);
        }
    }

    /** 查询和写入共用会话目录，只有写入时才需要创建。 */
    private Path sessionExportDir(String sessionId, boolean create) {
        Path dir = exportsRoot.resolve(sanitizeSegment(sessionId)).toAbsolutePath().normalize();
        Checks.isTrue(dir.startsWith(exportsRoot), "非法会话编号: " + sessionId);
        if (!create) return dir;
        try {
            return Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建浏览器导出目录: " + dir, e);
        }
    }

    /** 会话号要当成一个目录名用，不能让点号把路径带到上一级。 */
    private static String sanitizeSegment(String value) {
        String cleaned = value == null ? "" : UNSAFE_SEGMENT.matcher(value).replaceAll("_");
        return cleaned.isBlank() || ".".equals(cleaned) || "..".equals(cleaned) ? "default" : cleaned;
    }

    /** 会话号和文件名分别编码，路径中的空格用 %20 表示。 */
    private static String sessionPath(String sessionId, String kind, String tail) {
        String sid = URLEncoder.encode(sessionId == null ? "" : sessionId, StandardCharsets.UTF_8).replace("+", "%20");
        String leaf = URLEncoder.encode(tail == null ? "" : tail, StandardCharsets.UTF_8).replace("+", "%20");
        return "/api/sessions/" + sid + "/browser/" + kind + "/" + leaf;
    }

    /** 解析后的单帧画面数据 */
    @Getter
    @Setter
    static class ExtractedFrame {
        private long offsetMs; // 相对起始时间偏移（毫秒）
        private String url; // 当前帧页面地址
        private String ext; // 图像扩展名（jpg / png）
        private byte[] bytes; // 图像原始字节

        ExtractedFrame(long offsetMs, String url, String ext, byte[] bytes) {
            this.offsetMs = offsetMs;
            this.url = url;
            this.ext = ext;
            this.bytes = bytes;
        }
    }

    /** 解析后的过程录像帧序列与视口尺寸 */
    @Getter
    @Setter
    static class ReplayData {
        private List<ExtractedFrame> frames; // 有序有效画面帧
        private int width; // 视口宽度
        private int height; // 视口高度

        ReplayData(List<ExtractedFrame> frames, int width, int height) {
            this.frames = frames;
            this.width = width;
            this.height = height;
        }
    }

    interface FfmpegRunner {
        boolean isAvailable();

        /** 返回 null 表示成功，否则返回错误原因 */
        String transcode(Path concatList, Path outputFile, String format, int width, int height);
    }
}
