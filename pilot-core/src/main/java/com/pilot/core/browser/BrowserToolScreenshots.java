package com.pilot.core.browser;

import com.pilot.core.tool.runtime.ToolArtifacts;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.ImageFiles;
import com.pilot.core.workspace.PathValidator;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 浏览器产物目录管理、截图标准化与工作区原子转码落盘工具
 */
@Slf4j
final class BrowserToolScreenshots {

    static final int MAX_SCREENSHOTS_KEPT = 40; // 每个会话保留的内部截图上限
    static final int MAX_DOWNLOADS_KEPT = 40; // 每个会话保留的下载文件上限
    static final int MAX_RECORDINGS_KEPT = 20; // 每个会话保留的录像文件上限

    private static final long MAX_SCREENSHOT_BYTES = 16L * 1024 * 1024; // 单张截图最大字节数（16 MiB）

    private BrowserToolScreenshots() {
    }

    /**
     * 校验、标准化 sidecar 截图，并按需原子转码保存到工作区目标路径
     */
    static PreparedScreenshot prepareScreenshot(String rawScreenshotPath, Path workspaceOutput, PathValidator paths,
            Map<String, Object> metadata) {
        Path file = Path.of(rawScreenshotPath);

        // 1. 校验原始截图文件合法性并执行标准化编码
        LoadedScreenshot loaded = loadNormalizedScreenshot(file);
        if (loaded.getNorm() == null) {
            prune(file.getParent(), MAX_SCREENSHOTS_KEPT);
            String reason = loaded.getInvalidReason() == null ? "图片数据无效" : loaded.getInvalidReason();
            return PreparedScreenshot.failure("截图文件无效或已损坏（" + reason + "）");
        }
        ImageFiles.Normalization norm = loaded.getNorm();

        // 2. 写回标准化后的内部证据截图并清理旧截图
        Path stored = file.resolveSibling(ImageFiles.replaceExtension(file.getFileName().toString(), norm.extension()));
        if (!writeNormalizedScreenshot(file, stored, norm)) {
            prune(file.getParent(), MAX_SCREENSHOTS_KEPT);
            return PreparedScreenshot.failure("截图标准化写入失败");
        }
        prune(stored.getParent(), MAX_SCREENSHOTS_KEPT);

        // 3. 如显式指定工作区输出路径，按目标扩展名转码并原子落盘
        String outputPath;
        if (workspaceOutput != null) {
            String saveError = saveWorkspaceScreenshot(workspaceOutput, loaded.getRawBytes(), norm);
            if (saveError != null) return PreparedScreenshot.failure(saveError);
            outputPath = paths != null ? paths.display(workspaceOutput)
                    : workspaceOutput.toAbsolutePath().normalize().toString();
        } else {
            outputPath = BrowserToolSchema.str(metadata.get("outputPath"));
        }
        return PreparedScreenshot.ok(stored, norm.mimeType(), outputPath);
    }

    /**
     * 校验并把 sidecar 截图文件转码/原子写入工作区指定路径；返回失败原因或 null（成功）
     */
    static String validateAndSaveWorkspaceScreenshot(String rawScreenshotPath, Path workspaceOutput) {
        if (workspaceOutput == null) {
            return null;
        }
        if (rawScreenshotPath == null || rawScreenshotPath.isBlank()) {
            return "未取得截图文件，无法写入工作区截图";
        }
        Path file = Path.of(rawScreenshotPath);
        try {
            if (!Files.isRegularFile(file)) {
                return "图片文件不存在";
            }
            long size = Files.size(file);
            if (size <= 0 || size > MAX_SCREENSHOT_BYTES) {
                return size <= 0 ? "图片文件为空" : "图片超过大小上限";
            }
            byte[] rawBytes = Files.readAllBytes(file);
            ImageFiles.Normalization norm = ImageFiles.normalize(rawBytes);
            if (!norm.ok()) {
                return norm.reason() == null ? "图片数据无效" : norm.reason();
            }
            return saveWorkspaceScreenshot(workspaceOutput, rawBytes, norm);
        } catch (IOException | SecurityException e) {
            return "读取图片失败：" + e.getMessage();
        }
    }

    static Path nextScreenshot(String sessionId, long sequence) {
        Path dir = ToolArtifacts.directory(sessionBucket(sessionId));
        return dir.resolve("shot-" + System.currentTimeMillis() + "-" + sequence + ".png");
    }

    static Path nextDownloadDir(String sessionId) {
        return ToolArtifacts.directory(sessionBucket(sessionId) + "/downloads");
    }

    static Path nextRecordingDir(String browserSessionId) {
        return ToolArtifacts.directory(sessionBucket(browserSessionId) + "/recordings");
    }

    static Path nextRecordingFile(String browserSessionId) {
        return nextRecordingDir(browserSessionId).resolve(
                "rec-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 6)
                        + ".replay.json");
    }

