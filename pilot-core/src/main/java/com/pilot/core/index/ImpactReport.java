package com.pilot.core.index;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.List;

/**
 * 符号影响半径分析结果：聚合定义位置、直接引用文件与受影响的测试文件清单
 */
public record ImpactReport(String symbolName, List<SymbolEntry> definitions, List<String> referencingFiles,
        List<String> affectedTestFiles) {

    /** 校验符号名非空并冻结三个结果列表，防调用方修改 */
    public ImpactReport {
        symbolName = Checks.isNotBlank(symbolName, "符号名不能为空");
        definitions = Copies.list(definitions);
        referencingFiles = Copies.list(referencingFiles);
        affectedTestFiles = Copies.list(affectedTestFiles);
    }

    /**
     * 判断该符号是否在当前工作区中找到了至少一处定义
     */
    public boolean hasDefinitions() {
        return !definitions.isEmpty();
    }
}
