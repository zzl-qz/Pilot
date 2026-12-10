// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.index;

import java.nio.file.Path;
import java.util.List;

/**
 * 按语言划分的符号提取器接口，每种语言保持独立小文件实现。
 */
public interface LanguageSymbolExtractor {
    /**
     * 判断当前提取器是否支持解析给定路径的源文件。
     *
     * <p>示例：{@code boolean canParse = extractor.canExtractFile(Path.of("src/App.java"));}
     */
    boolean canExtractFile(Path filePath);

    /**
     * 从源码行列表中提取符号定义及其起止行号（1-based）。
     *
     * <p>示例：{@code List<SymbolEntry> symbols = extractor.extractSymbols("src/App.java", lines);}
     */
    List<SymbolEntry> extractSymbols(String relativePath, List<String> lines);
}
