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
            "synchronized", "return", "new", "throw", "else", "super", "this");
    private static final Set<String> STATEMENT_KEYWORDS = Set.of("return", "throw", "new", "case", "yield", "assert",
            "else", "break", "continue", "do"); // 位于行首时表明是语句而非方法/构造声明

    @Getter
    private static class TypeScope {
        private final String name; // 类型名称
        private final int endLine; // 类型作用域结束行号（1-based）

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

        ScanState(String relativePath, List<String> lines, List<String> masked) {
            this.relativePath = relativePath;
            this.lines = lines;
            this.masked = masked;
        }

        String currentType() {
            TypeScope scope = typeScopes.peek();
            return scope == null ? "" : scope.getName();
        }
    }

    @Override
    public boolean canExtractFile(Path filePath) {
        return "java".equals(FileNames.extension(filePath));
    }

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

    private static void processLine(ScanState state, int lineIndex, List<SymbolEntry> symbols) {
        while (!state.typeScopes.isEmpty() && lineIndex + 1 > state.typeScopes.peek().getEndLine()) {
            state.typeScopes.pop();
        }
        if (isTestAnnotation(state.masked.get(lineIndex))) {
            state.hasPendingTest = true;
            return;
        }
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

    private static void recordTypeEntry(ScanState state, SymbolEntry typeEntry, List<SymbolEntry> symbols) {
        symbols.add(typeEntry);
        state.typeScopes.push(new TypeScope(typeEntry.name(), typeEntry.endLine()));
        state.hasPendingTest = false;
    }

    private static SymbolEntry matchTypeEntry(ScanState state, int lineIndex) {
        Matcher matcher = TYPE_PATTERN.matcher(state.masked.get(lineIndex));
        if (!matcher.find()) {
            return null;
        }
        int endLine = BraceBlockSupport.findMatchingBraceEndLine(state.masked, lineIndex);
        return new SymbolEntry(matcher.group(2), mapTypeKind(matcher.group(1)), state.relativePath, lineIndex + 1,
                endLine, state.lines.get(lineIndex).strip(), state.currentType());
    }

    private static SymbolEntry matchMethodEntry(ScanState state, int lineIndex) {
        String maskedLine = state.masked.get(lineIndex);
        if (maskedLine.length() > MAX_METHOD_SIGNATURE_LINE_LENGTH || startsWithStatementKeyword(maskedLine)
                || !hasMethodBodyStart(state.masked, lineIndex) || maskedLine.contains("->")) {
            return null;
        }
        Matcher constructorMatcher = constructorMatcher(state, maskedLine);
        if (constructorMatcher != null) {
            int endLine = BraceBlockSupport.findMatchingBraceEndLine(state.masked, lineIndex);
            return new SymbolEntry(constructorMatcher.group(1), SymbolKind.CONSTRUCTOR, state.relativePath,
                    lineIndex + 1, endLine, state.lines.get(lineIndex).strip(), state.currentType());
        }
        Matcher matcher = METHOD_PATTERN.matcher(maskedLine);
        if (!matcher.find() || CONTROL_KEYWORDS.contains(matcher.group(1))) {
            return null;
        }
        int endLine = BraceBlockSupport.findMatchingBraceEndLine(state.masked, lineIndex);
        SymbolKind kind = state.hasPendingTest ? SymbolKind.TEST : SymbolKind.METHOD;
        return new SymbolEntry(matcher.group(1), kind, state.relativePath, lineIndex + 1, endLine,
                state.lines.get(lineIndex).strip(), state.currentType());
    }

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

    private static boolean startsWithStatementKeyword(String maskedLine) {
        String trimmed = maskedLine.strip();
        int end = 0;
        while (end < trimmed.length() && Character.isJavaIdentifierPart(trimmed.charAt(end))) {
            end++;
        }
        return end > 0 && STATEMENT_KEYWORDS.contains(trimmed.substring(0, end));
    }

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
            if (i > lineIndex) {
                // 续行出现 lambda 箭头或下一条类型声明说明当前行并非方法头
                if (line.contains("->") || TYPE_PATTERN.matcher(line).find()) {
                    return false;
                }
            }
        }
        return false;
    }

    private static boolean isTestAnnotation(String maskedLine) {
        String trimmed = maskedLine.strip();
        return trimmed.startsWith("@Test") || trimmed.startsWith("@ParameterizedTest");
    }

    private static SymbolKind mapTypeKind(String keyword) {
        return switch (keyword) {
            case "interface" -> SymbolKind.INTERFACE;
            case "record" -> SymbolKind.RECORD;
            case "enum" -> SymbolKind.ENUM;
            default -> SymbolKind.CLASS;
        };
    }
}
