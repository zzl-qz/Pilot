package com.pilot.core.tool.file;

import lombok.Getter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;

/**
 * 线性单趟 JS/TS/JSX/TSX 词法与定界符平衡扫描器（无回溯正则），
 * 捕获未闭合字符串、模板字面量、块注释与括号失配
 */
class JsTsSyntaxScanner {

    private static final int MAX_ERRORS = 5; // 单次最多收集错误数
    private static final Set<String> REGEX_PREFIX_KEYWORDS = Set.of(
            "return", "case", "throw", "typeof", "void", "delete", "in",
            "instanceof", "of", "await", "yield", "new", "else", "do");

    @Getter
    private static class OpenDelim {

        private final char symbol; // 左定界符字符
        private final int line; // 出现行号
        private final int col; // 出现列号
        private final boolean templateExpr; // 是否为模板字符串 ${...} 插值左花括号

        private OpenDelim(char symbol, int line, int col, boolean templateExpr) {
            this.symbol = symbol;
            this.line = line;
            this.col = col;
            this.templateExpr = templateExpr;
        }
    }

    private final String displayPath; // 展示路径
    private final String text; // 待扫描源码
    private final boolean jsx; // 是否允许 JSX 语法宽松处理
    private final int length; // 源码总长度
    private final Deque<OpenDelim> stack = new ArrayDeque<>(); // 未闭合左定界符栈
    private final List<FastSyntaxDiagnostics.SyntaxError> errors = new ArrayList<>(); // 已收集错误列表
    private int pos; // 当前字符偏移
    private int line = 1; // 当前行号（1-based）
    private int col = 1; // 当前列号（1-based）
    private boolean regexAllowed = true; // 当前词法位置是否允许正斜杠开启正则字面量

    private JsTsSyntaxScanner(String displayPath, String text, boolean jsx) {
        this.displayPath = displayPath;
        this.text = text;
        this.jsx = jsx;
        this.length = text.length();
    }

    static List<FastSyntaxDiagnostics.SyntaxError> scan(String displayPath, String text, boolean jsx) {
        return new JsTsSyntaxScanner(displayPath, text, jsx).run();
    }

    /** 线性扫描整段 JS/TS 源码，检查注释、字符串、模板字面量和括号配对。 */
    private List<FastSyntaxDiagnostics.SyntaxError> run() {
        // 按词法类别逐字符推进，收满 MAX_ERRORS 条就提前停，避免一个漏括号带出满屏假错
        while (pos < length && errors.size() < MAX_ERRORS) {
            char c = text.charAt(pos);
            if (Character.isWhitespace(c)) {
                advance();
                continue;
            }
            if (c == '/' && peek(1) == '/') {
                skipLineComment();
                continue;
            }
            if (c == '/' && peek(1) == '*') {
                skipBlockComment();
                continue;
            }
            // JSX 里经常出现闭合标签 </Foo>，所以 JSX 模式不把 '/' 当正则字面量起点
            if (c == '/' && regexAllowed && !jsx) {
                skipRegexLiteral();
                continue;
            }
            if (c == '\'' || c == '"') {
                scanQuotedString(c);
                continue;
            }
            if (c == '`') {
                scanTemplateChunk(line, col);
                continue;
            }
            if (handleDelimiter(c)) {
                continue;
            }
            if (Character.isJavaIdentifierStart(c)) {
                scanIdentifier();
                continue;
            }
            regexAllowed = isRegexPrefixChar(c);
            advance();
        }

        // 扫描结束还没报错但栈里仍有未闭合的左括号时，报最内层那一处
        if (errors.isEmpty() && !stack.isEmpty()) {
            OpenDelim unclosed = stack.peek();
            addError(unclosed.getLine(), unclosed.getCol(), "SyntaxError: unclosed '" + unclosed.getSymbol() + "'");
        }
        return errors;
    }

    /** 处理 ()、[]、{} 入栈与出栈；遇到模板插值 ${...} 对应的 '}' 时切回模板正文扫描。 */
    private boolean handleDelimiter(char c) {
        if (c == '(' || c == '[' || c == '{') {
            stack.push(new OpenDelim(c, line, col, false));
            regexAllowed = true;
            advance();
            return true;
        }
        if (c != ')' && c != ']' && c != '}') return false;

        // 消费闭合符后先看是不是模板字符串插值的收尾花括号，是的话继续扫后面的模板片段
        int closeLine = line;
        int closeCol = col;
        advance();
        if (c == '}' && !stack.isEmpty() && stack.peek().isTemplateExpr()) {
            OpenDelim expr = stack.pop();
            scanTemplateChunk(expr.getLine(), expr.getCol());
            return true;
        }

        // 普通闭合符必须和栈顶左括号成对，否则记失配错误
        if (stack.isEmpty() || !matches(stack.peek().getSymbol(), c)) {
            addError(closeLine, closeCol, "SyntaxError: unexpected closing '" + c + "'");
        } else {
            stack.pop();
        }
        regexAllowed = false;
        return true;
    }

