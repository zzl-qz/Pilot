package com.pilot.server.ide;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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
 * 多语言符号提取器：复用 {@code pilot-core} 的 Java / TypeScript / Python 提取器，
 * 并补齐 Go、Rust、JS/TS 类成员、CSS/SCSS、JSON/JSONC 及 Markdown/YAML/Kotlin/C 系兜底提取。
 */
final class MultiLanguageSymbolExtractor {
    private static final int MAX_SIGNATURE_CHARS = 140;
    private static final Set<String> TS_JS_EXTS = Set.of("ts", "tsx", "mts", "cts", "js", "jsx", "mjs", "cjs");
    private static final Set<String> CSS_EXTS = Set.of("css", "scss", "less");
    private static final Set<String> JSON_EXTS = Set.of("json", "jsonc");
    private static final Set<String> C_FAMILY_EXTS = Set.of("c", "h", "cc", "cpp", "cxx", "hpp", "hh", "cs");
    private static final Set<String> SUPPORTED_EXTS = Set.of("java", "ts", "tsx", "mts", "cts", "js", "jsx", "mjs",
        "cjs", "py", "go", "rs", "css", "scss", "less", "json", "jsonc", "kt", "kts", "c", "h", "cc", "cpp", "cxx",
        "hpp", "hh", "cs", "md", "markdown", "mdx", "yml", "yaml", "toml");
    private static final Set<String> CONTROL_KEYWORDS = Set.of("if", "else", "for", "while", "switch", "case", "catch",
        "try", "finally", "return", "throw", "new", "super", "this", "await", "delete", "typeof", "void");

