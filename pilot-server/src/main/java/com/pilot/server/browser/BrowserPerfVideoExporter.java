package com.pilot.server.browser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.tool.runtime.ToolArtifacts;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.server.browser.BrowserPerfAndExportService.ExtractedFrame;
import com.pilot.server.browser.BrowserPerfAndExportService.FfmpegRunner;
import com.pilot.server.browser.BrowserPerfAndExportService.ReplayData;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器过程录像帧解析与 FFmpeg 转码协作者：负责读取 .replay.json 帧序列、生成 ffconcat 清单及跨平台调用 ffmpeg。
 */
@Slf4j
final class BrowserPerfVideoExporter {

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(3); // ffmpeg 可用性探测超时
    private static final Duration TRANSCODE_TIMEOUT = Duration.ofSeconds(90); // 视频转码超时上限
    private static final Pattern LINE_SPLIT = Pattern.compile("\\R"); // 跨平台换行切分

    private BrowserPerfVideoExporter() {
    }

    /** 解析 .replay.json 录像帧序列，跳过开头空白帧并校验引用文件路径边界 */
    static ReplayData parseReplayFrames(ObjectMapper mapper, Path replayFile) throws IOException {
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
                // 老录像可能没有窗口尺寸，缺哪一项就从能读出的画面里补哪一项。
                width = width <= 0 ? frame.path("w").asInt(0) : width;
                height = height <= 0 ? frame.path("h").asInt(0) : height;
                raw.add(parsed);
            }
        }
        // 找到真正打开网页的那一帧再开始，实在找不到就保留全部画面。
        int firstReal = 0;
        for (int i = 0; i < raw.size(); i++) {
            String url = raw.get(i).getUrl();
            if (!url.isBlank() && !"about:blank".equals(url)) {
                firstReal = i;
                break;
            }
        }
        return new ReplayData(List.copyOf(raw.subList(firstReal, raw.size())), width, height);
    }

    /** 将提取后的帧写入临时目录并生成 ffmpeg ffconcat 播放清单 */
    static Path writeConcatFrames(Path tempDir, List<ExtractedFrame> frames) throws IOException {
        StringBuilder concat = new StringBuilder("ffconcat version 1.0\n");
        String lastFile = "";
        for (int i = 0; i < frames.size(); i++) {
            ExtractedFrame cur = frames.get(i);
            String name = String.format(Locale.ROOT, "frame-%05d.%s", i, cur.getExt());
            Files.write(tempDir.resolve(name), cur.getBytes());
            // 用相邻截图的时间差还原停留时间，最后一张没有下一帧，固定留半秒。
            long ms = i + 1 < frames.size()
                ? Math.clamp(frames.get(i + 1).getOffsetMs() - cur.getOffsetMs(), 40L, 2000L) : 500L;
            concat.append("file '").append(name).append("'\nduration ")
                .append(String.format(Locale.ROOT, "%.3f\n", ms / 1000.0));
            lastFile = name;
        }
        // 把末帧再列一次，ffmpeg 才能按上面指定的时长展示它。
        if (!lastFile.isEmpty()) {
            concat.append("file '").append(lastFile).append("'\n");
        }
        Path listFile = tempDir.resolve("list.txt");
        FileTrees.writeAtomic(listFile, concat.toString());
        return listFile;
    }

    /** 返回当前操作系统对应的 ffmpeg 可执行文件名 */
    static String ffmpegBinaryName() {
        return HostOs.isWindows() ? "ffmpeg.exe" : "ffmpeg";
    }

    /** 返回当前操作系统对应的 ffmpeg 安装引导命令 */
    static String ffmpegInstallHint() {
        if (HostOs.isMac()) {
            return "macOS 可运行: brew install ffmpeg";
        }
        return HostOs.isWindows() ? "Windows 可运行: winget install Gyan.FFmpeg 或 choco install ffmpeg"
            : "Linux 可运行: sudo apt install ffmpeg 或 sudo dnf install ffmpeg";
    }

    /** 构造基于系统 ffmpeg 命令的转码执行器 */
    static FfmpegRunner systemFfmpeg(String binary) {
        return new FfmpegRunner() {
            @Override
            public boolean isAvailable() {
                try {
                    // 实际跑一次版本查询，光找到文件还不能说明命令可用。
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
                List<String> cmd = buildTranscodeCommand(binary, concatList, outputFile, format, width, height);
                try {
                    // 清单里是相对文件名，让转码进程从图片所在目录启动。
                    ProcessSupport.CapturedOutput out = ProcessSupport.captureUtf8(
                        new ProcessBuilder(cmd).directory(concatList.getParent().toFile()), TRANSCODE_TIMEOUT, 8192);
                    if (out.exitCode() == 0) {
                        return null;
                    }
                    // 失败时只取最后一行给用户看，免得整段转码日志淹没错误原因。
                    String[] lines = LINE_SPLIT.split(out.output() == null ? "" : out.output().strip());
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

    /** 画面宽高向下取偶数，避免编码器因尺寸不支持而退出。 */
    private static List<String> buildTranscodeCommand(String binary, Path concatList, Path outputFile, String format,
        int width, int height) {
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
        return cmd;
    }

    /** 回放既可能直接带着截图，也可能只记录了图片路径。 */
    private static ExtractedFrame parseFrame(JsonNode frame, Path parentDir, Path artifactsRoot) {
        long offsetMs = frame.has("offsetMs") ? frame.path("offsetMs").asLong(0L) : frame.path("ts").asLong(0L);
        String url = frame.path("url").asString("");
        String data = frame.path("data").asString("").strip();
        // 有图片数据就直接用，不依赖录制时的临时文件。
        if (!data.isBlank()) {
            return decodeBase64Frame(offsetMs, url, data);
        }
        String rawPath = frame.path("path").asString("");
        if (rawPath.isBlank()) {
            return null;
        }
        Path file = Path.of(rawPath).toAbsolutePath().normalize();
        // 只读录像旁边或浏览器产物目录中的普通图片文件，跳过软链接。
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

    /** 同一份录像里可能混着原始 Base64 和带类型前缀的图片。 */
    private static ExtractedFrame decodeBase64Frame(long offsetMs, String url, String rawData) {
        String data = rawData;
        String ext = "jpg";
        if (data.startsWith("data:") && data.indexOf(',') > 0) {
            int comma = data.indexOf(',');
            ext = data.substring(0, comma).toLowerCase(Locale.ROOT).contains("image/png") ? "png" : "jpg";
            data = data.substring(comma + 1);
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(data);
            // 有些截图没写格式，解码后再看看开头是不是 PNG 的标记。
            if (bytes.length >= 2 && bytes[0] == (byte)0x89 && bytes[1] == 0x50) {
                ext = "png";
            }
            return bytes.length == 0 ? null : new ExtractedFrame(offsetMs, url, ext, bytes);
        } catch (IllegalArgumentException e) {
            log.debug("忽略非法 Base64 录像帧: {}", e.getMessage());
            return null;
        }
    }
}
