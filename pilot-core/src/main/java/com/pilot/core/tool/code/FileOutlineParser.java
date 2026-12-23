package com.pilot.core.tool.code;

import com.pilot.core.index.TypeScriptSymbolExtractor;
import com.pilot.core.nativebridge.PilotNativeAst;
import com.pilot.core.tool.code.FileOutline.Symbol;
import com.pilot.core.util.Texts;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 多语言结构符号提取主入口与 JVM/TypeScript 解析器：优先走原生 AST 桥接，不可用时回退至占有量词正则与线性扫描
 */
final class FileOutlineParser {

    static final int MAX_REGEX_LINE_LENGTH = 1_024; // 正则扫描单行长度上限（跳过压缩单行）
    private static final int MAX_SIGNATURE_CHARS = 120; // 单条符号签名展示截断长度
    static final Set<String> CONTROL_KEYWORDS = Set.of(
            "if", "else", "for", "while", "switch", "case", "catch", "try", "finally", "synchronized", "return",
            "throw", "new", "super", "this", "assert", "yield", "do", "await", "typeof", "delete", "void",
            "constructor", "import", "export", "from", "package");

    private static final Pattern VUE_SCRIPT_OPEN = Pattern.compile("<script\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern VUE_SCRIPT_CLOSE = Pattern.compile("</script\\s*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_ANNOTATION = Pattern.compile("^@[A-Za-z_][\\w$.]*+(?:\\([^)]*+\\))?\\s++");
    private static final Pattern JAVA_TYPE = Pattern.compile(
            "^\\s*(?:(?:public|protected|private|static|final|abstract|sealed|non-sealed|strictfp)\\s++)*+(@?interface|class|record|enum)\\s++([A-Za-z_][\\w$]*)");
    private static final Pattern JAVA_METHOD = Pattern.compile(
            "^\\s*(?:(?:public|protected|private|static|final|abstract|synchronized|default|native|strictfp)\\s++)*+(?:<[^>{};]++>\\s++)?(?:[\\w$.<>\\[\\],?@]++\\s++(?=[A-Za-z_]))*+([A-Za-z_][\\w$]*)\\s*+\\(([^;{}]*?)\\)\\s*+(?:throws\\s++[\\w$.,\\s]++)?(?:\\{|;)");
    private static final Pattern KT_DECL = Pattern.compile(
            "^\\s*(?:(?:public|protected|private|internal|open|final|abstract|sealed|data|value|enum|inner|override|suspend|inline|operator|infix|tailrec|external|companion)\\s++)*+(class|interface|object|fun|typealias)\\s++(?:<[^>]++>\\s++)?([A-Za-z_][\\w$.<>]*)");
    private static final Pattern TS_TYPE = Pattern.compile(
            "^\\s*(?:export\\s++(?:default\\s++)?)?(?:declare\\s++)?(?:abstract\\s++)?(class|interface|enum|type|namespace)\\s++([A-Za-z_$][\\w$]*)");
    private static final Pattern TS_FUNCTION = Pattern.compile(
            "^\\s*(?:export\\s++(?:default\\s++)?)?(?:declare\\s++)?(?:async\\s++)?function\\s*+\\*?\\s*+([A-Za-z_$][\\w$]*)\\s*+(?:<[^>]++>)?\\s*+\\(");
    private static final Pattern TS_METHOD = Pattern.compile(
            "^\\s{2,}(?:(?:public|protected|private|static|readonly|abstract|override|async|get|set)\\s++)*+([A-Za-z_$#][\\w$]*)\\s*+(?:<[^>]++>)?\\s*+\\([^;]*?\\)\\s*+(?::\\s*+[^{;=]++)?\\{");

    private FileOutlineParser() {
    }

    static boolean isTypeKind(String kind) {
        return "class".equals(kind) || "interface".equals(kind) || "record".equals(kind) || "enum".equals(kind)
                || "struct".equals(kind) || "trait".equals(kind) || "type".equals(kind);
    }

    static List<Symbol> extract(String ext, String[] lines) {
        if (ext == null || ext.isBlank() || lines == null || lines.length == 0) {
            return List.of();
        }
        String parseExt = "vue".equals(ext) ? "ts" : ext;
        String[] parseLines = "vue".equals(ext) ? extractVueScriptLines(lines) : lines;
        if ("vue".equals(ext) && isAllBlank(parseLines)) {
            return List.of();
        }
        var nativeAst = PilotNativeAst.extract(parseExt, String.join("\n", parseLines), false);
        if (nativeAst.isPresent()) {
            return mapNativeSymbols(nativeAst.get().symbols());
        }
        return extractFallback(parseExt, parseLines);
    }

    static List<Symbol> mapNativeSymbols(List<PilotNativeAst.SymbolInfo> infos) {
        List<Symbol> mapped = new ArrayList<>(infos.size());
        for (PilotNativeAst.SymbolInfo info : infos) {
            String kind = mapNativeKind(info.kind());
            String label = info.signature().isBlank() ? info.name() : clipSignature(info.signature());
            mapped.add(new Symbol(info.startLine(), info.name(), kind, label, info.nested()));
        }
        return mapped;
    }

    static List<Symbol> extractFallback(String ext, String[] lines) {
        if (ext == null || lines == null || lines.length == 0) {
            return List.of();
        }
        return switch (ext) {
            case "java" -> extractJava(lines);
            case "kt", "kts" -> extractKotlin(lines);
            case "ts", "tsx", "mts", "cts", "js", "jsx", "mjs", "cjs" -> extractTypeScript(lines);
            case "vue" -> extractTypeScript(extractVueScriptLines(lines));
            case "py", "pyi" -> FileOutlinePolyglotParser.extractPython(lines);
            case "go" -> FileOutlinePolyglotParser.extractGo(lines);
            case "rs" -> FileOutlinePolyglotParser.extractRust(lines);
            case "c", "h", "cc", "cpp", "cxx", "hpp", "hh", "cs" -> FileOutlinePolyglotParser.extractCFamily(lines);
            case "md", "markdown" -> FileOutlinePolyglotParser.extractMarkdown(lines);
            default -> FileOutlinePolyglotParser.extractGeneric(lines);
        };
    }

    /**
     * 仅保留 Vue SFC 的 script 块代码并保持原 1-based 行号，块外位置填充空行
     */
    static String[] extractVueScriptLines(String[] lines) {
        String[] masked = new String[lines.length];
        boolean inScript = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (!inScript) {
                Matcher open = VUE_SCRIPT_OPEN.matcher(line);
                if (!open.find() || open.group().endsWith("/>")) {
                    masked[i] = "";
                    continue;
                }
                String tail = line.substring(open.end());
                Matcher close = VUE_SCRIPT_CLOSE.matcher(tail);
                if (close.find()) {
                    masked[i] = tail.substring(0, close.start());
                } else {
                    masked[i] = tail;
                    inScript = true;
                }
            } else {
                Matcher close = VUE_SCRIPT_CLOSE.matcher(line);
                if (close.find()) {
                    masked[i] = line.substring(0, close.start());
                    inScript = false;
                } else {
                    masked[i] = line;
                }
            }
        }
        return masked;
    }

