package com.pilot.core.tool.file;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;

/**
 * 线性单趟 JS/TS/JSX/TSX 词法与定界符平衡扫描器（无回溯正则），
 * 捕获未闭合字符串、模板字面量、块注释与括号失配。
 */
final class JsTsSyntaxScanner {
    private static final int MAX_ERRORS = 5;
    private static final Set<String> REGEX_PREFIX_KEYWORDS = Set.of("return", "case", "throw", "typeof", "void",
        "delete", "in", "instanceof", "of", "await", "yield", "new", "else", "do");

    private record OpenDelim(char symbol, int line, int col, boolean templateExpr) {
    }

    private final String displayPath;
    private final String text;
    private final boolean jsx;
    private final int length;
    private final Deque<OpenDelim> stack = new ArrayDeque<>();
    private final List<FastSyntaxDiagnostics.SyntaxError> errors = new ArrayList<>();
    private int pos;
    private int line = 1;
    private int col = 1;
    private boolean regexAllowed = true;

    private JsTsSyntaxScanner(String displayPath, String text, boolean jsx) {
        this.displayPath = displayPath;
        this.text = text;
        this.jsx = jsx;
        this.length = text.length();
    }

    static List<FastSyntaxDiagnostics.SyntaxError> scan(String displayPath, String text, boolean jsx) {
        return new JsTsSyntaxScanner(displayPath, text, jsx).run();
    }

    private List<FastSyntaxDiagnostics.SyntaxError> run() {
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
        if (errors.isEmpty() && !stack.isEmpty()) {
            OpenDelim unclosed = stack.peek();
            addError(unclosed.line(), unclosed.col(), "SyntaxError: unclosed '" + unclosed.symbol() + "'");
        }
        return errors;
    }

    private boolean handleDelimiter(char c) {
        if (c == '(' || c == '[' || c == '{') {
            stack.push(new OpenDelim(c, line, col, false));
            regexAllowed = true;
            advance();
            return true;
        }
        if (c == ')' || c == ']' || c == '}') {
            int closeLine = line;
            int closeCol = col;
            advance();
            if (c == '}' && !stack.isEmpty() && stack.peek().templateExpr()) {
                OpenDelim expr = stack.pop();
                scanTemplateChunk(expr.line(), expr.col());
                return true;
            }
            if (stack.isEmpty() || !matches(stack.peek().symbol(), c)) {
                addError(closeLine, closeCol, "SyntaxError: unexpected closing '" + c + "'");
            } else {
                stack.pop();
            }
            regexAllowed = false;
            return true;
        }
        return false;
    }

    private void scanQuotedString(char quote) {
        int startLine = line;
        int startCol = col;
        advance();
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
                if (!jsx) {
                    addError(startLine, startCol, "SyntaxError: unterminated string literal");
                }
                regexAllowed = false;
                return;
            }
            advance();
        }
        if (!jsx) {
            addError(startLine, startCol, "SyntaxError: unterminated string literal");
        }
    }

    private void scanTemplateChunk(int startLine, int startCol) {
        if (pos < length && text.charAt(pos) == '`') {
            advance();
        }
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

    private void skipBlockComment() {
        int startLine = line;
        int startCol = col;
        advance();
        advance();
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

    private void skipRegexLiteral() {
        advance();
        boolean inClass = false;
        while (pos < length) {
            char c = text.charAt(pos);
            if (c == '\\') {
                advance();
                if (pos < length && text.charAt(pos) != '\n') {
                    advance();
                }
                continue;
            }
            if (c == '[') {
                inClass = true;
            } else if (c == ']') {
                inClass = false;
            } else if (c == '/' && !inClass) {
                advance();
                while (pos < length && Character.isLetter(text.charAt(pos))) {
                    advance();
                }
                regexAllowed = false;
                return;
            } else if (c == '\n' || c == '\r') {
                regexAllowed = false;
                return;
            }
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
