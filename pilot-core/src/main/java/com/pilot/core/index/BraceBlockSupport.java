// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.index;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 源码词法轻量辅助：剥离字符串与注释后定位花括号代码块范围并提取代码标识符。
 *
 * <p>保留逐行 1:1 映射，使行号计算和标识符引用统计都不受注释或字符串内容干扰。
 */
final class BraceBlockSupport {
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_]{1,})\\b");
    private static final Set<String> COMMON_KEYWORDS = Set.of("public", "private", "protected", "static", "final",
        "class", "interface", "record", "enum", "return", "import", "export", "const", "function", "async", "await",
        "true", "false", "null", "void", "boolean", "string", "number", "from", "extends", "implements", "throws",
        "default", "switch", "case", "break", "continue", "while", "else", "catch", "finally", "throw", "super", "this",
        "package", "abstract", "synchronized", "volatile", "transient", "native", "sealed", "permits");

    private static final class MaskState {
        boolean isInBlockComment;
        char activeQuote;
        final Deque<Integer> templateExprDepths = new ArrayDeque<>();
    }

    private BraceBlockSupport() {
    }

    static List<String> stripCommentsAndStrings(List<String> lines) {
        List<String> masked = new ArrayList<>(lines.size());
        MaskState state = new MaskState();
        for (String line : lines) {
            if (state.activeQuote != '`') {
                state.activeQuote = 0;
            }
            masked.add(maskSingleLine(line, state));
        }
        return masked;
    }

    static int findMatchingBraceEndLine(List<String> maskedLines, int startIndex) {
        int braceDepth = 0;
        boolean hasOpened = false;
        for (int i = startIndex; i < maskedLines.size(); i++) {
            String line = maskedLines.get(i);
            braceDepth = updateBraceDepth(line, braceDepth);
            if (line.indexOf('{') >= 0) {
                hasOpened = true;
            }
            if ((hasOpened && braceDepth <= 0) || (!hasOpened && line.indexOf(';') >= 0)) {
                return i + 1;
            }
        }
        return maskedLines.size();
    }

    static Set<String> extractIdentifiers(List<String> maskedLines) {
        Set<String> identifiers = new LinkedHashSet<>();
        for (String line : maskedLines) {
            collectLineIdentifiers(line, identifiers);
        }
        return identifiers;
    }

    private static void collectLineIdentifiers(String line, Set<String> identifiers) {
        Matcher matcher = IDENTIFIER_PATTERN.matcher(line);
        while (matcher.find()) {
            String token = matcher.group(1);
            if (!COMMON_KEYWORDS.contains(token)) {
                identifiers.add(token);
            }
        }
    }

    private static int updateBraceDepth(String line, int currentDepth) {
        int depth = currentDepth;
        for (int i = 0; i < line.length(); i++) {
            char current = line.charAt(i);
            if (current == '{') {
                depth++;
            } else if (current == '}') {
                depth--;
            }
        }
        return depth;
    }

    private static String maskSingleLine(String line, MaskState state) {
        StringBuilder cleaned = new StringBuilder(line.length());
        int cursor = 0;
        while (cursor < line.length()) {
            int nextCursor = stepMaskCursor(line, cursor, state, cleaned);
            if (nextCursor < 0) {
                break;
            }
            cursor = nextCursor;
        }
        return cleaned.toString();
    }

    private static int stepMaskCursor(String line, int cursor, MaskState state, StringBuilder cleaned) {
        if (state.isInBlockComment) {
            return consumeBlockCommentChar(line, cursor, state, cleaned);
        }
        if (state.activeQuote != 0) {
            return consumeQuotedChar(line, cursor, state, cleaned);
        }
        return consumeCodeChar(line, cursor, state, cleaned);
    }

    private static int consumeBlockCommentChar(String line, int cursor, MaskState state, StringBuilder cleaned) {
        char current = line.charAt(cursor);
        char next = cursor + 1 < line.length() ? line.charAt(cursor + 1) : 0;
        if (current == '*' && next == '/') {
            state.isInBlockComment = false;
            cleaned.append("  ");
            return cursor + 2;
        }
        cleaned.append(' ');
        return cursor + 1;
    }

    private static int consumeQuotedChar(String line, int cursor, MaskState state, StringBuilder cleaned) {
        char current = line.charAt(cursor);
        char next = cursor + 1 < line.length() ? line.charAt(cursor + 1) : 0;
        cleaned.append(' ');
        if (current == '\\' && cursor + 1 < line.length()) {
            cleaned.append(' ');
            return cursor + 2;
        }
        if (state.activeQuote == '`' && current == '$' && next == '{') {
            cleaned.append(' ');
            state.templateExprDepths.push(0);
            state.activeQuote = 0;
            return cursor + 2;
        }
        if (current == state.activeQuote) {
            state.activeQuote = 0;
        }
        return cursor + 1;
    }

    private static int consumeCodeChar(String line, int cursor, MaskState state, StringBuilder cleaned) {
        char current = line.charAt(cursor);
        char next = cursor + 1 < line.length() ? line.charAt(cursor + 1) : 0;
        if (current == '/' && next == '/') {
            return -1;
        }
        if (current == '/' && next == '*') {
            state.isInBlockComment = true;
            cleaned.append("  ");
            return cursor + 2;
        }
        if (current == '"' || current == '\'' || current == '`') {
            state.activeQuote = current;
            cleaned.append(' ');
            return cursor + 1;
        }
        if (!state.templateExprDepths.isEmpty()) {
            if (current == '{') {
                state.templateExprDepths.push(state.templateExprDepths.pop() + 1);
            } else if (current == '}') {
                int nested = state.templateExprDepths.pop();
                if (nested == 0) {
                    state.activeQuote = '`';
                    cleaned.append(' ');
                    return cursor + 1;
                }
                state.templateExprDepths.push(nested - 1);
            }
        }
        cleaned.append(current);
        return cursor + 1;
    }
}
