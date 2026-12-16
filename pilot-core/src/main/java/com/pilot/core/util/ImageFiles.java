package com.pilot.core.util;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.WritableRaster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 轻量图片文件校验与格式嗅探工具。
 *
 * <p>在送入视觉模型与 工具/附件接入边界前拦截截断、损坏、伪装扩展名或超规尺寸的图片，
 * 避免上游模型接口因无法解码整轮请求持续返回 HTTP 400。
 */
public final class ImageFiles {
    private static final Logger LOG = LoggerFactory.getLogger(ImageFiles.class);
    public static final int DEFAULT_MAX_DIMENSION = 2048;
    public static final int DEFAULT_TARGET_BYTES = 2_000_000;
    public static final int DEFAULT_HARD_LIMIT_BYTES = 4_500_000;

    private static final int[] SCALE_DIMENSIONS = {2048, 1536, 1024, 768};
    private static final float[] JPEG_QUALITIES = {0.78f, 0.72f, 0.60f, 0.50f};
    private static final int[] FALLBACK_SCALE_DIMENSIONS = {640, 512, 384, 256, 192};
    private static final float[] FALLBACK_JPEG_QUALITIES = {0.45f, 0.40f, 0.34f, 0.28f, 0.24f};
    private static final byte[] PNG_MAGIC = {(byte)0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    /** 校验结果：合法性、真实 MIME、像素尺寸、是否需转码为 JPEG 以及失败原因。 */
    public record Inspection(boolean valid, String detectedMime, int width, int height, boolean needsTranscode,
        String reason) {
        static Inspection ok(String mime, int width, int height, boolean needsTranscode) {
            return new Inspection(true, mime, width, height, needsTranscode, "");
        }

        static Inspection fail(String reason) {
            return new Inspection(false, null, 0, 0, false, reason == null ? "图片数据无效" : reason);
        }
    }

    /** 标准化重编码结果：输出字节、目标 MIME 与建议扩展名（用于入站与发模前的统一规范化落盘）。 */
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

    /** 原生 SIMD 图片编解码 SPI（通过 {@link ServiceLoader} 按需发现，保持包依赖单向无环）。 */
    public interface NativeImageCodec {
        Optional<Inspection> inspectImage(byte[] bytes);

        Optional<Normalization> normalizeImage(byte[] bytes, int maxDimension, int targetBytes, int hardLimitBytes);
    }

    private static final class NativeCodecHolder {
        private static final NativeImageCodec INSTANCE = discover();

        private static NativeImageCodec discover() {
            try {
                for (NativeImageCodec codec : ServiceLoader.load(NativeImageCodec.class)) {
                    return codec;
                }
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                LOG.debug("加载原生图片编解码 SPI 失败，将回退至纯 Java ImageIO：{}", e.getMessage());
            }
            return null;
        }
    }

    private ImageFiles() {
    }

    /** 仅根据文件头魔数识别多模态接口原生支持的四种图片 MIME；不匹配返回 {@code null}。 */
    public static String sniffSupportedImageMime(byte[] bytes) {
        if (bytes == null || bytes.length < 4) {
            return null;
        }
        if (hasPngMagic(bytes)) {
            return "image/png";
        }
        if (hasJpegMagic(bytes)) {
            return "image/jpeg";
        }
        if (hasGifMagic(bytes)) {
            return "image/gif";
        }
        if (hasWebpMagic(bytes)) {
            return "image/webp";
        }
        return null;
    }

    /** 读取磁盘图片并校验证件长度与完整性。 */
    public static Inspection inspect(Path path, long maxBytes) {
        if (path == null || !Files.isRegularFile(path)) {
            return Inspection.fail("图片文件不存在");
        }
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

    /** 按文件头魔数、容器结构完整性与像素解码校验图片字节。 */
    public static Inspection inspect(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return Inspection.fail("图片文件为空");
        }
        if (hasPngMagic(bytes)) {
            return inspectPng(bytes);
        }
        if (hasJpegMagic(bytes)) {
            return inspectJpeg(bytes);
        }
        if (hasGifMagic(bytes)) {
            return inspectGif(bytes);
        }
        if (hasWebpMagic(bytes)) {
            return inspectWebp(bytes);
        }
        if (hasBmpMagic(bytes)) {
            return inspectDecodedTranscode(bytes, "image/bmp", "BMP");
        }
        if (hasTiffMagic(bytes)) {
            return inspectDecodedTranscode(bytes, "image/tiff", "TIFF");
        }
        return Inspection.fail("文件头不是受支持的图片格式");
    }

    /** 使用默认分辨率与体积目标将图片标准化重编码为干净的可解码副本。 */
    public static Normalization normalize(byte[] rawBytes) {
        return normalize(rawBytes, DEFAULT_MAX_DIMENSION, DEFAULT_TARGET_BYTES, DEFAULT_HARD_LIMIT_BYTES);
    }

    /**
     * 入站与发模前统一标准化：先验头与解码，再按透明度保留干净 PNG 或转为受控分辨率 JPEG，
     * 消除截断尾部、异常色彩配置或假扩展名。
     */
    public static Normalization normalize(byte[] rawBytes, int maxDimension, int targetBytes, int hardLimitBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return Normalization.fail("图片文件为空");
        }
        int maxDim = maxDimension > 0 ? maxDimension : DEFAULT_MAX_DIMENSION;
        int target = targetBytes > 0 ? targetBytes : DEFAULT_TARGET_BYTES;
        int hard = hardLimitBytes > 0 ? Math.max(target, hardLimitBytes) : Math.max(target, DEFAULT_HARD_LIMIT_BYTES);
        NativeImageCodec nativeCodec = NativeCodecHolder.INSTANCE;
        if (nativeCodec != null && !hasTiffMagic(rawBytes)) {
            Optional<Normalization> nativeNorm = nativeCodec.normalizeImage(rawBytes, maxDim, target, hard);
            if (nativeNorm.isPresent()) {
                Normalization result = nativeNorm.get();
                if (result.ok()) {
                    return result;
                }
                // 仅对无法被像素解码的最小合成 WebP 头允许走后续 Java 头校验透传；像素炸弹/损坏图直接 fail-closed 防 ImageIO OOM
                if (!hasWebpMagic(rawBytes)) {
                    return result;
                }
            }
        }
        Inspection info = inspect(rawBytes);
        if (!info.valid()) {
            return Normalization.fail(info.reason());
        }
        BufferedImage decoded = tryDecode(rawBytes);
        if (decoded == null) {
            if ("image/webp".equals(info.detectedMime()) && !info.needsTranscode()
                && Math.max(info.width(), info.height()) <= maxDim && rawBytes.length <= hard) {
                return Normalization.ok(rawBytes, "image/webp", "webp", info.width(), info.height(), false);
            }
            return Normalization.fail("图片超出尺寸或大小上限且无法自动转码");
        }
        if ("image/gif".equals(info.detectedMime()) && isAnimatedGif(rawBytes)
            && Math.max(decoded.getWidth(), decoded.getHeight()) <= maxDim && rawBytes.length <= target) {
            return Normalization.ok(rawBytes, "image/gif", "gif", decoded.getWidth(), decoded.getHeight(), false);
        }
        if ("image/png".equals(info.detectedMime()) && hasVisibleTransparency(decoded)) {
            BufferedImage scaled = scaleImage(decoded, maxDim, true);
            byte[] pngBytes = encodePng(scaled);
            if (pngBytes != null && pngBytes.length <= target) {
                return Normalization.ok(pngBytes, "image/png", "png", scaled.getWidth(), scaled.getHeight(), true);
            }
        }
        byte[] bestBytes = null;
        int bestWidth = 0;
        int bestHeight = 0;
        int initialDim = Math.min(maxDim, Math.max(decoded.getWidth(), decoded.getHeight()));
        BufferedImage initial = scaleImage(decoded, initialDim, false);
        byte[] initialJpeg = encodeJpeg(initial, 0.86f);
        if (initialJpeg != null) {
            if (initialJpeg.length <= target) {
                return Normalization.ok(initialJpeg, "image/jpeg", "jpg", initial.getWidth(), initial.getHeight(),
                    true);
            }
            bestBytes = initialJpeg;
            bestWidth = initial.getWidth();
            bestHeight = initial.getHeight();
        }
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
                    return Normalization.ok(jpeg, "image/jpeg", "jpg", scaled.getWidth(), scaled.getHeight(), true);
                }
            }
        }
        if (bestBytes != null && bestBytes.length <= hard) {
            return Normalization.ok(bestBytes, "image/jpeg", "jpg", bestWidth, bestHeight, true);
        }
        for (int i = 0; i < FALLBACK_SCALE_DIMENSIONS.length; i++) {
            int stepDim = Math.min(maxDim, FALLBACK_SCALE_DIMENSIONS[i]);
            BufferedImage scaled = scaleImage(decoded, stepDim, false);
            byte[] jpeg = encodeJpeg(scaled, FALLBACK_JPEG_QUALITIES[i]);
            if (jpeg != null && jpeg.length <= hard) {
                return Normalization.ok(jpeg, "image/jpeg", "jpg", scaled.getWidth(), scaled.getHeight(), true);
            }
        }
        return Normalization.fail("图片超过单图大小上限且无法自动压缩");
    }

    /** 将文件名扩展名替换为标准化后的目标扩展名（仅替换最后一段不超过 10 字符的扩展名）。 */
    public static String replaceExtension(String fileName, String extension) {
        String ext = extension == null ? "" : extension.strip();
        if (ext.startsWith(".")) {
            ext = ext.substring(1);
        }
        if (ext.isEmpty()) {
            return fileName == null ? "" : fileName;
        }
        String base = fileName == null || fileName.isBlank() ? "image" : fileName;
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        int dot = base.lastIndexOf('.');
        if (dot > slash && dot > 0 && base.length() - dot - 1 <= 10) {
            return base.substring(0, dot + 1) + ext;
        }
        return base + "." + ext;
    }

    private static Inspection inspectPng(byte[] bytes) {
        if (bytes.length < 8 + 25 + 12) {
            return Inspection.fail("PNG 文件过短或已截断");
        }
        int pos = 8;
        boolean sawIhdr = false;
        boolean sawIend = false;
        int headerW = 0;
        int headerH = 0;
        while (pos + 12 <= bytes.length) {
            long chunkLen = readUInt32BE(bytes, pos);
            if (chunkLen > Integer.MAX_VALUE) {
                return Inspection.fail("PNG 分块长度异常");
            }
            long next = pos + 12L + chunkLen;
            if (next > bytes.length) {
                return Inspection.fail("PNG 数据块已截断，缺少完整尾部");
            }
            boolean isIhdr =
                bytes[pos + 4] == 'I' && bytes[pos + 5] == 'H' && bytes[pos + 6] == 'D' && bytes[pos + 7] == 'R';
            boolean isIend =
                bytes[pos + 4] == 'I' && bytes[pos + 5] == 'E' && bytes[pos + 6] == 'N' && bytes[pos + 7] == 'D';
            if (pos == 8) {
                if (!isIhdr || chunkLen != 13) {
                    return Inspection.fail("PNG 缺少合法 IHDR 头");
                }
                headerW = readInt32BE(bytes, pos + 8);
                headerH = readInt32BE(bytes, pos + 12);
                if (headerW <= 0 || headerH <= 0) {
                    return Inspection.fail("PNG 尺寸无效");
                }
                sawIhdr = true;
            }
            if (isIend) {
                if (chunkLen != 0) {
                    return Inspection.fail("PNG IEND 分块长度异常");
                }
                sawIend = true;
                break;
            }
            pos = (int)next;
        }
        if (!sawIhdr || !sawIend) {
            return Inspection.fail("PNG 缺少 IEND 结束块，可能写入中断或已截断");
        }
        BufferedImage decoded = tryDecode(bytes);
        if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) {
            return Inspection.fail("PNG 像素流损坏，无法解码");
        }
        return Inspection.ok("image/png", decoded.getWidth(), decoded.getHeight(), false);
    }

    private static Inspection inspectJpeg(byte[] bytes) {
        int pos = 2;
        boolean sawSos = false;
        while (pos < bytes.length) {
            if ((bytes[pos] & 0xFF) != 0xFF) {
                return Inspection.fail("JPEG 标记结构损坏");
            }
            while (pos < bytes.length && (bytes[pos] & 0xFF) == 0xFF) {
                pos++;
            }
            if (pos >= bytes.length) {
                return Inspection.fail("JPEG 文件头截断");
            }
            int marker = bytes[pos++] & 0xFF;
            if (marker == 0x00 || marker == 0xD9) {
                return Inspection.fail("JPEG 在扫描数据前结束");
            }
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                continue;
            }
            if (pos + 2 > bytes.length) {
                return Inspection.fail("JPEG 分段头截断");
            }
            int segLen = readUInt16BE(bytes, pos);
            if (segLen < 2 || pos + segLen > bytes.length) {
                return Inspection.fail("JPEG 分段越界或截断");
            }
            pos += segLen;
            if (marker == 0xDA) {
                sawSos = true;
                break;
            }
        }
        if (!sawSos) {
            return Inspection.fail("JPEG 缺少 SOS 图像扫描数据");
        }
        boolean sawEoi = false;
        while (pos < bytes.length) {
            if ((bytes[pos] & 0xFF) != 0xFF) {
                pos++;
                continue;
            }
            while (pos < bytes.length && (bytes[pos] & 0xFF) == 0xFF) {
                pos++;
            }
            if (pos >= bytes.length) {
                return Inspection.fail("JPEG 图像扫描数据截断");
            }
            int marker = bytes[pos++] & 0xFF;
            if (marker == 0x00 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                continue;
            }
            if (marker == 0xD9) {
                sawEoi = true;
                break;
            }
            if (pos + 2 > bytes.length) {
                return Inspection.fail("JPEG 扫描分段截断");
            }
            int segLen = readUInt16BE(bytes, pos);
            if (segLen < 2 || pos + segLen > bytes.length) {
                return Inspection.fail("JPEG 扫描分段越界");
            }
            pos += segLen;
        }
        if (!sawEoi) {
            return Inspection.fail("JPEG 缺少 EOI (FF D9) 结束标记，图像已截断");
        }
        BufferedImage decoded = tryDecode(bytes);
        if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) {
            return Inspection.fail("JPEG 像素流损坏，无法解码");
        }
        return Inspection.ok("image/jpeg", decoded.getWidth(), decoded.getHeight(), false);
    }

    private static Inspection inspectGif(byte[] bytes) {
        if (bytes.length < 14) {
            return Inspection.fail("GIF 文件过短或已截断");
        }
        int width = readUInt16LE(bytes, 6);
        int height = readUInt16LE(bytes, 8);
        if (width <= 0 || height <= 0) {
            return Inspection.fail("GIF 尺寸无效");
        }
        int tail = bytes.length - 1;
        while (tail >= 13 && bytes[tail] == 0) {
            tail--;
        }
        if ((bytes[tail] & 0xFF) != 0x3B) {
            return Inspection.fail("GIF 缺少 0x3B 结束标记，图像已截断");
        }
        BufferedImage decoded = tryDecode(bytes);
        if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) {
            return Inspection.fail("GIF 像素流损坏，无法解码");
        }
        return Inspection.ok("image/gif", decoded.getWidth(), decoded.getHeight(), false);
    }

    private static Inspection inspectWebp(byte[] bytes) {
        if (bytes.length < 20) {
            return Inspection.fail("WebP 文件过短或已截断");
        }
        long riffSize = readUInt32LE(bytes, 4);
        long limit = 8L + riffSize;
        if (riffSize < 12 || limit > bytes.length) {
            return Inspection.fail("WebP RIFF 容器长度大于实际字节数，图像已截断");
        }
        int pos = 12;
        int width = 0;
        int height = 0;
        boolean hasPrimaryChunk = false;
        while (pos + 8 <= limit) {
            long chunkSize = readUInt32LE(bytes, pos + 4);
            if (chunkSize > Integer.MAX_VALUE) {
                return Inspection.fail("WebP 分块长度异常");
            }
            long payloadEnd = pos + 8L + chunkSize;
            if (payloadEnd > limit) {
                return Inspection.fail("WebP 分块已截断");
            }
            if (matchAscii(bytes, pos, "VP8 ")) {
                if (chunkSize < 10) {
                    return Inspection.fail("WebP VP8 帧头过短");
                }
                int frameOffset = pos + 8;
                if ((bytes[frameOffset] & 1) == 0 && (bytes[frameOffset + 3] & 0xFF) == 0x9D
                    && (bytes[frameOffset + 4] & 0xFF) == 0x01 && (bytes[frameOffset + 5] & 0xFF) == 0x2A) {
                    int w = readUInt16LE(bytes, frameOffset + 6) & 0x3FFF;
                    int h = readUInt16LE(bytes, frameOffset + 8) & 0x3FFF;
                    if (w > 0 && h > 0) {
                        width = w;
                        height = h;
                        hasPrimaryChunk = true;
                    }
                }
            } else if (matchAscii(bytes, pos, "VP8L")) {
                if (chunkSize < 5 || (bytes[pos + 8] & 0xFF) != 0x2F) {
                    return Inspection.fail("WebP VP8L 无损帧头损坏");
                }
                long bits = readUInt32LE(bytes, pos + 9);
                int w = (int)((bits & 0x3FFFL) + 1);
                int h = (int)(((bits >> 14) & 0x3FFFL) + 1);
                if (w > 0 && h > 0) {
                    width = w;
                    height = h;
                    hasPrimaryChunk = true;
                }
            } else if (matchAscii(bytes, pos, "VP8X")) {
                if (chunkSize < 10) {
                    return Inspection.fail("WebP VP8X 扩展头过短");
                }
                int w = readUInt24LE(bytes, pos + 12) + 1;
                int h = readUInt24LE(bytes, pos + 15) + 1;
                if (w > 0 && h > 0) {
                    width = w;
                    height = h;
                    hasPrimaryChunk = true;
                }
            }
            long next = payloadEnd + (chunkSize & 1L);
            if (next > bytes.length) {
                return Inspection.fail("WebP 分块对齐越界");
            }
            pos = (int)next;
        }
        if (!hasPrimaryChunk || width <= 0 || height <= 0) {
            return Inspection.fail("WebP 缺少有效图像帧或尺寸无效");
        }
        return Inspection.ok("image/webp", width, height, false);
    }

    private static Inspection inspectDecodedTranscode(byte[] bytes, String mime, String label) {
        BufferedImage decoded = tryDecode(bytes);
        if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) {
            return Inspection.fail(label + " 图像损坏或无法解码");
        }
        return Inspection.ok(mime, decoded.getWidth(), decoded.getHeight(), true);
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
        double ratio = Math.min(1.0, (double)maxDimension / Math.max(width, height));
        int targetWidth = Math.max(1, (int)Math.round(width * ratio));
        int targetHeight = Math.max(1, (int)Math.round(height * ratio));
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

    private static BufferedImage tryDecode(byte[] bytes) {
        try {
            return ImageIO.read(new ByteArrayInputStream(bytes));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static boolean hasPngMagic(byte[] bytes) {
        if (bytes.length < PNG_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < PNG_MAGIC.length; i++) {
            if (bytes[i] != PNG_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasJpegMagic(byte[] bytes) {
        return bytes.length >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF;
    }

    private static boolean hasGifMagic(byte[] bytes) {
        return bytes.length >= 6 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8'
            && (bytes[4] == '7' || bytes[4] == '9') && bytes[5] == 'a';
    }

    private static boolean hasWebpMagic(byte[] bytes) {
        return bytes.length >= 12 && matchAscii(bytes, 0, "RIFF") && matchAscii(bytes, 8, "WEBP");
    }

    private static boolean hasBmpMagic(byte[] bytes) {
        return bytes.length >= 18 && bytes[0] == 'B' && bytes[1] == 'M';
    }

    private static boolean hasTiffMagic(byte[] bytes) {
        if (bytes.length < 8) {
            return false;
        }
        boolean little = bytes[0] == 'I' && bytes[1] == 'I' && bytes[2] == 0x2A && bytes[3] == 0x00;
        boolean big = bytes[0] == 'M' && bytes[1] == 'M' && bytes[2] == 0x00 && bytes[3] == 0x2A;
        return little || big;
    }

    private static boolean matchAscii(byte[] bytes, int offset, String ascii) {
        if (offset < 0 || offset + ascii.length() > bytes.length) {
            return false;
        }
        for (int i = 0; i < ascii.length(); i++) {
            if (bytes[offset + i] != (byte)ascii.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static int readUInt16BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readUInt16LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int readUInt24LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16);
    }

    private static int readInt32BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long readUInt32BE(byte[] b, int off) {
        return ((long)readInt32BE(b, off)) & 0xFFFF_FFFFL;
    }

    private static long readUInt32LE(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8) | ((b[off + 2] & 0xFFL) << 16)
            | ((b[off + 3] & 0xFFL) << 24);
    }
}
