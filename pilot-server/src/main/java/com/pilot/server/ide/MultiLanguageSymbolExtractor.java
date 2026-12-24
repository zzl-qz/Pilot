package com.pilot.server.ide;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.index.JavaSymbolExtractor;
import com.pilot.core.index.PythonSymbolExtractor;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.index.SymbolKind;
import com.pilot.core.index.TypeScriptSymbolExtractor;
import com.pilot.core.nativebridge.PilotNativeAst;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;

/**
 * 多语言符号提取器：优先走原生 AST 桥接，否则复用 {@code pilot-core} 的 Java/TS/Python 提取器并补齐类成员，
 * 其余语言（Go/Rust/CSS/JSON/Markdown/YAML/TOML/Kotlin/C 系）委托给 {@link SymbolExtractorFallbackLanguages}。
 */
class MultiLanguageSymbolExtractor {

    private static final int MAX_SIGNATURE_CHARS = 140; // 符号签名最大保留字符数
    private static final Set<String> TS_JS_EXTS = Set.of("ts", "tsx", "mts", "cts", "js", "jsx", "mjs", "cjs"); // TypeScript/JavaScript 扩展名
    private static final Set<String> SUPPORTED_EXTS = Set.of("java", "ts", "tsx", "mts", "cts", "js", "jsx", "mjs",
        "cjs", "py", "go", "rs", "css", "scss", "less", "json", "jsonc", "kt", "kts", "c", "h", "cc", "cpp", "cxx",
        "hpp", "hh", "cs", "md", "markdown", "mdx", "yml", "yaml", "toml"); // 支持符号提取的全部扩展名
    private static final Set<String> CONTROL_KEYWORDS = Set.of("if", "else", "for", "while", "switch", "case", "catch",
        "try", "finally", "return", "throw", "new", "super", "this", "await", "delete", "typeof", "void"); // 排除控制流关键字误匹配
    private static final Set<String> JAVA_STATEMENT_KEYWORDS = Set.of("if", "else", "for", "while", "switch", "case",
        "catch", "try", "finally", "return", "throw", "new", "super", "this", "assert", "yield"); // 排除 Java 语句行误判为抽象方法

    private static final Pattern JAVA_CONST =
        Pattern.compile("^\\s*(?:(?:public|protected|private)\\s+)?static\\s+final\\s+[A-Za-z0-9_.<>\\[\\],? ]+\\s+"
            + "([A-Z][A-Z0-9_]{1,})\\s*="); // Java 常量字段声明
    private static final Pattern JAVA_ABSTRACT_METHOD =
        Pattern.compile("^\\s*(?:(?:public|protected|private|abstract|default|static)\\s++)*+(?:<[^>]+>\\s++)?"
            + "[A-Za-z_][A-Za-z0-9_.$]*+(?:<[^>;{}]*+>)?+(?:\\[\\])*+\\s++([a-zA-Z_][A-Za-z0-9_]*)\\s*+\\([^;{}()]*+\\)\\s*+"
            + "(?:throws\\s++[\\w$.,\\s]++)?;\\s*$"); // Java 接口与抽象方法声明
    private static final Pattern TS_CLASS_METHOD = Pattern
        .compile("^\\s{2,}(?:(?:public|protected|private|static|readonly|abstract|override|async|get|set)\\s++)*+"
            + "([A-Za-z_$#][A-Za-z0-9_$]*)\\s*(?:<[^>]+>)?\\s*\\([^;]*\\)\\s*(?::\\s*[^{;=]+)?\\{"); // TS/JS 类成员方法
    private static final Pattern TS_EXPORT_CONST =
        Pattern.compile("^\\s*export\\s+(?:const|let|var)\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\b"); // TS/JS 导出常量

    private final JavaSymbolExtractor javaExtractor = new JavaSymbolExtractor(); // Java 核心符号提取器
    private final TypeScriptSymbolExtractor tsExtractor = new TypeScriptSymbolExtractor(); // TS/JS 核心符号提取器
    private final PythonSymbolExtractor pythonExtractor = new PythonSymbolExtractor(); // Python 核心符号提取器

    record ExtractedSymbol(String name, String kind, String path, int startLine, int endLine, String signature,
        String containerName) {
    }

    /** 判断指定文件扩展名是否在符号提取支持列表中 */
    boolean supports(Path file) {
        return SUPPORTED_EXTS.contains(FileNames.extension(file));
    }

