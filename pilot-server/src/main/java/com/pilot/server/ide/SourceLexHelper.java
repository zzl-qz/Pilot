package com.pilot.server.ide;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.Texts;

/**
 * 源码词法与文本读取辅助：提供受大小上限保护的安全 UTF-8 读取、注释/字符串遮罩（保持字符列偏移对齐）、
 * 花括号/JSON 块范围定位及按行列号抽取标识符。
 */
final class SourceLexHelper {
    private static final Logger LOGGER = LoggerFactory.getLogger(SourceLexHelper.class);
    private static final Set<String> HASH_COMMENT_EXTS = Set.of("py", "rb", "sh", "bash", "zsh", "yml", "yaml", "toml");
    private static final Set<String> NON_SYMBOL_KEYWORDS = Set.of("public", "private", "protected", "static", "final",
        "abstract", "class", "interface", "record", "enum", "struct", "trait", "impl", "return", "import", "export",
        "from", "package", "const", "let", "var", "function", "async", "await", "def", "func", "fn", "type", "if",
        "else", "for", "while", "switch", "case", "try", "catch", "finally", "throw", "throws", "new", "void", "true",
        "false", "null", "this", "super", "extends", "implements", "pub", "use", "mod");

    private SourceLexHelper() {
    }

    record IdentifierSpan(String name, int startColumn) {
    }

