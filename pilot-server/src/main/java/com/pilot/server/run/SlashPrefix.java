package com.pilot.server.run;

/**
 * 斜杠命令前缀：忽略大小写，且必须落在词边界。不匹配时返回 {@code null}。
 * {@code colon} 为真时，额外接受 {@code /cmd:} 与全角冒号。
 */
final class SlashPrefix {
    private SlashPrefix() {
    }

    static String rest(String input, String prefix, boolean colon) {
        String text = input == null ? "" : input.strip();
        if (text.length() < prefix.length() || !text.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return null;
        }
        String tail = text.substring(prefix.length());
        if (tail.isEmpty()) {
            return "";
        }
        char next = tail.charAt(0);
        if (Character.isWhitespace(next)) {
            return tail.strip();
        }
        if (colon && (next == ':' || next == '：')) {
            return tail.substring(1).strip();
        }
        return null;
    }
}
