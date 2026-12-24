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

    private static final Pattern CLASS_PATTERN = Pattern.compile("^(\\s*)class\\s+([A-Za-z_][A-Za-z0-9_]*)\\b"); // 匹配类声明及前导缩进
    private static final Pattern DEF_PATTERN = Pattern.compile(
            "^(\\s*)(?:async\\s+)?def\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\("); // 匹配同步/异步函数声明及前导缩进

    private static class ScanState {
        final String relativePath; // 当前源文件相对路径
        final List<String> lines; // 原始源码行
        String currentClass = ""; // 当前外层类名
        int currentClassIndent = -1; // 当前外层类缩进空格数

        /** 初始化单文件缩进扫描上下文 */
        ScanState(String relativePath, List<String> lines) {
            this.relativePath = relativePath;
            this.lines = lines;
        }
    }

    @Override
    public boolean canExtractFile(Path filePath) {
        return "py".equals(FileNames.extension(filePath));
    }

    /** 逐行扫描 Python 源码，按缩进层次提取类、函数、方法和 test_* 测试函数 */
    @Override
    public List<SymbolEntry> extractSymbols(String relativePath, List<String> lines) {
        ScanState state = new ScanState(relativePath, lines);
        List<SymbolEntry> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            processLine(state, i, symbols);
        }
        return symbols;
    }

    /** 匹配单行的 class 或 def 声明，并维护当前外层类的缩进状态 */
    private static void processLine(ScanState state, int lineIndex, List<SymbolEntry> symbols) {
        String line = state.lines.get(lineIndex);

        // 命中 class 时刷新当前外层类名和基准缩进，后面缩进更深的 def 会挂到它名下
        Matcher classMatcher = CLASS_PATTERN.matcher(line);
        if (classMatcher.find()) {
            state.currentClassIndent = measureLeadingSpaces(classMatcher.group(1));
            state.currentClass = classMatcher.group(2);
            int endLine = findIndentedBlockEndLine(state.lines, lineIndex, state.currentClassIndent);
            symbols.add(new SymbolEntry(state.currentClass, SymbolKind.CLASS, state.relativePath, lineIndex + 1,
                    endLine, line.strip(), ""));
            return;
        }

        // 没命中 class 再检查同步/异步 def 声明
        Matcher defMatcher = DEF_PATTERN.matcher(line);
        if (defMatcher.find()) {
            symbols.add(recordDefEntry(state, lineIndex, defMatcher));
        }
    }

    /** 根据当前 def 的缩进判断是否已退回顶层，再构造对应的函数/方法/测试符号 */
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

    /** 区分 pytest 测试函数（test_ 开头）、顶层函数和类成员方法 */
    private static SymbolKind resolveDefKind(String name, String containerName) {
        if (name.startsWith("test_")) {
            return SymbolKind.TEST;
        }
        return containerName.isEmpty() ? SymbolKind.FUNCTION : SymbolKind.METHOD;
    }

    /** 向下扫描缩进代码块，直到遇到缩进不大于声明行的首个非空非注释行，返回块末行号（1-based） */
    private static int findIndentedBlockEndLine(List<String> lines, int startIndex, int headerIndent) {
        int lastBodyLine = startIndex + 1;

        // 空行和纯注释行不算退缩进，只有真正代码行缩进回退到声明层级及以外才算块结束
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

    /** 计算行首缩进宽度（制表符按 4 个空格折算） */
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
