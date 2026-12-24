package com.pilot.core.tool.code;

import com.pilot.core.nativebridge.PilotNativeAst;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Repo Map 单文件解析与标识符扫描器：优先走原生 AST 桥接，否则以单趟字符状态机抽取去重代码标识符并跳过注释/字符串字面量
 */
final class RepoMapIdentifierScanner {

    private static final int MAX_IDENTIFIERS_PER_FILE = 1_500; // 单文件最多保留的去重标识符数
    static final Set<String> STOP_IDENTIFIERS = Set.of(
            "abstract", "and", "any", "args", "array", "assert", "async", "await", "bool", "boolean", "break",
            "builder", "byte", "case", "catch", "char", "class", "config", "const", "continue", "count", "data", "def",
            "default", "defer", "delete", "dict", "double", "elif", "else", "end", "enum", "equals", "err", "error",
            "export", "extends", "extern", "false", "file", "final", "finally", "float", "for", "from", "func",
            "function", "get", "global", "goto", "hashcode", "impl", "implements", "import", "index", "info", "init",
            "int", "integer", "interface", "internal", "item", "items", "key", "keys", "length", "let", "line", "lines",
            "list", "long", "main", "map", "match", "mod", "module", "mut", "name", "namespace", "new", "nil", "none",
            "not", "null", "number", "object", "open", "operator", "optional", "out", "override", "package", "pass",
            "path", "private", "protected", "pub", "public", "raise", "readonly", "record", "ref", "result", "return",
            "run", "sealed", "self", "set", "short", "size", "start", "state", "static", "status", "str", "stream",
            "string", "struct", "super", "switch", "synchronized", "test", "text", "this", "throw", "throws",
            "tostring", "trait", "true", "try", "type", "typedef", "typeof", "undefined", "union", "unsafe", "use",
            "using", "val", "value", "values", "var", "virtual", "void", "volatile", "where", "while", "with", "yield");

    private RepoMapIdentifierScanner() {
    }

    /**
     * 解析单个源码文件的结构符号、代码标识符、HTTP 路由与架构角色
     */
    static RepoMapCache.ParsedContent parseFile(String ext, byte[] bytes) {
        String content = new String(bytes, StandardCharsets.UTF_8);
        String[] lines = content.split("\\R", -1);
        boolean vue = "vue".equals(ext);
        String parseExt = vue ? "ts" : ext;
        String[] parseLines = vue ? FileOutline.extractVueScriptLines(lines) : lines;
        String parseContent = vue ? String.join("\n", parseLines) : content;

        // 1. 优先复用原生 AST 一次性提取符号与标识符，不可用时回退纯 Java 解析器
        List<FileOutline.Symbol> symbols;
        Set<String> identifiers;
        Optional<PilotNativeAst.ExtractResult> nativeAst =
                parseExt != null && !parseExt.isBlank() && !parseContent.isBlank()
                        ? PilotNativeAst.extract(parseExt, parseContent, true)
                        : Optional.empty();
        if (nativeAst.isPresent()) {
            symbols = FileOutline.mapNativeSymbols(nativeAst.get().symbols());
            identifiers = filterNativeIdentifiers(nativeAst.get().identifiers());
        } else {
            symbols = vue && parseContent.isBlank() ? List.of() : FileOutline.extractFallback(parseExt, parseLines);
            identifiers = extractIdentifiers(parseContent, parseExt);
        }

        // 2. 抽取 HTTP 路由与架构角色
        String routeExt = switch (parseExt == null ? "" : parseExt) {
            case "mts", "cts" -> "ts";
            case "pyi" -> "py";
            default -> parseExt;
        };
        RouteExtractor.FileArchitecture arch = RouteExtractor.analyze(routeExt, parseLines, symbols);
        return new RepoMapCache.ParsedContent(lines.length, symbols, identifiers, arch.getRoutes(), arch.getRoles());
    }

