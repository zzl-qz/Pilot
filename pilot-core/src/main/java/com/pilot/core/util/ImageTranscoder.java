package com.pilot.core.util;

import lombok.Getter;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.WritableRaster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;

/**
 * 纯 Java ImageIO 图片解码、透明度检测、缩放与阶梯压缩转码器
 */
final class ImageTranscoder {

    private static final int[] SCALE_DIMENSIONS = {2048, 1536, 1024, 768};
    private static final float[] JPEG_QUALITIES = {0.78f, 0.72f, 0.60f, 0.50f};
    private static final int[] FALLBACK_SCALE_DIMENSIONS = {640, 512, 384, 256, 192};
    private static final float[] FALLBACK_JPEG_QUALITIES = {0.45f, 0.40f, 0.34f, 0.28f, 0.24f};

    @Getter
    private static class EncodedJpeg {
        private final byte[] bytes; // 压缩后的 JPEG 字节数组
        private final int width; // 缩放后的宽度
        private final int height; // 缩放后的高度

        private EncodedJpeg(byte[] bytes, int width, int height) {
            this.bytes = bytes;
            this.width = width;
            this.height = height;
        }
    }

    private ImageTranscoder() {
    }

    static BufferedImage tryDecode(byte[] bytes) {
        try {
            return ImageIO.read(new ByteArrayInputStream(bytes));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * 对通过头校验的原始字节执行纯 Java 标准化重编码（保留动图 GIF、有透明度 PNG 或转为受控 JPEG）
     */
    static ImageFiles.Normalization normalizeDecoded(byte[] rawBytes, ImageFiles.Inspection info,
                                                     int maxDim, int target, int hard) {
        BufferedImage decoded = tryDecode(rawBytes);
        if (decoded == null) {
            if ("image/webp".equals(info.detectedMime()) && !info.needsTranscode()
                    && Math.max(info.width(), info.height()) <= maxDim && rawBytes.length <= hard) {
                return ImageFiles.Normalization.ok(rawBytes, "image/webp", "webp", info.width(), info.height(), false);
            }
            return ImageFiles.Normalization.fail("图片超出尺寸或大小上限且无法自动转码");
        }

        // 未超规的动态 GIF 直接透传以保留帧动画
        if ("image/gif".equals(info.detectedMime()) && isAnimatedGif(rawBytes)
                && Math.max(decoded.getWidth(), decoded.getHeight()) <= maxDim && rawBytes.length <= target) {
            return ImageFiles.Normalization.ok(rawBytes, "image/gif", "gif", decoded.getWidth(), decoded.getHeight(),
                    false);
        }

        // 带可见透明通道的 PNG 优先保留干净 PNG
        ImageFiles.Normalization pngResult = tryEncodeTransparentPng(decoded, info.detectedMime(), maxDim, target);
        if (pngResult != null) return pngResult;

        return compressToJpeg(decoded, maxDim, target, hard);
    }

    private static ImageFiles.Normalization tryEncodeTransparentPng(BufferedImage decoded, String mime,
                                                                    int maxDim, int target) {
        if (!"image/png".equals(mime) || !hasVisibleTransparency(decoded)) return null;
        BufferedImage scaled = scaleImage(decoded, maxDim, true);
        byte[] pngBytes = encodePng(scaled);
        if (pngBytes == null || pngBytes.length > target) return null;
        return ImageFiles.Normalization.ok(pngBytes, "image/png", "png", scaled.getWidth(), scaled.getHeight(), true);
    }

    private static ImageFiles.Normalization compressToJpeg(BufferedImage decoded, int maxDim, int target, int hard) {
        // 首轮按不放大原图尺寸以 0.86 质量尝试编码
        int initialDim = Math.min(maxDim, Math.max(decoded.getWidth(), decoded.getHeight()));
        EncodedJpeg best = encodeScaledJpeg(decoded, initialDim, 0.86f);
        if (best != null && best.getBytes().length <= target) return jpegOk(best);

        // 常规分辨率与质量阶梯压缩
        for (int i = 0; i < SCALE_DIMENSIONS.length; i++) {
            EncodedJpeg candidate = encodeScaledJpeg(decoded, Math.min(maxDim, SCALE_DIMENSIONS[i]), JPEG_QUALITIES[i]);
            if (candidate == null) continue;
            if (best == null || candidate.getBytes().length < best.getBytes().length) best = candidate;
            if (candidate.getBytes().length <= target) return jpegOk(candidate);
        }
        if (best != null && best.getBytes().length <= hard) return jpegOk(best);

        // 兜底强压缩档位，确保高熵大图尽量落入硬上限
        for (int i = 0; i < FALLBACK_SCALE_DIMENSIONS.length; i++) {
            EncodedJpeg candidate = encodeScaledJpeg(
                    decoded, Math.min(maxDim, FALLBACK_SCALE_DIMENSIONS[i]), FALLBACK_JPEG_QUALITIES[i]);
            if (candidate != null && candidate.getBytes().length <= hard) return jpegOk(candidate);
        }
        return ImageFiles.Normalization.fail("图片超过单图大小上限且无法自动压缩");
    }

    private static EncodedJpeg encodeScaledJpeg(BufferedImage decoded, int stepDim, float quality) {
        BufferedImage scaled = scaleImage(decoded, stepDim, false);
        byte[] bytes = encodeJpeg(scaled, quality);
        return bytes == null ? null : new EncodedJpeg(bytes, scaled.getWidth(), scaled.getHeight());
    }

    private static ImageFiles.Normalization jpegOk(EncodedJpeg jpeg) {
        return ImageFiles.Normalization.ok(jpeg.getBytes(), "image/jpeg", "jpg", jpeg.getWidth(), jpeg.getHeight(), true);
    }

    private static boolean isAnimatedGif(byte[] bytes) {
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("gif");
        if (!readers.hasNext()) {
            return false;
        }
        ImageReader reader = readers.next();
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (in == null) {
                return false;
            }
            reader.setInput(in, false, true);
            return reader.getNumImages(true) > 1;
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            reader.dispose();
        }
    }

    private static boolean hasVisibleTransparency(BufferedImage image) {
        if (image == null || !image.getColorModel().hasAlpha()) return false;
        int width = image.getWidth();
        int height = image.getHeight();
        WritableRaster alpha = image.getAlphaRaster();
        if (alpha != null) return hasTransparentAlphaRaster(alpha, width, height);
        for (int y = 0; y < height; y++) {
            if (hasTransparentRgbRow(image, y, width)) return true;
        }
        return false;
    }

    private static boolean hasTransparentAlphaRaster(WritableRaster alpha, int width, int height) {
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            alpha.getSamples(0, y, width, 1, 0, row);
            if (hasTransparentSample(row)) return true;
        }
        return false;
    }

