package com.pilot.core.index;

import com.pilot.core.util.FileNames;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TypeScript / JavaScript 源文件符号提取器：识别类、接口、类型别名、函数、类方法与测试块
 */
public class TypeScriptSymbolExtractor implements LanguageSymbolExtractor {

    private static final Set<String> EXTENSIONS = Set.of("ts", "tsx", "js", "jsx", "mjs", "cjs"); // 支持的 TS/JS 扩展名集合
    private static final int MAX_SIGNATURE_LINE_LENGTH = 512; // 单行签名长度上限
    private static final Pattern TYPE_PATTERN = Pattern.compile("^\\s*(?:export\\s+)?(?:default\\s+)?(?:declare\\s+)?"
            + "(class|interface|type|enum)\\s+([A-Za-z_$][A-Za-z0-9_$]*)");
    private static final Pattern FUNCTION_PATTERN = Pattern.compile(
            "^\\s*(?:export\\s+)?(?:default\\s+)?(?:async\\s+)?function\\s*\\*?\\s*([A-Za-z_$][A-Za-z0-9_$]*)(?:\\s*<[^>]*+>)?\\s*\\(");
    private static final Pattern CONST_DECL_PREFIX = Pattern.compile(
            "^\\s*(?:export\\s+)?(?:const|let|var)\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\b");
    private static final Pattern CJS_EXPORT_PREFIX = Pattern.compile(
            "^\\s*(?:module\\.)?exports\\.([A-Za-z_$][A-Za-z0-9_$]*)\\s*=");
    private static final Pattern CLASS_METHOD_PATTERN = Pattern.compile(
            "^\\s+(?:(?:public|private|protected|static|async|override|readonly)\\s++)*+"
                    + "(?:(?:get|set)\\s+)?([A-Za-z_$][A-Za-z0-9_$]*)(?:\\s*<[^>]*+>)?\\s*\\([^)]*+\\)\\s*(?::[^{;]+)?\\{");
    private static final Set<String> CONTROL_KEYWORDS = Set.of("if", "for", "while", "switch", "catch", "try", "else",
            "return", "throw", "new", "function");
    private static final Pattern TEST_CALL_PATTERN = Pattern.compile(
            "^\\s*(?:test|it)\\s*\\(\\s*['\"`]([^'\"`]+)['\"`]");
    private static final Pattern MASKED_TEST_PREFIX = Pattern.compile("^\\s*(?:test|it)\\s*\\(");

    private static class ScanState {
        String currentContainer = ""; // 当前所在的类或接口名称
        int currentContainerEndLine; // 当前容器作用域结束行号（1-based）
    }

    @Override
    public boolean canExtractFile(Path filePath) {
        return EXTENSIONS.contains(FileNames.extension(filePath));
    }

    /** 剥离注释和字符串后逐行扫描 TS/JS 源码，维护当前类作用域并提取各类符号 */
    @Override
    public List<SymbolEntry> extractSymbols(String relativePath, List<String> lines) {
        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(lines, "ts");
        List<SymbolEntry> symbols = new ArrayList<>();
        ScanState state = new ScanState();

        // 逐行扫描：走出当前类/接口的结束行后先清容器名，再按 测试 -> 类型 -> 函数/方法 顺序匹配
        for (int i = 0; i < lines.size(); i++) {
            if (i + 1 > state.currentContainerEndLine) {
                state.currentContainer = "";
            }
            SymbolEntry matched = matchLineSymbol(relativePath, lines, masked, i, state);
            if (matched != null) {
                symbols.add(matched);
            }
        }
        return symbols;
    }

    /** 按优先级尝试匹配单行：test/it 测试块优先于类型声明，最后才匹配函数与类方法 */
    private static SymbolEntry matchLineSymbol(String relativePath, List<String> lines, List<String> masked,
            int lineIndex, ScanState state) {
        String rawLine = lines.get(lineIndex);
        SymbolEntry testEntry = matchTestSymbol(relativePath, rawLine, masked, lineIndex);
        if (testEntry != null) return testEntry;
        SymbolEntry typeEntry = matchTypeSymbol(relativePath, rawLine, masked, lineIndex, state);
        if (typeEntry != null) return typeEntry;
        return matchFunctionSymbol(relativePath, rawLine, masked, lineIndex, state);
    }

