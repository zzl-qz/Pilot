package com.pilot.core.util;

import java.awt.image.BufferedImage;

/**
 * 图片文件头魔数嗅探与容器结构校验（PNG / JPEG / GIF / WebP / BMP / TIFF）
 */
final class ImageHeaders {

    private static final byte[] PNG_MAGIC = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    private ImageHeaders() {
    }

    /**
     * 仅根据文件头魔数识别多模态接口原生支持的四种图片 MIME；不匹配返回 null
     */
    static String sniffSupportedImageMime(byte[] bytes) {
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

    /**
     * 按文件头魔数分派容器完整性与像素解码校验
     */
    static ImageFiles.Inspection inspect(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return ImageFiles.Inspection.fail("图片文件为空");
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
        return ImageFiles.Inspection.fail("文件头不是受支持的图片格式");
    }

    static boolean hasPngMagic(byte[] bytes) {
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

    static boolean hasJpegMagic(byte[] bytes) {
        return bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF;
    }

    static boolean hasGifMagic(byte[] bytes) {
        return bytes.length >= 6
                && bytes[0] == 'G'
                && bytes[1] == 'I'
                && bytes[2] == 'F'
                && bytes[3] == '8'
                && (bytes[4] == '7' || bytes[4] == '9')
                && bytes[5] == 'a';
    }

    static boolean hasWebpMagic(byte[] bytes) {
        return bytes.length >= 12 && matchAscii(bytes, 0, "RIFF") && matchAscii(bytes, 8, "WEBP");
    }

    static boolean hasBmpMagic(byte[] bytes) {
        return bytes.length >= 18 && bytes[0] == 'B' && bytes[1] == 'M';
    }

    static boolean hasTiffMagic(byte[] bytes) {
        if (bytes.length < 8) {
            return false;
        }
        boolean little = bytes[0] == 'I' && bytes[1] == 'I' && bytes[2] == 0x2A && bytes[3] == 0x00;
        boolean big = bytes[0] == 'M' && bytes[1] == 'M' && bytes[2] == 0x00 && bytes[3] == 0x2A;
        return little || big;
    }

    private static ImageFiles.Inspection inspectPng(byte[] bytes) {
        if (bytes.length < 8 + 25 + 12) {
            return ImageFiles.Inspection.fail("PNG 文件过短或已截断");
        }
        int pos = 8;
        boolean sawIhdr = false;
        boolean sawIend = false;

        while (pos + 12 <= bytes.length) {
            long chunkLen = readUInt32BE(bytes, pos);
            if (chunkLen > Integer.MAX_VALUE) {
                return ImageFiles.Inspection.fail("PNG 分块长度异常");
            }
            long next = pos + 12L + chunkLen;
            if (next > bytes.length) {
                return ImageFiles.Inspection.fail("PNG 数据块已截断，缺少完整尾部");
            }

            boolean isIhdr = matchAscii(bytes, pos + 4, "IHDR");
            boolean isIend = matchAscii(bytes, pos + 4, "IEND");
            if (pos == 8) {
                if (!isIhdr || chunkLen != 13) {
                    return ImageFiles.Inspection.fail("PNG 缺少合法 IHDR 头");
                }
                int headerW = readInt32BE(bytes, pos + 8);
                int headerH = readInt32BE(bytes, pos + 12);
                if (headerW <= 0 || headerH <= 0) {
                    return ImageFiles.Inspection.fail("PNG 尺寸无效");
                }
                sawIhdr = true;
            }
            if (isIend) {
                if (chunkLen != 0) {
                    return ImageFiles.Inspection.fail("PNG IEND 分块长度异常");
                }
                sawIend = true;
                break;
            }
            pos = (int) next;
        }

        if (!sawIhdr || !sawIend) {
            return ImageFiles.Inspection.fail("PNG 缺少 IEND 结束块，可能写入中断或已截断");
        }
        BufferedImage decoded = ImageTranscoder.tryDecode(bytes);
        if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) {
            return ImageFiles.Inspection.fail("PNG 像素流损坏，无法解码");
        }
        return ImageFiles.Inspection.ok("image/png", decoded.getWidth(), decoded.getHeight(), false);
    }

    private static ImageFiles.Inspection inspectJpeg(byte[] bytes) {
        int pos = 2;
        boolean sawSos = false;

        // 扫描帧头直到 SOS 标记，校验分段长度不越界
        while (pos < bytes.length) {
            if ((bytes[pos] & 0xFF) != 0xFF) {
                return ImageFiles.Inspection.fail("JPEG 标记结构损坏");
            }
            while (pos < bytes.length && (bytes[pos] & 0xFF) == 0xFF) {
                pos++;
            }
            if (pos >= bytes.length) {
                return ImageFiles.Inspection.fail("JPEG 文件头截断");
            }
            int marker = bytes[pos++] & 0xFF;
            if (marker == 0x00 || marker == 0xD9) {
                return ImageFiles.Inspection.fail("JPEG 在扫描数据前结束");
            }
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                continue;
            }
            if (pos + 2 > bytes.length) {
                return ImageFiles.Inspection.fail("JPEG 分段头截断");
            }
            int segLen = readUInt16BE(bytes, pos);
            if (segLen < 2 || pos + segLen > bytes.length) {
                return ImageFiles.Inspection.fail("JPEG 分段越界或截断");
            }
            pos += segLen;
            if (marker == 0xDA) {
                sawSos = true;
                break;
            }
        }
        if (!sawSos) {
            return ImageFiles.Inspection.fail("JPEG 缺少 SOS 图像扫描数据");
        }

        // 扫描熵编码数据直至 EOI (FF D9) 结束标记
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
                return ImageFiles.Inspection.fail("JPEG 图像扫描数据截断");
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
                return ImageFiles.Inspection.fail("JPEG 扫描分段截断");
            }
            int segLen = readUInt16BE(bytes, pos);
            if (segLen < 2 || pos + segLen > bytes.length) {
                return ImageFiles.Inspection.fail("JPEG 扫描分段越界");
            }
            pos += segLen;
        }

        if (!sawEoi) {
            return ImageFiles.Inspection.fail("JPEG 缺少 EOI (FF D9) 结束标记，图像已截断");
        }
        BufferedImage decoded = ImageTranscoder.tryDecode(bytes);
        if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) {
            return ImageFiles.Inspection.fail("JPEG 像素流损坏，无法解码");
        }
        return ImageFiles.Inspection.ok("image/jpeg", decoded.getWidth(), decoded.getHeight(), false);
    }

    private static ImageFiles.Inspection inspectGif(byte[] bytes) {
        if (bytes.length < 14) {
            return ImageFiles.Inspection.fail("GIF 文件过短或已截断");
        }
        int width = readUInt16LE(bytes, 6);
        int height = readUInt16LE(bytes, 8);
        if (width <= 0 || height <= 0) {
            return ImageFiles.Inspection.fail("GIF 尺寸无效");
        }

        int tail = bytes.length - 1;
        while (tail >= 13 && bytes[tail] == 0) {
            tail--;
        }
        if ((bytes[tail] & 0xFF) != 0x3B) {
            return ImageFiles.Inspection.fail("GIF 缺少 0x3B 结束标记，图像已截断");
        }
        BufferedImage decoded = ImageTranscoder.tryDecode(bytes);
        if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) {
            return ImageFiles.Inspection.fail("GIF 像素流损坏，无法解码");
        }
        return ImageFiles.Inspection.ok("image/gif", decoded.getWidth(), decoded.getHeight(), false);
    }

    private static ImageFiles.Inspection inspectWebp(byte[] bytes) {
        if (bytes.length < 20) {
            return ImageFiles.Inspection.fail("WebP 文件过短或已截断");
        }
        long riffSize = readUInt32LE(bytes, 4);
        long limit = 8L + riffSize;
        if (riffSize < 12 || limit > bytes.length) {
            return ImageFiles.Inspection.fail("WebP RIFF 容器长度大于实际字节数，图像已截断");
        }

        int pos = 12;
        int width = 0;
        int height = 0;
        boolean hasPrimaryChunk = false;
        while (pos + 8 <= limit) {
            long chunkSize = readUInt32LE(bytes, pos + 4);
            if (chunkSize > Integer.MAX_VALUE) {
                return ImageFiles.Inspection.fail("WebP 分块长度异常");
            }
            long payloadEnd = pos + 8L + chunkSize;
            if (payloadEnd > limit) {
                return ImageFiles.Inspection.fail("WebP 分块已截断");
            }

            if (matchAscii(bytes, pos, "VP8 ")) {
                if (chunkSize < 10) {
                    return ImageFiles.Inspection.fail("WebP VP8 帧头过短");
                }
                int frameOffset = pos + 8;
                if ((bytes[frameOffset] & 1) == 0
                        && (bytes[frameOffset + 3] & 0xFF) == 0x9D
                        && (bytes[frameOffset + 4] & 0xFF) == 0x01
                        && (bytes[frameOffset + 5] & 0xFF) == 0x2A) {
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
                    return ImageFiles.Inspection.fail("WebP VP8L 无损帧头损坏");
                }
                long bits = readUInt32LE(bytes, pos + 9);
                int w = (int) ((bits & 0x3FFFL) + 1);
                int h = (int) (((bits >> 14) & 0x3FFFL) + 1);
                if (w > 0 && h > 0) {
                    width = w;
                    height = h;
                    hasPrimaryChunk = true;
                }
            } else if (matchAscii(bytes, pos, "VP8X")) {
                if (chunkSize < 10) {
                    return ImageFiles.Inspection.fail("WebP VP8X 扩展头过短");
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
                return ImageFiles.Inspection.fail("WebP 分块对齐越界");
            }
            pos = (int) next;
        }

        if (!hasPrimaryChunk || width <= 0 || height <= 0) {
            return ImageFiles.Inspection.fail("WebP 缺少有效图像帧或尺寸无效");
        }
        return ImageFiles.Inspection.ok("image/webp", width, height, false);
    }

    private static ImageFiles.Inspection inspectDecodedTranscode(byte[] bytes, String mime, String label) {
        BufferedImage decoded = ImageTranscoder.tryDecode(bytes);
        if (decoded == null || decoded.getWidth() <= 0 || decoded.getHeight() <= 0) {
            return ImageFiles.Inspection.fail(label + " 图像损坏或无法解码");
        }
        return ImageFiles.Inspection.ok(mime, decoded.getWidth(), decoded.getHeight(), true);
    }

    private static boolean matchAscii(byte[] bytes, int offset, String ascii) {
        if (offset < 0 || offset + ascii.length() > bytes.length) {
            return false;
        }
        for (int i = 0; i < ascii.length(); i++) {
            if (bytes[offset + i] != (byte) ascii.charAt(i)) {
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
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static long readUInt32BE(byte[] b, int off) {
        return ((long) readInt32BE(b, off)) & 0xFFFF_FFFFL;
    }

    private static long readUInt32LE(byte[] b, int off) {
        return (b[off] & 0xFFL)
                | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
    }
}
