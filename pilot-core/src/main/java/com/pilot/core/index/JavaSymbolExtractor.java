package com.pilot.core.index;

import com.pilot.core.util.FileNames;
import lombok.Getter;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Java 源文件符号提取器：识别类型声明、方法/构造函数与 @Test 测试用例并定位准确行范围
 */
public class JavaSymbolExtractor implements LanguageSymbolExtractor {

    private static final Pattern TYPE_PATTERN = Pattern.compile(
            "^\\s*(?:(?:public|protected|private|static|final|abstract|sealed|non-sealed)\\s++)*+"
                    + "(class|interface|record|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern METHOD_PATTERN = Pattern.compile(
            "^\\s*(?:(?:public|protected|private|static|final|synchronized|default|abstract|native)\\s++)*+"
                    + "(?:<[^>]*+>\\s++)?(?:[A-Za-z_$][A-Za-z0-9_.\\[\\]$]*+(?:<[^>]*+>)?+(?:\\[\\])*+\\s++(?=[A-Za-z_$]))++([a-zA-Z_$][A-Za-z0-9_$]*)\\s*+\\([^)]*+\\)?");
    private static final Pattern CONSTRUCTOR_PATTERN = Pattern.compile(
            "^\\s*(?:(?:public|protected|private)\\s++)?([A-Za-z_$][A-Za-z0-9_$]*)\\s*+\\([^)]*+\\)?");
    private static final int MAX_METHOD_SIGNATURE_LINE_LENGTH = 500; // 单行签名长度上限
    private static final int MAX_SIGNATURE_SCAN_LINES = 12; // 多行签名最多向后确认的行数
    private static final Set<String> CONTROL_KEYWORDS = Set.of("if", "for", "while", "switch", "catch", "try",
            "synchronized", "return", "new", "throw", "else", "super", "this"); // 排除控制流关键字被误判为方法名
    private static final Set<String> STATEMENT_KEYWORDS = Set.of("return", "throw", "new", "case", "yield", "assert",
            "else", "break", "continue", "do"); // 位于行首时表明是语句而非方法/构造声明

    @Getter
    private static class TypeScope {
        private final String name; // 类型名称
        private final int endLine; // 类型作用域结束行号（1-based）

        /** 记录类型名称与闭合行号 */
        TypeScope(String name, int endLine) {
            this.name = name;
            this.endLine = endLine;
        }
    }

    private static class ScanState {
        final String relativePath; // 当前源文件相对路径
        final List<String> lines; // 原始源码行
        final List<String> masked; // 去注释与去字符串后的源码行
        final Deque<TypeScope> typeScopes = new ArrayDeque<>(); // 嵌套类型作用域栈
        boolean hasPendingTest; // 上一行是否出现测试注解

        /** 初始化单文件扫描上下文 */
        ScanState(String relativePath, List<String> lines, List<String> masked) {
            this.relativePath = relativePath;
            this.lines = lines;
            this.masked = masked;
        }

        /** 返回当前所处的最内层类名，顶层返回空串 */
        String currentType() {
            TypeScope scope = typeScopes.peek();
            return scope == null ? "" : scope.getName();
        }
    }

    @Override
    public boolean canExtractFile(Path filePath) {
        return "java".equals(FileNames.extension(filePath));
    }