    /**
     * 基于缓存标识符集合判断是否可零读盘跳过引用扫描；短符号、停用词或达标识符上限时不跳过以保证完整召回
     */
    static boolean canSkipReferenceScan(RepoMapCache.ParsedFile parsed, String symbol) {
        if (parsed == null || symbol == null || symbol.length() < 3
                || STOP_IDENTIFIERS.contains(symbol.toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (parsed.getIdentifiers().size() >= MAX_IDENTIFIERS_PER_FILE) {
            return false;
        }
        return !parsed.getIdentifiers().contains(symbol);
    }

    /**
     * 单趟字符状态机抽取去重标识符集合，跳过注释与字符串字面量，防止含斜杠或通配符的字符串吞掉后续代码
     */
    static Set<String> extractIdentifiers(String content, String ext) {
        Set<String> ids = new HashSet<>();
        boolean hashComment = "py".equals(ext) || "pyi".equals(ext) || "rb".equals(ext);
        boolean rust = "rs".equals(ext);
        boolean go = "go".equals(ext);
        boolean backtickLiteral = go || "js".equals(ext) || "jsx".equals(ext) || "ts".equals(ext) || "tsx".equals(ext)
                || "mts".equals(ext) || "cts".equals(ext) || "mjs".equals(ext) || "cjs".equals(ext);
        int len = content.length();
        int i = 0;
        while (i < len && ids.size() < MAX_IDENTIFIERS_PER_FILE) {
            i = advanceScanner(content, i, hashComment, rust, go, backtickLiteral, ids);
        }
        return ids;
    }

    /** 单步推进词法扫描：优先跳过注释与各类字符串字面量，遇到标识符首字符再提取完整词 */
    private static int advanceScanner(String content, int i, boolean hashComment, boolean rust, boolean go,
                                      boolean backtickLiteral, Set<String> ids) {
        char c = content.charAt(i);
        if (hashComment && c == '#') return skipToEndOfLine(content, i + 1);
        if (!hashComment && c == '/') {
            int afterComment = skipSlashComment(content, i);
            if (afterComment >= 0) return afterComment;
        }
        if (c == '"') return skipDoubleQuote(content, i);
        if (c == '\'') return skipSingleQuote(content, i, hashComment, rust);
        if (backtickLiteral && c == '`') return skipBacktickLiteral(content, i + 1, !go);
        if (isIdentStart(c)) return readIdentifierToken(content, i, ids);
        return i + 1;
    }

    private static int skipSlashComment(String content, int i) {
        int len = content.length();
        if (i + 1 >= len) return -1;
        char next = content.charAt(i + 1);
        if (next == '/') return skipToEndOfLine(content, i + 2);
        if (next != '*') return -1;
        int end = content.indexOf("*/", i + 2);
        return end < 0 ? len : end + 2;
    }

    private static int skipDoubleQuote(String content, int i) {
        if (i + 2 < content.length() && content.charAt(i + 1) == '"' && content.charAt(i + 2) == '"') {
            return skipTripleQuoted(content, i + 3, "\"\"\"");
        }
        return skipQuotedLine(content, i + 1, '"');
    }

    private static int skipSingleQuote(String content, int i, boolean hashComment, boolean rust) {
        if (hashComment && i + 2 < content.length() && content.charAt(i + 1) == '\'' && content.charAt(i + 2) == '\'') {
            return skipTripleQuoted(content, i + 3, "'''");
        }
        if (!rust || isRustCharLiteral(content, i)) return skipQuotedLine(content, i + 1, '\'');
        return i + 1;
    }

    private static int readIdentifierToken(String content, int start, Set<String> ids) {
        int len = content.length();
        int i = start + 1;
        while (i < len && isIdentPart(content.charAt(i))) {
            i++;
        }
        int tokenLen = i - start;
        if (tokenLen < 3 || tokenLen > 64) return i;
        String token = content.substring(start, i);
        if (!STOP_IDENTIFIERS.contains(token.toLowerCase(Locale.ROOT))) ids.add(token);
        return i;
    }

    /** 过滤原生 AST 返回的标识符集合：剔除过短/过长词、通用停用词，并封顶 MAX_IDENTIFIERS_PER_FILE */
    private static Set<String> filterNativeIdentifiers(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }

        // 限制长度 3~64 且排除关键字与高频泛词，防止单个大文件撑爆引用热度索引
        Set<String> filtered = new HashSet<>(Math.min(raw.size(), MAX_IDENTIFIERS_PER_FILE));
        for (String token : raw) {
            if (filtered.size() >= MAX_IDENTIFIERS_PER_FILE) {
                break;
            }
            int len = token.length();
            if (len >= 3 && len <= 64 && !STOP_IDENTIFIERS.contains(token.toLowerCase(Locale.ROOT))) {
                filtered.add(token);
            }
        }
        return filtered;
    }

    /** 跳过单行引号字面量：处理反斜杠转义，遇到闭合引号或换行即停止（防止未闭合引号吞掉整份文件） */
    private static int skipQuotedLine(String content, int from, char quote) {
        // 遇到换行也强行结束，兜底处理不规范源码里的残缺引号
        int len = content.length();
        int i = from;
        while (i < len) {
            char c = content.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i += 2;
                continue;
            }
            if (c == quote || c == '\n' || c == '\r') {
                return i + 1;
            }
            i++;
        }
        return len;
    }

    /** 跳过多行三引号字面量（Python docstring / Java 文本块），处理内部反斜杠转义 */
    private static int skipTripleQuoted(String content, int from, String delimiter) {
        // 扫描到下一个未转义的同类三引号闭合符为止
        int len = content.length();
        int i = from;
        while (i < len) {
            char c = content.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i += 2;
                continue;
            }
            if (content.startsWith(delimiter, i)) {
                return i + 3;
            }
            i++;
        }
        return len;
    }

    /** 跳过反引号字面量：JS/TS 模板字符串允许反斜杠转义，Go raw string 不认反斜杠转义 */
    private static int skipBacktickLiteral(String content, int from, boolean allowEscape) {
        // Go 原始字符串里 \` 就是反斜杠加结束符，所以通过 allowEscape=false 区分
        int len = content.length();
        int i = from;
        while (i < len) {
            char c = content.charAt(i);
            if (allowEscape && c == '\\' && i + 1 < len) {
                i += 2;
                continue;
            }
            if (c == '`') {
                return i + 1;
            }
            i++;
        }
        return len;
    }

    /** 区分 Rust 字符字面量（'a' / '\n'）与生命周期标注（'a / 'static），避免把生命周期当未闭合字符串 */
    private static boolean isRustCharLiteral(String content, int quoteIdx) {
        int len = content.length();
        if (quoteIdx + 2 < len && content.charAt(quoteIdx + 1) != '\\' && content.charAt(quoteIdx + 2) == '\'') {
            return true;
        }
        return quoteIdx + 1 < len && content.charAt(quoteIdx + 1) == '\\';
    }

    private static int skipToEndOfLine(String content, int from) {
        int nl = content.indexOf('\n', from);
        return nl < 0 ? content.length() : nl + 1;
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }
}
