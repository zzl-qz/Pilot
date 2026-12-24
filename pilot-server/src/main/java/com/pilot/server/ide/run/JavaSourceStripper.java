package com.pilot.server.ide.run;

/**
 * 线性剥离 Java 注释与字符串/文本块字面量（O(n) 时间、O(1) 栈深），
 * 替代递归正则，避免超长文本块或字符串触发 {@link StackOverflowError}。
 */
final class JavaSourceStripper {
    private JavaSourceStripper() {
    }

    /** 查找启动类之前先略过注释和引号里的示例，避免把文档当成代码。 */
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
            // 被略过的片段留一个空格，防止两边原本分开的词连在一起。
            if (c == '/' && next == '/') {
                out.append(' ');
                i = skipLineComment(raw, i + 2);
            } else if (c == '/' && next == '*') {
                out.append(' ');
                i = skipBlockComment(raw, i + 2, out);
            } else if (c == '"' && next == '"' && i + 2 < len && raw.charAt(i + 2) == '"') {
                // 三个引号开头是多行文本块，不能按普通字符串遇到第二个引号就结束。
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

    /** 把换行留给外层处理，兼容不同系统的行尾。 */
    private static int skipLineComment(String raw, int start) {
        int i = start;
        int len = raw.length();
        while (i < len && raw.charAt(i) != '\n' && raw.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    /** 找到块注释结尾就从后一个字符接着扫，没闭合则跳过剩下的部分。 */
    private static int skipBlockComment(String raw, int start, StringBuilder out) {
        int i = start;
        int len = raw.length();
        while (i < len) {
            char ch = raw.charAt(i);
            if (ch == '*' && i + 1 < len && raw.charAt(i + 1) == '/') {
                return i + 2;
            }
            // 保留换行，避免多行注释前后的代码落到同一行。
            if (ch == '\n') {
                out.append('\n');
            }
            i++;
        }
        return len;
    }

    /** 文本块允许跨行，连续三个未被转义的双引号才是结尾。 */
    private static int skipTextBlock(String raw, int start, StringBuilder out) {
        int i = start;
        int len = raw.length();
        while (i < len) {
            char ch = raw.charAt(i);
            // 反斜杠连同下一个字符一起跳过，转义的引号不算结束。
            if (ch == '\\') {
                i += (i + 1 < len) ? 2 : 1;
                continue;
            }
            if (ch == '"' && i + 2 < len && raw.charAt(i + 1) == '"' && raw.charAt(i + 2) == '"') {
                return i + 3;
            }
            if (ch == '\n') out.append('\n');
            i++;
        }
        return len;
    }

    /** 普通字符串和字符字面量共用这段查找，结束符跟开头的引号一致。 */
    private static int skipQuotedLiteral(String raw, int start, char quote) {
        int i = start;
        int len = raw.length();
        while (i < len) {
            char ch = raw.charAt(i);
            // 转义的引号不能提前结束。遇到换行还没闭合时，让下一行照常参与扫描。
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
