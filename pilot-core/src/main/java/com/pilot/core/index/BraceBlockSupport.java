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

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_]{1,})\\b"); // 源码标识符匹配正则（至少 2 字符）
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

        /**
         * 根据语言名开启对应的注释与字符串语法开关
         */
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

    /**
     * 按通用类 C 语法剥离注释与字符串（不启用语言特有规则）
     */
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

    /**
     * 从起始行向下数花括号，找到成对闭合的结束行号（1-based）；若先遇到分号说明是无方法体声明
     */
    static int findMatchingBraceEndLine(List<String> maskedLines, int startIndex) {
        int braceDepth = 0;
        boolean hasOpened = false;

        // 逐行累计花括号深度，一旦配平就返回结束行；接口方法或抽象声明没开过花括号就按分号收尾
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

    /**
     * 从脱敏后的源码行里提取去重后的标识符集合，供倒排引用索引使用
     */
    static Set<String> extractIdentifiers(List<String> maskedLines) {
        Set<String> identifiers = new LinkedHashSet<>();
        for (String line : maskedLines) {
            collectLineIdentifiers(line, identifiers);
        }
        return identifiers;
    }

    /**
     * 提取单行里除常见关键字之外的所有标识符
     */
    private static void collectLineIdentifiers(String line, Set<String> identifiers) {
        Matcher matcher = IDENTIFIER_PATTERN.matcher(line);
        while (matcher.find()) {
            String token = matcher.group(1);
            if (!COMMON_KEYWORDS.contains(token)) {
                identifiers.add(token);
            }
        }
    }

    /**
     * 累加单行中左右花括号的净变化量
     */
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

    /**
     * 按字符游标扫描单行，把注释和字符串内容替换成等长空格，保持列位置不变
     */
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

    /**
     * 按当前所处的词法状态分派到对应的单步消费逻辑
     */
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

    /**
     * 消费三引号多行串内的字符：转义符连跳两位，遇到连续三个同款引号时退出多行串
     */
    private static int consumeTripleQuoteChar(String line, int cursor, MaskState state, StringBuilder cleaned) {
        char quote = state.activeTripleQuote;
        char current = line.charAt(cursor);

        // 先处理反斜杠转义，避免把 \" 里的引号误当成结束标记
        if (current == '\\' && cursor + 1 < line.length()) {
            cleaned.append("  ");
            return cursor + 2;
        }

        // 连续三个相同引号才算真正闭合多行文本块
        if (current == quote && cursor + 2 < line.length() && line.charAt(cursor + 1) == quote
                && line.charAt(cursor + 2) == quote) {
            state.activeTripleQuote = 0;
            cleaned.append("   ");
            return cursor + 3;
        }
        cleaned.append(' ');
        return cursor + 1;
    }

    /**
     * 消费块注释内部字符，直到遇见成对的闭合标记才切回普通代码态
     */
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

    /**
     * 消费普通引号串或反引号模板串字符，遇到 JS/TS 模板插值 ${ 时暂挂字符串态切回代码解析
     */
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

    /**
     * 消费普通代码态字符：识别行注释、块注释、各类字符串入口，并维护模板插值里的花括号栈
     */
    private static int consumeCodeChar(String line, int cursor, MaskState state, StringBuilder cleaned) {
        char current = line.charAt(cursor);
        char next = cursor + 1 < line.length() ? line.charAt(cursor + 1) : 0;

        // 命中行注释直接截断本行剩余内容，命中块注释则切入跨行注释态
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

        // 先判三引号再判单双引号，避免把三引号前两个字符当成空串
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

        // 处在模板插值里时要盯紧闭合 }，以免把外层模板字符串后面的代码也留成普通代码
        if (!state.templateExprDepths.isEmpty() && handleTemplateBrace(current, state, cleaned)) {
            return cursor + 1;
        }
        cleaned.append(current);
        return cursor + 1;
    }

    /**
     * 跟踪 JS/TS 模板插值 ${...} 内部嵌套的花括号；栈顶归零遇到 } 时恢复反引号模板串状态
     */
    private static boolean handleTemplateBrace(char current, MaskState state, StringBuilder cleaned) {
        // 插值表达式里自己开了新花括号（如对象字面量），把当前层深度加一
        if (current == '{') {
            state.templateExprDepths.push(state.templateExprDepths.pop() + 1);
            return false;
        }
        if (current != '}') return false;

        // 深度归零说明这个 } 闭合的是 ${...} 本身，要切回反引号字符串态并把 } 涂白
        int nested = state.templateExprDepths.pop();
        if (nested == 0) {
            state.activeQuote = '`';
            cleaned.append(' ');
            return true;
        }
        state.templateExprDepths.push(nested - 1);
        return false;
    }

    /**
     * 粗判 Rust 的单引号是字符字面量（'x' / '\n'）还是生命周期标注（'a / 'static）
     */
    private static boolean isRustCharLiteral(String line, int quoteIdx) {
        int len = line.length();
        if (quoteIdx + 2 < len && line.charAt(quoteIdx + 1) != '\\' && line.charAt(quoteIdx + 2) == '\'') {
            return true;
        }
        return quoteIdx + 1 < len && line.charAt(quoteIdx + 1) == '\\';
    }
}