    /** 将文件扩展名映射为前端与诊断共用的标准语言标识 */
    static String languageForExtension(String ext) {
        String lower = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        // 文件后缀不同也可能用同一套解析规则，比如 tsx 和 ts。
        return switch (lower) {
            case "java" -> "java";
            case "ts", "tsx", "mts", "cts" -> "typescript";
            case "js", "jsx", "mjs", "cjs" -> "javascript";
            case "py" -> "python";
            case "go" -> "go";
            case "rs" -> "rust";
            case "css", "scss", "less" -> "css";
            case "json", "jsonc" -> "json";
            case "kt", "kts" -> "kotlin";
            case "c", "h", "cc", "cpp", "cxx", "hpp", "hh" -> "cpp";
            case "cs" -> "csharp";
            case "md", "markdown", "mdx" -> "markdown";
            case "yml", "yaml" -> "yaml";
            case "toml" -> "toml";
            default -> "text";
        };
    }

    /** 提取单个源文件的有序符号列表，优先尝试原生 AST，未命中时回退到 Java 解析链 */
    List<ExtractedSymbol> extract(String relativePath, List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return List.of();
        }
        String normalizedPath = relativePath.replace('\\', '/');
        String ext = FileNames.extension(normalizedPath);

        // 1. 优先尝试原生 AST 加速解析
        var nativeAst = PilotNativeAst.extract(ext, String.join("\n", lines), false);
        if (nativeAst.isPresent()) {
            List<ExtractedSymbol> mapped = new ArrayList<>(nativeAst.get().symbols().size());
            for (PilotNativeAst.SymbolInfo info : nativeAst.get().symbols()) {
                String sig = info.signature().isBlank() ? info.name() : clip(info.signature());
                mapped.add(new ExtractedSymbol(info.name(), mapNativeKind(info.kind()), normalizedPath,
                    info.startLine(), info.endLine(), sig, info.containerName()));
            }
            return List.copyOf(mapped);
        }

