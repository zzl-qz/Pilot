package com.pilot.core.util;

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
        if ("image/png".equals(info.detectedMime()) && hasVisibleTransparency(decoded)) {
            BufferedImage scaled = scaleImage(decoded, maxDim, true);
            byte[] pngBytes = encodePng(scaled);
            if (pngBytes != null && pngBytes.length <= target) {
                return ImageFiles.Normalization.ok(pngBytes, "image/png", "png", scaled.getWidth(), scaled.getHeight(),
                        true);
            }
        }

        return compressToJpeg(decoded, maxDim, target, hard);
    }

    private static ImageFiles.Normalization compressToJpeg(BufferedImage decoded, int maxDim, int target, int hard) {
        byte[] bestBytes = null;
        int bestWidth = 0;
        int bestHeight = 0;

        // 首轮按不放大原图尺寸以 0.86 质量尝试编码
        int initialDim = Math.min(maxDim, Math.max(decoded.getWidth(), decoded.getHeight()));
        BufferedImage initial = scaleImage(decoded, initialDim, false);
        byte[] initialJpeg = encodeJpeg(initial, 0.86f);
        if (initialJpeg != null) {
            if (initialJpeg.length <= target) {
                return ImageFiles.Normalization.ok(initialJpeg, "image/jpeg", "jpg", initial.getWidth(),
                        initial.getHeight(), true);
            }
            bestBytes = initialJpeg;
            bestWidth = initial.getWidth();
            bestHeight = initial.getHeight();
        }

        // 常规分辨率与质量阶梯压缩
        for (int i = 0; i < SCALE_DIMENSIONS.length; i++) {
            int stepDim = Math.min(maxDim, SCALE_DIMENSIONS[i]);
            BufferedImage scaled = scaleImage(decoded, stepDim, false);
            byte[] jpeg = encodeJpeg(scaled, JPEG_QUALITIES[i]);
            if (jpeg != null) {
                if (bestBytes == null || jpeg.length < bestBytes.length) {
                    bestBytes = jpeg;
                    bestWidth = scaled.getWidth();
                    bestHeight = scaled.getHeight();
                }
                if (jpeg.length <= target) {
                    return ImageFiles.Normalization.ok(jpeg, "image/jpeg", "jpg", scaled.getWidth(), scaled.getHeight(),
                            true);
                }
            }
        }
        if (bestBytes != null && bestBytes.length <= hard) {
            return ImageFiles.Normalization.ok(bestBytes, "image/jpeg", "jpg", bestWidth, bestHeight, true);
        }

        // 兜底强压缩档位，确保高熵大图尽量落入硬上限
        for (int i = 0; i < FALLBACK_SCALE_DIMENSIONS.length; i++) {
            int stepDim = Math.min(maxDim, FALLBACK_SCALE_DIMENSIONS[i]);
            BufferedImage scaled = scaleImage(decoded, stepDim, false);
            byte[] jpeg = encodeJpeg(scaled, FALLBACK_JPEG_QUALITIES[i]);
            if (jpeg != null && jpeg.length <= hard) {
                return ImageFiles.Normalization.ok(jpeg, "image/jpeg", "jpg", scaled.getWidth(), scaled.getHeight(),
                        true);
            }
        }
        return ImageFiles.Normalization.fail("图片超过单图大小上限且无法自动压缩");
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
        if (image == null || !image.getColorModel().hasAlpha()) {
            return false;
        }
        int width = image.getWidth();
        int height = image.getHeight();
        WritableRaster alpha = image.getAlphaRaster();
        if (alpha != null) {
            int[] row = new int[width];
            for (int y = 0; y < height; y++) {
                alpha.getSamples(0, y, width, 1, 0, row);
                for (int x = 0; x < width; x++) {
                    if (row[x] < 255) {
                        return true;
                    }
                }
            }
            return false;
        }
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (((image.getRGB(x, y) >>> 24) & 0xFF) < 255) {
                    return true;
                }
            }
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
