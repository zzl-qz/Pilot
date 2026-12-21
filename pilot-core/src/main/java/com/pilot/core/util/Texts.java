package com.pilot.core.util;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Small text-boundary helpers: null-safe blank check, one-line summary, binary probe. */
public final class Texts {
    /** Only inspect this many leading bytes when probing binary content. */
    public static final int BINARY_SAMPLE_BYTES = 8000;

    private Texts() {
    }

    /** Returns true when text is null or contains only whitespace. */
    public static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }

    /** Collapses whitespace to one line and truncates with an ellipsis when too long. */
    public static String oneLine(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String single = text.replaceAll("\\s+", " ").strip();
        return single.length() <= maxChars ? single : single.substring(0, maxChars) + "\u2026";
    }

    /** 忽略大小写查找。调用方传入的 needle 已经是小写。 */
    public static boolean containsIgnoreCase(String text, String lowerNeedle) {
        if (text == null || lowerNeedle == null) {
            return false;
        }
        int len = lowerNeedle.length();
        if (len == 0) {
            return true;
        }
        int max = text.length() - len;
        if (max < 0) {
            return false;
        }
        char first = lowerNeedle.charAt(0);
        char firstUpper = Character.toUpperCase(first);
        for (int i = 0; i <= max; i++) {
            char c = text.charAt(i);
            if ((c == first || c == firstUpper) && text.regionMatches(true, i, lowerNeedle, 0, len)) {
                return true;
            }
        }
        return false;
    }

    /** 1 起始行号：offset 之前有多少个换行。 */
    public static int lineNumberAt(String text, int offset) {
        if (text == null || offset <= 0) {
            return 1;
        }
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    /** Treats a leading NUL byte as binary content; this is only a coarse probe. */
    public static boolean isBinary(byte[] bytes) {
        int limit = Math.min(bytes.length, BINARY_SAMPLE_BYTES);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /** 容错解码源码字节（BOM / 严格 UTF-8 / GB18030 / ISO-8859-1），供跨包索引与工具共用。 */
    public static String decodeText(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        String utf8 = tryDecodeStrict(bytes, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return utf8;
        }
        String gb = tryDecodeStrict(bytes, Charset.forName("GB18030"));
        return gb != null ? gb : new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private static String tryDecodeStrict(byte[] bytes, Charset charset) {
        try {
            return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** 按空白切分命令行词元，尊重成对单引号与双引号（不解析 shell 变量或反斜杠转义）。 */
    public static List<String> splitQuotedWords(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> words = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (Character.isWhitespace(ch)) {
                if (!current.isEmpty()) {
                    words.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(ch);
            }
        }
        if (!current.isEmpty()) {
            words.add(current.toString());
        }
        return words;
    }
}