    /** 剥离注释和字符串后逐行扫描 Java 源码，提取嵌套类型、构造器、普通方法和测试方法 */
    @Override
    public List<SymbolEntry> extractSymbols(String relativePath, List<String> lines) {
        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(lines, "java");
        ScanState state = new ScanState(relativePath, lines, masked);
        List<SymbolEntry> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            processLine(state, i, symbols);
        }
        return symbols;
    }

    /** 处理单行扫描：先弹栈过期类型作用域，再依次识别测试注解、类型声明和方法/构造器 */
    private static void processLine(ScanState state, int lineIndex, List<SymbolEntry> symbols) {
        // 越过栈顶类型的结束行就弹栈，确保内部类结束后后续方法能挂回外层类
        while (!state.typeScopes.isEmpty() && lineIndex + 1 > state.typeScopes.peek().getEndLine()) {
            state.typeScopes.pop();
        }

        // 看到 @Test / @ParameterizedTest 先打标，下一条匹配到的方法会自动归类为 TEST
        if (isTestAnnotation(state.masked.get(lineIndex))) {
            state.hasPendingTest = true;
            return;
        }

        // 优先匹配类型声明，没命中再尝试匹配构造器或普通方法
        SymbolEntry typeEntry = matchTypeEntry(state, lineIndex);
        if (typeEntry != null) {
            recordTypeEntry(state, typeEntry, symbols);
            return;
        }
        SymbolEntry methodEntry = matchMethodEntry(state, lineIndex);
        if (methodEntry != null) {
            symbols.add(methodEntry);
            state.hasPendingTest = false;
        }
    }

    /** 登记类型符号并把它的行范围压入作用域栈，同时清掉残留的测试注解标记 */
    private static void recordTypeEntry(ScanState state, SymbolEntry typeEntry, List<SymbolEntry> symbols) {
        symbols.add(typeEntry);
        state.typeScopes.push(new TypeScope(typeEntry.name(), typeEntry.endLine()));
        state.hasPendingTest = false;
    }

    /** 尝试把当前行识别为 class/interface/record/enum 声明 */
    private static SymbolEntry matchTypeEntry(ScanState state, int lineIndex) {
        Matcher matcher = TYPE_PATTERN.matcher(state.masked.get(lineIndex));
        if (!matcher.find()) {
            return null;
        }
        int endLine = BraceBlockSupport.findMatchingBraceEndLine(state.masked, lineIndex);
        return new SymbolEntry(matcher.group(2), mapTypeKind(matcher.group(1)), state.relativePath, lineIndex + 1,
                endLine, state.lines.get(lineIndex).strip(), state.currentType());
    }

    /** 尝试把当前行识别为构造器、普通方法或测试方法，过滤语句行与 lambda 避免误报 */
    private static SymbolEntry matchMethodEntry(ScanState state, int lineIndex) {
        // 先快速挡掉超长行、return/throw 等语句行、无方法体行以及 lambda 箭头行
        String maskedLine = state.masked.get(lineIndex);
        if (maskedLine.length() > MAX_METHOD_SIGNATURE_LINE_LENGTH || startsWithStatementKeyword(maskedLine)
                || !hasMethodBodyStart(state.masked, lineIndex) || maskedLine.contains("->")) {
            return null;
        }

        // 先匹配与当前类名同名的构造器，免得因为没有返回类型被方法正则漏掉
        Matcher constructorMatcher = constructorMatcher(state, maskedLine);
        if (constructorMatcher != null) {
            int endLine = BraceBlockSupport.findMatchingBraceEndLine(state.masked, lineIndex);
            return new SymbolEntry(constructorMatcher.group(1), SymbolKind.CONSTRUCTOR, state.relativePath,
                    lineIndex + 1, endLine, state.lines.get(lineIndex).strip(), state.currentType());
        }

        // 再走带返回类型的方法正则，排除 if/for/switch 等控制语句
        Matcher matcher = METHOD_PATTERN.matcher(maskedLine);
        if (!matcher.find() || CONTROL_KEYWORDS.contains(matcher.group(1))) {
            return null;
        }
        int endLine = BraceBlockSupport.findMatchingBraceEndLine(state.masked, lineIndex);
        SymbolKind kind = state.hasPendingTest ? SymbolKind.TEST : SymbolKind.METHOD;
        return new SymbolEntry(matcher.group(1), kind, state.relativePath, lineIndex + 1, endLine,
                state.lines.get(lineIndex).strip(), state.currentType());
    }

    /** 匹配与当前栈顶类名完全一致的构造器声明 */
    private static Matcher constructorMatcher(ScanState state, String maskedLine) {
        String currentType = state.currentType();
        if (currentType.isEmpty()) {
            return null;
        }
        Matcher matcher = CONSTRUCTOR_PATTERN.matcher(maskedLine);
        if (!matcher.find() || !currentType.equals(matcher.group(1))) {
            return null;
        }
        return matcher;
    }

    /** 提取行首第一个标识符，判断是否以 return/throw/new 等语句关键字开头 */
    private static boolean startsWithStatementKeyword(String maskedLine) {
        String trimmed = maskedLine.strip();
        int end = 0;
        while (end < trimmed.length() && Character.isJavaIdentifierPart(trimmed.charAt(end))) {
            end++;
        }
        return end > 0 && STATEMENT_KEYWORDS.contains(trimmed.substring(0, end));
    }

    /** 向下预读若干行确认签名后面跟的是方法体左花括号而非分号，支持跨行参数列表 */
    private static boolean hasMethodBodyStart(List<String> masked, int lineIndex) {
        int limit = Math.min(masked.size(), lineIndex + MAX_SIGNATURE_SCAN_LINES);
        for (int i = lineIndex; i < limit; i++) {
            String line = masked.get(i);
            int braceOffset = line.indexOf('{');
            int semiOffset = line.indexOf(';');
            if (braceOffset >= 0 && (semiOffset < 0 || braceOffset < semiOffset)) {
                return true;
            }
            if (semiOffset >= 0) {
                return false;
            }
            // 续行出现 lambda 箭头或下一条类型声明说明当前行并非方法头
            if (i > lineIndex && (line.contains("->") || TYPE_PATTERN.matcher(line).find())) {
                return false;
            }
        }
        return false;
    }

    /** 判断当前行是否为 JUnit 测试方法注解 */
    private static boolean isTestAnnotation(String maskedLine) {
        String trimmed = maskedLine.strip();
        return trimmed.startsWith("@Test") || trimmed.startsWith("@ParameterizedTest");
    }

    /** 把 Java 类型关键字映射到统一的 SymbolKind */
    private static SymbolKind mapTypeKind(String keyword) {
        return switch (keyword) {
            case "interface" -> SymbolKind.INTERFACE;
            case "record" -> SymbolKind.RECORD;
            case "enum" -> SymbolKind.ENUM;
            default -> SymbolKind.CLASS;
        };
    }
}
