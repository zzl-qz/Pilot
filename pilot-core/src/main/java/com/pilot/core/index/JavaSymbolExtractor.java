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
 * Java 源文件符号提取器：识别类型声明、方法与 {@code @Test} 测试用例并定位准确行范围。
 */
public final class JavaSymbolExtractor implements LanguageSymbolExtractor {
    private static final Pattern TYPE_PATTERN =
        Pattern.compile("^\\s*(?:(?:public|protected|private|static|final|abstract|sealed|non-sealed)\\s+)*"
            + "(class|interface|record|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern METHOD_PATTERN =
        Pattern.compile("^\\s*(?:(?:public|protected|private|static|final|synchronized|default|abstract|native)\\s++)*"
            + "(?:<[^>]*+>\\s++)?(?:[A-Za-z_$][A-Za-z0-9_.\\[\\]$]*+(?:<[^>]*+>)?+(?:\\[\\])*+\\s++)+([a-zA-Z_$][A-Za-z0-9_$]*)\\s*+\\([^)]*+\\)?");
    private static final int MAX_METHOD_SIGNATURE_LINE_LENGTH = 500;
    private static final Set<String> CONTROL_KEYWORDS = Set.of("if", "for", "while", "switch", "catch", "try",
        "synchronized", "return", "new", "throw", "else", "super", "this");

    private static final class ScanState {
        final String relativePath;
        final List<String> lines;
        final List<String> masked;
        String currentType = "";
        int currentTypeEndLine;
        boolean hasPendingTest;

        ScanState(String relativePath, List<String> lines, List<String> masked) {
            this.relativePath = relativePath;
            this.lines = lines;
            this.masked = masked;
        }
    }

    @Override
    public boolean canExtractFile(Path filePath) {
        return "java".equals(FileNames.extension(filePath));
    }

    @Override
    public List<SymbolEntry> extractSymbols(String relativePath, List<String> lines) {
        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(lines);
        ScanState state = new ScanState(relativePath, lines, masked);
        List<SymbolEntry> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            processLine(state, i, symbols);
        }
        return symbols;
    }

    private static void processLine(ScanState state, int lineIndex, List<SymbolEntry> symbols) {
        if (lineIndex + 1 > state.currentTypeEndLine) {
            state.currentType = "";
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
        state.currentType = typeEntry.name();
        state.currentTypeEndLine = typeEntry.endLine();
        state.hasPendingTest = false;
    }

    private static SymbolEntry matchTypeEntry(ScanState state, int lineIndex) {
        Matcher matcher = TYPE_PATTERN.matcher(state.masked.get(lineIndex));
        if (!matcher.find()) {
            return null;
        }
        int endLine = BraceBlockSupport.findMatchingBraceEndLine(state.masked, lineIndex);
        return new SymbolEntry(matcher.group(2), mapTypeKind(matcher.group(1)), state.relativePath, lineIndex + 1,
            endLine, state.lines.get(lineIndex).strip(), "");
    }

    private static SymbolEntry matchMethodEntry(ScanState state, int lineIndex) {
        String maskedLine = state.masked.get(lineIndex);
        if (maskedLine.length() > MAX_METHOD_SIGNATURE_LINE_LENGTH || !hasMethodBodyStart(state.masked, lineIndex)
            || maskedLine.contains("->")) {
            return null;
        }
        Matcher matcher = METHOD_PATTERN.matcher(maskedLine);
        if (!matcher.find() || CONTROL_KEYWORDS.contains(matcher.group(1))) {
            return null;
        }
        int endLine = BraceBlockSupport.findMatchingBraceEndLine(state.masked, lineIndex);
        SymbolKind kind = state.hasPendingTest ? SymbolKind.TEST : SymbolKind.METHOD;
        return new SymbolEntry(matcher.group(1), kind, state.relativePath, lineIndex + 1, endLine,
            state.lines.get(lineIndex).strip(), state.currentType);
    }

    private static boolean hasMethodBodyStart(List<String> masked, int lineIndex) {
        int limit = Math.min(masked.size(), lineIndex + 3);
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
