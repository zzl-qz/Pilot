package com.pilot.core.util;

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
}