        // 2. 核心语言走 pilot-core 提取器并补齐类成员，其余语言委托兜底提取器
        if ("java".equals(ext)) {
            return extractJava(normalizedPath, lines);
        }
        if (TS_JS_EXTS.contains(ext)) {
            return extractTypeScriptAndJs(normalizedPath, lines);
        }
        if ("py".equals(ext)) {
            return fromCoreEntries(pythonExtractor.extractSymbols(normalizedPath, lines));
        }
        return SymbolExtractorFallbackLanguages.extract(ext, normalizedPath, lines);
    }

    static String clip(String text) {
        return Texts.oneLine(text, MAX_SIGNATURE_CHARS);
    }

    /** 在已有的类型和方法清单上补 Java 常量和没有方法体的声明。 */
    private List<ExtractedSymbol> extractJava(String path, List<String> lines) {
        List<ExtractedSymbol> symbols = new ArrayList<>(fromCoreEntries(javaExtractor.extractSymbols(path, lines)));
        Set<Integer> existingLines = new HashSet<>();
        List<ExtractedSymbol> types = new ArrayList<>();
        for (ExtractedSymbol sym : symbols) {
            existingLines.add(sym.startLine());
            if ("class".equals(sym.kind()) || "interface".equals(sym.kind()) || "record".equals(sym.kind())
                || "enum".equals(sym.kind())) {
                types.add(sym);
            }
        }
        // 先遮掉注释和字符串，核心解析器已经认出的行就不再添加。
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        for (int i = 0; i < lines.size(); i++) {
            int lineNo = i + 1;
            if (existingLines.contains(lineNo)) {
                continue;
            }
            String maskedLine = masked.get(i);
            String container = enclosingContainer(types, lineNo);
            if (container.isEmpty()) {
                continue;
            }
            Matcher constant = JAVA_CONST.matcher(maskedLine);
            if (constant.find()) {
                symbols.add(new ExtractedSymbol(constant.group(1), "constant", path, lineNo, lineNo, clip(lines.get(i)),
                    container));
                continue;
            }
            // 声明和普通调用都可能以括号加分号结尾，赋值、构造对象等语句得排除。
            Matcher abstractMethod = JAVA_ABSTRACT_METHOD.matcher(maskedLine);
            if (abstractMethod.find() && !CONTROL_KEYWORDS.contains(abstractMethod.group(1))
                && !maskedLine.contains("=") && !maskedLine.contains("->") && !isJavaStatementLine(maskedLine)) {
                symbols.add(new ExtractedSymbol(abstractMethod.group(1), "method", path, lineNo, lineNo,
                    clip(lines.get(i)), container));
            }
        }
        symbols.sort((a, b) -> Integer.compare(a.startLine(), b.startLine()));
        return List.copyOf(symbols);
    }

    /** 在脚本大纲里补上导出的常量和类型中的成员方法。 */
    private List<ExtractedSymbol> extractTypeScriptAndJs(String path, List<String> lines) {
        List<ExtractedSymbol> symbols = new ArrayList<>(fromCoreEntries(tsExtractor.extractSymbols(path, lines)));
        Set<Integer> existingLines = new HashSet<>();
        List<ExtractedSymbol> types = new ArrayList<>();
        for (ExtractedSymbol sym : symbols) {
            existingLines.add(sym.startLine());
            if ("class".equals(sym.kind()) || "interface".equals(sym.kind())) {
                types.add(sym);
            }
        }
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        for (int i = 0; i < lines.size(); i++) {
            int lineNo = i + 1;
            if (existingLines.contains(lineNo)) {
                continue;
            }
            String raw = lines.get(i);
            String maskedLine = masked.get(i);
            // 常量可以在文件顶层声明，不必先找到所属的类。
            Matcher exportConst = TS_EXPORT_CONST.matcher(maskedLine);
            if (exportConst.find()) {
                int endLine = SourceLexHelper.findBraceEndLine(masked, i);
                symbols
                    .add(new ExtractedSymbol(exportConst.group(1), "constant", path, lineNo, endLine, clip(raw), ""));
                continue;
            }
            Matcher method = TS_CLASS_METHOD.matcher(maskedLine);
            if (!method.find() || CONTROL_KEYWORDS.contains(method.group(1))) continue;
            // 形似方法的调用到处都有，只有落在类型内部才收为成员。
            String container = enclosingContainer(types, lineNo);
            if (container.isEmpty()) continue;
            int endLine = SourceLexHelper.findBraceEndLine(masked, i);
            symbols.add(new ExtractedSymbol(method.group(1), "method", path, lineNo, endLine, clip(raw), container));
        }
        symbols.sort((a, b) -> Integer.compare(a.startLine(), b.startLine()));
        return List.copyOf(symbols);
    }

    /** 排除创建对象和以语句关键字开头的行，少把调用认成新方法。 */
    private static boolean isJavaStatementLine(String maskedLine) {
        String trimmed = maskedLine.stripLeading();
        if (trimmed.contains(" new ") || trimmed.startsWith("new ")) {
            return true;
        }
        int space = trimmed.indexOf(' ');
        String firstWord = space > 0 ? trimmed.substring(0, space) : trimmed;
        return JAVA_STATEMENT_KEYWORDS.contains(firstWord);
    }

    /** 把原生解析器给出的类型名换成编辑器大纲里用的名字。 */
    private static String mapNativeKind(String raw) {
        if (raw == null) {
            return "function";
        }
        return switch (raw.toUpperCase(Locale.ROOT)) {
            case "CLASS" -> "class";
            case "STRUCT" -> "struct";
            case "INTERFACE" -> "interface";
            case "TRAIT" -> "trait";
            case "MOD" -> "mod";
            case "RECORD" -> "record";
            case "ENUM" -> "enum";
            case "METHOD" -> "method";
            case "CONSTRUCTOR" -> "constructor";
            case "TYPE_ALIAS" -> "type";
            case "CONSTANT" -> "constant";
            case "KEYFRAMES" -> "keyframes";
            case "SELECTOR" -> "selector";
            case "KEY" -> "key";
            case "TEST" -> "test";
            // 未识别的种类仍保留名称和位置，先按普通函数展示。
            default -> "function";
        };
    }

    /** 保留索引提供的文件和起止行，只把签名缩短到适合列表预览的长度。 */
    private static List<ExtractedSymbol> fromCoreEntries(List<SymbolEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        List<ExtractedSymbol> result = new ArrayList<>(entries.size());
        for (SymbolEntry entry : entries) {
            result.add(new ExtractedSymbol(entry.name(), mapCoreKind(entry.kind()), entry.relativePath(),
                entry.startLine(), entry.endLine(), clip(entry.signature()), entry.containerName()));
        }
        return List.copyOf(result);
    }

    private static String mapCoreKind(SymbolKind kind) {
        return switch (kind) {
            case CLASS -> "class";
            case INTERFACE -> "interface";
            case RECORD -> "record";
            case ENUM -> "enum";
            case FUNCTION -> "function";
            case METHOD -> "method";
            case CONSTRUCTOR -> "constructor";
            case TYPE_ALIAS -> "type";
            case CONSTANT -> "constant";
            case TEST -> "test";
        };
    }

    /** 内部类和外部类都覆盖这一行时，跨度最小的才是最近的所属类型。 */
    private static String enclosingContainer(List<ExtractedSymbol> types, int lineNo) {
        String best = "";
        int bestSpan = Integer.MAX_VALUE;
        for (ExtractedSymbol type : types) {
            if (lineNo <= type.startLine() || lineNo > type.endLine()) continue;
            int span = type.endLine() - type.startLine();
            if (span >= bestSpan) continue;
            best = type.name();
            bestSpan = span;
        }
        return best;
    }
}
