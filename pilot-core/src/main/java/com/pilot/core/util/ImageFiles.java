package com.pilot.core.util;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

/**
 * 轻量图片文件校验、格式嗅探与标准化重编码工具
 * <p>
 * 在送入视觉模型与工具/附件接入边界前拦截截断、损坏、伪装扩展名或超规尺寸的图片，
 * 避免上游模型接口因无法解码整轮请求持续返回 HTTP 400。
 */
@Slf4j
public final class ImageFiles {

    public static final int DEFAULT_MAX_DIMENSION = 2048; // 标准化输出默认最长边像素上限
    public static final int DEFAULT_TARGET_BYTES = 2_000_000; // 常规压缩优先压到的目标字节数（约 2MB）
    public static final int DEFAULT_HARD_LIMIT_BYTES = 4_500_000; // 单图绝不允许突破的硬体积上限（约 4.5MB）

    /**
     * 图片校验结果：合法性、真实 MIME、像素尺寸、是否需转码为 JPEG 以及失败原因
     */
    public record Inspection(boolean valid, String detectedMime, int width, int height, boolean needsTranscode,
                             String reason) {

        static Inspection ok(String mime, int width, int height, boolean needsTranscode) {
            return new Inspection(true, mime, width, height, needsTranscode, "");
        }

        static Inspection fail(String reason) {
            return new Inspection(false, null, 0, 0, false, reason == null ? "图片数据无效" : reason);
        }
    }

    /**
     * 图片标准化重编码结果：输出字节、目标 MIME 与建议扩展名（用于入站与发模前的统一规范化落盘）
     */
    public record Normalization(boolean ok, byte[] bytes, String mimeType, String extension, int width, int height,
                                boolean reencoded, String reason) {

        static Normalization ok(byte[] bytes, String mimeType, String extension, int width, int height,
                                boolean reencoded) {
            return new Normalization(true, bytes, mimeType, extension, width, height, reencoded, "");
        }

        static Normalization fail(String reason) {
            return new Normalization(false, null, null, null, 0, 0, false, reason == null ? "图片标准化失败" : reason);
        }
    }

    /**
     * 原生 SIMD 图片编解码 SPI（通过 ServiceLoader 按需发现，保持包依赖单向无环）
     */
    public interface NativeImageCodec {

        Optional<Inspection> inspectImage(byte[] bytes);

        Optional<Normalization> normalizeImage(byte[] bytes, int maxDimension, int targetBytes, int hardLimitBytes);
    }

    private static final class NativeCodecHolder {

        private static final NativeImageCodec INSTANCE = discover();

        private NativeCodecHolder() {
        }

        /**
         * 通过 ServiceLoader 懒加载原生 SIMD 图片编解码器，没有或加载失败时静默退回纯 Java 实现
         */
        private static NativeImageCodec discover() {
            try {
                for (NativeImageCodec codec : ServiceLoader.load(NativeImageCodec.class)) {
                    return codec;
                }
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                log.debug("加载原生图片编解码 SPI 失败，将回退至纯 Java ImageIO：{}", e.getMessage());
            }
            return null;
        }
    }

    private ImageFiles() {
    }

    /**
     * 仅根据文件头魔数识别多模态接口原生支持的四种图片 MIME；不匹配返回 null
     */
    public static String sniffSupportedImageMime(byte[] bytes) {
        return ImageHeaders.sniffSupportedImageMime(bytes);
    }

    /**
     * 读取磁盘图片并校验文件长度与完整性
     */
    public static Inspection inspect(Path path, long maxBytes) {
        if (path == null || !Files.isRegularFile(path)) {
            return Inspection.fail("图片文件不存在");
        }

        // 先查磁盘文件大小挡掉空文件和超大文件，避免直接 readAllBytes 把大文件全读进堆内存
        try {
            long size = Files.size(path);
            if (size <= 0) {
                return Inspection.fail("图片文件为空");
            }
            if (maxBytes > 0 && size > maxBytes) {
                return Inspection.fail("图片超过大小上限");
            }
            return inspect(Files.readAllBytes(path));
        } catch (IOException | SecurityException e) {
            return Inspection.fail("读取图片失败：" + e.getMessage());
        }
    }

    /**
     * 按文件头魔数、容器结构完整性与像素解码校验图片字节
     */
    public static Inspection inspect(byte[] bytes) {
        return ImageHeaders.inspect(bytes);
    }

    /**
     * 使用默认分辨率与体积目标将图片标准化重编码为干净的可解码副本
     */
    public static Normalization normalize(byte[] rawBytes) {
        return normalize(rawBytes, DEFAULT_MAX_DIMENSION, DEFAULT_TARGET_BYTES, DEFAULT_HARD_LIMIT_BYTES);
    }

    /**
     * 入站与发模前统一标准化：先验头与解码，再按透明度保留干净 PNG 或转为受控分辨率 JPEG，
     * 消除截断尾部、异常色彩配置或假扩展名
     */
    public static Normalization normalize(byte[] rawBytes, int maxDimension, int targetBytes, int hardLimitBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return Normalization.fail("图片文件为空");
        }
        int maxDim = maxDimension > 0 ? maxDimension : DEFAULT_MAX_DIMENSION;
        int target = targetBytes > 0 ? targetBytes : DEFAULT_TARGET_BYTES;
        int hard = hardLimitBytes > 0 ? Math.max(target, hardLimitBytes) : Math.max(target, DEFAULT_HARD_LIMIT_BYTES);

        // 优先走原生 SIMD 编解码器；像素炸弹与损坏图直接 fail-closed 防 ImageIO OOM
        Normalization nativeResult = tryNormalizeNative(rawBytes, maxDim, target, hard);
        if (nativeResult != null) return nativeResult;

        Inspection info = inspect(rawBytes);
        if (!info.valid()) {
            return Normalization.fail(info.reason());
        }
        return ImageTranscoder.normalizeDecoded(rawBytes, info, maxDim, target, hard);
    }

    /**
     * 尝试走原生编解码器标准化；TIFF 跳过原生层，原生报错时除 WebP 外直接透传失败防 ImageIO OOM
     */
    private static Normalization tryNormalizeNative(byte[] rawBytes, int maxDim, int target, int hard) {
        NativeImageCodec nativeCodec = NativeCodecHolder.INSTANCE;
        if (nativeCodec == null || ImageHeaders.hasTiffMagic(rawBytes)) return null;
        Normalization result = nativeCodec.normalizeImage(rawBytes, maxDim, target, hard).orElse(null);
        if (result == null) return null;
        if (result.ok()) return result;
        // 仅对无法被像素解码的最小合成 WebP 头允许走后续 Java 头校验透传
        return ImageHeaders.hasWebpMagic(rawBytes) ? null : result;
    }

    /**
     * 将文件名扩展名替换为标准化后的目标扩展名（仅替换最后一段不超过 10 字符的扩展名）
     */
    public static String replaceExtension(String fileName, String extension) {
        // 规范化目标扩展名，去掉前导点号；没传扩展名就原样返回
        String ext = extension == null ? "" : extension.strip();
        if (ext.startsWith(".")) {
            ext = ext.substring(1);
        }
        if (ext.isEmpty()) {
            return fileName == null ? "" : fileName;
        }

        // 只替换文件名里长度 <= 10 的末段扩展名，防止把带点的版本号或长句误截断
        String base = fileName == null || fileName.isBlank() ? "image" : fileName;
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        int dot = base.lastIndexOf('.');
        if (dot > slash && dot > 0 && base.length() - dot - 1 <= 10) {
            return base.substring(0, dot + 1) + ext;
        }
        return base + "." + ext;
    }
}
