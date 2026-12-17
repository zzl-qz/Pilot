// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.index;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.util.FileNames;

/**
 * TypeScript / JavaScript 源文件符号提取器：识别类、接口、类型别名、函数与测试块。
 */
public final class TypeScriptSymbolExtractor implements LanguageSymbolExtractor {
    private static final Set<String> EXTENSIONS = Set.of("ts", "tsx", "js", "jsx", "mjs", "cjs");
    private static final Pattern TYPE_PATTERN = Pattern.compile("^\\s*(?:export\\s+)?(?:default\\s+)?(?:declare\\s+)?"
        + "(class|interface|type|enum)\\s+([A-Za-z_$][A-Za-z0-9_$]*)");
    private static final Pattern FUNCTION_PATTERN = Pattern.compile(
        "^\\s*(?:export\\s+)?(?:default\\s+)?(?:async\\s+)?function\\s+([A-Za-z_$][A-Za-z0-9_$]*)(?:\\s*<[^>]*+>)?\\s*\\(");
    private static final Pattern ARROW_CONST_PATTERN = Pattern.compile(
        "^\\s*(?:export\\s+)?const\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\s*(?::(?:[^=]++|=>)++)?=\\s*(?:async\\s+)?(?:<[^>]*+>\\s*)?\\([^)]*\\)\\s*(?::(?:[^=]++|=>)++)?=>");
    private static final Pattern CLASS_METHOD_PATTERN =
        Pattern.compile("^\\s+(?:(?:public|private|protected|static|async|override|readonly)\\s++)*+"
            + "(?:(?:get|set)\\s+)?([A-Za-z_$][A-Za-z0-9_$]*)(?:\\s*<[^>]*+>)?\\s*\\([^)]*+\\)\\s*(?::[^{;]+)?\\{");
    private static final Set<String> CONTROL_KEYWORDS =
        Set.of("if", "for", "while", "switch", "catch", "try", "else", "return", "throw", "new", "function");
    private static final Pattern TEST_CALL_PATTERN =
        Pattern.compile("^\\s*(?:test|it)\\s*\\(\\s*['\"`]([^'\"`]+)['\"`]");

    private static final Pattern MASKED_TEST_PREFIX = Pattern.compile("^\\s*(?:test|it)\\s*\\(");

    private static final class ScanState {
        String currentContainer = "";
        int currentContainerEndLine;
    }

    @Override
    public boolean canExtractFile(Path filePath) {
        return EXTENSIONS.contains(FileNames.extension(filePath));
    }

    @Override
    public List<SymbolEntry> extractSymbols(String relativePath, List<String> lines) {
        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(lines, "ts");
        List<SymbolEntry> symbols = new ArrayList<>();
        ScanState state = new ScanState();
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

    private static SymbolEntry matchLineSymbol(String relativePath, List<String> lines, List<String> masked,
        int lineIndex, ScanState state) {
        String rawLine = lines.get(lineIndex);
        String maskedLine = masked.get(lineIndex);
        if (MASKED_TEST_PREFIX.matcher(maskedLine).find()) {
            Matcher testMatcher = TEST_CALL_PATTERN.matcher(rawLine);
            if (testMatcher.find()) {
                int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, lineIndex);
                return new SymbolEntry(testMatcher.group(1), SymbolKind.TEST, relativePath, lineIndex + 1, endLine,
                    rawLine.strip(), "");
            }
        }
        Matcher typeMatcher = TYPE_PATTERN.matcher(maskedLine);
        if (typeMatcher.find()) {
            int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, lineIndex);
            SymbolKind kind = mapTypeKind(typeMatcher.group(1));
            if (kind == SymbolKind.CLASS || kind == SymbolKind.INTERFACE) {
                state.currentContainer = typeMatcher.group(2);
                state.currentContainerEndLine = endLine;
            }
            return new SymbolEntry(typeMatcher.group(2), kind, relativePath, lineIndex + 1, endLine, rawLine.strip(),
                "");
        }
        return matchFunctionSymbol(relativePath, rawLine, masked, lineIndex, state);
    }

    private static SymbolEntry matchFunctionSymbol(String relativePath, String rawLine, List<String> masked,
        int lineIndex, ScanState state) {
        String maskedLine = masked.get(lineIndex);
        Matcher functionMatcher = FUNCTION_PATTERN.matcher(maskedLine);
        if (functionMatcher.find()) {
            int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, lineIndex);
            return new SymbolEntry(functionMatcher.group(1), SymbolKind.FUNCTION, relativePath, lineIndex + 1, endLine,
                rawLine.strip(), "");
        }
        Matcher arrowMatcher = ARROW_CONST_PATTERN.matcher(maskedLine);
        if (arrowMatcher.find()) {
            int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, lineIndex);
            return new SymbolEntry(arrowMatcher.group(1), SymbolKind.FUNCTION, relativePath, lineIndex + 1, endLine,
                rawLine.strip(), "");
        }
        Matcher methodMatcher = CLASS_METHOD_PATTERN.matcher(maskedLine);
        if (!state.currentContainer.isEmpty() && methodMatcher.find()
            && !CONTROL_KEYWORDS.contains(methodMatcher.group(1))) {
            int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, lineIndex);
            return new SymbolEntry(methodMatcher.group(1), SymbolKind.METHOD, relativePath, lineIndex + 1, endLine,
                rawLine.strip(), state.currentContainer);
        }
        return null;
    }

    private static SymbolKind mapTypeKind(String keyword) {
        return switch (keyword) {
            case "interface" -> SymbolKind.INTERFACE;
            case "type" -> SymbolKind.TYPE_ALIAS;
            case "enum" -> SymbolKind.ENUM;
            default -> SymbolKind.CLASS;
        };
    }
}