    /**
     * 截图与下载目录只留最近若干份，防止长会话把数据目录撑满
     */
    static void prune(Path dir, int maxKept) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> sorted = files.filter(Files::isRegularFile)
                    .sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed()).toList();
            for (int i = maxKept; i < sorted.size(); i++) {
                Files.deleteIfExists(sorted.get(i));
            }
        } catch (IOException ignored) {
            // 清理失败不影响本次结果
        }
    }

    private static String sessionBucket(String id) {
        String clean = id == null || id.isBlank() ? "default" : id;
        return "browser/" + clean.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String saveWorkspaceScreenshot(Path workspaceOutput, byte[] rawBytes,
            ImageFiles.Normalization norm) {
        String targetFormat = BrowserCommand.screenshotOutputExtension(workspaceOutput);
        if (targetFormat == null) {
            return "工作区截图格式不受支持：" + workspaceOutput.getFileName();
        }
        byte[] outputBytes = encodeForOutputFormat(rawBytes, norm, targetFormat);
        if (outputBytes == null || outputBytes.length == 0) {
            return "工作区截图转码失败（目标格式：" + targetFormat + "）";
        }
        try {
            if (Files.isSymbolicLink(workspaceOutput) || (Files.exists(workspaceOutput, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(workspaceOutput, LinkOption.NOFOLLOW_LINKS))) {
                return "工作区截图目标不是普通文件，拒绝写入：" + workspaceOutput.getFileName();
            }
            FileTrees.writeAtomic(workspaceOutput, outputBytes);
            return null;
        } catch (IOException e) {
            log.warn("写入工作区截图失败：{}", workspaceOutput, e);
            return "保存工作区截图失败：" + e.getMessage();
        }
    }

    private static byte[] encodeForOutputFormat(byte[] rawBytes, ImageFiles.Normalization norm, String targetFormat) {
        String rawMime = ImageFiles.sniffSupportedImageMime(rawBytes);
        if ("png".equals(targetFormat)) {
            if ("image/png".equals(rawMime)) {
                return rawBytes;
            }
            if ("image/png".equals(norm.mimeType())) {
                return norm.bytes();
            }
            return transcodeImage(rawBytes, "png", true);
        }
        if ("image/jpeg".equals(norm.mimeType())) {
            return norm.bytes();
        }
        if ("image/jpeg".equals(rawMime)) {
            return rawBytes;
        }
        return transcodeImage(rawBytes, "jpg", false);
    }

    private static LoadedScreenshot loadNormalizedScreenshot(Path file) {
        try {
            if (!Files.isRegularFile(file)) return LoadedScreenshot.invalid("图片文件不存在");
            long size = Files.size(file);
            if (size <= 0) return LoadedScreenshot.invalid("图片文件为空");
            if (size > MAX_SCREENSHOT_BYTES) return LoadedScreenshot.invalid("图片超过大小上限");
            byte[] rawBytes = Files.readAllBytes(file);
            ImageFiles.Normalization norm = ImageFiles.normalize(rawBytes);
            if (!norm.ok()) return LoadedScreenshot.invalid(norm.reason());
            return LoadedScreenshot.valid(rawBytes, norm);
        } catch (IOException | SecurityException e) {
            return LoadedScreenshot.invalid("读取图片失败：" + e.getMessage());
        }
    }

    private static boolean writeNormalizedScreenshot(Path file, Path stored, ImageFiles.Normalization norm) {
        if (!norm.reencoded() && stored.equals(file)) return true;
        try {
            Files.write(stored, norm.bytes());
            if (!stored.equals(file)) Files.deleteIfExists(file);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static byte[] transcodeImage(byte[] sourceBytes, String format, boolean keepAlpha) {
        try {
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(sourceBytes));
            if (decoded == null) return null;
            BufferedImage target = flattenAlphaToRgb(decoded, keepAlpha);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            return ImageIO.write(target, format, out) ? out.toByteArray() : null;
        } catch (IOException | RuntimeException e) {
            log.debug("截图转码为 {} 失败", format, e);
            return null;
        }
    }

    private static BufferedImage flattenAlphaToRgb(BufferedImage decoded, boolean keepAlpha) {
        if (keepAlpha || !decoded.getColorModel().hasAlpha()) return decoded;
        BufferedImage target = new BufferedImage(decoded.getWidth(), decoded.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = target.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, decoded.getWidth(), decoded.getHeight());
            g.drawImage(decoded, 0, 0, null);
        } finally {
            g.dispose();
        }
        return target;
    }

    @Getter
    private static class LoadedScreenshot {

        private final byte[] rawBytes; // 原始截图字节数组
        private final ImageFiles.Normalization norm; // 标准化结果；null 表示无效
        private final String invalidReason; // 校验失败原因

        private LoadedScreenshot(byte[] rawBytes, ImageFiles.Normalization norm, String invalidReason) {
            this.rawBytes = rawBytes;
            this.norm = norm;
            this.invalidReason = invalidReason;
        }

        private static LoadedScreenshot valid(byte[] rawBytes, ImageFiles.Normalization norm) {
            return new LoadedScreenshot(rawBytes, norm, null);
        }

        private static LoadedScreenshot invalid(String reason) {
            return new LoadedScreenshot(null, null, reason);
        }
    }

    @Getter
    static class PreparedScreenshot {

        private final Path storedPath; // 标准化后的内部证据截图路径
        private final String mimeType; // 标准化截图 MIME 类型
        private final String outputPath; // 写入的工作区相对路径（未请求时为空串）
        private final String failureReason; // 失败原因；null 表示成功

        private PreparedScreenshot(Path storedPath, String mimeType, String outputPath, String failureReason) {
            this.storedPath = storedPath;
            this.mimeType = mimeType;
            this.outputPath = outputPath;
            this.failureReason = failureReason;
        }

        private static PreparedScreenshot ok(Path storedPath, String mimeType, String outputPath) {
            return new PreparedScreenshot(storedPath, mimeType, outputPath, null);
        }

        private static PreparedScreenshot failure(String reason) {
            return new PreparedScreenshot(null, null, "", reason);
        }
    }
}