    private static boolean hasTransparentSample(int[] row) {
        for (int sample : row) {
            if (sample < 255) return true;
        }
        return false;
    }

    private static boolean hasTransparentRgbRow(BufferedImage image, int y, int width) {
        for (int x = 0; x < width; x++) {
            if (((image.getRGB(x, y) >>> 24) & 0xFF) < 255) return true;
        }
        return false;
    }

    private static BufferedImage scaleImage(BufferedImage source, int maxDimension, boolean keepAlpha) {
        int width = source.getWidth();
        int height = source.getHeight();
        double ratio = Math.min(1.0, (double) maxDimension / Math.max(width, height));
        int targetWidth = Math.max(1, (int) Math.round(width * ratio));
        int targetHeight = Math.max(1, (int) Math.round(height * ratio));
        BufferedImage target = new BufferedImage(targetWidth, targetHeight,
                keepAlpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D g = target.createGraphics();
        try {
            if (!keepAlpha) {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, targetWidth, targetHeight);
            } else {
                g.setComposite(AlphaComposite.Src);
            }
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        } finally {
            g.dispose();
        }
        return target;
    }

    private static byte[] encodePng(BufferedImage image) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            return ImageIO.write(image, "png", out) ? out.toByteArray() : null;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static byte[] encodeJpeg(BufferedImage image, float quality) {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            return null;
        }
        ImageWriter writer = writers.next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream stream = new MemoryCacheImageOutputStream(out)) {
            writer.setOutput(stream);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
            }
            writer.write(null, new IIOImage(image, null, null), param);
            stream.flush();
            return out.toByteArray();
        } catch (IOException | RuntimeException ignored) {
            return null;
        } finally {
            writer.dispose();
        }
    }
}
