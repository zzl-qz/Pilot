package com.pilot.core.verify;

import java.util.List;

import com.pilot.core.ledger.ToolOutcome;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 跨构建工具的统一结构化验证报告，可直接转换为 ToolOutcome.VerifyOutcome 写入运行账本
 */
public record VerifyReport(String adapterName, boolean isPassed, int passedCount, int failedCount, int skippedCount,
        List<TestFailureDetail> failures, String summary) {

    /** 构造时做边界校验并做防御性拷贝，防止负数统计或外部篡改失败列表 */
    public VerifyReport {
        adapterName = Checks.isNotBlank(adapterName, "适配器名称不能为空");
        Checks.isTrue(passedCount >= 0 && failedCount >= 0 && skippedCount >= 0, "测试计数不能为负数");
        failures = Copies.list(failures);
        summary = Copies.trimmed(summary);
    }

    /**
     * 将验证报告转换为写入运行账本的强类型验证结果
     */
    public ToolOutcome.VerifyOutcome toToolOutcome() {
        List<String> failureLines = failures.stream()
                .map(TestFailureDetail::formatSummary)
                .filter(item -> !item.isBlank())
                .toList();
        return new ToolOutcome.VerifyOutcome(adapterName, isPassed && failedCount == 0, passedCount, failedCount,
                failureLines);
    }
}
