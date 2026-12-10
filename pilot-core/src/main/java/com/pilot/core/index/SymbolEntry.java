// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.index;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 单个代码符号的定位元数据，覆盖跨语言定义名、行范围与所属容器。
 */
public record SymbolEntry(String name, SymbolKind kind, String relativePath, int startLine, int endLine,
    String signature, String containerName) {
    public SymbolEntry {
        String rawName = name;
        String rawPath = relativePath;
        name = Checks.isNotBlank(rawName,
            () -> new IllegalArgumentException("Symbol name \"" + rawName + "\" is invalid: expected non-blank name"));
        kind = Checks.isNotNull(kind,
            () -> new IllegalArgumentException("Symbol kind null is invalid: expected non-null SymbolKind"));
        relativePath = Checks
            .isNotBlank(rawPath,
                () -> new IllegalArgumentException(
                    "Relative path \"" + rawPath + "\" is invalid: expected non-blank workspace path"))
            .replace('\\', '/');
        Checks.isTrue(startLine >= 1 && endLine >= startLine, () -> new IllegalArgumentException(
            "Line range [" + startLine + ", " + endLine + "] is invalid: expected 1 <= startLine <= endLine"));
        signature = Copies.trimmed(signature);
        containerName = Copies.trimmed(containerName);
    }

    /**
     * 判断该符号是否属于测试代码（测试函数、测试类或测试文件路径）。
     *
     * <p>示例：{@code boolean isTest = entry.isTestSymbol();}
     */
    public boolean isTestSymbol() {
        return kind == SymbolKind.TEST || CodeGraph.isTestPath(relativePath);
    }

    /**
     * 返回用于向调用方或模型展示的紧凑定位标签，格式为 {@code path:start-end}。
     *
     * <p>示例：{@code String label = entry.formatLocation();}
     */
    public String formatLocation() {
        return relativePath + ":" + startLine + "-" + endLine;
    }
}
