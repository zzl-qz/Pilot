package com.pilot.server.ide.run;

/**
 * 线性剥离 Java 注释与字符串/文本块字面量（O(n) 时间、O(1) 栈深），
 * 替代递归正则，避免超长文本块或字符串触发 {@link StackOverflowError}。
 */
final class JavaSourceStripper {
    private JavaSourceStripper() {
    }

    static String stripCommentsAndStrings(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int len = raw.length();
        StringBuilder out = new StringBuilder(len);
        int i = 0;
        while (i < len) {
            char c = raw.charAt(i);
            char next = i + 1 < len ? raw.charAt(i + 1) : '\0';
            if (c == '/' && next == '/') {
                out.append(' ');
                i = skipLineComment(raw, i + 2);
            } else if (c == '/' && next == '*') {
                out.append(' ');
                i = skipBlockComment(raw, i + 2, out);
            } else if (c == '"' && next == '"' && i + 2 < len && raw.charAt(i + 2) == '"') {
                out.append(' ');
                i = skipTextBlock(raw, i + 3, out);
            } else if (c == '"' || c == '\'') {
                out.append(' ');
                i = skipQuotedLiteral(raw, i + 1, c);
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static int skipLineComment(String raw, int start) {
        int i = start;
        int len = raw.length();
        while (i < len && raw.charAt(i) != '\n' && raw.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    private static int skipBlockComment(String raw, int start, StringBuilder out) {
        int i = start;
        int len = raw.length();
        while (i < len) {
            char ch = raw.charAt(i);
            if (ch == '*' && i + 1 < len && raw.charAt(i + 1) == '/') {
                return i + 2;
            }
            if (ch == '\n') {
                out.append('\n');
            }
            i++;
        }
        return len;
    }

    private static int skipTextBlock(String raw, int start, StringBuilder out) {
        int i = start;
        int len = raw.length();
        while (i < len) {
            char ch = raw.charAt(i);
            if (ch == '\\') {
                i += (i + 1 < len) ? 2 : 1;
            } else if (ch == '"' && i + 2 < len && raw.charAt(i + 1) == '"' && raw.charAt(i + 2) == '"') {
                return i + 3;
            } else {
                if (ch == '\n') {
                    out.append('\n');
                }
                i++;
            }
        }
        return len;
    }

    private static int skipQuotedLiteral(String raw, int start, char quote) {
        int i = start;
        int len = raw.length();
        while (i < len) {
            char ch = raw.charAt(i);
            if (ch == '\\') {
                i += (i + 1 < len) ? 2 : 1;
            } else if (ch == quote) {
                return i + 1;
            } else if (ch == '\n' || ch == '\r') {
                return i;
            } else {
                i++;
            }
        }
        return len;
    }
}
