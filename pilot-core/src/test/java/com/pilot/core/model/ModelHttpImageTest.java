package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Attachment;

class ModelHttpImageTest {

    private static byte[] encode(String format, int w, int h) throws IOException {
        BufferedImage img = new BufferedImage(w, h,
            "jpeg".equals(format) || "bmp".equals(format) ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
        var g = img.createGraphics();
        try {
            g.setColor(Color.BLUE);
            g.fillRect(0, 0, w, h);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, format, out));
        return out.toByteArray();
    }

    private static byte[] oversizedValidWebpVp8x(int payloadPadBytes) {
        byte[] out = new byte[30 + payloadPadBytes];
        long riffSize = 22L + payloadPadBytes;
        out[0] = 'R';
        out[1] = 'I';
        out[2] = 'F';
        out[3] = 'F';
        out[4] = (byte)(riffSize & 0xFF);
        out[5] = (byte)((riffSize >> 8) & 0xFF);
        out[6] = (byte)((riffSize >> 16) & 0xFF);
        out[7] = (byte)((riffSize >> 24) & 0xFF);
        out[8] = 'W';
        out[9] = 'E';
        out[10] = 'B';
        out[11] = 'P';
        out[12] = 'V';
        out[13] = 'P';
        out[14] = '8';
        out[15] = 'X';
        long chunkSize = 10L + payloadPadBytes;
        out[16] = (byte)(chunkSize & 0xFF);
        out[17] = (byte)((chunkSize >> 8) & 0xFF);
        out[18] = (byte)((chunkSize >> 16) & 0xFF);
        out[19] = (byte)((chunkSize >> 24) & 0xFF);
        out[24] = 9;
        out[27] = 9;
        return out;
    }

    @Test
    void degradesCorruptedTruncatedOversizedAndFixesMismatchedAndBmpImages(@TempDir Path tempDir) throws IOException {
        byte[] png = encode("png", 8, 8);
        Path truncPath = tempDir.resolve("trunc.png");
        Files.write(truncPath, Arrays.copyOf(png, png.length - 6));
        ModelHttp.ContentPart truncPart =
            ModelHttp.imagePart(new Attachment("trunc.png", "image/png", truncPath.toString()));
        assertTrue(truncPart instanceof ModelHttp.TextPart text && text.text().contains("无法解码"));

        Path hugeCorrupt = tempDir.resolve("corrupt.png");
        Files.write(hugeCorrupt, new byte[2048]);
        ModelHttp.ContentPart corruptPart =
            ModelHttp.imagePart(new Attachment("corrupt.png", "image/png", hugeCorrupt.toString()), 512, 1024);
        assertTrue(corruptPart instanceof ModelHttp.TextPart text && text.text().contains("无法解码"));

        Path hugeWebp = tempDir.resolve("huge.webp");
        Files.write(hugeWebp, oversizedValidWebpVp8x(2048));
        ModelHttp.ContentPart oversizedPart =
            ModelHttp.imagePart(new Attachment("huge.webp", "image/webp", hugeWebp.toString()), 512, 1024);
        assertTrue(oversizedPart instanceof ModelHttp.TextPart text && text.text().contains("超过单图大小上限"));

        Path misnamed = tempDir.resolve("misnamed.png");
        Files.write(misnamed, encode("jpeg", 6, 6));
        ModelHttp.ContentPart fixed =
            ModelHttp.imagePart(new Attachment("misnamed.png", "image/png", misnamed.toString()));
        assertTrue(fixed instanceof ModelHttp.ImagePart img && "image/jpeg".equals(img.mimeType())
            && img.dataUrl().startsWith("data:image/jpeg;base64,"));

        Path bmp = tempDir.resolve("pic.bmp");
        Files.write(bmp, encode("bmp", 6, 6));
        ModelHttp.ContentPart bmpPart = ModelHttp.imagePart(new Attachment("pic.bmp", "image/png", bmp.toString()));
        assertTrue(bmpPart instanceof ModelHttp.ImagePart img && "image/jpeg".equals(img.mimeType()));
    }

    @Test
    void classifiesCorruptedOrTruncatedImageHttpErrorsAsInvalidImage() {
        String upstreamBody =
            """
                {"error":{"message":".messages[100].content[1]: You have uploaded an invalid image. The image data is corrupted or truncated and could not be decoded.","type":"invalid_request_error"}}""";
        assertEquals(ModelFailureKind.INVALID_IMAGE, ModelFailureSignals.statusKind(400, upstreamBody));
        assertEquals(ModelFailureKind.PERMANENT,
            ModelFailureSignals.statusKind(400, "{\"error\":{\"message\":\"invalid json payload\"}}"));
        assertEquals(ModelFailureKind.PERMANENT,
            ModelFailureSignals.statusKind(402, "{\"error\":{\"message\":\"corrupted image billing limit\"}}"));
    }

    @Test
    void normalizesOversizedPngToBoundedJpegAndKeepsCleanSmallPngDeterministically(@TempDir Path tempDir)
        throws IOException {
        byte[] smallPng = encode("png", 16, 12);
        Path smallPath = tempDir.resolve("small.png");
        Files.write(smallPath, smallPng);
        ModelHttp.ContentPart smallPart =
            ModelHttp.imagePart(new Attachment("small.png", "image/png", smallPath.toString()));
        assertTrue(smallPart instanceof ModelHttp.ImagePart img && "image/png".equals(img.mimeType())
            && Base64.getEncoder().encodeToString(smallPng).equals(img.base64()));

        byte[] widePng = encode("png", 2400, 1000);
        Path widePath = tempDir.resolve("wide.png");
        Files.write(widePath, widePng);
        ModelHttp.ContentPart widePart =
            ModelHttp.imagePart(new Attachment("wide.png", "image/png", widePath.toString()));
        assertTrue(widePart instanceof ModelHttp.ImagePart img && "image/jpeg".equals(img.mimeType()));
        BufferedImage decoded = ImageIO
            .read(new ByteArrayInputStream(Base64.getDecoder().decode(((ModelHttp.ImagePart)widePart).base64())));
        assertEquals(ModelHttp.MAX_INLINE_IMAGE_DIMENSION, decoded.getWidth());
    }

    @Test
    void classifiesTextOnlyModelVisionRejectionErrors() {
        for (String visionRejected : new String[] {
            "{\"error\":{\"message\":\"Failed to deserialize the JSON body into the target type: messages[1]: unknown variant `image_url`, expected `text`\"}}",
            "{\"error\":{\"message\":\"messages[1].content: invalid type: sequence, expected a string\"}}",
            "{\"error\":{\"message\":\"qwen2.5-coder does not support image input\"}}",
            "{\"error\":{\"message\":\"当前模型不支持多模态图片输入\"}}"}) {
            assertTrue(ModelFailureSignals.unsupportedImageInput(400, visionRejected), visionRejected);
            assertEquals(ModelFailureKind.INVALID_IMAGE, ModelFailureSignals.statusKind(400, visionRejected),
                visionRejected);
        }

        String corrupt =
            "{\"error\":{\"message\":\"The image data is corrupted or truncated and could not be decoded.\"}}";
        assertFalse(ModelFailureSignals.unsupportedImageInput(400, corrupt));
        assertEquals(ModelFailureKind.INVALID_IMAGE, ModelFailureSignals.statusKind(400, corrupt));

        String unrelated = "{\"error\":{\"message\":\"invalid json payload\"}}";
        assertFalse(ModelFailureSignals.unsupportedImageInput(400, unrelated));
        assertEquals(ModelFailureKind.PERMANENT, ModelFailureSignals.statusKind(400, unrelated));
    }
}
