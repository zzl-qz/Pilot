package com.pilot.core.index;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 源码词法轻量辅助：剥离字符串与注释后定位花括号代码块范围并提取代码标识符，
 * 保留逐行 1:1 映射以确保行号计算与标识符统计不受注释或字符串干扰
 */
final class BraceBlockSupport {

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_]{1,})\\b");
    private static final Set<String> COMMON_KEYWORDS = Set.of("public", "private", "protected", "static", "final",
            "class", "interface", "record", "enum", "return", "import", "export", "const", "function", "async",
            "await", "true", "false", "null", "void", "boolean", "string", "number", "from", "extends", "implements",
            "throws", "default", "switch", "case", "break", "continue", "while", "else", "catch", "finally", "throw",
            "super", "this", "package", "abstract", "synchronized", "volatile", "transient", "native", "sealed",
            "permits"); // 跨语言高频关键字，过滤后减少倒排索引噪音

    private static class MaskState {
        boolean isInBlockComment; // 当前是否处于跨行块注释中
        char activeTripleQuote; // 当前处于三引号串的引号字符（Java """ 或 Python """/'''）
        char activeQuote; // 当前处于单引号/双引号/反引号字符串的引号字符
        final boolean javaTextBlocks; // 是否启用 Java 文本块规则
        final boolean python; // 是否启用 Python # 注释与三引号规则
        final boolean go; // 是否启用 Go 原始反引号字符串规则
        final boolean rust; // 是否启用 Rust 生命周期/字符字面量区分规则
        final Deque<Integer> templateExprDepths = new ArrayDeque<>(); // JS/TS 模板字符串内嵌 ${...} 花括号深度栈

        MaskState(String language) {
            String normalized = language == null ? "" : language.strip().toLowerCase(Locale.ROOT);
            this.javaTextBlocks = "java".equals(normalized);
            this.python = "python".equals(normalized) || "py".equals(normalized);
            this.go = "go".equals(normalized);
            this.rust = "rust".equals(normalized) || "rs".equals(normalized);
        }
    }

    private BraceBlockSupport() {
    }

    static List<String> stripCommentsAndStrings(List<String> lines) {
        return stripCommentsAndStrings(lines, "");
    }

    /**
     * 按语言做词法剥离：Java 识别三引号文本块；Python 识别 # 注释与三引号多行串且保留 // 整除；
     * 其余语言避免把 TS 私有字段 #field 误判为注释
     */
    static List<String> stripCommentsAndStrings(List<String> lines, String language) {
        List<String> masked = new ArrayList<>(lines.size());
        MaskState state = new MaskState(language);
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
        if (state.activeTripleQuote != 0) {
            return consumeTripleQuoteChar(line, cursor, state, cleaned);
        }
        if (state.activeQuote != 0) {
            return consumeQuotedChar(line, cursor, state, cleaned);
        }
        return consumeCodeChar(line, cursor, state, cleaned);
    }

    private static int consumeTripleQuoteChar(String line, int cursor, MaskState state, StringBuilder cleaned) {
        char quote = state.activeTripleQuote;
        char current = line.charAt(cursor);
        if (current == '\\' && cursor + 1 < line.length()) {
            cleaned.append("  ");
            return cursor + 2;
        }
        if (current == quote && cursor + 2 < line.length() && line.charAt(cursor + 1) == quote
                && line.charAt(cursor + 2) == quote) {
            state.activeTripleQuote = 0;
            cleaned.append("   ");
            return cursor + 3;
        }
        cleaned.append(' ');
        return cursor + 1;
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
        // Go 原始反引号字符串不支持反斜杠转义
        if (!(state.go && state.activeQuote == '`') && current == '\\' && cursor + 1 < line.length()) {
            cleaned.append(' ');
            return cursor + 2;
        }
        if (!state.go && state.activeQuote == '`' && current == '$' && next == '{') {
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
        if (current == '/' && next == '/' && !state.python) {
            return -1;
        }
        if (current == '/' && next == '*' && !state.python) {
            state.isInBlockComment = true;
            cleaned.append("  ");
            return cursor + 2;
        }
        if (state.python && current == '#') {
            return -1;
        }
        char third = cursor + 2 < line.length() ? line.charAt(cursor + 2) : 0;
        if (state.javaTextBlocks && current == '"' && next == '"' && third == '"') {
            state.activeTripleQuote = '"';
            cleaned.append("   ");
            return cursor + 3;
        }
        if (state.python && (current == '"' || current == '\'') && next == current && third == current) {
            state.activeTripleQuote = current;
            cleaned.append("   ");
            return cursor + 3;
        }
        // Python 无反引号模板串；Rust 生命周期参数（'a / 'static）不能按字符字面量吞掉整行
        if (current == '"' || (current == '\'' && (!state.rust || isRustCharLiteral(line, cursor)))
                || (current == '`' && !state.python)) {
            state.activeQuote = current;
            cleaned.append(' ');
            return cursor + 1;
        }
        if (!state.templateExprDepths.isEmpty() && handleTemplateBrace(current, state, cleaned)) {
            return cursor + 1;
        }
        cleaned.append(current);
        return cursor + 1;
    }

    private static boolean handleTemplateBrace(char current, MaskState state, StringBuilder cleaned) {
        if (current == '{') {
            state.templateExprDepths.push(state.templateExprDepths.pop() + 1);
            return false;
        }
        if (current != '}') return false;
        int nested = state.templateExprDepths.pop();
        if (nested == 0) {
            state.activeQuote = '`';
            cleaned.append(' ');
            return true;
        }
        state.templateExprDepths.push(nested - 1);
        return false;
    }

    private static boolean isRustCharLiteral(String line, int quoteIdx) {
        int len = line.length();
        if (quoteIdx + 2 < len && line.charAt(quoteIdx + 1) != '\\' && line.charAt(quoteIdx + 2) == '\'') {
            return true;
        }
        return quoteIdx + 1 < len && line.charAt(quoteIdx + 1) == '\\';
    }
}
