package com.pilot.core.util;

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
