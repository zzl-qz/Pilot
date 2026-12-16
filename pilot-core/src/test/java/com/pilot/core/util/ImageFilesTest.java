package com.pilot.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImageFilesTest {

    private static byte[] encode(String format, int width, int height) throws IOException {
        BufferedImage img = new BufferedImage(width, height,
            "jpeg".equals(format) || "bmp".equals(format) ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
        var g = img.createGraphics();
        try {
            g.setColor(Color.BLUE);
            g.fillRect(0, 0, width, height);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, format, out), "应支持写入 " + format);
        return out.toByteArray();
    }

    private static byte[] minimalWebpVp8l(int width, int height) {
        byte[] out = new byte[26];
        writeAscii(out, 0, "RIFF");
        writeU32LE(out, 4, 18);
        writeAscii(out, 8, "WEBP");
        writeAscii(out, 12, "VP8L");
        writeU32LE(out, 16, 6);
        out[20] = 0x2F;
        long bits = ((long)(width - 1)) | (((long)(height - 1)) << 14);
        writeU32LE(out, 21, bits);
        return out;
    }

    private static byte[] minimalWebpVp8x(int width, int height) {
        byte[] out = new byte[30];
        writeAscii(out, 0, "RIFF");
        writeU32LE(out, 4, 22);
        writeAscii(out, 8, "WEBP");
        writeAscii(out, 12, "VP8X");
        writeU32LE(out, 16, 10);
        int wMinus1 = width - 1;
        int hMinus1 = height - 1;
        out[24] = (byte)(wMinus1 & 0xFF);
        out[25] = (byte)((wMinus1 >> 8) & 0xFF);
        out[26] = (byte)((wMinus1 >> 16) & 0xFF);
        out[27] = (byte)(hMinus1 & 0xFF);
        out[28] = (byte)((hMinus1 >> 8) & 0xFF);
        out[29] = (byte)((hMinus1 >> 16) & 0xFF);
        return out;
    }

    private static void writeAscii(byte[] out, int off, String text) {
        for (int i = 0; i < text.length(); i++) {
            out[off + i] = (byte)text.charAt(i);
        }
    }

    private static void writeU32LE(byte[] out, int off, long val) {
        out[off] = (byte)(val & 0xFF);
        out[off + 1] = (byte)((val >> 8) & 0xFF);
        out[off + 2] = (byte)((val >> 16) & 0xFF);
        out[off + 3] = (byte)((val >> 24) & 0xFF);
    }

    @Test
    void acceptsValidRasterFormatsAndMarksBmpForTranscode(@TempDir Path tempDir) throws IOException {
        byte[] png = encode("png", 12, 8);
        ImageFiles.Inspection pngInfo = ImageFiles.inspect(png);
        assertTrue(pngInfo.valid());
        assertEquals("image/png", pngInfo.detectedMime());
        assertEquals(12, pngInfo.width());
        assertEquals(8, pngInfo.height());
        assertFalse(pngInfo.needsTranscode());

        byte[] jpg = encode("jpeg", 10, 6);
        ImageFiles.Inspection jpgInfo = ImageFiles.inspect(jpg);
        assertTrue(jpgInfo.valid());
        assertEquals("image/jpeg", jpgInfo.detectedMime());
        assertFalse(jpgInfo.needsTranscode());

        byte[] gif = encode("gif", 5, 4);
        ImageFiles.Inspection gifInfo = ImageFiles.inspect(gif);
        assertTrue(gifInfo.valid());
        assertEquals("image/gif", gifInfo.detectedMime());
        assertFalse(gifInfo.needsTranscode());

        ImageFiles.Inspection vp8l = ImageFiles.inspect(minimalWebpVp8l(10, 20));
        assertTrue(vp8l.valid());
        assertEquals("image/webp", vp8l.detectedMime());
        assertEquals(10, vp8l.width());
        assertEquals(20, vp8l.height());
        assertFalse(vp8l.needsTranscode());

        ImageFiles.Inspection vp8x = ImageFiles.inspect(minimalWebpVp8x(100, 50));
        assertTrue(vp8x.valid());
        assertEquals("image/webp", vp8x.detectedMime());
        assertEquals(100, vp8x.width());
        assertEquals(50, vp8x.height());

        byte[] bmp = encode("bmp", 4, 4);
        ImageFiles.Inspection bmpInfo = ImageFiles.inspect(bmp);
        assertTrue(bmpInfo.valid());
        assertEquals("image/bmp", bmpInfo.detectedMime());
        assertTrue(bmpInfo.needsTranscode());

        Path pngFile = tempDir.resolve("ok.png");
        Files.write(pngFile, png);
        assertTrue(ImageFiles.inspect(pngFile, 1024 * 1024).valid());
        assertFalse(ImageFiles.inspect(pngFile, 8).valid(), "超限文件应判为无效");
        assertEquals("image/jpeg", ImageFiles.sniffSupportedImageMime(jpg));
        assertNull(ImageFiles.sniffSupportedImageMime(bmp));
    }

    @Test
    void rejectsTruncatedCorruptedEmptyAndDisguisedTextImages(@TempDir Path tempDir) throws IOException {
        byte[] png = encode("png", 16, 16);
        ImageFiles.Inspection truncPng = ImageFiles.inspect(Arrays.copyOf(png, png.length - 8));
        assertFalse(truncPng.valid());
        assertTrue(truncPng.reason().contains("截断") || truncPng.reason().contains("IEND"), truncPng.reason());

        byte[] jpg = encode("jpeg", 16, 16);
        ImageFiles.Inspection truncJpg = ImageFiles.inspect(Arrays.copyOf(jpg, jpg.length - 4));
        assertFalse(truncJpg.valid());
        assertTrue(truncJpg.reason().contains("截断") || truncJpg.reason().contains("EOI"), truncJpg.reason());

        byte[] gif = encode("gif", 8, 8);
        ImageFiles.Inspection truncGif = ImageFiles.inspect(Arrays.copyOf(gif, gif.length - 2));
        assertFalse(truncGif.valid());

        byte[] webp = minimalWebpVp8l(16, 16);
        ImageFiles.Inspection truncWebp = ImageFiles.inspect(Arrays.copyOf(webp, webp.length - 3));
        assertFalse(truncWebp.valid());

        assertFalse(ImageFiles.inspect(new byte[0]).valid());
        assertFalse(ImageFiles.inspect("<html>not a png</html>".getBytes(StandardCharsets.UTF_8)).valid());

        Path empty = tempDir.resolve("empty.png");
        Files.write(empty, new byte[0]);
        assertFalse(ImageFiles.inspect(empty, 1024).valid());
        assertFalse(ImageFiles.inspect(tempDir.resolve("missing.png"), 1024).valid());
    }

    @Test
    void normalizesOpaqueToJpegResizesOversizedAndPreservesTransparentPng() throws IOException {
        byte[] opaqueArgbPng = encode("png", 64, 48);
        ImageFiles.Normalization opaqueNorm = ImageFiles.normalize(opaqueArgbPng);
        assertTrue(opaqueNorm.ok());
        assertEquals("image/jpeg", opaqueNorm.mimeType());
        assertEquals("jpg", opaqueNorm.extension());
        assertEquals(64, opaqueNorm.width());
        assertEquals(48, opaqueNorm.height());
        assertTrue(ImageFiles.inspect(opaqueNorm.bytes()).valid());

        byte[] largePng = encode("png", 2400, 1200);
        ImageFiles.Normalization resized = ImageFiles.normalize(largePng);
        assertTrue(resized.ok());
        assertEquals("image/jpeg", resized.mimeType());
        assertEquals("jpg", resized.extension());
        assertEquals(2048, resized.width());
        assertEquals(1024, resized.height());

        BufferedImage transparent = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        var tg = transparent.createGraphics();
        try {
            tg.setComposite(AlphaComposite.Clear);
            tg.fillRect(0, 0, 32, 32);
            tg.setComposite(AlphaComposite.SrcOver);
            tg.setColor(Color.RED);
            tg.fillRect(8, 8, 16, 16);
        } finally {
            tg.dispose();
        }
        ByteArrayOutputStream transOut = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(transparent, "png", transOut));
        ImageFiles.Normalization transNorm = ImageFiles.normalize(transOut.toByteArray());
        assertTrue(transNorm.ok());
        assertEquals("image/png", transNorm.mimeType());
        assertEquals("png", transNorm.extension());
        BufferedImage decodedTrans = ImageIO.read(new ByteArrayInputStream(transNorm.bytes()));
        assertEquals(0, (decodedTrans.getRGB(0, 0) >>> 24) & 0xFF);

        assertFalse(ImageFiles.normalize(Arrays.copyOf(opaqueArgbPng, opaqueArgbPng.length - 8)).ok());

        ImageFiles.Normalization webpNorm = ImageFiles.normalize(minimalWebpVp8l(32, 32));
        assertTrue(webpNorm.ok());
        assertEquals("image/webp", webpNorm.mimeType());
        assertEquals("webp", webpNorm.extension());
        assertFalse(webpNorm.reencoded());

        assertEquals("shot.jpg", ImageFiles.replaceExtension("shot.png", "jpg"));
        assertEquals("SHOT.jpg", ImageFiles.replaceExtension("SHOT.PNG", "jpg"));
        assertEquals("screenshot.jpg", ImageFiles.replaceExtension("screenshot", "jpg"));
        assertEquals("my.clip.jpg", ImageFiles.replaceExtension("my.clip.png", "jpg"));
        assertEquals("dir.v1/img.jpg", ImageFiles.replaceExtension("dir.v1/img", "jpg"));
    }

    @Test
    void compressesHighFrequencyPngWithinTightBudgetAndRejectsImpossibleLimit() throws IOException {
        BufferedImage dense = new BufferedImage(1200, 900, BufferedImage.TYPE_INT_ARGB);
        var g = dense.createGraphics();
        try {
            g.setColor(Color.BLUE);
            g.fillRect(0, 0, 1200, 900);
            for (int i = 0; i < 600; i += 4) {
                g.setColor(new Color((i * 37) % 255, (i * 19) % 255, (i * 73) % 255));
                g.drawLine(i, 0, 1199 - i, 899);
            }
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(dense, "png", out));
        byte[] rawPng = out.toByteArray();

        ImageFiles.Normalization compressed = ImageFiles.normalize(rawPng, 2048, 15_000, 50_000);
        assertTrue(compressed.ok(), compressed.reason());
        assertEquals("image/jpeg", compressed.mimeType());
        assertTrue(compressed.bytes().length <= 50_000, "compressed len=" + compressed.bytes().length);
        assertTrue(compressed.bytes().length < rawPng.length);
        assertTrue(ImageFiles.inspect(compressed.bytes()).valid());

        ImageFiles.Normalization impossible = ImageFiles.normalize(rawPng, 2048, 128, 256);
        assertFalse(impossible.ok());
        assertTrue(impossible.reason().contains("无法自动压缩"), impossible.reason());
    }
}
