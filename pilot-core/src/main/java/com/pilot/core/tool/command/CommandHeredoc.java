package com.pilot.core.tool.command;

/**
 * 字面量 heredoc（{@code cmd <<'EOF'\n...\nEOF} 或 {@code cmd <<EOF\n...\nEOF}）提取器：
 * 仅识别显式单条命令的字面量 heredoc，不展开变量也不执行命令替换。
 */
final class CommandHeredoc {
    private static final int MAX_HEREDOC_CHARS = 256 * 1024;

    record Split(String header, String body, int segmentIndex, String error) {
    }

    private record DelimiterParse(String delimiter, int nextCursor, String error) {
    }

    private CommandHeredoc() {
    }

    static Split tryExtract(String raw) {
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        int firstNewline = normalized.indexOf('\n');
        if (firstNewline < 0) {
            return null;
        }
        String firstLine = normalized.substring(0, firstNewline);
        int markerPos = findUnquotedHeredoc(firstLine);
        if (markerPos < 0) {
            return null;
        }
        DelimiterParse parsed = parseDelimiter(firstLine, markerPos);
        if (parsed.error() != null) {
            return new Split(null, null, 0, parsed.error());
        }
        String header = (firstLine.substring(0, markerPos) + firstLine.substring(parsed.nextCursor())).strip();
        if (header.isEmpty()) {
            return new Split(null, null, 0, "heredoc 缺少主命令");
        }
        int segmentIndex = countOperatorsBefore(firstLine, markerPos);
        return extractBody(normalized.substring(firstNewline + 1), header, parsed.delimiter(), segmentIndex);
    }

    private static int countOperatorsBefore(String line, int limit) {
        int count = 0;
        char quote = 0;
        for (int i = 0; i < limit; i++) {
            char ch = line.charAt(i);
            if (quote != 0) {
                if (CommandChain.isDoubleQuoteEscape(quote, line, i)) {
                    i++;
                } else if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == ';') {
                count++;
            } else if (ch == '&' || ch == '|') {
                if (i + 1 < limit && line.charAt(i + 1) == ch) {
                    i++;
                }
                count++;
            }
        }
        return count;
    }

    private static DelimiterParse parseDelimiter(String firstLine, int markerPos) {
        int cursor = markerPos + 2;
        if (cursor < firstLine.length() && firstLine.charAt(cursor) == '-') {
            cursor++;
        }
        while (cursor < firstLine.length() && (firstLine.charAt(cursor) == ' ' || firstLine.charAt(cursor) == '\t')) {
            cursor++;
        }
        if (cursor >= firstLine.length()) {
            return new DelimiterParse(null, cursor, "heredoc 缺少结束标记（例如 <<'EOF'）");
        }
        char delimQuote = 0;
        if (firstLine.charAt(cursor) == '\'' || firstLine.charAt(cursor) == '"') {
            delimQuote = firstLine.charAt(cursor++);
        }
        int start = cursor;
        while (cursor < firstLine.length()) {
            char c = firstLine.charAt(cursor);
            if (delimQuote != 0) {
                if (c == delimQuote) {
                    break;
                }
            } else if (Character.isWhitespace(c) || "&|;<>".indexOf(c) >= 0) {
                break;
            }
            cursor++;
        }
        String delimiter = firstLine.substring(start, cursor);
        if (delimQuote != 0) {
            if (cursor >= firstLine.length() || firstLine.charAt(cursor) != delimQuote) {
                return new DelimiterParse(null, cursor, "heredoc 标记引号没有闭合");
            }
            cursor++;
        }
        if (!delimiter.matches("[A-Za-z_][A-Za-z0-9_-]{0,63}")) {
            return new DelimiterParse(null, cursor, "heredoc 结束标记只允许字母、数字、下划线或连字符：" + delimiter);
        }
        return new DelimiterParse(delimiter, cursor, null);
    }

    private static Split extractBody(String rest, String header, String delimiter, int segmentIndex) {
        String[] bodyLines = rest.split("\n", -1);
        int closing = -1;
        for (int idx = 0; idx < bodyLines.length; idx++) {
            if (bodyLines[idx].strip().equals(delimiter)) {
                closing = idx;
                break;
            }
        }
        if (closing < 0) {
            return new Split(null, null, 0, "heredoc 缺少结束行：" + delimiter);
        }
        for (int after = closing + 1; after < bodyLines.length; after++) {
            if (!bodyLines[after].isBlank()) {
                return new Split(null, null, 0, "heredoc 结束标记后不能再跟其他命令，请分次调用");
            }
        }
        StringBuilder body = new StringBuilder();
        for (int idx = 0; idx < closing; idx++) {
            if (idx > 0) {
                body.append('\n');
            }
            body.append(bodyLines[idx]);
        }
        if (closing > 0) {
            body.append('\n');
        }
        if (body.length() > MAX_HEREDOC_CHARS) {
            return new Split(null, null, 0, "heredoc 内容超过上限（256 KiB）");
        }
        return new Split(header, body.toString(), segmentIndex, null);
    }

    private static int findUnquotedHeredoc(String line) {
        char quote = 0;
        for (int i = 0; i + 1 < line.length(); i++) {
            char ch = line.charAt(i);
            if (quote != 0) {
                if (CommandChain.isDoubleQuoteEscape(quote, line, i)) {
                    i++;
                } else if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == '<' && line.charAt(i + 1) == '<'
                && (i + 2 >= line.length() || line.charAt(i + 2) != '<')) {
                return i;
            }
        }
        return -1;
    }
}