    /** 受单文件大小上限保护地读取 UTF-8 文本；超限、二进制或 I/O 失败时返回 {@code null}。 */
    static String readUtf8Bounded(Path file, long maxBytes) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            long size = Files.size(file);
            if (size > maxBytes) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(file);
            if (Texts.isBinary(bytes)) {
                return null;
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.debug("读取工作区源码文件失败 {}: {}", file, e.getMessage());
            return null;
        }
    }

    /** 统一处理 CRLF / CR / LF 并保留空行，避免末尾空行丢失或行号漂移。 */
    static List<String> splitLines(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        return List.of(normalized.split("\n", -1));
    }

    /** 按文件扩展名遮罩注释与字符串，保留原始行号与列偏移。 */
    static List<String> maskForExtension(String ext, List<String> lines) {
        String lower = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        if (HASH_COMMENT_EXTS.contains(lower)) {
            return maskHashCommentsAndStrings(lines, "py".equals(lower));
        }
        return maskCStyle(lines);
    }

    /** 剥离 C 风格注释与字符串字面量，保持逐行 1:1 映射与字符偏移对齐。 */
    static List<String> maskCStyle(List<String> lines) {
        List<String> masked = new ArrayList<>(lines.size());
        boolean[] inBlockComment = new boolean[] {false};
        for (String line : lines) {
            masked.add(maskCStyleLine(line, inBlockComment));
        }
        return masked;
    }

    private static String maskCStyleLine(String line, boolean[] inBlockComment) {
        StringBuilder out = new StringBuilder(line.length());
        char activeQuote = 0;
        int i = 0;
        while (i < line.length()) {
            char ch = line.charAt(i);
            char next = i + 1 < line.length() ? line.charAt(i + 1) : 0;
            if (inBlockComment[0]) {
                if (ch == '*' && next == '/') {
                    inBlockComment[0] = false;
                    out.append("  ");
                    i += 2;
                } else {
                    out.append(' ');
                    i++;
                }
                continue;
            }
            if (activeQuote != 0) {
                out.append(' ');
                if (ch == '\\' && i + 1 < line.length()) {
                    out.append(' ');
                    i += 2;
                    continue;
                }
                if (ch == activeQuote) {
                    activeQuote = 0;
                }
                i++;
                continue;
            }
            if (ch == '/' && next == '/') {
                break;
            }
            if (ch == '/' && next == '*') {
                inBlockComment[0] = true;
                out.append("  ");
                i += 2;
                continue;
            }
            if (ch == '"' || ch == '\'' || ch == '`') {
                activeQuote = ch;
                out.append(' ');
                i++;
                continue;
            }
            out.append(ch);
            i++;
        }
        return out.toString();
    }

    private static List<String> maskHashCommentsAndStrings(List<String> lines, boolean python) {
        List<String> masked = new ArrayList<>(lines.size());
        String tripleQuote = null;
        for (String line : lines) {
            if (python && tripleQuote != null) {
                if (countTripleQuotes(line, tripleQuote) % 2 == 1) {
                    tripleQuote = null;
                }
                masked.add(" ".repeat(line.length()));
                continue;
            }
            String trimmed = line.stripLeading();
            if (python) {
                String opened = openingTripleQuote(trimmed);
                if (opened != null) {
                    if (countTripleQuotes(trimmed, opened) % 2 == 1) {
                        tripleQuote = opened;
                    }
                    masked.add(" ".repeat(line.length()));
                    continue;
                }
            }
            masked.add(maskSingleHashLine(line));
        }
        return masked;
    }

    private static String maskSingleHashLine(String line) {
        StringBuilder out = new StringBuilder(line.length());
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quote != 0) {
                out.append(' ');
                if (ch == '\\' && i + 1 < line.length()) {
                    out.append(' ');
                    i++;
                } else if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '#') {
                break;
            }
            if (ch == '"' || ch == '\'') {
                quote = ch;
                out.append(' ');
                continue;
            }
            out.append(ch);
        }
        return out.toString();
    }

    private static String openingTripleQuote(String trimmed) {
        String candidate = trimmed;
        if (candidate.length() >= 4 && "rRuUfFbB".indexOf(candidate.charAt(0)) >= 0) {
            candidate = candidate.substring(1);
        }
        if (candidate.startsWith("\"\"\"")) {
            return "\"\"\"";
        }
        if (candidate.startsWith("'''")) {
            return "'''";
        }
        return null;
    }

    private static int countTripleQuotes(String text, String quote) {
        int count = 0;
        int pos = 0;
        while ((pos = text.indexOf(quote, pos)) >= 0) {
            count++;
            pos += 3;
        }
        return count;
    }

    static int findBraceEndLine(List<String> maskedLines, int startIndex) {
        int depth = 0;
        boolean opened = false;
        for (int i = startIndex; i < maskedLines.size(); i++) {
            String line = maskedLines.get(i);
            for (int c = 0; c < line.length(); c++) {
                char ch = line.charAt(c);
                if (ch == '{') {
                    depth++;
                    opened = true;
                } else if (ch == '}') {
                    depth--;
                }
            }
            if ((opened && depth <= 0) || (!opened && line.indexOf(';') >= 0)) {
                return i + 1;
            }
        }
        return Math.min(maskedLines.size(), startIndex + 1);
    }

    static int findJsonBlockEndLine(List<String> lines, int startIndex) {
        int depth = 0;
        boolean opened = false;
        for (int i = startIndex; i < lines.size(); i++) {
            String stripped = stripJsonStrings(lines.get(i));
            for (int c = 0; c < stripped.length(); c++) {
                char ch = stripped.charAt(c);
                if (ch == '{' || ch == '[') {
                    depth++;
                    opened = true;
                } else if (ch == '}' || ch == ']') {
                    depth--;
                }
            }
            if (opened && depth <= 0) {
                return i + 1;
            }
        }
        return Math.min(lines.size(), startIndex + 1);
    }

    static int updateJsonBraceDepth(String line, int currentDepth) {
        int depth = currentDepth;
        String stripped = stripJsonStrings(line);
        for (int c = 0; c < stripped.length(); c++) {
            char ch = stripped.charAt(c);
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
            }
        }
        return Math.max(0, depth);
    }

    static String stripJsonStrings(String line) {
        StringBuilder out = new StringBuilder(line.length());
        boolean inString = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (inString) {
                if (ch == '\\') {
                    i++;
                } else if (ch == '"') {
                    inString = false;
                }
                continue;
            }
            if (ch == '"') {
                inString = true;
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    /**
     * 从指定代码行与可选 1-based 列号中提取光标所处标识符及其起始 1-based 列号。
     * 列号未提供或指向空白/标点时，回退提取该行首个有意义的业务标识符。
     */
    static IdentifierSpan extractIdentifierAt(String line, Integer oneBasedColumn) {
        if (line == null || line.isEmpty()) {
            return null;
        }
        if (oneBasedColumn != null && oneBasedColumn >= 1) {
            int idx = Math.min(oneBasedColumn - 1, line.length() - 1);
            if (!isIdentChar(line.charAt(idx)) && idx > 0 && isIdentChar(line.charAt(idx - 1))) {
                idx--;
            }
            if (isIdentChar(line.charAt(idx))) {
                return expandIdentifier(line, idx);
            }
        }
        return findFirstMeaningfulIdentifier(line);
    }

    private static IdentifierSpan expandIdentifier(String line, int pivot) {
        int start = pivot;
        while (start > 0 && isIdentChar(line.charAt(start - 1))) {
            start--;
        }
        int end = pivot + 1;
        while (end < line.length() && isIdentChar(line.charAt(end))) {
            end++;
        }
        String token = line.substring(start, end);
        return isValidIdentifier(token) ? new IdentifierSpan(token, start + 1) : null;
    }

    private static IdentifierSpan findFirstMeaningfulIdentifier(String line) {
        IdentifierSpan fallback = null;
        int i = 0;
        while (i < line.length()) {
            if (!isIdentStart(line.charAt(i))) {
                i++;
                continue;
            }
            int start = i;
            i++;
            while (i < line.length() && isIdentChar(line.charAt(i))) {
                i++;
            }
            String token = line.substring(start, i);
            if (token.length() < 2) {
                continue;
            }
            if (fallback == null) {
                fallback = new IdentifierSpan(token, start + 1);
            }
            if (!NON_SYMBOL_KEYWORDS.contains(token)) {
                return new IdentifierSpan(token, start + 1);
            }
        }
        return fallback;
    }

    static boolean isIdentStart(char ch) {
        return Character.isLetter(ch) || ch == '_' || ch == '$';
    }

    static boolean isIdentChar(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_' || ch == '$';
    }

    static boolean isValidIdentifier(String token) {
        if (token == null || token.isEmpty() || !isIdentStart(token.charAt(0))) {
            return false;
        }
        for (int i = 1; i < token.length(); i++) {
            if (!isIdentChar(token.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
