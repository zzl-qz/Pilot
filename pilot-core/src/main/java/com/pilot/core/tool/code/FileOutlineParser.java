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

    /** 判断符号类型是否属于类/接口/结构体等容器型定义 */
    static boolean isTypeKind(String kind) {
        return "class".equals(kind) || "interface".equals(kind) || "record".equals(kind) || "enum".equals(kind)
                || "struct".equals(kind) || "trait".equals(kind) || "type".equals(kind);
    }

    /** 符号提取总入口：Vue 先剥出 script 块，优先走原生 Tree-sitter AST，不可用时回退正则解析 */
    static List<Symbol> extract(String ext, String[] lines) {
        if (ext == null || ext.isBlank() || lines == null || lines.length == 0) {
            return List.of();
        }

        // Vue 单文件把非 script 区域清空但保留行号，后续按 ts 语法直接解析
        String parseExt = "vue".equals(ext) ? "ts" : ext;
        String[] parseLines = "vue".equals(ext) ? extractVueScriptLines(lines) : lines;
        if ("vue".equals(ext) && isAllBlank(parseLines)) {
            return List.of();
        }

        // 原生 AST 精度最高；原生库未加载或不支持该扩展名时走纯 Java 兜底解析
        var nativeAst = PilotNativeAst.extract(parseExt, String.join("\n", parseLines), false);
        if (nativeAst.isPresent()) {
            return mapNativeSymbols(nativeAst.get().symbols());
        }
        return extractFallback(parseExt, parseLines);
    }

    /** 把原生 AST 返回的符号列表转成统一 Symbol 结构，并截断过长签名 */
    static List<Symbol> mapNativeSymbols(List<PilotNativeAst.SymbolInfo> infos) {
        List<Symbol> mapped = new ArrayList<>(infos.size());
        for (PilotNativeAst.SymbolInfo info : infos) {
            String kind = mapNativeKind(info.kind());
            String label = info.signature().isBlank() ? info.name() : clipSignature(info.signature());
            mapped.add(new Symbol(info.startLine(), info.name(), kind, label, info.nested()));
        }
        return mapped;
    }

    /** 纯 Java 兜底分发：按文件扩展名路由到各语言的轻量正则提取器 */
    static List<Symbol> extractFallback(String ext, String[] lines) {
        if (ext == null || lines == null || lines.length == 0) {
            return List.of();
        }

        // 主流语言各自精确匹配，未列举的扩展名交给通用关键词兜底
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
            inScript = stepVueScriptLine(lines[i], inScript, masked, i);
        }
        return masked;
    }

    /** 逐行推进 Vue script 状态机：块内遇到闭合标签截断后退出，块外遇到开始标签截去前缀进入 */
    private static boolean stepVueScriptLine(String line, boolean inScript, String[] masked, int index) {
        // 已在 <script> 块内：检查本行是否提前闭合，闭合则只保留 </script> 前半段
        if (inScript) {
            Matcher close = VUE_SCRIPT_CLOSE.matcher(line);
            if (close.find()) {
                masked[index] = line.substring(0, close.start());
                return false;
            }
            masked[index] = line;
            return true;
        }

        // 块外寻找 <script ...> 开始标签，自闭合标签（<script .../>）不含代码体直接置空
        Matcher open = VUE_SCRIPT_OPEN.matcher(line);
        if (!open.find() || open.group().endsWith("/>")) {
            masked[index] = "";
            return false;
        }

        // 处理单行写完 <script>...</script> 的情况，避免误把后续模板行吃进脚本块
        String tail = line.substring(open.end());
        Matcher close = VUE_SCRIPT_CLOSE.matcher(tail);
        if (close.find()) {
            masked[index] = tail.substring(0, close.start());
            return false;
        }
        masked[index] = tail;
        return true;
    }

    /**
     * 跳过 C 风格块注释、单行注释与空白行，向回调传递非注释代码行的索引与原文（超长压缩行自动跳过）
     */
    static void scanCStyleLines(String[] lines, BiConsumer<Integer, String> visitor) {
        boolean inBlockComment = false;
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];

            // 超长压缩行不做正则扫描防卡顿，但仍要检查有没有把未结束的块注释关掉
            if (raw.length() > MAX_REGEX_LINE_LENGTH) {
                inBlockComment = inBlockComment && !raw.contains("*/");
                continue;
            }
            String trimmed = raw.strip();

            // 维护 /* ... */ 块注释跨行状态，并过滤单行注释和 Javadoc 星号行
            if (inBlockComment) {
                inBlockComment = !trimmed.contains("*/");
                continue;
            }
            if (trimmed.startsWith("/*")) {
                inBlockComment = !trimmed.contains("*/");
                continue;
            }
            if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("*")) continue;
            visitor.accept(i, raw);
        }
    }

    /** 计算行首视觉缩进（Tab 按 4 空格折算），用来粗判嵌套成员 */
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

    /** 去掉签名末尾多余的 '{'，让大纲展示更清爽 */
    static String trimTrailingBrace(String text) {
        if (text.endsWith("{")) {
            return text.substring(0, text.length() - 1).stripTrailing();
        }
        return text;
    }

    static String clipSignature(String text) {
        return Texts.oneLine(text, MAX_SIGNATURE_CHARS);
    }

    /** 判断整个行数组是否全是空白行 */
    private static boolean isAllBlank(String[] lines) {
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                return false;
            }
        }
        return true;
    }

    /** 把原生 AST 的大写枚举名统一映射成小写展示类型 */
    private static String mapNativeKind(String raw) {
        if (raw == null) {
            return "function";
        }

        // 构造器与测试函数统一归到 method，方便上层按 kind=method 筛选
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

    /** Java 兜底提取：先剥掉行首内联注解，再按“先类型、后方法”顺序识别 */
    private static List<Symbol> extractJava(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            if (trimmed.startsWith("import ") || trimmed.startsWith("package ")) {
                return;
            }

            // 剥掉行首内联注解（如 @Override）后还原缩进，避免干扰正则匹配
            String effective = stripLeadingAnnotations(trimmed);
            if (effective.isEmpty()) {
                return;
            }
            String effectiveLine = effective.equals(trimmed) ? raw : " ".repeat(leadingSpaces(raw)) + effective;

            // 先匹配 class/interface/record/enum，没命中再尝试按方法或构造器识别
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

    /** 识别单行或跨行 Java 方法/构造器声明，过滤掉控制语句和普通函数调用 */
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

    /** 把折成多行的 Java 方法头拼接起来（最多向下看 2 行），直到遇到 '{' 或 ';' */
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

    /** Kotlin 兜底提取：识别类、接口、object、顶层或成员 fun 及 typealias */
    private static List<Symbol> extractKotlin(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            Matcher matcher = KT_DECL.matcher(raw);
            if (!matcher.find()) return;
            String kw = matcher.group(1);
            String name = matcher.group(2);
            String kind = "fun".equals(kw) ? "function" : ("typealias".equals(kw) ? "type" : kw);
            boolean nested = "fun".equals(kw) && leadingSpaces(raw) >= 2;
            symbols.add(new Symbol(i + 1, name, kind, clipSignature(trimTrailingBrace(raw.strip())), nested));
        });
        return symbols;
    }

    /** TS/JS 兜底提取：依次匹配类型声明、具名函数、const 箭头/CJS 导出函数以及类内方法 */
    private static List<Symbol> extractTypeScript(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();

            // 1. 先匹配 class / interface / enum / type / namespace
            Matcher typeMatch = TS_TYPE.matcher(raw);
            if (typeMatch.find()) {
                symbols.add(new Symbol(i + 1, typeMatch.group(2), typeMatch.group(1),
                        clipSignature(trimTrailingBrace(trimmed)), false));
                return;
            }

            // 2. 再匹配标准 function 声明和 const fn = (...) => / module.exports 风格导出函数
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

            // 3. 最后识别缩进的类方法，过滤掉 if/for/switch 等控制关键字误判
            Matcher method = TS_METHOD.matcher(raw);
            if (!method.find()) return;
            String name = method.group(1);
            if (!CONTROL_KEYWORDS.contains(name)) {
                symbols.add(new Symbol(i + 1, name, "method", clipSignature(trimTrailingBrace(trimmed)), true));
            }
        });
        return symbols;
    }
}
