package com.pilot.core.tool.file;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

/** 需要完整读入原文件的文本编辑工具共用的读取与编码保持策略。 */
final class EditableText {
    private static final int MAX_MEBIBYTES = 32;
    static final int MAX_BYTES = MAX_MEBIBYTES * 1024 * 1024;
    private static final int CHARSET_SAMPLE_BYTES = 64 * 1024;
    private static final Charset GB18030 = Charset.isSupported("GB18030") ? Charset.forName("GB18030") : null;

    record DecodedText(String text, Charset charset, boolean bom) {
        byte[] encode(String updated) {
            String value = updated == null ? "" : updated;
            byte[] payload = value.getBytes(charset);
            if (!bom) {
                return payload;
            }
            if (StandardCharsets.UTF_16LE.equals(charset)) {
                return prepend(new byte[] {(byte)0xFF, (byte)0xFE}, payload);
            }
            if (StandardCharsets.UTF_16BE.equals(charset)) {
                return prepend(new byte[] {(byte)0xFE, (byte)0xFF}, payload);
            }
            return payload;
        }

        private static byte[] prepend(byte[] prefix, byte[] body) {
            byte[] combined = new byte[prefix.length + body.length];
            System.arraycopy(prefix, 0, combined, 0, prefix.length);
            System.arraycopy(body, 0, combined, prefix.length, body.length);
            return combined;
        }
    }

    private EditableText() {
    }

    static String readForReplacement(Path file, String displayPath) throws IOException {
        return readDecodedForReplacement(file, displayPath).text();
    }

    static String readForPatch(Path file, String displayPath) throws IOException {
        return readDecodedForPatch(file, displayPath).text();
    }

    static DecodedText readDecodedForReplacement(Path file, String displayPath) throws IOException {
        return readDecoded(file, "，无法整份替换。", "二进制文件，无法编辑: " + displayPath);
    }

    static DecodedText readDecodedForPatch(Path file, String displayPath) throws IOException {
        return readDecoded(file, ": " + displayPath, "二进制文件，无法修改: " + displayPath);
    }

    static boolean isBinary(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || hasUtf16Bom(bytes)) {
            return false;
        }
        return Texts.isBinary(bytes);
    }

    static boolean hasUtf16Bom(byte[] bytes) {
        if (bytes == null || bytes.length < 2) {
            return false;
        }
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        return (b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF);
    }

    static Charset detectCharset(Path file) throws IOException {
        long fileSize = Files.size(file);
        byte[] sample;
        try (InputStream input = Files.newInputStream(file)) {
            sample = input.readNBytes(CHARSET_SAMPLE_BYTES);
        }
        if (sample.length == 0) {
            return StandardCharsets.UTF_8;
        }
        if (sample.length >= 2) {
            int b0 = sample[0] & 0xFF;
            int b1 = sample[1] & 0xFF;
            if (b0 == 0xFF && b1 == 0xFE) {
                return StandardCharsets.UTF_16LE;
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return StandardCharsets.UTF_16BE;
            }
        }
        int end = sample.length;
        // 抽样截断在大文件中间时，裁掉尾部可能被拦腰切断的多字节序列再做严格 UTF-8 校验。
        if (fileSize > sample.length) {
            int cut = 0;
            while (end > 0 && cut < 4 && (sample[end - 1] & 0x80) != 0) {
                boolean lead = (sample[end - 1] & 0xC0) != 0x80;
                end--;
                cut++;
                if (lead) {
                    break;
                }
            }
        }
        if (tryStrictDecode(sample, 0, end, StandardCharsets.UTF_8) != null) {
            return StandardCharsets.UTF_8;
        }
        if (GB18030 != null && tryStrictDecode(sample, 0, end, GB18030) != null) {
            return GB18030;
        }
        return StandardCharsets.ISO_8859_1;
    }

    static DecodedText decode(byte[] bytes) {
        if (bytes.length >= 2) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            if (b0 == 0xFF && b1 == 0xFE) {
                return new DecodedText(new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE),
                    StandardCharsets.UTF_16LE, true);
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return new DecodedText(new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE),
                    StandardCharsets.UTF_16BE, true);
            }
        }
        boolean utf8Bom =
            bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF;
        String utf8 = tryStrictDecode(bytes, 0, bytes.length, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return new DecodedText(utf8, StandardCharsets.UTF_8, utf8Bom);
        }
        if (GB18030 != null) {
            String gb = tryStrictDecode(bytes, 0, bytes.length, GB18030);
            if (gb != null) {
                return new DecodedText(gb, GB18030, false);
            }
        }
        return new DecodedText(new String(bytes, StandardCharsets.ISO_8859_1), StandardCharsets.ISO_8859_1, false);
    }

    private static String tryStrictDecode(byte[] bytes, int offset, int length, Charset charset) {
        try {
            CharsetDecoder decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
            CharBuffer out = decoder.decode(ByteBuffer.wrap(bytes, offset, length));
            return out.toString();
        } catch (CharacterCodingException ignored) {
            return null;
        }
    }

    private static DecodedText readDecoded(Path file, String largeFileSuffix, String binaryMessage) throws IOException {
        if (Files.size(file) > MAX_BYTES) {
            throw tooLarge(largeFileSuffix);
        }
        byte[] bytes;
        try (var input = Files.newInputStream(file)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) {
            throw tooLarge(largeFileSuffix);
        }
        Checks.isTrue(!(isBinary(bytes)), () -> new IllegalArgumentException(binaryMessage));
        return decode(bytes);
    }

    private static IllegalArgumentException tooLarge(String suffix) {
        return new IllegalArgumentException("文件过大（上限 " + MAX_MEBIBYTES + "MB）" + suffix);
    }
}
