// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.index;

import java.util.List;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 符号影响半径分析结果：聚合定义位置、直接引用文件与受影响的测试文件清单。
 */
public record ImpactReport(String symbolName, List<SymbolEntry> definitions, List<String> referencingFiles,
    List<String> affectedTestFiles) {
    public ImpactReport {
        String rawSymbol = symbolName;
        symbolName = Checks.isNotBlank(rawSymbol, () -> new IllegalArgumentException(
            "Symbol name \"" + rawSymbol + "\" is invalid: expected non-blank symbol"));
        definitions = Copies.list(definitions);
        referencingFiles = Copies.list(referencingFiles);
        affectedTestFiles = Copies.list(affectedTestFiles);
    }

    /**
     * 判断该符号是否在当前工作区中找到了至少一处定义。
     *
     * <p>示例：{@code boolean found = report.hasDefinitions();}
     */
    public boolean hasDefinitions() {
        return !definitions.isEmpty();
    }
}