    /** 识别 Jest/Vitest/Mocha 风格的 test("...") 与 it("...") 测试块，用脱敏行防注释误报 */
    private static SymbolEntry matchTestSymbol(String relativePath, String rawLine, List<String> masked,
            int lineIndex) {
        if (!MASKED_TEST_PREFIX.matcher(masked.get(lineIndex)).find()) return null;
        Matcher testMatcher = TEST_CALL_PATTERN.matcher(rawLine);
        if (!testMatcher.find()) return null;
        int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, lineIndex);
        return new SymbolEntry(testMatcher.group(1), SymbolKind.TEST, relativePath, lineIndex + 1, endLine,
                rawLine.strip(), "");
    }

    /** 识别 class/interface/type/enum 声明，命中类或接口时更新当前容器作用域 */
    private static SymbolEntry matchTypeSymbol(String relativePath, String rawLine, List<String> masked,
            int lineIndex, ScanState state) {
        Matcher typeMatcher = TYPE_PATTERN.matcher(masked.get(lineIndex));
        if (!typeMatcher.find()) return null;
        int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, lineIndex);
        SymbolKind kind = mapTypeKind(typeMatcher.group(1));
        if (kind == SymbolKind.CLASS || kind == SymbolKind.INTERFACE) {
            state.currentContainer = typeMatcher.group(2);
            state.currentContainerEndLine = endLine;
        }
        return new SymbolEntry(typeMatcher.group(2), kind, relativePath, lineIndex + 1, endLine, rawLine.strip(), "");
    }

    /** 依次识别普通 function 声明、箭头函数/CJS 导出函数以及类体内的成员方法 */
    private static SymbolEntry matchFunctionSymbol(String relativePath, String rawLine, List<String> masked,
            int lineIndex, ScanState state) {
        // 超长压缩行跳过，防止复杂正则在单行打包产物上卡死
        String maskedLine = masked.get(lineIndex);
        if (maskedLine.length() > MAX_SIGNATURE_LINE_LENGTH) {
            return null;
        }

        // 先匹配显式 function 关键字声明的顶层函数
        Matcher functionMatcher = FUNCTION_PATTERN.matcher(maskedLine);
        if (functionMatcher.find()) {
            int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, lineIndex);
            return new SymbolEntry(functionMatcher.group(1), SymbolKind.FUNCTION, relativePath, lineIndex + 1, endLine,
                    rawLine.strip(), "");
        }

        // 再用线性扫描匹配 const foo = () => {} 和 exports.foo = function() {}
        String arrowOrExportFn = matchConstOrCjsFunctionName(maskedLine);
        if (arrowOrExportFn != null) {
            int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, lineIndex);
            return new SymbolEntry(arrowOrExportFn, SymbolKind.FUNCTION, relativePath, lineIndex + 1, endLine,
                    rawLine.strip(), "");
        }

        // 最后在已进入类/接口作用域的前提下匹配类成员方法，并过滤掉 if/for/switch 等控制块
        Matcher methodMatcher = CLASS_METHOD_PATTERN.matcher(maskedLine);
        if (!state.currentContainer.isEmpty() && methodMatcher.find()
                && !CONTROL_KEYWORDS.contains(methodMatcher.group(1))) {
            int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, lineIndex);
            return new SymbolEntry(methodMatcher.group(1), SymbolKind.METHOD, relativePath, lineIndex + 1, endLine,
                    rawLine.strip(), state.currentContainer);
        }
        return null;
    }

    /**
     * 线性扫描 const/let/var 与 CommonJS exports 函数定义，避免复杂 TS 函数类型标注触发正则回溯
     */
    public static String matchConstOrCjsFunctionName(String maskedLine) {
        // 先检查 module.exports.foo = ... / exports.foo = ... 导出写法
        Matcher cjs = CJS_EXPORT_PREFIX.matcher(maskedLine);
        if (cjs.find() && isFunctionRhs(maskedLine, cjs.end())) {
            return cjs.group(1);
        }

        // 再检查 const/let/var 声明：跳过可能很长的 TS 类型标注，找到顶层赋值号后判断右侧是不是函数
        Matcher decl = CONST_DECL_PREFIX.matcher(maskedLine);
        if (!decl.find()) {
            return null;
        }
        int assignIdx = findTopLevelAssignment(maskedLine, decl.end());
        if (assignIdx < 0) {
            return null;
        }
        return isFunctionRhs(maskedLine, assignIdx + 1) ? decl.group(1) : null;
    }

    /** 跳过泛型与括号嵌套，寻找真正的顶层赋值号 =（排除 =>、==、!=） */
    private static int findTopLevelAssignment(String line, int from) {
        int depth = 0;
        for (int i = from; i < line.length(); i++) {
            char c = line.charAt(i);

            // 处于尖括号/圆括号/花括号/方括号内部时忽略一切等号（例如默认参数或泛型约束里的 =）
            if (isOpeningDelimiter(c)) {
                depth++;
                continue;
            }
            if (isClosingDelimiter(c) && depth > 0) {
                depth--;
                continue;
            }
            if (c != '=' || depth != 0) {
                continue;
            }

            // 顶层遇到 => 属于箭头函数类型标注（如 const fn: (a: number) => void = ...），要整组跳过
            char next = i + 1 < line.length() ? line.charAt(i + 1) : 0;
            if (next == '>') {
                i++;
                continue;
            }
            char prev = i > 0 ? line.charAt(i - 1) : 0;
            if (prev != '!' && prev != '=' && next != '=') {
                return i;
            }
        }
        return -1;
    }

    private static boolean isOpeningDelimiter(char c) {
        return c == '<' || c == '(' || c == '{' || c == '[';
    }

    private static boolean isClosingDelimiter(char c) {
        return c == '>' || c == ')' || c == '}' || c == ']';
    }

    /** 判断赋值号右侧是否为 function 表达式或箭头函数 */
    private static boolean isFunctionRhs(String line, int from) {
        String rhs = line.substring(Math.min(from, line.length())).stripLeading();
        if (rhs.startsWith("async ")) {
            rhs = rhs.substring("async ".length()).stripLeading();
        }
        if (rhs.startsWith("function ") || rhs.startsWith("function(") || rhs.startsWith("function*")) {
            return true;
        }
        return rhs.contains("=>");
    }

    /** 把 TS/JS 类型关键字映射到统一符号种类 */
    private static SymbolKind mapTypeKind(String keyword) {
        return switch (keyword) {
            case "interface" -> SymbolKind.INTERFACE;
            case "type" -> SymbolKind.TYPE_ALIAS;
            case "enum" -> SymbolKind.ENUM;
            default -> SymbolKind.CLASS;
        };
    }
}
