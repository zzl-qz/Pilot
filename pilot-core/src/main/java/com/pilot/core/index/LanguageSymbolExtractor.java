package com.pilot.core.index;

import java.nio.file.Path;
import java.util.List;

/**
 * 按语言划分的符号提取器接口
 */
public interface LanguageSymbolExtractor {

    /**
     * 判断当前提取器是否支持解析给定路径的源文件
     */
    boolean canExtractFile(Path filePath);

    /**
     * 从源码行列表中提取符号定义及其起止行号（1-based）
     */
    List<SymbolEntry> extractSymbols(String relativePath, List<String> lines);
}
