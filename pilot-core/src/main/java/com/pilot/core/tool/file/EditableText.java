package com.pilot.core.tool.file;

import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 文本编辑工具共用的整文件读取、字符集探测、BOM 保持与快速行计数工具
 */
final class EditableText {

    private static final int MAX_MEBIBYTES = 32; // 编辑读入单文件最大体积（MiB）
    static final int MAX_BYTES = MAX_MEBIBYTES * 1024 * 1024; // 编辑读入字节上限
    private static final int CHARSET_SAMPLE_BYTES = 64 * 1024; // 字符集采样窗口大小
    private static final int FAST_COUNT_BUFFER_BYTES = 64 * 1024; // 快速计行缓冲区大小
    private static final long MAX_ASCII_SCAN_BYTES = 1024L * 1024; // 纯 ASCII 前缀向前探测上限
    private static final Charset GB18030 = Charset.isSupported("GB18030") ? Charset.forName("GB18030") : null;

    record DecodedText(String text, Charset charset, boolean bom) {

        /** 按原字符集与原 BOM 写回字节；原为 ISO-8859-1 但新内容写入了中文等不可编码字符时自动升级 UTF-8 */
        byte[] encode(String updated) {
            String value = updated == null ? "" : updated;

            // 防止老 ISO-8859-1 文件改入非 Latin1 字符后被静默编码成 '?'
            Charset effectiveCharset = StandardCharsets.ISO_8859_1.equals(charset)
                    && !charset.newEncoder().canEncode(value)
                    ? StandardCharsets.UTF_8
                    : charset;
            if (!bom) {
                return value.getBytes(effectiveCharset);
            }

            // 原文件带 BOM 时按 UTF-8 / UTF-16LE / UTF-16BE 原样补回对应 BOM 字节头
            if (StandardCharsets.UTF_8.equals(effectiveCharset)) {
                byte[] payload = value.getBytes(StandardCharsets.UTF_8);
                return value.startsWith("\uFEFF")
                        ? payload
                        : prepend(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, payload);
            }
            String body = value.startsWith("\uFEFF") ? value.substring(1) : value;
            byte[] payload = body.getBytes(effectiveCharset);
            if (StandardCharsets.UTF_16LE.equals(effectiveCharset)) {
                return prepend(new byte[]{(byte) 0xFF, (byte) 0xFE}, payload);
            }
            if (StandardCharsets.UTF_16BE.equals(effectiveCharset)) {
                return prepend(new byte[]{(byte) 0xFE, (byte) 0xFF}, payload);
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

    /**
     * 原始文件字节与解码文本的配对结果（供原子事务保留原始字节以便回滚）
     */
    @Getter
    static class RawDecoded {

        private final byte[] rawBytes; // 磁盘原始字节内容
        private final DecodedText decoded; // 对应的解码文本与编码元信息

        RawDecoded(byte[] rawBytes, DecodedText decoded) {
            this.rawBytes = rawBytes;
            this.decoded = decoded;
        }
    }

    private static class LineCounter {

        private int lines; // 已完整计数行数
        private boolean prevCr; // 上一字符是否为 CR（用于合并 CRLF）
        private boolean hasPending; // 当前行是否有未以换行符结束的残留字符

        /** 逐字符推进换行状态机：把 CR+LF 合并算 1 行，单独 CR 或 LF 各算 1 行 */
        private void accept(int ch) {
            // 紧跟在 \r 后的 \n 只清掉 prevCr 不再重复加行
            if (ch == '\n') {
                if (prevCr) {
                    prevCr = false;
                } else {
                    lines++;
                }
                hasPending = false;
            } else if (ch == '\r') {
                lines++;
                prevCr = true;
                hasPending = false;
            } else {
                prevCr = false;
                hasPending = true;
            }
        }

        private void acceptBytes(byte[] buf, int count) {
            for (int i = 0; i < count; i++) {
                accept(buf[i] & 0xFF);
            }
        }

        private int finish() {
            return hasPending ? lines + 1 : lines;
        }
    }

    private EditableText() {
    }

    static DecodedText readDecodedForReplacement(Path file, String displayPath) throws IOException {
        return decode(readTextBytes(file, "，无法整份替换。", "二进制文件，无法编辑: " + displayPath));
    }

    static RawDecoded readRawAndDecodeForReplacement(Path file, String displayPath) throws IOException {
        byte[] raw = readTextBytes(file, "，无法整份替换。", "二进制文件，无法编辑: " + displayPath);
        return new RawDecoded(raw, decode(raw));
    }

    static byte[] readBytesForPatch(Path file, String displayPath) throws IOException {
        return readTextBytes(file, ": " + displayPath, "二进制文件，无法修改: " + displayPath);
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

    static List<Charset> fallbackCharsets(Charset failed) {
        if (GB18030 != null && !GB18030.equals(failed)) {
            return List.of(GB18030, StandardCharsets.ISO_8859_1);
        }
        return StandardCharsets.ISO_8859_1.equals(failed) ? List.of() : List.of(StandardCharsets.ISO_8859_1);
    }

    /** 采样探测文件字符集：先认 UTF-16 BOM，再判非 ASCII 样本（UTF-8/GB18030/ISO-8859-1），纯 ASCII 前缀则向后深探 */
    static Charset detectCharset(Path file) throws IOException {
        try (SeekableByteChannel channel = Files.newByteChannel(file)) {
            long fileSize = channel.size();
            if (fileSize == 0) {
                return StandardCharsets.UTF_8;
            }

            // 先读头部 64KB：有 UTF-16 BOM 直接定型，有非 ASCII 字节时裁掉尾部半截多字节再严格解码判定
            byte[] sample = readChunk(channel, 0, CHARSET_SAMPLE_BYTES);
            Charset bomCharset = detectUtf16Bom(sample);
            if (bomCharset != null) {
                return bomCharset;
            }
            if (hasNonAscii(sample, 0, sample.length)) {
                int end = trimTrailingIncompleteUtf8(sample, sample.length, fileSize > sample.length);
                return classifyBytes(sample, 0, end);
            }
            if (fileSize <= sample.length) {
                return StandardCharsets.UTF_8;
            }
            return detectBeyondAsciiPrefix(channel, fileSize, sample.length);
        }
    }

    private static Charset detectUtf16Bom(byte[] sample) {
        if (sample.length < 2) {
            return null;
        }
        int b0 = sample[0] & 0xFF;
        int b1 = sample[1] & 0xFF;
        if (b0 == 0xFF && b1 == 0xFE) {
            return StandardCharsets.UTF_16LE;
        }
        if (b0 == 0xFE && b1 == 0xFF) {
            return StandardCharsets.UTF_16BE;
        }
        return null;
    }

    /**
     * 前 64KB 为纯 ASCII 时继续前扫并探测文件尾部，避免前 ASCII + 后 GB18030 文件被误判为 UTF-8
     */
    private static Charset detectBeyondAsciiPrefix(SeekableByteChannel channel, long fileSize, long startOffset)
            throws IOException {
        // 1. 顺序向前扫最多 1MB，一旦遇到首个非 ASCII 字节就从该位置采 64KB 窗口定编码
        long scanLimit = Math.min(fileSize, MAX_ASCII_SCAN_BYTES);
        long pos = startOffset;
        byte[] buf = new byte[CHARSET_SAMPLE_BYTES];
        while (pos < scanLimit) {
            int read = readInto(channel, pos, buf, (int) Math.min(buf.length, scanLimit - pos));
            if (read <= 0) {
                break;
            }
            int nonAsciiIdx = firstNonAscii(buf, 0, read);
            if (nonAsciiIdx >= 0) {
                long nonAsciiPos = pos + nonAsciiIdx;
                byte[] window = readChunk(channel, nonAsciiPos, CHARSET_SAMPLE_BYTES);
                int end = trimTrailingIncompleteUtf8(window, window.length, nonAsciiPos + window.length < fileSize);
                return classifyBytes(window, 0, end);
            }
            pos += read;
        }

        // 2. 前 1MB 全是 ASCII 且文件更大时，跳读末尾 64KB 并对齐多字节边界再判一次
        if (fileSize <= pos) return StandardCharsets.UTF_8;
        long tailStart = Math.max(pos, fileSize - CHARSET_SAMPLE_BYTES);
        byte[] tail = readChunk(channel, tailStart, (int) (fileSize - tailStart));
        if (!hasNonAscii(tail, 0, tail.length)) return StandardCharsets.UTF_8;
        int alignedStart = tailStart > pos ? alignSeekedStart(tail) : 0;
        return classifyBytes(tail, alignedStart, tail.length - alignedStart);
    }

    /** 按严格 UTF-8 -> 严格 GB18030 -> ISO-8859-1 顺序判定字节段编码 */
    private static Charset classifyBytes(byte[] bytes, int offset, int length) {
        if (tryStrictDecode(bytes, offset, length, StandardCharsets.UTF_8) != null) {
            return StandardCharsets.UTF_8;
        }
        if (GB18030 != null && tryStrictDecode(bytes, offset, length, GB18030) != null) {
            return GB18030;
        }
        return StandardCharsets.ISO_8859_1;
    }

    /** 随机 seek 到文件中间后可能正好劈开一个多字节字符，往后找到首个安全字符边界再解码 */
    private static int alignSeekedStart(byte[] tail) {
        if (tail.length == 0 || (tail[0] & 0x80) == 0) {
            return 0;
        }

        // 优先跳到前 64 字节内第一个 ASCII 字节（对 UTF-8 和 GB18030 都绝对安全），找不到再跳过 UTF-8 续字节
        for (int i = 1; i < Math.min(tail.length, 64); i++) {
            if ((tail[i] & 0x80) == 0) {
                return i;
            }
        }
        int skip = 0;
        while (skip < Math.min(tail.length, 3) && (tail[skip] & 0xC0) == 0x80) {
            skip++;
        }
        return skip;
    }

    private static int trimTrailingIncompleteUtf8(byte[] sample, int length, boolean truncated) {
        if (!truncated) return length;
        int end = length;
        int cut = 0;
        while (end > 0 && cut < 4 && (sample[end - 1] & 0x80) != 0) {
            boolean lead = (sample[end - 1] & 0xC0) != 0x80;
            end--;
            cut++;
            if (lead) break;
        }
        return end;
    }

    private static boolean hasNonAscii(byte[] bytes, int offset, int length) {
        return firstNonAscii(bytes, offset, length) >= 0;
    }

    private static int firstNonAscii(byte[] bytes, int offset, int length) {
        for (int i = offset; i < offset + length; i++) {
            if (bytes[i] < 0) {
                return i - offset;
            }
        }
        return -1;
    }

    private static byte[] readChunk(SeekableByteChannel channel, long position, int maxBytes) throws IOException {
        byte[] buf = new byte[maxBytes];
        int read = readInto(channel, position, buf, maxBytes);
        if (read <= 0) {
            return new byte[0];
        }
        if (read == buf.length) {
            return buf;
        }
        byte[] trimmed = new byte[read];
        System.arraycopy(buf, 0, trimmed, 0, read);
        return trimmed;
    }

    private static int readInto(SeekableByteChannel channel, long position, byte[] dst, int maxBytes)
            throws IOException {
        channel.position(position);
        ByteBuffer buffer = ByteBuffer.wrap(dst, 0, maxBytes);
        int total = 0;
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer);
            if (n <= 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    static DecodedText decode(byte[] bytes) {
        DecodedText utf16 = decodeUtf16Bom(bytes);
        if (utf16 != null) return utf16;
        boolean utf8Bom = bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF;
        String utf8 = tryStrictDecode(bytes, 0, bytes.length, StandardCharsets.UTF_8);
        if (utf8 != null) return new DecodedText(utf8, StandardCharsets.UTF_8, utf8Bom);
        String gb = GB18030 == null ? null : tryStrictDecode(bytes, 0, bytes.length, GB18030);
        if (gb != null) return new DecodedText(gb, GB18030, false);
        return new DecodedText(new String(bytes, StandardCharsets.ISO_8859_1), StandardCharsets.ISO_8859_1, false);
    }

    private static DecodedText decodeUtf16Bom(byte[] bytes) {
        if (bytes.length < 2) return null;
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
        return null;
    }

    private static String tryStrictDecode(byte[] bytes, int offset, int length, Charset charset) {
        try {
            CharsetDecoder decoder = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            CharBuffer out = decoder.decode(ByteBuffer.wrap(bytes, offset, length));
            return out.toString();
        } catch (CharacterCodingException ignored) {
            return null;
        }
    }

    private static byte[] readTextBytes(Path file, String largeFileSuffix, String binaryMessage) throws IOException {
        if (Files.size(file) > MAX_BYTES) {
            throw tooLarge(largeFileSuffix);
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(file)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) {
            throw tooLarge(largeFileSuffix);
        }
        Checks.isTrue(!isBinary(bytes), binaryMessage);
        return bytes;
    }

    /**
     * 以 64KB 字节缓冲快速精确计数总行数，与按行读取对 LF/CRLF/CR 语义完全一致
     */
    static int countLinesFast(Path file, Charset charset) throws IOException {
        if (StandardCharsets.UTF_16LE.equals(charset) || StandardCharsets.UTF_16BE.equals(charset)) {
            return countLinesUtf16(file, StandardCharsets.UTF_16LE.equals(charset));
        }
        LineCounter counter = new LineCounter();
        byte[] buf = new byte[FAST_COUNT_BUFFER_BYTES];
        try (InputStream in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buf)) > 0) {
                counter.acceptBytes(buf, read);
            }
        }
        return counter.finish();
    }

    private static int countLinesUtf16(Path file, boolean littleEndian) throws IOException {
        LineCounter counter = new LineCounter();
        byte[] buf = new byte[FAST_COUNT_BUFFER_BYTES];
        int[] state = {-1, 0}; // [0]=跨块残留字节, [1]=是否已检测首字符 BOM
        try (InputStream in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buf)) > 0) {
                acceptUtf16Chunk(counter, buf, read, littleEndian, state);
            }
        }
        if (state[0] >= 0) counter.accept(state[0]);
        return counter.finish();
    }

    /** 按双字节步进消费 UTF-16 块并跳过首字符 BOM；块尾落单的奇数字节暂存到 state[0] 等下一块拼齐 */
    private static void acceptUtf16Chunk(LineCounter counter, byte[] buf, int read, boolean littleEndian, int[] state) {
        // 每次凑齐高/低 2 字节还原成 16 位码元，首码元为 0xFEFF（BOM）时不计入有效内容
        int i = 0;
        while (i < read) {
            if (state[0] < 0 && i + 1 >= read) {
                state[0] = buf[i++] & 0xFF;
                break;
            }
            int b0 = state[0] >= 0 ? state[0] : (buf[i++] & 0xFF);
            state[0] = -1;
            int b1 = buf[i++] & 0xFF;
            int ch = littleEndian ? (b0 | (b1 << 8)) : ((b0 << 8) | b1);
            boolean skipBom = state[1] == 0 && ch == 0xFEFF;
            state[1] = 1;
            if (!skipBom) counter.accept(ch);
        }
    }

    private static IllegalArgumentException tooLarge(String suffix) {
        return new IllegalArgumentException("文件过大（上限 " + MAX_MEBIBYTES + "MB）" + suffix);
    }
}
