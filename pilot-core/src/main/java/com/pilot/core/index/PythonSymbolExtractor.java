package com.pilot.core.index;

import com.pilot.core.util.FileNames;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Python 源文件符号提取器：按缩进层级定位类、函数、异步函数与 pytest 用例范围
 */
public class PythonSymbolExtractor implements LanguageSymbolExtractor {

    private static final Pattern CLASS_PATTERN = Pattern.compile("^(\\s*)class\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern DEF_PATTERN = Pattern.compile(
            "^(\\s*)(?:async\\s+)?def\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\(");

    private static class ScanState {
        final String relativePath; // 当前源文件相对路径
        final List<String> lines; // 原始源码行
        String currentClass = ""; // 当前外层类名
        int currentClassIndent = -1; // 当前外层类缩进空格数

        ScanState(String relativePath, List<String> lines) {
            this.relativePath = relativePath;
            this.lines = lines;
        }
    }

    @Override
    public boolean canExtractFile(Path filePath) {
        return "py".equals(FileNames.extension(filePath));
    }

    @Override
    public List<SymbolEntry> extractSymbols(String relativePath, List<String> lines) {
        ScanState state = new ScanState(relativePath, lines);
        List<SymbolEntry> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            processLine(state, i, symbols);
        }
        return symbols;
    }

    private static void processLine(ScanState state, int lineIndex, List<SymbolEntry> symbols) {
        String line = state.lines.get(lineIndex);
        Matcher classMatcher = CLASS_PATTERN.matcher(line);
        if (classMatcher.find()) {
            state.currentClassIndent = measureLeadingSpaces(classMatcher.group(1));
            state.currentClass = classMatcher.group(2);
            int endLine = findIndentedBlockEndLine(state.lines, lineIndex, state.currentClassIndent);
            symbols.add(new SymbolEntry(state.currentClass, SymbolKind.CLASS, state.relativePath, lineIndex + 1,
                    endLine, line.strip(), ""));
            return;
        }
        Matcher defMatcher = DEF_PATTERN.matcher(line);
        if (defMatcher.find()) {
            symbols.add(recordDefEntry(state, lineIndex, defMatcher));
        }
    }

    private static SymbolEntry recordDefEntry(ScanState state, int lineIndex, Matcher defMatcher) {
        int indent = measureLeadingSpaces(defMatcher.group(1));
        if (indent <= state.currentClassIndent) {
            state.currentClass = "";
            state.currentClassIndent = -1;
        }
        String name = defMatcher.group(2);
        int endLine = findIndentedBlockEndLine(state.lines, lineIndex, indent);
        SymbolKind kind = resolveDefKind(name, state.currentClass);
        return new SymbolEntry(name, kind, state.relativePath, lineIndex + 1, endLine,
                state.lines.get(lineIndex).strip(), state.currentClass);
    }

    private static SymbolKind resolveDefKind(String name, String containerName) {
        if (name.startsWith("test_")) {
            return SymbolKind.TEST;
        }
        return containerName.isEmpty() ? SymbolKind.FUNCTION : SymbolKind.METHOD;
    }

    private static int findIndentedBlockEndLine(List<String> lines, int startIndex, int headerIndent) {
        int lastBodyLine = startIndex + 1;
        for (int i = startIndex + 1; i < lines.size(); i++) {
            String line = lines.get(i);
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (measureLeadingSpaces(line) <= headerIndent) {
                return lastBodyLine;
            }
            lastBodyLine = i + 1;
        }
        return lastBodyLine;
    }

    private static int measureLeadingSpaces(String text) {
        int spaces = 0;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == ' ') {
                spaces++;
            } else if (current == '\t') {
                spaces += 4;
            } else {
                break;
            }
        }
        return spaces;
    }
}