    /**
     * 跳过 C 风格块注释、单行注释与空白行，向回调传递非注释代码行的索引与原文（超长压缩行自动跳过）
     */
    static void scanCStyleLines(String[] lines, BiConsumer<Integer, String> visitor) {
        boolean inBlockComment = false;
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            if (raw.length() > MAX_REGEX_LINE_LENGTH) {
                if (inBlockComment && raw.contains("*/")) {
                    inBlockComment = false;
                }
                continue;
            }
            String trimmed = raw.strip();
            if (inBlockComment) {
                if (trimmed.contains("*/")) {
                    inBlockComment = false;
                }
                continue;
            }
            if (trimmed.startsWith("/*")) {
                inBlockComment = !trimmed.contains("*/");
                continue;
            }
            if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("*")) {
                continue;
            }
            visitor.accept(i, raw);
        }
    }

    static int leadingSpaces(String line) {
        int count = 0;
        while (count < line.length()) {
            char ch = line.charAt(count);
            if (ch == ' ') {
                count++;
            } else if (ch == '\t') {
                count += 4;
            } else {
                break;
            }
        }
        return count;
    }

    static String trimTrailingBrace(String text) {
        if (text.endsWith("{")) {
            return text.substring(0, text.length() - 1).stripTrailing();
        }
        return text;
    }

    static String clipSignature(String text) {
        return Texts.oneLine(text, MAX_SIGNATURE_CHARS);
    }

    private static boolean isAllBlank(String[] lines) {
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                return false;
            }
        }
        return true;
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
            case "TYPE_ALIAS" -> "type";
            case "METHOD", "CONSTRUCTOR", "TEST" -> "method";
            default -> "function";
        };
    }

    private static List<Symbol> extractJava(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            if (trimmed.startsWith("import ") || trimmed.startsWith("package ")) {
                return;
            }
            String effective = stripLeadingAnnotations(trimmed);
            if (effective.isEmpty()) {
                return;
            }
            String effectiveLine = effective.equals(trimmed) ? raw : " ".repeat(leadingSpaces(raw)) + effective;
            Matcher typeMatch = JAVA_TYPE.matcher(effectiveLine);
            if (typeMatch.find()) {
                String kind = typeMatch.group(1).replace("@", "");
                String name = typeMatch.group(2);
                symbols.add(new Symbol(i + 1, name, kind, clipSignature(trimmed), leadingSpaces(raw) >= 4));
                return;
            }
            Symbol method = matchJavaMethod(lines, i, effectiveLine, effective, trimmed);
            if (method != null) {
                symbols.add(method);
            }
        });
        return symbols;
    }

    /**
     * 剥离行首内联注解（如 @Override public void run()），纯注解行返回空串
     */
    private static String stripLeadingAnnotations(String trimmed) {
        String current = trimmed;
        while (current.startsWith("@") && !current.startsWith("@interface ")) {
            Matcher matcher = INLINE_ANNOTATION.matcher(current);
            if (!matcher.find()) {
                return "";
            }
            current = current.substring(matcher.end()).stripLeading();
        }
        return current;
    }

    private static Symbol matchJavaMethod(String[] lines, int index, String raw, String trimmed, String displayLine) {
        // 方法签名里不会在 '(' 前出现 '='，排除字段初始化与 lambda 赋值
        int paren = trimmed.indexOf('(');
        int eq = trimmed.indexOf('=');
        if (paren < 0 || (eq >= 0 && eq < paren)) {
            return null;
        }
        String candidate = joinJavaSignature(lines, index, raw, trimmed);
        Matcher methodMatch = JAVA_METHOD.matcher(candidate);
        if (!methodMatch.find()) {
            return null;
        }
        String name = methodMatch.group(1);
        if (CONTROL_KEYWORDS.contains(name)) {
            return null;
        }

        // 排除普通语句调用：方法声明前必须有返回类型、修饰符，或是大写开头的构造器
        String beforeName = trimmed.substring(0, trimmed.indexOf(name)).strip();
        if ((beforeName.isEmpty() && !Character.isUpperCase(name.charAt(0))) || beforeName.endsWith(".")
                || beforeName.endsWith("->")) {
            return null;
        }
        String shown = displayLine.equals(trimmed) ? candidate.strip() : displayLine;
        return new Symbol(index + 1, name, "method", clipSignature(trimTrailingBrace(shown)), true);
    }

    private static String joinJavaSignature(String[] lines, int index, String raw, String trimmed) {
        if (trimmed.endsWith("{") || trimmed.endsWith(";")) {
            return raw;
        }
        // 多行方法签名把后续最多 2 行拼在一起识别 '{' 或 ';'
        StringBuilder joined = new StringBuilder(raw);
        for (int next = index + 1; next < Math.min(lines.length, index + 3); next++) {
            joined.append(' ').append(lines[next].strip());
            if (lines[next].contains("{") || lines[next].contains(";")) {
                break;
            }
        }
        return joined.toString();
    }

    private static List<Symbol> extractKotlin(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            Matcher matcher = KT_DECL.matcher(raw);
            if (matcher.find()) {
                String kw = matcher.group(1);
                String name = matcher.group(2);
                String kind = "fun".equals(kw) ? "function" : ("typealias".equals(kw) ? "type" : kw);
                boolean nested = "fun".equals(kw) && leadingSpaces(raw) >= 2;
                symbols.add(new Symbol(i + 1, name, kind, clipSignature(trimTrailingBrace(raw.strip())), nested));
            }
        });
        return symbols;
    }

    private static List<Symbol> extractTypeScript(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            Matcher typeMatch = TS_TYPE.matcher(raw);
            if (typeMatch.find()) {
                symbols.add(new Symbol(i + 1, typeMatch.group(2), typeMatch.group(1),
                        clipSignature(trimTrailingBrace(trimmed)), false));
                return;
            }
            Matcher fnMatch = TS_FUNCTION.matcher(raw);
            if (fnMatch.find()) {
                symbols.add(new Symbol(i + 1, fnMatch.group(1), "function", clipSignature(trimTrailingBrace(trimmed)),
                        leadingSpaces(raw) >= 2));
                return;
            }
            String arrowOrExport = TypeScriptSymbolExtractor.matchConstOrCjsFunctionName(raw);
            if (arrowOrExport != null) {
                symbols.add(new Symbol(i + 1, arrowOrExport, "function", clipSignature(trimTrailingBrace(trimmed)),
                        leadingSpaces(raw) >= 2));
                return;
            }
            Matcher method = TS_METHOD.matcher(raw);
            if (method.find()) {
                String name = method.group(1);
                if (!CONTROL_KEYWORDS.contains(name)) {
                    symbols.add(new Symbol(i + 1, name, "method", clipSignature(trimTrailingBrace(trimmed)), true));
                }
            }
        });
        return symbols;
    }
}