    /** 扫描单引号或双引号字符串，遇到未转义换行或文件末尾未闭合时报错（JSX 文本中的撇号跳过）。 */
    private void scanQuotedString(char quote) {
        int startLine = line;
        int startCol = col;
        advance();

        // 逐字符跳过转义序列，碰到匹配引号正常结束，碰到裸换行直接判未闭合
        while (pos < length) {
            char c = text.charAt(pos);
            if (c == '\\') {
                skipEscapeSequence();
                continue;
            }
            if (c == quote) {
                advance();
                regexAllowed = false;
                return;
            }
            if (c == '\n' || c == '\r') {
                reportUnterminatedString(startLine, startCol);
                regexAllowed = false;
                return;
            }
            advance();
        }
        reportUnterminatedString(startLine, startCol);
    }

    private void reportUnterminatedString(int startLine, int startCol) {
        if (!jsx) addError(startLine, startCol, "SyntaxError: unterminated string literal");
    }

    /** 扫描反引号模板字符串正文；遇到 ${ 把标记帧压栈后交回主循环解析插值表达式。 */
    private void scanTemplateChunk(int startLine, int startCol) {
        // 首次进入跳过开头反引号；从插值 '}' 回到这里时当前位置已经是正文首字符
        if (pos < length && text.charAt(pos) == '`') {
            advance();
        }

        // 遇到结束反引号正常闭合，遇到 ${ 压入模板插值帧，直到文件结束都没闭合就报错
        while (pos < length) {
            char c = text.charAt(pos);
            if (c == '\\') {
                skipEscapeSequence();
                continue;
            }
            if (c == '`') {
                advance();
                regexAllowed = false;
                return;
            }
            if (c == '$' && peek(1) == '{') {
                stack.push(new OpenDelim('{', startLine, startCol, true));
                advance();
                advance();
                regexAllowed = true;
                return;
            }
            advance();
        }
        addError(startLine, startCol, "SyntaxError: unterminated template literal");
    }

    private void skipEscapeSequence() {
        advance();
        if (pos < length) {
            advance();
        }
    }

    private void skipLineComment() {
        while (pos < length && text.charAt(pos) != '\n') {
            advance();
        }
    }

    /** 跳过 /* ... *&#47; 块注释；扫到文件尾仍未闭合时在起点位置报错。 */
    private void skipBlockComment() {
        int startLine = line;
        int startCol = col;
        advance();
        advance();

        // 逐字符寻找成对的结束标记，找到即返回
        while (pos < length) {
            if (text.charAt(pos) == '*' && peek(1) == '/') {
                advance();
                advance();
                return;
            }
            advance();
        }
        addError(startLine, startCol, "SyntaxError: unclosed block comment");
    }

    /** 跳过正则字面量 /pattern/flags，跟踪字符类 [...] 防止把方括号里的 '/' 误认成正则结尾。 */
    private void skipRegexLiteral() {
        advance();
        boolean inClass = false;

        // 遇到反斜杠跳过转义，只有不在 [...] 字符类内的 '/' 才算闭合，遇换行视为非正则安全退回
        while (pos < length) {
            char c = text.charAt(pos);
            if (c == '\\') {
                skipRegexEscape();
                continue;
            }
            if (c == '[') {
                inClass = true;
            } else if (c == ']') {
                inClass = false;
            } else if (c == '/' && !inClass) {
                skipRegexFlags();
                regexAllowed = false;
                return;
            } else if (c == '\n' || c == '\r') {
                regexAllowed = false;
                return;
            }
            advance();
        }
    }

    private void skipRegexEscape() {
        advance();
        if (pos < length && text.charAt(pos) != '\n') advance();
    }

    private void skipRegexFlags() {
        advance();
        while (pos < length && Character.isLetter(text.charAt(pos))) {
            advance();
        }
    }

    private void scanIdentifier() {
        int start = pos;
        while (pos < length && Character.isJavaIdentifierPart(text.charAt(pos))) {
            advance();
        }
        regexAllowed = REGEX_PREFIX_KEYWORDS.contains(text.substring(start, pos));
    }

    private void addError(int errLine, int errCol, String message) {
        errors.add(new FastSyntaxDiagnostics.SyntaxError(displayPath, errLine, errCol, message));
    }

    private void advance() {
        char c = text.charAt(pos++);
        if (c == '\n') {
            line++;
            col = 1;
        } else {
            col++;
        }
    }

    private char peek(int offset) {
        return pos + offset < length ? text.charAt(pos + offset) : '\0';
    }

    private static boolean matches(char open, char close) {
        return (open == '(' && close == ')') || (open == '[' && close == ']') || (open == '{' && close == '}');
    }

    private static boolean isRegexPrefixChar(char c) {
        return c == ',' || c == ';' || c == ':' || c == '=' || c == '!' || c == '?' || c == '&' || c == '|' || c == '^'
                || c == '~' || c == '+' || c == '-' || c == '*' || c == '%' || c == '<' || c == '>';
    }
}