    private static final Pattern JAVA_CONST =
        Pattern.compile("^\\s*(?:(?:public|protected|private)\\s+)?static\\s+final\\s+[A-Za-z0-9_.<>\\[\\],? ]+\\s+"
            + "([A-Z][A-Z0-9_]{1,})\\s*=");
    private static final Pattern JAVA_ABSTRACT_METHOD =
        Pattern.compile("^\\s*(?:(?:public|protected|private|abstract|default|static)\\s++)*+(?:<[^>]+>\\s++)?"
            + "[A-Za-z_][A-Za-z0-9_.$]*+(?:<[^>;{}]*+>)?+(?:\\[\\])*+\\s++([a-zA-Z_][A-Za-z0-9_]*)\\s*+\\([^;{}()]*+\\)\\s*+"
            + "(?:throws\\s++[\\w$.,\\s]++)?;\\s*$");
    private static final Pattern TS_CLASS_METHOD = Pattern
        .compile("^\\s{2,}(?:(?:public|protected|private|static|readonly|abstract|override|async|get|set)\\s++)*+"
            + "([A-Za-z_$#][A-Za-z0-9_$]*)\\s*(?:<[^>]+>)?\\s*\\([^;]*\\)\\s*(?::\\s*[^{;=]+)?\\{");
    private static final Pattern TS_EXPORT_CONST =
        Pattern.compile("^\\s*export\\s+(?:const|let|var)\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\b");
    private static final Pattern GO_TYPE =
        Pattern.compile("^\\s*type\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+(struct|interface|\\S+)");
    private static final Pattern GO_FUNC =
        Pattern.compile("^\\s*func\\s+(?:\\(([^)]+)\\)\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[[^]]+])?\\s*\\(");
    private static final Pattern GO_CONST_VAR = Pattern.compile("^(?:const|var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern RUST_TYPE = Pattern.compile(
        "^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(?:unsafe\\s+)?(struct|enum|trait|mod|type)\\s+([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern RUST_IMPL = Pattern
        .compile("^\\s*(?:unsafe\\s+)?impl(?:<[^>]+>)?\\s+(?:[A-Za-z0-9_:<>]+\\s+for\\s+)?([A-Za-z_][A-Za-z0-9_:]*)");
    private static final Pattern RUST_FN = Pattern.compile(
        "^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(?:async\\s+)?(?:unsafe\\s+)?(?:const\\s+)?fn\\s+([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern RUST_CONST =
        Pattern.compile("^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(?:const|static)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*:");
    private static final Pattern CSS_KEYFRAMES = Pattern.compile("^\\s*@keyframes\\s+([A-Za-z0-9_-]+)");
    private static final Pattern CSS_MEDIA = Pattern.compile("^\\s*(@media\\s+[^{]+)\\{");
    private static final Pattern CSS_VAR = Pattern.compile("^\\s*(--[A-Za-z0-9_-]+)\\s*:");
    private static final Pattern CSS_SELECTOR = Pattern.compile("^\\s*([.#][A-Za-z0-9_-][^{};@]*?)\\s*\\{");
    private static final Pattern JSON_KEY = Pattern.compile("^(\\s*)\"([^\"]{1,120})\"\\s*:\\s*(.*)$");
    private static final Pattern KT_DECL = Pattern.compile(
        "^\\s*(?:(?:public|protected|private|internal|open|final|abstract|sealed|data|value|enum|inner|override|"
            + "suspend|inline|operator|companion)\\s++)*+(class|interface|object|fun|typealias)\\s+(?:<[^>]+>\\s+)?"
            + "([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern C_TYPE =
        Pattern.compile("^\\s*(?:(?:public|private|protected|internal|static|sealed|abstract|partial|typedef)\\s++)*+"
            + "(class|struct|interface|enum|namespace)\\s+([A-Za-z_][A-Za-z0-9_:]*)");
    private static final Pattern MD_HEADING = Pattern.compile("^(#{1,4})\\s+(.+?)\\s*#*$");
    private static final Pattern YAML_KEY = Pattern.compile("^([A-Za-z_][A-Za-z0-9_.-]*)\\s*:(?:\\s|$)");
    private static final Pattern TOML_SECTION = Pattern.compile("^\\s*(\\[\\[?[^\\[\\]]+\\]\\]?)\\s*(?:#.*)?$");
    private static final Pattern TOML_KEY = Pattern.compile("^([A-Za-z_][A-Za-z0-9_.-]*)\\s*=");

    private final JavaSymbolExtractor javaExtractor = new JavaSymbolExtractor();
    private final TypeScriptSymbolExtractor tsExtractor = new TypeScriptSymbolExtractor();
    private final PythonSymbolExtractor pythonExtractor = new PythonSymbolExtractor();

    record ExtractedSymbol(String name, String kind, String path, int startLine, int endLine, String signature,
        String containerName) {
    }

    boolean supports(Path file) {
        return SUPPORTED_EXTS.contains(FileNames.extension(file));
    }

    static String languageForExtension(String ext) {
        String lower = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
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

    List<ExtractedSymbol> extract(String relativePath, List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return List.of();
        }
        String normalizedPath = relativePath.replace('\\', '/');
        String ext = FileNames.extension(normalizedPath);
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
        if ("java".equals(ext)) {
            return extractJava(normalizedPath, lines);
        }
        if (TS_JS_EXTS.contains(ext)) {
            return extractTypeScriptAndJs(normalizedPath, lines);
        }
        if ("py".equals(ext)) {
            return fromCoreEntries(pythonExtractor.extractSymbols(normalizedPath, lines));
        }
        if ("go".equals(ext)) {
            return extractGo(normalizedPath, lines);
        }
        if ("rs".equals(ext)) {
            return extractRust(normalizedPath, lines);
        }
        if (CSS_EXTS.contains(ext)) {
            return extractCss(normalizedPath, lines);
        }
        if (JSON_EXTS.contains(ext)) {
            return extractJson(normalizedPath, lines);
        }
        return extractSupplemental(ext, normalizedPath, lines);
    }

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
            default -> "function";
        };
    }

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

    private static final Set<String> JAVA_STATEMENT_KEYWORDS = Set.of("if", "else", "for", "while", "switch", "case",
        "catch", "try", "finally", "return", "throw", "new", "super", "this", "assert", "yield");

    private static boolean isJavaStatementLine(String maskedLine) {
        String trimmed = maskedLine.stripLeading();
        if (trimmed.contains(" new ") || trimmed.startsWith("new ")) {
            return true;
        }
        int space = trimmed.indexOf(' ');
        String firstWord = space > 0 ? trimmed.substring(0, space) : trimmed;
        return JAVA_STATEMENT_KEYWORDS.contains(firstWord);
    }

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
            Matcher exportConst = TS_EXPORT_CONST.matcher(maskedLine);
            if (exportConst.find()) {
                int endLine = SourceLexHelper.findBraceEndLine(masked, i);
                symbols
                    .add(new ExtractedSymbol(exportConst.group(1), "constant", path, lineNo, endLine, clip(raw), ""));
                continue;
            }
            Matcher method = TS_CLASS_METHOD.matcher(maskedLine);
            if (method.find() && !CONTROL_KEYWORDS.contains(method.group(1))) {
                String container = enclosingContainer(types, lineNo);
                if (!container.isEmpty()) {
                    int endLine = SourceLexHelper.findBraceEndLine(masked, i);
                    symbols.add(
                        new ExtractedSymbol(method.group(1), "method", path, lineNo, endLine, clip(raw), container));
                }
            }
        }
        symbols.sort((a, b) -> Integer.compare(a.startLine(), b.startLine()));
        return List.copyOf(symbols);
    }

    private List<ExtractedSymbol> extractGo(String path, List<String> lines) {
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        List<ExtractedSymbol> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String maskedLine = masked.get(i);
            String raw = lines.get(i);
            Matcher typeMatch = GO_TYPE.matcher(maskedLine);
            if (typeMatch.find()) {
                String targetKind = typeMatch.group(2);
                String kind = "struct".equals(targetKind) || "interface".equals(targetKind) ? targetKind : "type";
                symbols.add(new ExtractedSymbol(typeMatch.group(1), kind, path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), clip(raw), ""));
                continue;
            }
            Matcher fnMatch = GO_FUNC.matcher(maskedLine);
            if (fnMatch.find()) {
                String container = parseGoReceiverType(fnMatch.group(1));
                String name = fnMatch.group(2);
                symbols.add(new ExtractedSymbol(name, resolveGoFnKind(name, container), path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), clip(raw), container));
                continue;
            }
            Matcher constVar = GO_CONST_VAR.matcher(maskedLine);
            if (constVar.find()) {
                symbols.add(new ExtractedSymbol(constVar.group(1), "constant", path, i + 1, i + 1, clip(raw), ""));
            }
        }
        return List.copyOf(symbols);
    }

    private List<ExtractedSymbol> extractRust(String path, List<String> lines) {
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        List<ExtractedSymbol> symbols = new ArrayList<>();
        String currentImpl = "";
        int currentImplEnd = 0;
        boolean pendingTest = false;
        for (int i = 0; i < lines.size(); i++) {
            int lineNo = i + 1;
            if (lineNo > currentImplEnd) {
                currentImpl = "";
            }
            String maskedLine = masked.get(i);
            String raw = lines.get(i);
            if (maskedLine.strip().startsWith("#[test]")) {
                pendingTest = true;
                continue;
            }
            Matcher implMatch = RUST_IMPL.matcher(maskedLine);
            if (implMatch.find()) {
                currentImpl = simpleRustName(implMatch.group(1));
                currentImplEnd = SourceLexHelper.findBraceEndLine(masked, i);
                pendingTest = false;
                continue;
            }
            Matcher typeMatch = RUST_TYPE.matcher(maskedLine);
            if (typeMatch.find()) {
                String kind = "mod".equals(typeMatch.group(1)) ? "module" : typeMatch.group(1);
                int endLine = SourceLexHelper.findBraceEndLine(masked, i);
                symbols.add(new ExtractedSymbol(typeMatch.group(2), kind, path, lineNo, endLine, clip(raw), ""));
                if ("trait".equals(kind)) {
                    currentImpl = typeMatch.group(2);
                    currentImplEnd = endLine;
                }
                pendingTest = false;
                continue;
            }
            Matcher fnMatch = RUST_FN.matcher(maskedLine);
            if (fnMatch.find()) {
                symbols.add(new ExtractedSymbol(fnMatch.group(1), resolveRustFnKind(pendingTest, currentImpl), path,
                    lineNo, SourceLexHelper.findBraceEndLine(masked, i), clip(raw), currentImpl));
                pendingTest = false;
                continue;
            }
            Matcher constMatch = RUST_CONST.matcher(maskedLine);
            if (constMatch.find()) {
                symbols.add(
                    new ExtractedSymbol(constMatch.group(1), "constant", path, lineNo, lineNo, clip(raw), currentImpl));
                pendingTest = false;
            }
        }
        return List.copyOf(symbols);
    }

    private List<ExtractedSymbol> extractCss(String path, List<String> lines) {
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        List<ExtractedSymbol> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String maskedLine = masked.get(i);
            String raw = lines.get(i);
            Matcher kf = CSS_KEYFRAMES.matcher(maskedLine);
            if (kf.find()) {
                symbols.add(new ExtractedSymbol(kf.group(1), "keyframes", path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), clip(raw), ""));
                continue;
            }
            Matcher media = CSS_MEDIA.matcher(maskedLine);
            if (media.find()) {
                symbols.add(new ExtractedSymbol(media.group(1).strip(), "media", path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), clip(raw), ""));
                continue;
            }
            Matcher cssVar = CSS_VAR.matcher(maskedLine);
            if (cssVar.find()) {
                symbols.add(new ExtractedSymbol(cssVar.group(1), "constant", path, i + 1, i + 1, clip(raw), ""));
                continue;
            }
            Matcher sel = CSS_SELECTOR.matcher(maskedLine);
            if (sel.find()) {
                symbols.add(new ExtractedSymbol(sel.group(1).strip(), "selector", path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), clip(raw), ""));
            }
        }
        return List.copyOf(symbols);
    }

    private List<ExtractedSymbol> extractJson(String path, List<String> lines) {
        List<ExtractedSymbol> symbols = new ArrayList<>();
        Deque<JsonContainer> stack = new ArrayDeque<>();
        int braceDepth = 0;
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            String trimmed = raw.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("//")) {
                continue;
            }
            while (!stack.isEmpty() && braceDepth < stack.peek().depth()) {
                stack.pop();
            }
            Matcher keyMatch = JSON_KEY.matcher(raw);
            if (keyMatch.find() && braceDepth >= 1 && braceDepth <= 2) {
                String key = keyMatch.group(2);
                String rest = keyMatch.group(3).strip();
                String container = braceDepth == 2 && !stack.isEmpty() ? stack.peek().name() : "";
                int endLine = (rest.startsWith("{") || rest.startsWith("["))
                    ? SourceLexHelper.findJsonBlockEndLine(lines, i) : i + 1;
                symbols.add(new ExtractedSymbol(key, "key", path, i + 1, endLine, clip(raw), container));
                if (rest.startsWith("{") && braceDepth == 1) {
                    stack.push(new JsonContainer(key, 2));
                }
            }
            braceDepth = SourceLexHelper.updateJsonBraceDepth(trimmed, braceDepth);
        }
        return List.copyOf(symbols);
    }

    private List<ExtractedSymbol> extractSupplemental(String ext, String path, List<String> lines) {
        if ("md".equals(ext) || "markdown".equals(ext) || "mdx".equals(ext)) {
            return extractMarkdown(path, lines);
        }
        if ("yml".equals(ext) || "yaml".equals(ext)) {
            return extractYaml(path, lines);
        }
        if ("toml".equals(ext)) {
            return extractToml(path, lines);
        }
        if ("kt".equals(ext) || "kts".equals(ext)) {
            return extractKotlin(path, lines);
        }
        if (C_FAMILY_EXTS.contains(ext)) {
            return extractCFamily(path, lines);
        }
        return List.of();
    }

    private List<ExtractedSymbol> extractMarkdown(String path, List<String> lines) {
        List<ExtractedSymbol> symbols = new ArrayList<>();
        boolean inFence = false;
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).strip();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence) {
                continue;
            }
            Matcher heading = MD_HEADING.matcher(trimmed);
            if (heading.find()) {
                symbols.add(new ExtractedSymbol(heading.group(2), "heading", path, i + 1, i + 1, clip(trimmed), ""));
            }
        }
        return List.copyOf(symbols);
    }

    private List<ExtractedSymbol> extractYaml(String path, List<String> lines) {
        List<ExtractedSymbol> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            Matcher matcher = YAML_KEY.matcher(raw);
            if (matcher.find()) {
                symbols.add(new ExtractedSymbol(matcher.group(1), "key", path, i + 1, i + 1, clip(raw), ""));
            }
        }
        return List.copyOf(symbols);
    }

    private List<ExtractedSymbol> extractToml(String path, List<String> lines) {
        List<ExtractedSymbol> symbols = new ArrayList<>();
        String currentSection = "";
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            Matcher sec = TOML_SECTION.matcher(raw);
            if (sec.find()) {
                currentSection = sec.group(1).strip();
                symbols.add(new ExtractedSymbol(currentSection, "section", path, i + 1, i + 1, clip(raw), ""));
                continue;
            }
            Matcher key = TOML_KEY.matcher(raw);
            if (key.find()) {
                symbols.add(new ExtractedSymbol(key.group(1), "key", path, i + 1, i + 1, clip(raw), currentSection));
            }
        }
        return List.copyOf(symbols);
    }

    private List<ExtractedSymbol> extractKotlin(String path, List<String> lines) {
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        List<ExtractedSymbol> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Matcher matcher = KT_DECL.matcher(masked.get(i));
            if (matcher.find()) {
                String kind = switch (matcher.group(1)) {
                    case "fun" -> "function";
                    case "typealias" -> "type";
                    default -> matcher.group(1);
                };
                symbols.add(new ExtractedSymbol(matcher.group(2), kind, path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), clip(lines.get(i)), ""));
            }
        }
        return List.copyOf(symbols);
    }

    private List<ExtractedSymbol> extractCFamily(String path, List<String> lines) {
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        List<ExtractedSymbol> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Matcher typeMatch = C_TYPE.matcher(masked.get(i));
            if (typeMatch.find()) {
                symbols.add(new ExtractedSymbol(typeMatch.group(2), typeMatch.group(1), path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), clip(lines.get(i)), ""));
            }
        }
        return List.copyOf(symbols);
    }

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

    private static String resolveGoFnKind(String name, String container) {
        if (name.startsWith("Test")) {
            return "test";
        }
        return container.isEmpty() ? "function" : "method";
    }

    private static String resolveRustFnKind(boolean pendingTest, String currentImpl) {
        if (pendingTest) {
            return "test";
        }
        return currentImpl.isEmpty() ? "function" : "method";
    }

    private static String parseGoReceiverType(String receiver) {
        if (receiver == null || receiver.isBlank()) {
            return "";
        }
        String[] parts = receiver.strip().split("\\s+");
        String rawType = parts[parts.length - 1].replace("*", "");
        int bracket = rawType.indexOf('[');
        return bracket > 0 ? rawType.substring(0, bracket) : rawType;
    }

    private static String simpleRustName(String raw) {
        if (raw == null) {
            return "";
        }
        int sep = raw.lastIndexOf("::");
        return sep >= 0 ? raw.substring(sep + 2) : raw;
    }

    private static String enclosingContainer(List<ExtractedSymbol> types, int lineNo) {
        String best = "";
        int bestSpan = Integer.MAX_VALUE;
        for (ExtractedSymbol type : types) {
            if (lineNo > type.startLine() && lineNo <= type.endLine()) {
                int span = type.endLine() - type.startLine();
                if (span < bestSpan) {
                    best = type.name();
                    bestSpan = span;
                }
            }
        }
        return best;
    }

    private static String clip(String text) {
        return Texts.oneLine(text, MAX_SIGNATURE_CHARS);
    }

    private record JsonContainer(String name, int depth) {
    }
}
