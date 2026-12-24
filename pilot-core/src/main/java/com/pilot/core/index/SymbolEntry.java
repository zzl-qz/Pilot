package com.pilot.core.index;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 单个代码符号的定位元数据，覆盖跨语言定义名、行范围与所属容器
 */
public record SymbolEntry(String name, SymbolKind kind, String relativePath, int startLine, int endLine,
        String signature, String containerName) {

    /** 校验符号必填字段与起止行号合法性，并统一路径斜杠格式 */
    public SymbolEntry {
        name = Checks.isNotBlank(name, "符号名不能为空");
        kind = Checks.isNotNull(kind, "符号类型不能为空");
        relativePath = Checks.isNotBlank(relativePath, "相对路径不能为空").replace('\\', '/');
        Checks.isTrue(startLine >= 1 && endLine >= startLine, "行号范围不合法");
        signature = Copies.trimmed(signature);
        containerName = Copies.trimmed(containerName);
    }

    /**
     * 判断该符号是否属于测试代码（测试函数、测试类或测试文件路径）
     */
    public boolean isTestSymbol() {
        return kind == SymbolKind.TEST || CodeGraph.isTestPath(relativePath);
    }

    /**
     * 返回紧凑定位标签（格式为 {@code path:start-end}）
     */
    public String formatLocation() {
        return relativePath + ":" + startLine + "-" + endLine;
    }
}
