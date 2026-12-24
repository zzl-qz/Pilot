package com.pilot.server.settings;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.util.ImageFiles;
import com.pilot.kit.util.Checks;
import com.pilot.server.settings.AppearanceSettings.BackgroundPayloadTooLargeException;
import com.pilot.server.settings.AppearanceSettings.StoredBackgroundFile;
import com.pilot.server.settings.AppearanceSettings.UploadPayload;
import com.pilot.server.store.PilotDataDir;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 负责 {@code .pilot/appearance/} 目录下的自定义背景图片校验、原子落盘与旧文件清理。
 */
@Slf4j
class AppearanceBackgroundStorage {

    private static final int MAX_NAME_LENGTH = 80; // 展示文件名最大保留长度
    private static final Map<String, String> ALLOWED_IMAGE_MIMES =
        Map.of("image/png", "png", "image/jpeg", "jpg", "image/webp", "webp", "image/gif", "gif"); // 允许落盘的背景图 MIME 与扩展名映射
    private static final Pattern SAFE_STORED_FILE = Pattern.compile("^background-[A-Za-z0-9_-]+\\.(png|jpg|webp|gif)$"); // 磁盘背景文件名白名单格式
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cntrl}]"); // 控制字符清洗正则

    @Getter
    static class WrittenImage {
        private final String fileName; // 落盘文件名
        private final String mimeType; // 探测到的实际 MIME 类型
        private final String displayName; // 清洗后的展示文件名
        private final String version; // 用于缓存失效控制的版本号

        WrittenImage(String fileName, String mimeType, String displayName, String version) {
            this.fileName = fileName;
            this.mimeType = mimeType;
            this.displayName = displayName;
            this.version = version;
        }
    }

    private final Path appearanceDirectory; // 背景图片持久化根目录

    AppearanceBackgroundStorage(PilotDataDir dataDir) {
        Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        this.appearanceDirectory = dataDir.file("appearance").toAbsolutePath().normalize();
    }

    /** 校验上传图片内容与尺寸后原子写入磁盘，并清理此前遗留的背景文件。 */
    WrittenImage writeValidatedImage(UploadPayload payload) {
        byte[] bytes = validateUploadBytes(payload);
        ImageFiles.Inspection inspection = inspectUploadImage(bytes);
        String extension = ALLOWED_IMAGE_MIMES.get(inspection.detectedMime());
        String shortUuid = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String version = System.currentTimeMillis() + "-" + shortUuid;
        String fileName = "background-" + version + "." + extension;

        writeAtomically(fileName, bytes);
        String displayName = sanitizeDisplayName(payload.originalFilename(), extension);
        deleteOtherBackgroundFiles(fileName);
        return new WrittenImage(fileName, inspection.detectedMime(), displayName, version);
    }

    /** 校验白名单文件名并解析磁盘背景图片，防止路径穿越。 */
    Optional<StoredBackgroundFile> resolveStoredFile(String fileName, String mimeType, String version) {
        if (!SAFE_STORED_FILE.matcher(fileName).matches() || !ALLOWED_IMAGE_MIMES.containsKey(mimeType)) {
            return Optional.empty();
        }
        Path candidate = appearanceDirectory.resolve(fileName).normalize();
        if (!appearanceDirectory.equals(candidate.getParent()) || !Files.isRegularFile(candidate)) {
            return Optional.empty();
        }
        return Optional.of(new StoredBackgroundFile(candidate, mimeType, version));
    }

    void deleteFileQuietly(Path target) {
        try {
            Files.deleteIfExists(target);
        } catch (IOException ioError) {
            log.warn("删除背景图片文件失败（{}）：{}", target.getFileName(), ioError.getMessage());
        }
    }

    /** 读图片格式前先拦住空文件和过大的上传，超限和格式错误分别提示。 */
    private static byte[] validateUploadBytes(UploadPayload payload) {
        if (payload == null || payload.bytes() == null || payload.bytes().length == 0) {
            throw new IllegalArgumentException("上传的背景图片为空：expected non-empty PNG/JPEG/WebP/GIF");
        }
        if (payload.bytes().length > AppearanceSettings.MAX_BACKGROUND_BYTES) {
            throw new BackgroundPayloadTooLargeException("背景图片大小 " + payload.bytes().length + " 字节超过上限 "
                + AppearanceSettings.MAX_BACKGROUND_BYTES + " 字节（10 MB）");
        }
        return payload.bytes();
    }

    /** 文件名可以随便改，真正的图片格式和尺寸要从内容里读。 */
    private static ImageFiles.Inspection inspectUploadImage(byte[] bytes) {
        ImageFiles.Inspection inspection = ImageFiles.inspect(bytes);
        Checks.isTrue(inspection.valid(), "不支持或损坏的背景图片：" + inspection.reason());
        Checks.isTrue(ALLOWED_IMAGE_MIMES.containsKey(inspection.detectedMime()),
            "不支持的图片类型 \"" + inspection.detectedMime() + "\"：仅支持 PNG、JPEG、WebP 或 GIF");

        int limit = AppearanceSettings.MAX_BACKGROUND_DIMENSION;
        boolean validSize = inspection.width() > 0 && inspection.height() > 0 && inspection.width() <= limit
            && inspection.height() <= limit;
        Checks.isTrue(validSize,
            "图片尺寸 " + inspection.width() + "x" + inspection.height() + " 超出上限：最大允许 " + limit + "x" + limit);
        return inspection;
    }

    /** 先写临时文件，全部写完再替换背景图，中途失败也要清理临时文件。 */
    private void writeAtomically(String fileName, byte[] bytes) {
        Path tempFile = appearanceDirectory.resolve(fileName + ".tmp");
        Path targetFile = appearanceDirectory.resolve(fileName);
        try {
            Files.createDirectories(appearanceDirectory);
            Files.write(tempFile, bytes);
            moveReplacing(tempFile, targetFile);
        } catch (IOException ioError) {
            throw new UncheckedIOException("保存背景图片到磁盘失败", ioError);
        } finally {
            deleteFileQuietly(tempFile);
        }
    }

    /** 优先一次替换旧图片，文件系统不支持时再用普通的覆盖移动。 */
    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 只清理由背景上传生成的旧文件，保留当前正在用的那一张。 */
    private void deleteOtherBackgroundFiles(String keepFileName) {
        if (!Files.isDirectory(appearanceDirectory)) {
            return;
        }
        try (Stream<Path> entries = Files.list(appearanceDirectory)) {
            entries.filter(Files::isRegularFile).forEach(entry -> {
                String name = entry.getFileName().toString();
                // 外观目录可能还放了别的资源，不能直接清空目录。
                if (name.startsWith("background-") && !name.equals(keepFileName)) {
                    deleteFileQuietly(entry);
                }
            });
        } catch (IOException ioError) {
            log.warn("清理旧背景图片列表失败（目录：{}）：{}", appearanceDirectory, ioError.getMessage());
        }
    }

    /** 上传文件名可能带完整路径，只留下最后一段用于显示。 */
    private static String sanitizeDisplayName(String rawName, String extension) {
        if (rawName == null || rawName.isBlank()) {
            return "background." + extension;
        }
        String stripped = rawName.replace('\\', '/');
        int lastSlash = stripped.lastIndexOf('/');
        String baseName = lastSlash >= 0 ? stripped.substring(lastSlash + 1) : stripped;
        String clean = CONTROL_CHARS.matcher(baseName).replaceAll("_").strip();
        if (clean.isEmpty()) {
            return "background." + extension;
        }
        return clean.length() > MAX_NAME_LENGTH ? clean.substring(0, MAX_NAME_LENGTH) : clean;
    }
}
